#!/usr/bin/env python3
"""Drives a real-editor-shaped LSP request sequence against a dotty.tools.languageserver.Main
process launched with the given command: initialize with a real editor's full capabilities and
workspaceFolders, didOpen/didChange, hover, definition, completion, references, rename,
documentSymbol and workspace/symbol, against real dotc compilation of build/lsp-trace-fixture.
An end-to-end functional test to run by hand after changing Main.scala/Lsp.scala/PcLanguageServer.scala
(it once traced reflection config for the lsp4j+Gson server; see docs/findings.md
"JVM-free language server (LSP)").

Usage: lsp-trace-drive.py <project-dir> <command...>
<project-dir> must contain Model.scala, Greeter.scala, Main.scala (see
build/lsp-trace-fixture/) and have a .scalino-build/scalino-lsp.json already generated
there (e.g. via `dist/scalino setup-ide Model.scala Greeter.scala Main.scala`).
"""
import json, subprocess, sys, threading, time, queue, os

def uri(path):
    # file:///D:/a/b on Windows (file://D:\a\b is not a URI); POSIX paths already start with a slash
    if os.name == "nt":
        import pathlib
        return pathlib.Path(path).as_uri()
    return "file://" + path

class LspClient:
    def __init__(self, proc):
        self.proc = proc
        self.next_id = 1
        self.notifications = queue.Queue()
        self.responses = {}
        self.lock = threading.Lock()
        self.cond = threading.Condition(self.lock)
        threading.Thread(target=self._read_loop, daemon=True).start()
        self.stderr_lines = []
        threading.Thread(target=self._stderr_loop, daemon=True).start()

    def _stderr_loop(self):
        for line in iter(self.proc.stderr.readline, b''):
            self.stderr_lines.append(line.decode('utf-8', errors='replace').rstrip())

    def _read_loop(self):
        stdout = self.proc.stdout
        while True:
            headers = {}
            while True:
                line = stdout.readline()
                if not line:
                    return
                line = line.rstrip(b'\r\n')
                if line == b'':
                    break
                if b':' in line:
                    k, v = line.split(b':', 1)
                    headers[k.strip().lower()] = v.strip()
            length = int(headers.get(b'content-length', b'0'))
            body = b''
            while len(body) < length:
                chunk = stdout.read(length - len(body))
                if not chunk:
                    return
                body += chunk
            try:
                msg = json.loads(body.decode('utf-8'))
            except Exception:
                continue
            with self.cond:
                if 'id' in msg and ('result' in msg or 'error' in msg):
                    self.responses[msg['id']] = msg
                    self.cond.notify_all()
                else:
                    self.notifications.put(msg)

    def send(self, method, params, is_notification=False):
        msg = {"jsonrpc": "2.0", "method": method, "params": params}
        if not is_notification:
            msg_id = self.next_id
            self.next_id += 1
            msg["id"] = msg_id
        else:
            msg_id = None
        data = json.dumps(msg).encode('utf-8')
        header = f"Content-Length: {len(data)}\r\n\r\n".encode('utf-8')
        self.proc.stdin.write(header + data)
        self.proc.stdin.flush()
        return msg_id

    def request(self, method, params, timeout=150):
        start = time.time()
        msg_id = self.send(method, params, is_notification=False)
        with self.cond:
            while msg_id not in self.responses:
                remaining = timeout - (time.time() - start)
                if remaining <= 0:
                    return None, None
                self.cond.wait(timeout=remaining)
            resp = self.responses.pop(msg_id)
        elapsed = time.time() - start
        return resp, elapsed

    def notify(self, method, params):
        self.send(method, params, is_notification=True)

    def drain_notifications(self, predicate, timeout=5):
        start = time.time()
        collected = []
        while time.time() - start < timeout:
            try:
                n = self.notifications.get(timeout=0.2)
                collected.append(n)
                if predicate(n):
                    return n, collected
            except queue.Empty:
                continue
        return None, collected

def section(title):
    print("\n" + "=" * 100); print(title); print("=" * 100)

def show(label, resp, elapsed):
    if resp is None:
        print(f"[{label}] NO RESPONSE (timeout)"); return
    ms = f"{elapsed*1000:.0f}ms" if elapsed is not None else "?"
    if 'error' in resp:
        print(f"[{label}] ERROR in {ms}: {json.dumps(resp['error'])}")
    else:
        print(f"[{label}] OK in {ms}")

def main():
    if len(sys.argv) < 3:
        print("usage: lsp-trace-drive.py <project-dir> <command...>", file=sys.stderr)
        sys.exit(1)
    project = os.path.abspath(sys.argv[1])
    cmd = sys.argv[2:]

    model_uri = uri(os.path.join(project, "Model.scala"))
    greeter_uri = uri(os.path.join(project, "Greeter.scala"))
    main_uri = uri(os.path.join(project, "Main.scala"))
    with open(os.path.join(project, "Model.scala")) as f: model_text = f.read()
    with open(os.path.join(project, "Greeter.scala")) as f: greeter_text = f.read()
    with open(os.path.join(project, "Main.scala")) as f: main_text = f.read()
    main_text_broken = main_text.replace(
        'val a = Point(0, 0)',
        'val a: Point = Point(0, 0)\n  val badVal: Int = "not an int"'
    )

    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                             stderr=subprocess.PIPE, cwd=project)
    client = LspClient(proc)
    ok = True
    try:
        # A real editor's `initialize` carries `clientInfo` and a deeply nested `capabilities` tree.
        # A bare `"capabilities": {}` never exercised it, and a real client's `initialize` died
        # with "Type ... was never registered" in Gson (invisible to the client, only in the
        # server's stderr). See docs/findings.md "JVM-free language server (LSP)".
        client_capabilities = {
            "workspace": {
                "applyEdit": True,
                "workspaceEdit": {"documentChanges": True, "resourceOperations": ["create", "rename", "delete"]},
                "didChangeConfiguration": {"dynamicRegistration": True},
                "inlayHint": {"refreshSupport": True},
                "didChangeWatchedFiles": {"dynamicRegistration": True},
                "symbol": {"dynamicRegistration": True, "symbolKind": {"valueSet": list(range(1, 27))}},
                "executeCommand": {"dynamicRegistration": True},
                "workspaceFolders": True,
                "configuration": True,
            },
            "textDocument": {
                "synchronization": {"dynamicRegistration": True, "willSave": True, "willSaveWaitUntil": True, "didSave": True},
                "completion": {
                    "dynamicRegistration": True,
                    "completionItem": {
                        "snippetSupport": True,
                        "commitCharactersSupport": True,
                        "documentationFormat": ["markdown", "plaintext"],
                        "deprecatedSupport": True,
                        "preselectSupport": True,
                    },
                    "completionItemKind": {"valueSet": list(range(1, 26))},
                    "contextSupport": True,
                },
                "hover": {"dynamicRegistration": True, "contentFormat": ["markdown", "plaintext"]},
                "signatureHelp": {
                    "dynamicRegistration": True,
                    "signatureInformation": {"documentationFormat": ["markdown", "plaintext"]},
                },
                "declaration": {"dynamicRegistration": True, "linkSupport": True},
                "definition": {"dynamicRegistration": True, "linkSupport": True},
                "typeDefinition": {"dynamicRegistration": True, "linkSupport": True},
                "implementation": {"dynamicRegistration": True, "linkSupport": True},
                "references": {"dynamicRegistration": True},
                "documentHighlight": {"dynamicRegistration": True},
                "documentSymbol": {
                    "dynamicRegistration": True,
                    "symbolKind": {"valueSet": list(range(1, 27))},
                    "hierarchicalDocumentSymbolSupport": True,
                },
                "codeAction": {
                    "dynamicRegistration": True,
                    "codeActionLiteralSupport": {"codeActionKind": {"valueSet": ["", "quickfix", "refactor", "source"]}},
                },
                "codeLens": {"dynamicRegistration": True},
                "documentLink": {"dynamicRegistration": True, "tooltipSupport": True},
                "colorProvider": {"dynamicRegistration": True},
                "formatting": {"dynamicRegistration": True},
                "rangeFormatting": {"dynamicRegistration": True},
                "onTypeFormatting": {"dynamicRegistration": True},
                "rename": {"dynamicRegistration": True, "prepareSupport": True},
                "publishDiagnostics": {"relatedInformation": True, "tagSupport": {"valueSet": [1, 2]}},
                "foldingRange": {"dynamicRegistration": True, "rangeLimit": 5000, "lineFoldingOnly": True},
            },
            "window": {"workDoneProgress": True},
            # Zed's `initialize` also sends these two groups; without them in this fixture a real
            # Zed launch hung ~60s (the read-loop pool's keep-alive) and then self-exited with no
            # error. Bisected to these two fields; see docs/findings.md "JVM-free language server (LSP)".
            "general": {"positionEncodings": ["utf-16"]},
            "experimental": {"serverStatusNotification": True, "localDocs": True},
        }

        section("initialize (with clientInfo + full nested capabilities + workspaceFolders, like a real editor)")
        resp, elapsed = client.request("initialize", {
            "processId": os.getpid(),
            "clientInfo": {"name": "trace-client", "version": "0.1.0"},
            "rootUri": uri(project),
            "capabilities": client_capabilities,
            "trace": "off",
            "workspaceFolders": [{"uri": uri(project), "name": os.path.basename(project)}],
        }, timeout=60)
        show("initialize", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        client.notify("initialized", {})
        time.sleep(0.5)

        section("didOpen x3")
        for u, text in [(model_uri, model_text), (greeter_uri, greeter_text), (main_uri, main_text)]:
            client.notify("textDocument/didOpen", {"textDocument": {"uri": u, "languageId": "scala", "version": 1, "text": text}})
        t0 = time.time(); diags = {}
        while time.time() - t0 < 20 and len(diags) < 3:
            n, _ = client.drain_notifications(lambda n: n.get("method") == "textDocument/publishDiagnostics", timeout=2)
            if n:
                diags[n["params"]["uri"]] = n["params"]["diagnostics"]
        print(f"got diagnostics for {len(diags)}/3 files")
        # The fixture compiles cleanly. Main.scala's `Counter()` is a constructor-proxy call to a
        # class in a file never opened here, which the PC late-compiles from its source path: it
        # used to fail with "Expected a term, but found a type: Counter" (patches/scala3-0067),
        # leaving everything typed from `c` symbol-less (no definition/hover).
        for u, ds in diags.items():
            for d in ds:
                if d.get("severity") == 1:
                    print(f"  unexpected error in {os.path.basename(u)}:{d['range']['start']['line'] + 1}: {d['message']}")
                    ok = False

        main_lines = main_text.splitlines()
        hover_line = col = None
        for i, l in enumerate(main_lines):
            if "Point.distance" in l:
                hover_line = i; col = l.index("distance") + 2; break

        section("hover(distance)")
        resp, elapsed = client.request("textDocument/hover", {"textDocument": {"uri": main_uri}, "position": {"line": hover_line, "character": col}})
        show("hover(distance)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("definition(distance)")
        resp, elapsed = client.request("textDocument/definition", {"textDocument": {"uri": main_uri}, "position": {"line": hover_line, "character": col}})
        show("definition(distance)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("definition(Counter) -- constructor-proxy call to a class in a never-opened file")
        cline = next(i for i, l in enumerate(main_lines) if "Counter(" in l)
        resp, elapsed = client.request("textDocument/definition", {"textDocument": {"uri": main_uri}, "position": {"line": cline, "character": main_lines[cline].index("Counter(") + 2}})
        show("definition(Counter)", resp, elapsed)
        targets = [loc["uri"] for loc in (resp or {}).get("result") or []]
        print(f"  -> {targets}")
        ok = ok and any(t.endswith("Counter.scala") for t in targets)

        section("definition+hover on declaration names (case class without companion, enum case with one)")
        kinds_path = os.path.join(project, "Kinds.scala")
        kinds_uri = uri(kinds_path)
        with open(kinds_path) as f: kinds_text = f.read()
        client.notify("textDocument/didOpen", {"textDocument": {"uri": kinds_uri, "languageId": "scala", "version": 1, "text": kinds_text}})
        kinds_lines = kinds_text.splitlines()
        for decl, name in [("case class Tag", "Tag"), ("case Red", "Red"), ("Small, Medium", "Medium"), ("(Tag(\"a\")", "Tag")]:
            kl = next(i for i, l in enumerate(kinds_lines) if decl in l)
            kpos = {"line": kl, "character": kinds_lines[kl].index(decl) + decl.index(name) + 1}
            dresp, delapsed = client.request("textDocument/definition", {"textDocument": {"uri": kinds_uri}, "position": kpos})
            hresp, _ = client.request("textDocument/hover", {"textDocument": {"uri": kinds_uri}, "position": kpos})
            show(f"definition({name})", dresp, delapsed)
            dlocs = (dresp or {}).get("result") or []
            hov = (hresp or {}).get("result")
            print(f"  {name}: {len(dlocs)} location(s), hover {'present' if hov else 'MISSING'}")
            ok = ok and len(dlocs) > 0 and bool(hov)

        gline = gcol = None
        for i, l in enumerate(main_lines):
            if "g.greet" in l:
                gline = i; gcol = l.index("g.greet") + 2; break
        section("completion(g.)")
        resp, elapsed = client.request("textDocument/completion", {"textDocument": {"uri": main_uri}, "position": {"line": gline, "character": gcol}})
        show("completion(g.)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("references(distance)")
        resp, elapsed = client.request("textDocument/references", {"textDocument": {"uri": main_uri}, "position": {"line": hover_line, "character": col}, "context": {"includeDeclaration": True}})
        show("references(distance)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("rename(distance->dist)")
        resp, elapsed = client.request("textDocument/rename", {"textDocument": {"uri": main_uri}, "position": {"line": hover_line, "character": col}, "newName": "dist"})
        show("rename(distance->dist)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("documentSymbol(Model.scala)")
        resp, elapsed = client.request("textDocument/documentSymbol", {"textDocument": {"uri": model_uri}})
        show("documentSymbol(Model.scala)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("workspace/symbol(Point)")
        resp, elapsed = client.request("workspace/symbol", {"query": "Point"})
        show("workspace/symbol(Point)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("textDocument/typeDefinition(distance)")
        resp, elapsed = client.request("textDocument/typeDefinition", {"textDocument": {"uri": main_uri}, "position": {"line": hover_line, "character": col}})
        show("typeDefinition(distance)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("textDocument/prepareRename(distance)")
        resp, elapsed = client.request("textDocument/prepareRename", {"textDocument": {"uri": main_uri}, "position": {"line": hover_line, "character": col}})
        show("prepareRename(distance)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp

        section("textDocument/selectionRange(distance)")
        resp, elapsed = client.request("textDocument/selectionRange", {"textDocument": {"uri": main_uri}, "positions": [{"line": hover_line, "character": col}]})
        show("selectionRange(distance)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp
        if resp is not None and 'error' not in resp:
            print(f"  {len(resp['result'])} selection range(s) returned")

        section("textDocument/inlayHint(Main.scala, full range)")
        resp, elapsed = client.request("textDocument/inlayHint", {
            "textDocument": {"uri": main_uri},
            "range": {"start": {"line": 0, "character": 0}, "end": {"line": len(main_lines), "character": 0}},
        })
        show("inlayHint(Main.scala)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp
        if resp is not None and 'error' not in resp:
            print(f"  {len(resp['result'])} inlay hint(s) returned")
            hints_all = len(resp['result'])
            ok = ok and hints_all > 0

            section("workspace/didChangeConfiguration: disable every inlay hint kind")
            kinds = ["inferredTypes", "typeParameters", "implicitArguments", "implicitConversions",
                     "byNameParameters", "namedParameters", "hintsInPatternMatch"]
            def settings(enabled):
                return {"settings": {"scalino-lsp": {"inlayHints": {k: {"enable": enabled} for k in kinds}}}}
            hint_params = {
                "textDocument": {"uri": main_uri},
                "range": {"start": {"line": 0, "character": 0}, "end": {"line": len(main_lines), "character": 0}},
            }
            client.notify("workspace/didChangeConfiguration", settings(False))
            refresh, _ = client.drain_notifications(lambda n: n.get("method") == "workspace/inlayHint/refresh")
            print(f"  refresh request from server: {refresh is not None}")
            ok = ok and refresh is not None
            resp, elapsed = client.request("textDocument/inlayHint", hint_params)
            n_off = len(resp['result']) if resp and 'error' not in resp else -1
            print(f"  {n_off} inlay hint(s) with all kinds disabled")
            ok = ok and n_off == 0

            client.notify("workspace/didChangeConfiguration", settings(True))
            resp, elapsed = client.request("textDocument/inlayHint", hint_params)
            n_on = len(resp['result']) if resp and 'error' not in resp else -1
            print(f"  {n_on} inlay hint(s) after re-enabling")
            ok = ok and n_on == hints_all

        section("textDocument/semanticTokens/full(Main.scala)")
        resp, elapsed = client.request("textDocument/semanticTokens/full", {"textDocument": {"uri": main_uri}})
        show("semanticTokens(Main.scala)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp
        if resp is not None and 'error' not in resp:
            data = resp['result']['data']
            print(f"  {len(data)} ints ({len(data)//5} tokens)")
            ok = ok and len(data) > 0 and len(data) % 5 == 0

        section("textDocument/codeAction(distance)")
        resp, elapsed = client.request("textDocument/codeAction", {
            "textDocument": {"uri": main_uri},
            "range": {"start": {"line": hover_line, "character": col}, "end": {"line": hover_line, "character": col}},
            "context": {"diagnostics": []},
        })
        show("codeAction(distance)", resp, elapsed)
        ok = ok and resp is not None and 'error' not in resp
        if resp is not None and 'error' not in resp:
            print(f"  {len(resp['result'])} code action(s): {[a['title'] for a in resp['result']]}")

        section("didChange: introduce type error")
        client.notify("textDocument/didChange", {"textDocument": {"uri": main_uri, "version": 2}, "contentChanges": [{"text": main_text_broken}]})
        n, _ = client.drain_notifications(
            lambda n: n.get("method") == "textDocument/publishDiagnostics" and n["params"]["uri"] == main_uri and len(n["params"]["diagnostics"]) > 0,
            timeout=150)
        print("got error diagnostics after didChange" if n else "NO error diagnostics within 150s")
        ok = ok and n is not None

        section("STDERR")
        time.sleep(0.5)
        for line in client.stderr_lines:
            print(line)
    finally:
        try:
            client.request("shutdown", {}, timeout=5)
            client.notify("exit", {})
        except Exception:
            pass
        time.sleep(0.5)
        proc.terminate()
        try:
            proc.wait(timeout=5)
        except Exception:
            proc.kill()

    sys.exit(0 if ok else 1)

if __name__ == "__main__":
    main()

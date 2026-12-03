#!/usr/bin/env python3
"""Editor-shaped robustness driver for scalino-lsp against a real project.

For each given file it:
  1. opens it and records the baseline diagnostics;
  2. sweeps go-to-definition (and hover where definition is empty) over every identifier outside
     comments and strings, reporting "dead spots": identifiers neither request resolves;
  3. replays edit scenarios the way VS Code drives a server: full-text didChange per keystroke,
     then semanticTokens/full, inlayHint, codeAction and documentHighlight for the new version,
     completion after `.`, signatureHelp after `(`, and `$/cancelRequest` for the previous
     keystroke's requests that are still pending;
  4. restores the original text after each scenario and checks the server recovered: the same
     error diagnostics as the baseline, and definitions that worked before still work.

Reports timeouts (a request unanswered for --timeout seconds: what an editor shows as a hang),
JSON-RPC errors, a dead server, exceptions printed to stderr, and per-method latency.

Usage: lsp-fuzz.py [--timeout S] [--seed N] [--scenarios N] [--no-sweep] [--sweep-limit N]
                   <project-dir> <file...> -- <server command...>
Needs <project-dir>/.scalino-build/scalino-lsp.json (`scalino setup-ide ...`).
"""
import argparse, json, os, queue, random, re, subprocess, sys, threading, time, zlib

KEYWORDS = set("""abstract case catch class def do else enum export extends false final finally for
forSome given if implicit import inline lazy match new null object opaque open override package
private protected return sealed super then this throw trait transparent true try type using val var
while with yield derives end extension infix as""".split())


class Client:
    def __init__(self, cmd, cwd):
        self.proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=subprocess.PIPE, cwd=cwd)
        self.next_id = 1
        self.lock = threading.Condition()
        self.responses = {}
        self.sent_at = {}
        self.methods = {}
        self.diags = {}          # uri -> (version_seen_counter, diagnostics)
        self.diag_seq = 0
        self.stderr = []
        self.write_lock = threading.Lock()
        self.max_rss_mb = 0
        self.rss_limit_mb = 0
        self.killed_for_rss = False
        threading.Thread(target=self._read, daemon=True).start()
        threading.Thread(target=self._read_err, daemon=True).start()
        threading.Thread(target=self._watch_rss, daemon=True).start()

    def _watch_rss(self):
        # Tracks the server's peak RSS; past --rss-limit-mb kills it (a runaway server once swapped
        # a 16 GB machine into a reboot).
        while self.proc.poll() is None:
            try:
                kb = int(subprocess.run(["ps", "-o", "rss=", "-p", str(self.proc.pid)], capture_output=True, text=True).stdout.strip() or 0)
            except Exception:
                kb = 0
            self.max_rss_mb = max(self.max_rss_mb, kb // 1024)
            if self.rss_limit_mb and kb // 1024 > self.rss_limit_mb:
                self.killed_for_rss = True
                self.proc.kill()
                return
            time.sleep(0.5)

    def _read_err(self):
        for line in iter(self.proc.stderr.readline, b''):
            self.stderr.append(line.decode('utf-8', 'replace').rstrip())

    def _read(self):
        out = self.proc.stdout
        while True:
            headers = {}
            while True:
                line = out.readline()
                if not line:
                    with self.lock:
                        self.lock.notify_all()
                    return
                line = line.rstrip(b'\r\n')
                if not line:
                    break
                k, _, v = line.partition(b':')
                headers[k.strip().lower()] = v.strip()
            n = int(headers.get(b'content-length', b'0'))
            body = b''
            while len(body) < n:
                chunk = out.read(n - len(body))
                if not chunk:
                    return
                body += chunk
            msg = json.loads(body)
            if 'method' in msg and 'id' in msg:
                # server -> client request (e.g. workspace/inlayHint/refresh): answer null
                self._write({"jsonrpc": "2.0", "id": msg['id'], "result": None})
                continue
            with self.lock:
                if 'id' in msg:
                    self.responses[msg['id']] = (msg, time.time())
                elif msg.get('method') == 'textDocument/publishDiagnostics':
                    self.diag_seq += 1
                    self.diags[msg['params']['uri']] = (self.diag_seq, msg['params']['diagnostics'])
                self.lock.notify_all()

    def _write(self, msg):
        data = json.dumps(msg).encode()
        with self.write_lock:
            try:
                self.proc.stdin.write(b"Content-Length: %d\r\n\r\n" % len(data) + data)
                self.proc.stdin.flush()
            except BrokenPipeError:
                pass

    def alive(self):
        return self.proc.poll() is None

    def send(self, method, params):
        with self.lock:
            i = self.next_id
            self.next_id += 1
            self.sent_at[i] = time.time()
            self.methods[i] = method
        self._write({"jsonrpc": "2.0", "id": i, "method": method, "params": params})
        return i

    def notify(self, method, params):
        self._write({"jsonrpc": "2.0", "method": method, "params": params})

    def cancel(self, i):
        self.notify("$/cancelRequest", {"id": i})

    def wait(self, i, timeout):
        deadline = time.time() + timeout
        with self.lock:
            while i not in self.responses:
                left = deadline - time.time()
                if left <= 0 or not self.alive():
                    return None
                self.lock.wait(min(left, 1.0))
            return self.responses[i][0]

    def request(self, method, params, timeout):
        return self.wait(self.send(method, params), timeout)

    def wait_diags(self, uri, after_seq, timeout):
        deadline = time.time() + timeout
        with self.lock:
            while True:
                cur = self.diags.get(uri)
                if cur and cur[0] > after_seq:
                    return cur[1]
                left = deadline - time.time()
                if left <= 0 or not self.alive():
                    return None
                self.lock.wait(min(left, 1.0))


CHAR_LIT = re.compile(r"'(\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'")


def code_mask(text):
    """True for each char that is code (not inside a comment, string or char literal). The code
    inside `${...}` of an interpolated string counts as code, its own literals as literals."""
    n = len(text)
    mask = [True] * n

    def blank(a, b):
        for k in range(a, min(b, n)):
            mask[k] = False

    def lex(i, closing):
        """Lex code from i; return the index after the `}` closing it (closing=True) or n."""
        depth = 0
        while i < n:
            c = text[i]
            if text.startswith('//', i):
                j = text.find('\n', i)
                j = n if j < 0 else j
                blank(i, j); i = j
            elif text.startswith('/*', i):
                d, j = 1, i + 2
                while j < n and d:
                    if text.startswith('/*', j): d += 1; j += 2
                    elif text.startswith('*/', j): d -= 1; j += 2
                    else: j += 1
                blank(i, j); i = j
            elif c == '"':
                interp = i > 0 and (text[i - 1].isalnum() or text[i - 1] == '_')
                i = string(i, interp)
            elif c == "'" and CHAR_LIT.match(text, i):
                j = CHAR_LIT.match(text, i).end()
                blank(i, j); i = j
            elif c == '{':
                depth += 1; i += 1
            elif c == '}':
                if closing and depth == 0:
                    return i + 1
                depth -= 1; i += 1
            else:
                i += 1
        return n

    def string(i, interp):
        triple = text.startswith('"""', i)
        j = i + (3 if triple else 1)
        start = i
        while j < n:
            if triple and text.startswith('"""', j):
                j += 3
                while j < n and text[j] == '"': j += 1
                break
            if not triple and text[j] == '"':
                j += 1; break
            if not triple and text[j] == '\n':
                break
            if not triple and text[j] == '\\' :
                j += 2; continue
            if interp and text.startswith('$$', j):
                j += 2; continue
            if interp and text.startswith('${', j):
                blank(start, j + 2)
                j = lex(j + 2, True)
                start = j
                continue
            if interp and text[j] == '$' and j + 1 < n and (text[j + 1].isalpha() or text[j + 1] == '_'):
                blank(start, j + 1)
                k = j + 1
                while k < n and (text[k].isalnum() or text[k] == '_'): k += 1
                j = start = k
                continue
            j += 1
        blank(start, j)
        return j

    lex(0, False)
    return mask


def identifiers(text):
    mask = code_mask(text)
    for m in re.finditer(r'[A-Za-z_][A-Za-z0-9_]*', text):
        s = m.start()
        if not mask[s] or m.group() in KEYWORDS or m.group() == '_':
            continue
        if s > 0 and (text[s - 1].isdigit() or text[s - 1] == '`'):
            continue
        yield s, m.group()


def pos_of(text, off):
    line = text.count('\n', 0, off)
    col = off - (text.rfind('\n', 0, off) + 1)
    return {"line": line, "character": col}


class Report:
    def __init__(self):
        self.issues = []
        self.latency = {}

    def issue(self, kind, where, detail):
        self.issues.append((kind, where, detail))
        print(f"  !! {kind} {where}: {detail}", flush=True)

    def lat(self, method, secs):
        self.latency.setdefault(method, []).append(secs)


def errors_of(diags):
    return sorted((d['range']['start']['line'], d['message']) for d in (diags or []) if d.get('severity') == 1)


class Session:
    def __init__(self, client, report, args):
        self.c = client
        self.r = report
        self.args = args
        self.version = {}

    def open(self, uri, text):
        self.version[uri] = 1
        seq = self.c.diag_seq
        self.c.notify("textDocument/didOpen", {"textDocument": {"uri": uri, "languageId": "scala", "version": 1, "text": text}})
        return self.c.wait_diags(uri, seq, self.args.timeout)

    def change(self, uri, text):
        self.version[uri] += 1
        self.c.notify("textDocument/didChange", {"textDocument": {"uri": uri, "version": self.version[uri]},
                                                 "contentChanges": [{"text": text}]})

    def timed(self, method, params, where):
        t0 = time.time()
        resp = self.c.request(method, params, self.args.timeout)
        dt = time.time() - t0
        self.r.lat(method, dt)
        if resp is None:
            self.r.issue("TIMEOUT" if self.c.alive() else "DEAD", where, f"{method} unanswered after {dt:.1f}s")
        elif 'error' in resp:
            self.r.issue("ERROR", where, f"{method}: {resp['error'].get('message', '')[:300]}")
        return resp

    # -- definition sweep ---------------------------------------------------------------------
    def sweep(self, uri, text, name, limit):
        ids = list(identifiers(text))
        if limit and len(ids) > limit:
            rnd = random.Random(1)
            ids = sorted(rnd.sample(ids, limit))
        dead, resolved = [], {}
        # A random character of the identifier, the first one included: an editor sends the
        # position of the character clicked.
        pick = random.Random(2)
        for start, ident in ids:
            off = start + pick.randrange(len(ident))
            p = pos_of(text, off)
            where = f"{name}:{p['line'] + 1}:{p['character']}"
            resp = self.timed("textDocument/definition", {"textDocument": {"uri": uri}, "position": p}, where)
            if not self.c.alive():
                return dead, resolved
            locs = (resp or {}).get('result') or []
            if locs:
                resolved[off] = locs
                continue
            h = self.timed("textDocument/hover", {"textDocument": {"uri": uri}, "position": p}, where)
            if not ((h or {}).get('result')):
                dead.append((p['line'] + 1, p['character'], ident))
        return dead, resolved

    # -- edit scenarios -----------------------------------------------------------------------
    def burst(self, uri, text, cursor, pending, where):
        """What VS Code sends after a keystroke: cancel stale requests, then the per-version set."""
        for i in pending:
            self.c.cancel(i)
        pending.clear()
        p = pos_of(text, cursor)
        lines = text.count('\n')
        rng = {"start": {"line": max(0, p['line'] - 40), "character": 0}, "end": {"line": min(lines, p['line'] + 40), "character": 0}}
        doc = {"uri": uri}
        reqs = [
            ("textDocument/semanticTokens/full", {"textDocument": doc}),
            ("textDocument/inlayHint", {"textDocument": doc, "range": rng}),
            ("textDocument/codeAction", {"textDocument": doc, "range": {"start": p, "end": p}, "context": {"diagnostics": []}}),
            ("textDocument/documentHighlight", {"textDocument": doc, "position": p}),
        ]
        prev = text[cursor - 1] if cursor > 0 else ''
        if prev == '.':
            reqs.append(("textDocument/completion", {"textDocument": doc, "position": p, "context": {"triggerKind": 2, "triggerCharacter": "."}}))
        elif prev.isalnum():
            reqs.append(("textDocument/completion", {"textDocument": doc, "position": p, "context": {"triggerKind": 1}}))
        if prev in '(,':
            reqs.append(("textDocument/signatureHelp", {"textDocument": doc, "position": p}))
        for m, params in reqs:
            pending.append(self.c.send(m, params))

    def drain(self, pending, where):
        """Wait for every request (cancelled or not) to be answered; record latency."""
        for i in list(pending):
            resp = self.c.wait(i, self.args.timeout)
            m = self.c.methods[i]
            if resp is None:
                self.r.issue("TIMEOUT" if self.c.alive() else "DEAD", where, f"{m} (id {i}) unanswered after {time.time() - self.c.sent_at[i]:.1f}s")
                return False
            self.r.lat(m, self.c.responses[i][1] - self.c.sent_at[i])
            if 'error' in resp and resp['error'].get('code') != -32800:
                self.r.issue("ERROR", where, f"{m}: {resp['error'].get('message', '')[:300]}")
        pending.clear()
        return True

    def type_text(self, uri, base, at, s, where, keystroke_delay):
        """Type `s` into `base` at offset `at`, one char per didChange. Returns final text."""
        pending, text = [], base
        for k, ch in enumerate(s):
            text = text[:at + k] + ch + text[at + k:]
            self.change(uri, text)
            self.burst(uri, text, at + k + 1, pending, where)
            time.sleep(keystroke_delay)
        # keep the last burst's requests and wait for them, like an editor that stopped typing
        self.drain_all(pending, where)
        return text

    def drain_all(self, pending, where):
        # Cancelled ids are already gone from `pending` in burst(); collect every id we sent and wait.
        return self.drain(pending, where)

    def scenario_edits(self, text, rnd):
        """Yield (label, list of (offset, delete_len, insert_str, typed)) edit scripts."""
        lines = text.split('\n')
        offs, o = [], 0
        for l in lines:
            offs.append(o)
            o += len(l) + 1
        code_lines = [i for i, l in enumerate(lines) if l.strip() and not l.strip().startswith(('//', '*', '/*', 'import', 'package'))]
        ids = [(off, s) for off, s in identifiers(text)]
        mask = code_mask(text)

        def body_line():
            cands = [i for i in code_lines if lines[i].startswith('    ')]
            return rnd.choice(cands or code_lines)

        out = []
        # 1. type a new statement using a nearby value, member-select and call it
        i = body_line()
        indent = re.match(r'\s*', lines[i]).group()
        near = [s for off, s in ids if abs(off - offs[i]) < 2000 and s[0].islower() and len(s) > 1]
        v = rnd.choice(near) if near else "x"
        out.append(("type statement", [(offs[i], 0, f"{indent}val fuzz1 = {v}.toString.length + (1, 2)._1\n", True)]))
        # 2. type an incomplete member selection, then leave it
        i = body_line()
        indent = re.match(r'\s*', lines[i]).group()
        out.append(("dangling select", [(offs[i], 0, f"{indent}{v}.\n", True)]))
        # 3. delete a closing brace or paren (unbalanced code)
        closers = [k for k, ch in enumerate(text) if ch in ')}]' and mask[k]]
        if closers:
            k = rnd.choice(closers)
            out.append(("delete closer", [(k, 1, "", False)]))
        # 4. unterminated string literal
        i = body_line()
        out.append(("unterminated string", [(offs[i] + len(lines[i]), 0, ' "oops', True)]))
        # 5. open a block comment that never closes
        i = body_line()
        out.append(("open comment", [(offs[i], 0, "/* ", True)]))
        # 6. delete a whole line
        i = rnd.choice(code_lines)
        out.append(("delete line", [(offs[i], len(lines[i]) + 1, "", False)]))
        # 7. rename an identifier occurrence by typing a suffix
        if ids:
            off, s = rnd.choice(ids)
            out.append(("rename occurrence", [(off + len(s), 0, "Zz", True)]))
        # 8. paste a duplicate of a 10-line region
        i = rnd.choice(code_lines)
        j = min(len(lines), i + 10)
        chunk = '\n'.join(lines[i:j]) + '\n'
        out.append(("paste duplicate", [(offs[i], 0, chunk, False)]))
        # 9. delete a 20-line region
        i = rnd.choice(code_lines)
        j = min(len(lines), i + 20)
        out.append(("delete region", [(offs[i], (offs[j] if j < len(lines) else len(text)) - offs[i], "", False)]))
        # 10. type garbage
        i = body_line()
        out.append(("garbage", [(offs[i], 0, "}{)(=>:;.,[", True)]))
        # 11. truncate the file at a random point
        k = rnd.randrange(len(text) // 4, len(text))
        out.append(("truncate", [(k, len(text) - k, "", False)]))
        # 12. empty the file
        out.append(("empty file", [(0, len(text), "", False)]))
        return out

    def run_scenario(self, uri, name, base, label, script, args):
        where = f"{name} [{label}]"
        print(f"  - {label}", flush=True)
        text = base
        pending = []
        for off, dl, ins, typed in script:
            if dl:
                text = text[:off] + text[off + dl:]
                self.change(uri, text)
                self.burst(uri, text, min(off, len(text)), pending, where)
            if ins:
                if typed:
                    if not self.drain(pending, where):
                        return False
                    text = self.type_text(uri, text, off, ins, where, args.keystroke_delay)
                else:
                    text = text[:off] + ins + text[off:]
                    self.change(uri, text)
                    self.burst(uri, text, off + len(ins), pending, where)
        if not self.drain(pending, where):
            return False
        # Requests on the edited text at a few positions: must answer (empty is fine).
        for k in random.Random(len(text)).sample(range(len(text) + 1), min(5, len(text) + 1)):
            p = pos_of(text, k)
            for m in os.environ.get("FUZZ_POS_METHODS", "textDocument/definition,textDocument/hover,textDocument/completion,textDocument/signatureHelp,textDocument/selectionRange").split(","):
                params = {"textDocument": {"uri": uri}, "position": p}
                if m == "textDocument/selectionRange":
                    params = {"textDocument": {"uri": uri}, "positions": [p]}
                self.timed(m, params, f"{where} @{p['line'] + 1}:{p['character']}")
                if not self.c.alive():
                    return False
        # Restore and check recovery.
        seq = self.c.diag_seq
        self.change(uri, base)
        diags = self.c.wait_diags(uri, seq, self.args.timeout)
        if diags is None:
            self.r.issue("NO-DIAGNOSTICS", where, "no publishDiagnostics after restoring the original text")
        return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--timeout", type=float, default=30)
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--scenarios", type=int, default=0, help="limit scenarios per file (0 = all)")
    ap.add_argument("--no-sweep", action="store_true")
    ap.add_argument("--sweep-limit", type=int, default=400)
    ap.add_argument("--keystroke-delay", type=float, default=0.03)
    ap.add_argument("--rss-limit-mb", type=int, default=5000)
    ap.add_argument("--only", default="", help="comma-separated scenario labels to run")
    ap.add_argument("project")
    ap.add_argument("rest", nargs=argparse.REMAINDER)
    args = ap.parse_args()
    if "--" not in args.rest:
        ap.error("missing -- <server command>")
    k = args.rest.index("--")
    files, cmd = args.rest[:k], args.rest[k + 1:]
    project = os.path.abspath(args.project)

    report = Report()
    c = Client(cmd, project)
    c.rss_limit_mb = args.rss_limit_mb
    s = Session(c, report, args)
    t0 = time.time()
    resp = c.request("initialize", {"processId": os.getpid(), "rootUri": "file://" + project,
                                     "workspaceFolders": [{"uri": "file://" + project, "name": os.path.basename(project)}],
                                     "capabilities": {"workspace": {"inlayHint": {"refreshSupport": True}}}}, 60)
    if resp is None:
        print("initialize: no response"); sys.exit(2)
    c.notify("initialized", {})

    for f in files:
        path = os.path.abspath(os.path.join(project, f))
        name = os.path.relpath(path, project)
        uri = "file://" + path
        text = open(path, encoding='utf-8').read()
        print(f"== {name} ({text.count(chr(10))} lines)", flush=True)
        base_diags = s.open(uri, text)
        if base_diags is None:
            report.issue("NO-DIAGNOSTICS", name, "no publishDiagnostics after didOpen")
        base_errors = errors_of(base_diags)
        for line, msg in base_errors:
            report.issue("BASELINE-ERROR", f"{name}:{line + 1}", msg.splitlines()[0][:200])

        resolved = {}
        if not args.no_sweep:
            dead, resolved = s.sweep(uri, text, name, args.sweep_limit)
            for line, col, ident in dead:
                report.issue("DEAD-SPOT", f"{name}:{line}:{col}", f"no definition or hover for `{ident}`")
            print(f"  sweep: {len(resolved)} resolved, {len(dead)} dead", flush=True)

        rnd = random.Random(args.seed * 7919 + zlib.crc32(name.encode()))
        scenarios = s.scenario_edits(text, rnd)
        if args.only:
            wanted = set(args.only.split(","))
            scenarios = [sc for sc in scenarios if sc[0] in wanted]
        if args.scenarios:
            scenarios = scenarios[:args.scenarios]
        for label, script in scenarios:
            if not c.alive():
                break
            seq = c.diag_seq
            if not s.run_scenario(uri, name, text, label, script, args):
                break
            # After restoring, the errors must match the baseline (recovery) ...
            cur = c.diags.get(uri)
            if cur and errors_of(cur[1]) != base_errors:
                report.issue("NOT-RECOVERED", f"{name} [{label}]", f"errors after restore {errors_of(cur[1])[:3]} != baseline {base_errors[:3]}")
            # ... and a sample of definitions that resolved before must resolve the same way.
            sample = random.Random(1).sample(sorted(resolved), min(8, len(resolved)))
            for off in sample:
                p = pos_of(text, off)
                resp = s.timed("textDocument/definition", {"textDocument": {"uri": uri}, "position": p}, f"{name} [{label}] recheck")
                got = (resp or {}).get('result') or []
                if got != resolved[off]:
                    report.issue("NOT-RECOVERED", f"{name}:{p['line'] + 1}:{p['character']} [{label}]", f"definition {got[:1]} != baseline {resolved[off][:1]}")
        c.notify("textDocument/didClose", {"textDocument": {"uri": uri}})
        if not c.alive():
            why = f"killed: RSS over {args.rss_limit_mb} MB" if c.killed_for_rss else f"server exited with {c.proc.returncode}"
            report.issue("DEAD", name, why)
            break

    if c.alive():
        c.request("shutdown", None, 10)
        c.notify("exit", None)
    time.sleep(0.3)

    exc = [l for l in c.stderr if re.search(r'Exception|Error:|FAILED|at dotty\.|at scala\.', l)]
    print("\n== summary (%.0fs)" % (time.time() - t0))
    for m, xs in sorted(report.latency.items()):
        xs = sorted(xs)
        print(f"  {m:40s} n={len(xs):4d} p50={xs[len(xs) // 2] * 1000:7.0f}ms p95={xs[int(len(xs) * .95)] * 1000:7.0f}ms max={xs[-1] * 1000:7.0f}ms")
    kinds = {}
    for k, _, _ in report.issues:
        kinds[k] = kinds.get(k, 0) + 1
    print(f"  peak RSS: {c.max_rss_mb} MB")
    print("  issues:", kinds or "none")
    if exc:
        print(f"  stderr: {len(exc)} exception-looking lines, first ones:")
        for l in exc[:40]:
            print("    " + l[:300])
    sys.exit(1 if any(k not in ("DEAD-SPOT", "BASELINE-ERROR") for k in kinds) or exc else 0)


if __name__ == "__main__":
    main()

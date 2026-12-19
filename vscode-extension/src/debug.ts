// Debugging Scala Native programs: the "scalino" debug type, whose adapter is
// `scalino debug --dap` (cli/Debug.scala: it builds the program, then hands
// over to lldb-dap), and "Run | Debug" code lenses over main methods and test
// classes.

import * as path from "path";
import * as vscode from "vscode";

export const DEBUG_TYPE = "scalino";

/** The `scalino` command: the `scalino.scalinoPath` setting, else `scalino`
 *  next to the language server, else the PATH. */
export type ScalinoResolver = () => string | undefined;

function folderOf(config: vscode.DebugConfiguration, folder?: vscode.WorkspaceFolder): string | undefined {
  if (typeof config.cwd === "string" && config.cwd) return config.cwd;
  if (folder) return folder.uri.fsPath;
  const editor = vscode.window.activeTextEditor;
  if (editor) {
    const f = vscode.workspace.getWorkspaceFolder(editor.document.uri);
    if (f) return f.uri.fsPath;
    return path.dirname(editor.document.uri.fsPath);
  }
  return vscode.workspace.workspaceFolders?.[0]?.uri.fsPath;
}

class Configurations implements vscode.DebugConfigurationProvider {
  resolveDebugConfiguration(
    folder: vscode.WorkspaceFolder | undefined,
    config: vscode.DebugConfiguration,
  ): vscode.DebugConfiguration | undefined {
    // F5 with no launch.json: debug the project of the open file
    if (!config.type && !config.request && !config.name) {
      const editor = vscode.window.activeTextEditor;
      if (!editor || editor.document.languageId !== "scala") return config;
      config.type = DEBUG_TYPE;
      config.request = "launch";
      config.name = "Debug";
    }
    const cwd = folderOf(config, folder);
    if (cwd) config.cwd = cwd;
    return config;
  }
}

class Adapter implements vscode.DebugAdapterDescriptorFactory {
  constructor(private readonly scalino: ScalinoResolver) {}

  createDebugAdapterDescriptor(session: vscode.DebugSession): vscode.ProviderResult<vscode.DebugAdapterDescriptor> {
    const scalino = this.scalino();
    if (!scalino) {
      throw new Error('scalino not found: set "scalino.scalinoPath", or put scalino on the PATH');
    }
    const cwd = session.configuration.cwd ?? session.workspaceFolder?.uri.fsPath;
    return new vscode.DebugAdapterExecutable(scalino, ["debug", "--dap"], cwd ? { cwd } : undefined);
  }
}

interface Entry {
  line: number;
  kind: "main" | "test";
  name: string; // fully qualified: main class or test class
}

// Good enough to place lenses: the compiler is not asked, so a main method in a
// comment or a string gets one too.
const PACKAGE = /^\s*package\s+([\w.]+)\s*(?::|\{)?\s*$/;
const MAIN_FUNCTION = /^\s*@main\s+def\s+(\w+)/;
const OBJECT = /^\s*(?:(?:private|protected|final|case)\s+)*object\s+(\w+)/;
const MAIN_METHOD = /^\s*(?:override\s+)?def\s+main\s*\(\s*\w+\s*:\s*Array\s*\[\s*String\s*\]\s*\)/;
const APP = /^\s*(?:(?:private|protected|final)\s+)*object\s+(\w+)\s+extends\s+(?:[\w.]*\.)?(?:App|IOApp(?:\.Simple)?|ZIOAppDefault)\b/;
const TEST_CLASS =
  /^\s*(?:(?:abstract|final|private|protected)\s+)*(class|object)\s+(\w+)\b.*\bextends\s+(?:[\w.]*\.)?(FunSuite|CatsEffectSuite|ScalaCheckSuite|DisciplineSuite|TestSuite|SimpleIOSuite|IOSuite|FunSuiteLike|AnyFunSuite|AnyFlatSpec|AnyWordSpec|AnyFreeSpec|AnyFunSpec|AnyPropSpec|ZIOSpecDefault)\b/;

function entries(doc: vscode.TextDocument): Entry[] {
  const out: Entry[] = [];
  const packages: string[] = [];
  let object: { name: string; line: number } | undefined;
  for (let i = 0; i < doc.lineCount; i++) {
    const text = doc.lineAt(i).text;
    let m: RegExpExecArray | null;
    const qualified = (n: string) => (packages.length ? `${packages.join(".")}.${n}` : n);
    if ((m = PACKAGE.exec(text))) packages.push(m[1]);
    else if ((m = MAIN_FUNCTION.exec(text))) out.push({ line: i, kind: "main", name: qualified(m[1]) });
    else if ((m = APP.exec(text))) out.push({ line: i, kind: "main", name: qualified(m[1]) });
    else if ((m = TEST_CLASS.exec(text))) out.push({ line: i, kind: "test", name: qualified(m[2]) });
    else if ((m = OBJECT.exec(text))) object = { name: m[1], line: i };
    else if (MAIN_METHOD.test(text) && object) out.push({ line: i, kind: "main", name: qualified(object.name) });
  }
  return out;
}

class Lenses implements vscode.CodeLensProvider {
  private readonly changed = new vscode.EventEmitter<void>();
  readonly onDidChangeCodeLenses = this.changed.event;

  refresh(): void {
    this.changed.fire();
  }

  provideCodeLenses(doc: vscode.TextDocument): vscode.CodeLens[] {
    if (!vscode.workspace.getConfiguration("scalino").get<boolean>("codeLens.enable", true)) return [];
    const folder = vscode.workspace.getWorkspaceFolder(doc.uri)?.uri.fsPath ?? path.dirname(doc.uri.fsPath);
    return entries(doc).flatMap((e) => {
      const range = new vscode.Range(e.line, 0, e.line, 0);
      const target = e.kind === "main" ? { mainClass: e.name } : { test: true, testOnly: e.name };
      const what = e.kind === "main" ? "Run" : "Run tests";
      return [
        new vscode.CodeLens(range, {
          title: what,
          command: "scalino.run",
          arguments: [folder, target],
        }),
        new vscode.CodeLens(range, {
          title: e.kind === "main" ? "Debug" : "Debug tests",
          command: "scalino.debug",
          arguments: [folder, target],
        }),
      ];
    });
  }
}

type Target = { mainClass?: string; test?: boolean; testOnly?: string };

function shellQuote(s: string): string {
  if (process.platform === "win32") return /[\s"]/.test(s) ? `"${s.replace(/"/g, '\\"')}"` : s;
  return /^[\w@%+=:,./-]+$/.test(s) ? s : `'${s.replace(/'/g, "'\\''")}'`;
}

export function registerDebugging(context: vscode.ExtensionContext, scalino: ScalinoResolver): void {
  const lenses = new Lenses();
  context.subscriptions.push(
    vscode.debug.registerDebugConfigurationProvider(DEBUG_TYPE, new Configurations()),
    vscode.debug.registerDebugAdapterDescriptorFactory(DEBUG_TYPE, new Adapter(scalino)),
    vscode.languages.registerCodeLensProvider({ scheme: "file", pattern: "**/*.scala" }, lenses),
    vscode.workspace.onDidChangeConfiguration((e) => {
      if (e.affectsConfiguration("scalino.codeLens.enable")) lenses.refresh();
    }),
    vscode.commands.registerCommand("scalino.debug", (folder: string, target: Target) => {
      const name = target.test ? `Debug ${target.testOnly ?? "tests"}` : `Debug ${target.mainClass ?? ""}`.trim();
      const ws = vscode.workspace.getWorkspaceFolder(vscode.Uri.file(folder));
      return vscode.debug.startDebugging(ws, { type: DEBUG_TYPE, request: "launch", name, cwd: folder, ...target });
    }),
    vscode.commands.registerCommand("scalino.run", (folder: string, target: Target) => {
      const command = scalino();
      if (!command) {
        vscode.window.showErrorMessage('scalino not found: set "scalino.scalinoPath", or put scalino on the PATH');
        return;
      }
      const args = target.test
        ? ["test", ".", ...(target.testOnly ? ["--test-only", target.testOnly] : [])]
        : ["run", ".", ...(target.mainClass ? ["--main-class", target.mainClass] : [])];
      const terminal = vscode.window.createTerminal({ name: "scalino", cwd: folder });
      terminal.show();
      terminal.sendText([command, ...args].map(shellQuote).join(" "));
    }),
  );
}

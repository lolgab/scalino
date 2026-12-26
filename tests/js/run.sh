#!/usr/bin/env bash
# End-to-end checks for the Scala.js target, run against dist/ (build/04d + 03 + 07 first):
# a program with arguments, optimized ES module packaging, Scala.js dependencies (macro
# derivation included), scalino test on node, and the client/server example (Scala Native
# server serving the Scala.js client it embeds). Needs node, curl and network (dependencies).
#
# Usage: tests/js/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
export SCALINO_AUDIT=0  # no osv.dev check after `package`/`deps lock`
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
# processes first: Windows can't delete a directory a running program has as its working directory (best effort there)
trap 'for pid in "${SERVER_PID:-}" "${WATCH_PID:-}"; do [[ -z "$pid" ]] || kill "$pid" 2>/dev/null || true; done; sleep 1; rm -rf "$WORK" 2>/dev/null || true' EXIT
command -v node >/dev/null || { echo "node not found" >&2; exit 1; }
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [[ "$1" == *"$2"* ]] || fail "expected '$2' in: $1"; }

echo "== shell completion of the Scala.js option values (bash)"
"$SCALINO" completions bash > "$WORK/scalino.bash"
complete_words() { bash -c 'source "$1"; shift; COMP_WORDS=("$@"); COMP_CWORD=$((${#COMP_WORDS[@]}-1)); COMPREPLY=(); _scalino; echo "${COMPREPLY[*]}"' _ "$WORK/scalino.bash" "$@"; }
expect "$(complete_words scalino run --js-module-kind "")" "esmodule"
expect "$(complete_words scalino run --js-mode "")" "fastLinkJS"
expect "$(complete_words scalino run --platform "")" "scala-js"
expect "$(complete_words scalino run --js-runtime "")" "deno"

echo "== program arguments (platform from a directive, plain script output)"
mkdir "$WORK/hello" && cd "$WORK/hello"
cat > Hello.scala <<'SCALA'
//> using platform scala-js
@main def hello(args: String*) = println("hello " + args.mkString(",") + " " + List(1, 2, 3).map(_ * 2))
SCALA
out="$("$SCALINO" run . -q -- a b 2>&1)"; expect "$out" "hello a,b List(2, 4, 6)"

echo "== release + esmodule package"
"$SCALINO" package . -q --js-mode release --js-module-kind esmodule -o app.mjs >/dev/null
out="$(node app.mjs)"; expect "$out" "hello  List(2, 4, 6)"
[[ ! -e app.mjs.map ]] || fail "source map written without --js-emit-source-maps"

echo "== WebAssembly: --js-emit-wasm run and package (ES module loader + .wasm)"
out="$("$SCALINO" run . -q --js-emit-wasm -- w 2>&1)"; expect "$out" "hello w List(2, 4, 6)"
out="$("$SCALINO" package . -q --js-emit-wasm --js-mode release -o wasm-app.mjs 2>&1)"
[[ -s wasm-app.loader.mjs && -s wasm-app.wasm ]] || fail "package --js-emit-wasm did not write its loader and .wasm: $(ls)"
out="$(node wasm-app.mjs)"; expect "$out" "hello  List(2, 4, 6)"
if "$SCALINO" run . -q --js-emit-wasm --js-module-kind commonjs >/dev/null 2>&1; then fail "--js-emit-wasm must refuse commonjs"; fi

echo "== WebAssembly: standalone module with @WasmImport/@WasmExport (--js-module-kind wasm)"
mkdir "$WORK/wasm" && cd "$WORK/wasm"
cat > Main.scala <<'SCALA'
//> using platform js
//> using jsModuleKind wasm
import scala.scalajs.wasm
import scala.scalajs.wasm.annotation.*

object host:
  @WasmImport("./host.mjs", "report")
  def report(a: Int, b: Long, c: Double): Unit = wasm.native

object Main:
  @WasmExport("triple")
  def triple(x: Int): Int = x * 3

  def main(args: Array[String]): Unit =
    host.report(List(1, 2, 3).map(_ * 2).sum, args.length.toLong << 40, 0.5 + 0.25)
SCALA
cat > host.mjs <<'JS'
export function report(a, b, c) { console.log(`report ${a} ${b} ${c}`); }
JS
# `run` resolves the import's relative module name from the directory it runs in
out="$("$SCALINO" run . -q --js-check-ir -- x y 2>&1)"; expect "$out" "report 12 2199023255552 0.75"
"$SCALINO" package . -q --js-mode release -o lib.wasm >/dev/null
[[ -s lib.wasm ]] || fail "package --js-module-kind wasm wrote no lib.wasm"
out="$(node --input-type=module -e '
  const { readFile } = await import("node:fs/promises");
  const { pathToFileURL } = await import("node:url");
  const host = await import(pathToFileURL(process.cwd() + "/host.mjs").href);
  const { instance } = await WebAssembly.instantiate(await readFile("lib.wasm"), { "./host.mjs": host });
  console.log("triple " + instance.exports.triple(14));' 2>&1)"
expect "$out" "report 12 0 0.75"; expect "$out" "triple 42"
cat > Bad.scala <<'SCALA'
object Bad { def f() = scala.scalajs.js.Dynamic.global.console.log("x") }
object UseBad { @scala.scalajs.wasm.annotation.WasmExport("g") def g(): Int = { Bad.f(); 1 } }
SCALA
out="$("$SCALINO" run . -q 2>&1 || true)"; expect "$out" "Wasm-without-JS"
rm Bad.scala
cat > Neg.scala <<'SCALA'
object Neg:
  @scala.scalajs.wasm.annotation.WasmImport("m", "f")
  def f(x: String): Int = scala.scalajs.wasm.native
SCALA
out="$("$SCALINO" compile . 2>&1 || true)"; expect "$out" "Wasm imports and exports only support Int, Long"
rm Neg.scala
cd "$WORK/hello"

echo "== target.platform drops files for the other platform"
cat > NativeOnly.scala <<'SCALA'
//> using target.platform scala-native
object NativeOnly { val x: scala.scalanative.unsafe.CInt = 1 }
SCALA
out="$("$SCALINO" run . -q 2>&1)"; expect "$out" "hello"

echo "== Scala.js dependencies (macro derivation + cats)"
mkdir "$WORK/deps" && cd "$WORK/deps"
cat > App.scala <<'SCALA'
//> using platform js
//> using dep com.lihaoyi::upickle::4.0.2
//> using dep org.typelevel::cats-core::2.12.0
import upickle.default.*
import cats.syntax.all.*
case class User(name: String, tags: List[String]) derives ReadWriter
object App:
  def main(args: Array[String]): Unit =
    val j = write(User("ann", List("a", "b")))
    println(j)
    println(read[User](j))
    println((1.some, 2.some).mapN(_ + _))
SCALA
out="$("$SCALINO" run . -q 2>&1)"
expect "$out" '{"name":"ann","tags":["a","b"]}'; expect "$out" "User(ann,List(a, b))"; expect "$out" "Some(3)"

echo "== scalino deps lock, then an offline build from the lockfile"
cd "$WORK/deps"
"$SCALINO" deps lock . >/dev/null 2>&1
grep -q 'platform=js' scalino.lock.json || fail "the lockfile has no Scala.js dependency set"
rm -rf .scalino-build
out="$("$SCALINO" run . -q --offline 2>&1)"; expect "$out" "Some(3)"
rm -f scalino.lock.json

echo "== a build with no dependencies needs no network (vendored base libraries)"
cd "$WORK/hello"
if [[ -f "$(dirname "$SCALINO")/jslibs.cp" ]]; then
  rm -rf .scalino-build
  out="$(SCALINO_OFFLINE=1 "$SCALINO" run . -q --offline -- x 2>&1)"; expect "$out" "hello x"
fi

echo "== run -w: restart the program after a rebuild, keep it on a failed build"
mkdir "$WORK/watch" && cd "$WORK/watch"
cat > W.scala <<'SCALA'
//> using platform js
@main def w() =
  println("version 1")
  scala.scalajs.js.timers.setInterval(1000)(())
SCALA
"$SCALINO" run -w . > watch.log 2>&1 &
WATCH_PID=$!
wait_for() { for _ in $(seq 1 150); do grep -q "$1" watch.log && return 0; sleep 0.2; done; fail "'$1' not in watch.log: $(cat watch.log)"; }
wait_for "version 1"
sed -i.bak 's/version 1/version 2/' W.scala && rm -f W.scala.bak
wait_for "version 2"; grep -q "Restarting the application" watch.log || fail "no restart message"
printf 'val broken: Int = "x"\n' >> W.scala
sleep 6; ! grep -q "version 3" watch.log || fail "restarted on a failed build"
# Git for Windows' bash has no pgrep
js_running() {
  if command -v pgrep >/dev/null; then pgrep -f '\.scalino-build/w/js/main\.js' >/dev/null
  else powershell -NoProfile -Command "if (Get-CimInstance Win32_Process | Where-Object { \$_.CommandLine -like '*scalino-build*w*js*main.js*' }) { exit 0 } else { exit 1 }"
  fi
}
js_running || fail "the running program was stopped by a failed build"
kill "$WATCH_PID" 2>/dev/null || true; wait "$WATCH_PID" 2>/dev/null || true
cd "$WORK"

echo "== scalino test (munit on node)"
mkdir -p "$WORK/tests/test" && cd "$WORK/tests"
cat > Lib.scala <<'SCALA'
//> using platform js
//> using test.dep org.scalameta::munit::1.0.2
object Lib { def double(i: Int) = i * 2 }
SCALA
cat > test/LibSuite.scala <<'SCALA'
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
class LibSuite extends munit.FunSuite:
  test("double") { assertEquals(Lib.double(2), 4) }
  test("async") { Future(21).map(v => assertEquals(v * 2, 42)) }
SCALA
out="$("$SCALINO" test . 2>&1)"; expect "$out" "2 passed, 0 failed"
cat > test/Failing.scala <<'SCALA'
class Failing extends munit.FunSuite:
  test("fails") { assertEquals(1 + 1, 3) }
SCALA
if "$SCALINO" test . >/dev/null 2>&1; then fail "a failing test must give a non-zero exit code"; fi

echo "== client/server example"
cp -R "$ROOT/examples/client-server" "$WORK/cs" && cd "$WORK/cs"
"$SCALINO" package server -q -o app >/dev/null
PORT=$((20000 + RANDOM % 20000))
./app "$PORT" 3 > server.log 2>&1 &
SERVER_PID=$!
for _ in $(seq 1 50); do grep -q listening server.log 2>/dev/null && break; sleep 0.2; done
expect "$(curl -s "localhost:$PORT/")" '<script src="/client/main.js">'
curl -s "localhost:$PORT/client/main.js" -o client.js
node -e 'global.document = { getElementById: () => ({ set innerHTML(v) { console.log("DOM <- " + v) } }) }; require("./client.js")' > dom.log
expect "$(cat dom.log)" "<h1>Hello, Scala.js!</h1><p>2, 4, 6</p>"
expect "$(cat server.log)" "Hello, Scala Native!"

echo "== scalino test builds and embeds the jsClient (/client/main.js readable from a test)"
mkdir -p "$WORK/cst/server" "$WORK/cst/client" && cd "$WORK/cst"
cat > client/Client.scala <<'SCALA'
//> using platform scala-js
object Client:
  def main(args: Array[String]): Unit = println("client")
SCALA
cat > server/Server.scala <<'SCALA'
//> using jsClient ../client
//> using test.dep org.scalameta::munit::1.0.2
object Server:
  def main(args: Array[String]): Unit = println("server")
SCALA
mkdir server/test && cat > server/test/ClientSuite.scala <<'SCALA'
class ClientSuite extends munit.FunSuite:
  test("the client bundle is embedded") {
    val in = getClass.getResourceAsStream("/client/main.js")
    assert(in != null, "missing resource client/main.js")
    assert(in.readAllBytes().length > 0)
  }
SCALA
out="$("$SCALINO" test server 2>&1)"; expect "$out" "1 passed, 0 failed"

echo "== jsClientOut / --js-client-out writes the client to a directory instead of embedding it"
cd "$WORK/cs"
mkdir -p "$WORK/cs-out" && echo keep > "$WORK/cs-out/other.css"
echo stale > "$WORK/cs-out/old.js"
printf '{"entry":"main.js","files":[{"path":"old.js","size":5}]}' > "$WORK/cs-out/manifest.json"
"$SCALINO" package server -q --js-client-out "$WORK/cs-out" -o app-noembed >/dev/null
[[ "$(cat "$WORK/cs-out/other.css")" == keep ]] || fail "an unrelated file in the client output dir was touched"
[[ ! -e "$WORK/cs-out/old.js" ]] || fail "a file the previous manifest listed was not removed"
[[ -s "$WORK/cs-out/main.js" ]] || fail "main.js missing in the client output dir"
expect "$(cat "$WORK/cs-out/manifest.json")" '"entry": "main.js"'
expect "$(cat "$WORK/cs-out/manifest.json")" '"path": "main.js"'
node -e 'global.document = { getElementById: () => ({ set innerHTML(v) { console.log("DOM <- " + v) } }) }; require(process.argv[1])' "$WORK/cs-out/main.js" > dom2.log
expect "$(cat dom2.log)" "<h1>Hello, Scala.js!</h1><p>2, 4, 6</p>"
[[ "$(wc -c < app-noembed)" -lt "$(wc -c < app)" ]] || fail "the bundle is still embedded in the binary"

echo "== --js-module-split-style smallestmodules writes many modules, listed in the manifest"
"$SCALINO" package server -q --js-client-out "$WORK/cs-split" --js-module-kind esmodule --js-module-split-style smallestmodules -o app-split >/dev/null
expect "$(cat "$WORK/cs-split/manifest.json")" '"entry": "main.mjs"'
[[ "$(ls "$WORK/cs-split"/*.mjs | wc -l)" -gt 1 ]] || fail "expected several modules in the split output"
for f in "$WORK/cs-split"/*.mjs; do expect "$(cat "$WORK/cs-split/manifest.json")" "\"path\": \"$(basename "$f")\""; done
node --input-type=module -e 'globalThis.document = { getElementById: () => ({ set innerHTML(v) { console.log("DOM <- " + v) } }) }; await import((await import("node:url")).pathToFileURL(process.argv[1]).href)' "$WORK/cs-split/main.mjs" > dom3.log
expect "$(cat dom3.log)" "<h1>Hello, Scala.js!</h1><p>2, 4, 6</p>"
if "$SCALINO" package server -q --js-module-split-style smallestmodules --js-module-kind esmodule -o app-bad >/dev/null 2>&1; then fail "a split jsClient must not be embedded"; fi

echo "== the client follows the native mode: fastLinkJS by default, fullLinkJS in a release-* mode, --js-mode wins"
cd "$WORK/cs"
out="$("$SCALINO" package server --js-client-out "$WORK/cs-m1" -o app-m1 2>&1)"; expect "$out" "Linking project (Scala.js"; expect "$out" ", dev)"
out="$("$SCALINO" package server --native-mode release-fast --js-client-out "$WORK/cs-m2" -o app-m2 2>&1)"; expect "$out" "Linking project (Scala.js"; expect "$out" ", release)"
out="$("$SCALINO" package server --native-mode release-fast --js-mode dev --js-client-out "$WORK/cs-m3" -o app-m3 2>&1)"; expect "$out" ", dev)"

echo "OK: Scala.js smoke tests passed"

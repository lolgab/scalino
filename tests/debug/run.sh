#!/usr/bin/env bash
# End-to-end checks for `scalino debug` (cli/Debug.scala), run against dist/ (build/06 and build/07
# first), with LLDB in batch mode: a breakpoint on a line and on a method, values shown by their
# runtime class (String, List, Option, a case class, a boxed Long, arrays), Scala names in `sn bt`,
# stepping, the tests under the debugger, a multithreaded release-fast program that stops for GCs
# (the LLDB script resumes those stops), a failing build, and the debug adapter (`debug --dap`,
# when lldb-dap is installed) driven by tests/debug/dap_client.py. Needs lldb, python3 and the
# network (munit).
#
# Usage: tests/debug/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0 NO_COLOR=1
PY="$(command -v python3 || command -v python)"
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [[ "$1" == *"$2"* ]] || fail "expected '$2' in: $1"; }
reject() { [[ "$1" != *"$2"* ]] || fail "did not expect '$2' in: $1"; }
# Batch LLDB with a pipe for stdin: if the program crashes it quits instead of waiting for input
debug() { "$SCALINO" debug --batch "$@" </dev/null 2>&1; }

mkdir -p "$WORK/p/test" && cd "$WORK/p"
cat > Main.scala <<'SCALA'
case class Point(x: Int, y: Int, label: String)

object Main:
  def area(p: Point, factor: Long): Long =
    val base = p.x.toLong * p.y
    base * factor + 1

  def main(args: Array[String]): Unit =
    val greeting = "hello debugger"
    val nums = List(1, 2, 3)
    val opt: Option[String] = Some("inside")
    val p = Point(3, 4, "origin-ish")
    val arr = Array(10, 20, 30)
    val boxed: Any = 42L
    val total = area(p, 7L)
    println(s"$greeting ${args.mkString(",")} $nums $opt $p ${arr.mkString(",")} $boxed $total")
SCALA
cat > test/MainTest.scala <<'SCALA'
//> using test.dep org.scalameta::munit::1.2.1
class MainTest extends munit.FunSuite:
  test("area") {
    val got = Main.area(Point(2, 5, "t"), 2L)
    assertEquals(got, 21L)
  }
SCALA

echo "== a line breakpoint, locals by their runtime class, sn bt, next"
out="$(debug Main.scala --break Main.scala:15 --lldb-command 'frame variable' --lldb-command 'sn bt' \
  --lldb-command next --lldb-command 'frame variable total' --lldb-command c -- one two)"
expect "$out" "stop reason = breakpoint"
expect "$out" 'greeting = '
expect "$out" '"hello debugger"'
expect "$out" 'List(1, 2, 3)'
expect "$out" 'Some("inside")'
expect "$out" 'Point(3, 4, "origin-ish")'
expect "$out" 'Array(10, 20, 30)'
expect "$out" 'Array("one", "two")'
expect "$out" ' 42'
expect "$out" 'Main$.main(args=Array("one", "two")) at Main.scala:15'
expect "$out" '(long) total = 85'
expect "$out" 'hello debugger one,two List(1, 2, 3)'
expect "$out" "exited with status = 0"

echo "== a method breakpoint, the arguments"
out="$(debug Main.scala --break Main.area --lldb-command 'frame variable p factor' --lldb-command 'sn bt 2' --lldb-command c)"
expect "$out" 'Main$.area(p=Point(3, 4, "origin-ish"), factor=7)'
expect "$out" 'Main$.main(args=Array()) at Main.scala:15'

echo "== the tests under the debugger"
out="$(debug --test . --break Main.area --lldb-command 'frame variable factor' --lldb-command 'sn bt 2' --lldb-command c)"
expect "$out" '(long) factor = 2'
expect "$out" 'MainTest'
expect "$out" 'exited with status = 0'

echo "== a multithreaded release-fast program: the GC's stops are not shown"
mkdir -p "$WORK/gc" && cd "$WORK/gc"
cat > Gc.scala <<'SCALA'
object Gc:
  def main(args: Array[String]): Unit =
    val threads = (1 to 3).map { n =>
      val t = new Thread(() => {
        var acc = 0L
        var i = 0
        while i < 2000000 do
          acc += List.fill(8)(i).sum
          i += 1
        println(s"worker $n done $acc")
      })
      t.start(); t
    }
    var keep = List.empty[Array[Int]]
    for i <- 0 until 200000 do
      keep = new Array[Int](64) :: keep.take(100)
    threads.foreach(_.join())
    val done = keep.size
    println(s"main done $done")
SCALA
out="$(debug Gc.scala --native-mode release-fast --break Gc.scala:19 --lldb-command 'frame variable done' --lldb-command c)"
expect "$out" "stop reason = breakpoint"
expect "$out" '(int) done = 101'
expect "$out" 'worker 3 done 15999992000000'
expect "$out" 'main done 101'
reject "$out" 'scalanative_gc_safepoint_poll_resume_brk'
reject "$out" 'stop reason = signal'

echo "== a build that fails"
mkdir -p "$WORK/broken" && cd "$WORK/broken"
printf 'object Broken:\n  def main(args: Array[String]): Unit = println(undefinedThing)\n' > Broken.scala
if out="$(debug Broken.scala)"; then fail "debug of a broken build succeeded: $out"; fi
expect "$out" "Not found: undefinedThing"
reject "$out" "(lldb)"

echo "== debug --dap"
cd "$WORK/p"
if "$SCALINO" doctor 2>&1 | grep -q 'lldb-dap.*not found'; then
  echo "skipped: no lldb-dap"
else
  out="$("$PY" -u "$ROOT/tests/debug/dap_client.py" "$SCALINO" "$WORK/p" Main.scala 15 2>&1)" || fail "dap_client: $out"
  expect "$out" "initialize: True"
  expect "$out" "breakpoints: [(True, 15)]"
  expect "$out" "launch: True"
  expect "$out" "stopped: breakpoint"
  expect "$out" 'frame: Main$.main(args=Array("from-dap")) Main.scala:15'
  expect "$out" 'variable: nums = '
  expect "$out" 'List(1, 2, 3)'
  expect "$out" 'Point(3, 4, "origin-ish")'
  expect "$out" 'evaluate: (java.lang.String *) p.label = "origin-ish"'
  expect "$out" 'stdout: hello debugger from-dap'
  expect "$out" "exited: 0"
fi

echo "OK"

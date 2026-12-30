#!/usr/bin/env bash
# End-to-end checks for `--sanitize` (cli/Sanitize.scala, patches/scala-native-0016), run against
# dist/ (build/07 first):
#  - address: an off-by-one write through a Ptr into malloc'd memory, a stackalloc overflow and a
#    use-after-free are caught, exit 1, with Scala names in the stack; a GC-heavy multithreaded
#    program with exceptions and a Zone runs clean in debug and release-fast; a munit suite (it
#    calls Class.forName, which walks generated globals) passes
#  - thread: two threads bumping a plain field race and are reported (exit 66); AtomicInteger,
#    synchronized and a GC-heavy program with no shared state report nothing; a munit suite reports
#    the race in the code under test
#  - undefined: signed overflow in the project's C code is reported and stops the program (exit 1),
#    UBSAN_OPTIONS=halt_on_error=0 goes on to the bad shift; the runtime's own C code is not checked
#  - --sanitize refuses Scala.js, --interpret and an unknown name; the directive works
# Needs network (munit). Linux needs clang's sanitizer runtimes (libclang-rt-<N>-dev on Debian/Ubuntu).
#
# Usage: tests/sanitize/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0 NO_COLOR=1
case "$OSTYPE" in msys*|cygwin*) echo "skipped: --sanitize isn't supported on Windows"; exit 0 ;; esac
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [[ "$1" == *"$2"* ]] || fail "expected '$2' in: $1"; }
reject() { [[ "$1" != *"$2"* ]] || fail "did not expect '$2' in: $1"; }
# runs scalino, keeps stdout+stderr in $out and the exit code in $code
run() { set +e; out="$("$SCALINO" "$@" 2>&1)"; code=$?; set -e; }

# ---- address ---------------------------------------------------------------------------------
mkdir -p "$WORK/asan" && cd "$WORK/asan"
cat > Main.scala <<'SCALA'
import scala.scalanative.unsafe.*
import scala.scalanative.libc.stdlib

object Main:
  @noinline def fill(p: Ptr[Int], n: Int): Unit =
    var i = 0
    while i <= n do // one too many
      p(i) = i
      i += 1

  @noinline def onStack(n: Int): Int =
    val p = stackalloc[Int](4)
    var i = 0
    while i <= n do { p(i) = i; i += 1 }
    p(0)

  @noinline def afterFree(): Int =
    val p = stdlib.malloc(16).asInstanceOf[Ptr[Int]]
    stdlib.free(p)
    p(0)

  def main(args: Array[String]): Unit =
    args.headOption match
      case Some("heap") =>
        val p = stdlib.malloc(10 * 4).asInstanceOf[Ptr[Int]]
        fill(p, 10)
      case Some("stack") => println(onStack(4))
      case Some("uaf") => println(afterFree())
      case _ =>
        val threads = (1 to 4).map { t =>
          val th = new Thread(() => {
            var acc = 0L
            for i <- 1 to 50000 do acc += List.fill(10)(i.toString).map(_.length).sum
            try throw new RuntimeException("boom") catch case e: RuntimeException => acc += e.getMessage.length
            println(s"thread $t: $acc")
          })
          th.start(); th
        }
        threads.foreach(_.join())
        Zone { val z = alloc[Int](100); z(99) = 1; println(s"zone ${z(99)}") }
        println("clean")
SCALA
# --sanitize turns debug info on, for file:line in the reports. Without the debug-info fixes
# (patch scala-native-0014, PR #21) linking with it fails in MetadataCodeGen: go on without.
run run -q --sanitize address Main.scala -- heap
nodebug=""
if [[ "$out" == *"scala.MatchError"*"MetadataCodeGen"* ]]; then
  echo "note: --native-debug-info fails to link here (needs patch scala-native-0014): no file:line checks"
  nodebug=--native-debug-info=false
  run run -q --sanitize address $nodebug Main.scala -- heap
else
  expect "$out" "Main.scala:"
fi
[[ $code == 1 ]] || fail "asan heap: exit $code, expected 1: $out"
expect "$out" "AddressSanitizer: heap-buffer-overflow"
expect "$out" "in Main\$.fill(Ptr, Int)"
expect "$out" "in Main\$.main(Array[String])"
reject "$out" "_SM5Main"
run run -q --sanitize address $nodebug Main.scala -- stack
[[ $code == 1 ]] || fail "asan stack: exit $code: $out"
expect "$out" "stack-buffer-overflow"
expect "$out" "in Main\$.onStack(Int)"
run run -q --sanitize address $nodebug Main.scala -- uaf
[[ $code == 1 ]] || fail "asan uaf: exit $code: $out"
expect "$out" "heap-use-after-free"
expect "$out" "in Main\$.afterFree"
for mode in debug release-fast; do
  run run -q --sanitize address $nodebug --native-mode "$mode" Main.scala
  [[ $code == 0 ]] || fail "asan clean ($mode): exit $code: $out"
  expect "$out" "clean"
  reject "$out" "ERROR: AddressSanitizer"
done
# without --sanitize the same program is not instrumented
run run -q Main.scala -- heap
reject "$out" "AddressSanitizer"
echo "ok: address"

# ---- thread ----------------------------------------------------------------------------------
mkdir -p "$WORK/tsan" && cd "$WORK/tsan"
cat > Main.scala <<'SCALA'
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class Counter:
  var n = 0

object Main:
  // the threads are all inside `body` at the same time
  def together(threads: Int)(body: () => Unit): Unit =
    val ready = new CountDownLatch(threads)
    val ts = (1 to threads).map(_ => new Thread(() => { ready.countDown(); ready.await(); body() }))
    ts.foreach(_.start())
    ts.foreach(_.join())

  def main(args: Array[String]): Unit =
    args.headOption match
      case Some("race") =>
        val c = new Counter
        together(2)(() => for _ <- 1 to 100000 do c.n += 1)
      case Some("atomic") =>
        val c = new AtomicInteger
        together(2)(() => for _ <- 1 to 100000 do c.incrementAndGet())
        println(c.get)
      case Some("sync") =>
        val c = new Counter
        together(2)(() => for _ <- 1 to 100000 do c.synchronized { c.n += 1 })
        println(c.n)
      case _ =>
        together(4) { () =>
          var acc = 0L
          for i <- 1 to 30000 do acc += List.fill(10)(i.toString).map(_.length).sum
          println(acc)
        }
        println("clean")
SCALA
run package -q --sanitize thread $nodebug -o tsan Main.scala
[[ $code == 0 ]] || fail "tsan build: $out"
run run -q --sanitize thread $nodebug Main.scala -- race
[[ $code == 66 ]] || fail "tsan race: exit $code, expected 66: $out"
expect "$out" "WARNING: ThreadSanitizer: data race"
expect "$out" "Main\$.main\$\$anonfun"
for arg in atomic sync clean; do
  set +e; o="$(./tsan "$arg" 2>&1)"; c=$?; set -e
  [[ $c == 0 ]] || fail "tsan $arg: exit $c: $o"
  reject "$o" "ThreadSanitizer"
done
echo "ok: thread"

# ---- test --sanitize --------------------------------------------------------------------------
mkdir -p "$WORK/suite" && cd "$WORK/suite"
cat > Counter.scala <<'SCALA'
class Counter:
  var n = 0
  def bump(): Unit = n += 1
SCALA
cat > CounterSuite.test.scala <<'SCALA'
//> using test.dep org.scalameta::munit::1.0.4
import java.util.concurrent.CountDownLatch

class CounterSuite extends munit.FunSuite:
  test("two threads bump one counter") {
    // a fresh counter each round: a lock the runtime takes between the two threads' bumps (a thread
    // ending first, a collection) orders them, and then TSan sees no race in that round
    for _ <- 1 to 20 do
      val c = new Counter
      val ready = new CountDownLatch(2)
      val ts = (1 to 2).map(_ => new Thread(() => { ready.countDown(); ready.await(); for _ <- 1 to 100000 do c.bump() }))
      ts.foreach(_.start()); ts.foreach(_.join())
      assert(c.n > 0)
  }
SCALA
run test -q --sanitize thread $nodebug
[[ $code == 66 ]] || fail "test --sanitize thread: exit $code, expected 66: $out"
expect "$out" "#0 Counter.bump"
expect "$out" "1 passed"
run test -q --sanitize address $nodebug
[[ $code == 0 ]] || fail "test --sanitize address: exit $code: $out"
expect "$out" "1 passed"
echo "ok: test"

# ---- undefined -------------------------------------------------------------------------------
mkdir -p "$WORK/ubsan/native/scala-native" && cd "$WORK/ubsan"
cat > native/scala-native/mathlib.c <<'C'
int mathlib_add(int a, int b) { return a + b; }
int mathlib_shift(int x, int by) { return x << by; }
C
cat > Main.scala <<'SCALA'
//> using resourceDir native
//> using nativeSanitize undefined
import scala.scalanative.unsafe.*

@extern object mathlib:
  @name("mathlib_add") def add(a: CInt, b: CInt): CInt = extern
  @name("mathlib_shift") def shift(x: CInt, by: CInt): CInt = extern

object Main:
  def main(args: Array[String]): Unit =
    println(mathlib.add(Int.MaxValue, 1))
    println(mathlib.shift(1, 40))
    println(List.fill(100000)("x").mkString.length)
SCALA
run run -q $nodebug Main.scala
[[ $code == 1 ]] || fail "ubsan: exit $code, expected 1: $out"
expect "$out" "mathlib.c:1:"
expect "$out" "signed integer overflow: 2147483647 + 1"
reject "$out" "shift exponent"   # stopped at the first error
reject "$out" "scala-native/gc/"
reject "$out" "nativelib_native"
# UBSAN_OPTIONS still wins: report everything and go on
set +e; out="$(UBSAN_OPTIONS=halt_on_error=0 "$SCALINO" run -q $nodebug Main.scala 2>&1)"; code=$?; set -e
[[ $code == 0 ]] || fail "ubsan halt_on_error=0: exit $code: $out"
expect "$out" "shift exponent 40 is too large"
echo "ok: undefined"

# ---- refused ---------------------------------------------------------------------------------
cd "$WORK/asan"
run run -q --sanitize memory Main.scala
[[ $code != 0 ]] || fail "--sanitize memory was accepted"
expect "$out" "expected address, thread, undefined or none"
run run -q --js --sanitize address Main.scala
[[ $code != 0 ]] || fail "--js --sanitize was accepted"
expect "$out" "no clang sanitizers"
run run -q --interpret --sanitize address Main.scala
[[ $code != 0 ]] || fail "--interpret --sanitize was accepted"
echo "ok: refused"

echo "OK: sanitize"

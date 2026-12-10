#!/usr/bin/env bash
# A lambda that captures nothing is one static instance instead of an allocation per evaluation
# (patch scala-native-0030, Class.isCapturelessLambda): two evaluations are `eq`, capturing lambdas
# still allocate, SAM traits and thunks too, contended monitors on the shared instance, and GC runs
# where the instances are reachable only from heap arrays (also with SCALANATIVE_EVAC_ENABLE=1).
# Debug and release-fast, compact and regular object headers, and SCALANATIVE_LAMBDA_SINGLETONS=0
# (every lambda allocated again).
#
# Usage: tests/lambda-singletons/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0
fail() { echo "FAIL: $*" >&2; exit 1; }
cd "$WORK"

cat > Main.scala <<'SCALA'
import java.util.concurrent.{CountDownLatch, Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicInteger

trait Op { def run(x: Int): Int }

object Main {
  var failures = 0
  def check(name: String, ok: Boolean): Unit =
    if (!ok) { println(s"FAIL $name"); failures += 1 }

  @noinline def inc: Int => Int = (x: Int) => x + 1
  @noinline def adder(n: Int): Int => Int = (x: Int) => x + n
  @noinline def op: Op = (x: Int) => x * 3
  @noinline def runnable(counter: AtomicInteger): Runnable = () => counter.incrementAndGet()
  @noinline def thunk: () => String = () => "thunk"
  @noinline def id[T](x: T): T = x

  def main(args: Array[String]): Unit = {
    val a = inc; val b = inc
    println(s"captureless same=${a eq b} class=${a.getClass.getName} apply=${a(41)}")
    val expectShared = !args.contains("--expect-distinct")
    check("captureless identity", (a eq b) == expectShared)
    check("captureless apply", a(41) == 42 && b(1) == 2)
    check("captureless hashCode stable", a.hashCode == a.hashCode && a == a)
    check("captureless isInstance", a.isInstanceOf[Function1[?, ?]] && classOf[Function1[?, ?]].isInstance(a))
    check("captureless toString", a.toString.contains("$$Lambda$"))

    val c = adder(1); val d = adder(1)
    println(s"capturing same=${c eq d}")
    check("capturing distinct", !(c eq d) && c(1) == 2 && adder(5)(1) == 6)

    val o1 = op; val o2 = op
    check("SAM trait", o1.run(2) == 6 && ((o1 eq o2) == expectShared))
    check("thunk", thunk() == "thunk" && ((thunk eq thunk) == expectShared))

    // Monitors on the shared instance, contended across threads (inflated lock)
    val lock = id(inc)
    var shared = 0
    val pool = Executors.newFixedThreadPool(4)
    val done = new CountDownLatch(4)
    for (_ <- 0 until 4) pool.execute { () =>
      var i = 0
      while (i < 100000) { lock.synchronized { shared += 1 }; i += 1 }
      done.countDown()
    }
    done.await(60, TimeUnit.SECONDS)
    pool.shutdown()
    println(s"synchronized total=$shared")
    check("synchronized", shared == 400000)
    lock.synchronized { lock.synchronized { check("reentrant", true) } }

    // Shared instances reachable only from heap objects across many collections
    val counter = new AtomicInteger
    var round = 0
    var sum = 0L
    while (round < 20) {
      val arr = Array.tabulate[AnyRef](200000)(i => if (i % 2 == 0) inc else adder(i))
      System.gc()
      var i = 0
      while (i < arr.length) { sum += arr(i).asInstanceOf[Int => Int](i); i += 1 }
      runnable(counter).run()
      round += 1
    }
    println(s"gc sum=$sum counter=${counter.get}")
    val expected = (0 until 20).map(_ => (0 until 200000).map(i => if (i % 2 == 0) i + 1L else 2L * i).sum).sum
    check("gc sum", sum == expected && counter.get == 20)
    check("after gc identity", (inc eq a) == expectShared && inc(1) == 2)

    if (failures == 0) println("OK") else { println(s"$failures failures"); sys.exit(1) }
  }
}
SCALA

check() { # <label> <expected first line> [args...]
  local label=$1 first=$2; shift 2
  out="$(./main "$@")" || fail "$label: run: $out"
  [[ "$(head -1 <<<"$out")" == "$first" && "$(tail -1 <<<"$out")" == "OK" ]] || fail "$label: unexpected output: $out"
  out="$(SCALANATIVE_EVAC_ENABLE=1 ./main "$@")" || fail "$label: run with EVAC: $out"
  [[ "$(tail -1 <<<"$out")" == "OK" ]] || fail "$label: unexpected output with EVAC: $out"
}
shared='captureless same=true class=Main$$$Lambda$1 apply=42'
distinct='captureless same=false class=Main$$$Lambda$1 apply=42'

for mode in debug release-fast; do
  echo "== $mode"
  "$SCALINO" package Main.scala -o main -q --native-mode "$mode" || fail "$mode: package"
  check "$mode" "$shared"
done
echo "== regular headers"
"$SCALINO" package Main.scala -o main -q --native-mode release-fast --native-compact-headers=false || fail "regular headers: package"
check "regular headers" "$shared"
echo "== SCALANATIVE_LAMBDA_SINGLETONS=0"
SCALANATIVE_LAMBDA_SINGLETONS=0 "$SCALINO" package Main.scala -o main -q --native-mode release-fast || fail "off: package"
check "off" "$distinct" --expect-distinct
echo "OK"

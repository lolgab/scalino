#!/usr/bin/env bash
# `scalino bench`: bench scope (left out of run/test), discovery, filtering, the table and JSON,
# baselines (--save/--compare, --fail-on-regression), a failing benchmark, that the work a benchmark
# does is not optimized away, and Scala.js (needs node). Timings are short (--time 100ms) so this
# checks behavior, not numbers; the regression check uses a 20x slowdown.
#
# Usage: tests/bench/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }
QUICK=(--time 100ms --warmup 30ms --samples 5)

mkdir -p "$WORK/p/bench" "$WORK/p/test" && cd "$WORK/p"
cat > Fib.scala <<'SCALA'
def fib(n: Int): BigInt =
  var a = BigInt(0)
  var b = BigInt(1)
  for _ <- 0 until n do
    val t = a + b
    a = b
    b = t
  a

@main def main() = println(fib(10))
SCALA
# same file name as the main source (and the test): its `Fib$package` must survive an edit of this one
cat > bench/Fib.scala <<'SCALA'
import scalino.bench.*

object FibBench extends Benchmarks:
  bench("fib 90")(fib(90))

object Work extends Benchmarks:
  // the result is a fresh array nobody reads: it must still be allocated, each time
  bench("alloc")(new Array[Int](100))
  bench("in place", Array.tabulate(1000)(i => 1000 - i))(a => java.util.Arrays.sort(a))
  bench("consume") {
    var i = 0
    while i < 1000 do
      Blackhole.consume(i * 31)
      i += 1
  }
SCALA
cat > Broken.bench.scala <<'SCALA'
object Broken extends scalino.bench.Benchmarks:
  bench("throws")(throw new IllegalStateException("boom"))
SCALA
cat > test/Fib.scala <<'SCALA'
//> using test.dep org.scalameta::munit::1.2.1
class FibSuite extends munit.FunSuite:
  test("fib")(assertEquals(fib(10), BigInt(55)))
SCALA

echo "== run and test leave the benchmarks out"
[[ "$("$SCALINO" run -q . 2>/dev/null)" == "55" ]] || fail "run"
"$SCALINO" test -q . > log 2>&1 || { tail -20 log >&2; fail "test"; }
grep -q "1 passed" log || fail "test: $(tail -3 log)"

echo "== --list"
"$SCALINO" bench --list > list 2> log || { tail -20 log >&2; fail "bench --list"; }
expected=$'Broken/throws\nFibBench/fib 90\nWork/alloc\nWork/in place\nWork/consume'
[[ "$(cat list)" == "$expected" ]] || fail "--list: $(cat list)"

echo "== a run: release-fast, the table, a failing benchmark"
set +e
"$SCALINO" bench "${QUICK[@]}" > out 2> err
code=$?
set -e
[[ $code == 1 ]] || { cat out err >&2; fail "a failing benchmark should make the exit code 1, got $code"; }
grep -q "Running benchmarks (release-fast)" err || fail "not built in release-fast: $(cat err | tail -3)"
grep -q "Broken/throws.*failed: java.lang.IllegalStateException: boom" out || fail "failure not reported: $(cat out)"
for id in "FibBench/fib 90" "Work/alloc" "Work/in place" "Work/consume"; do
  grep -q "^$id .*/op" out || fail "$id missing from the table: $(cat out)"
done

echo "== --format json, --only, the work is kept"
"$SCALINO" bench "${QUICK[@]}" --only Work --format json > json 2> err || { cat err >&2; fail "json run"; }
python3 - json <<'PY' || fail "json: $(cat json)"
import json, sys
d = json.load(open(sys.argv[1]))
b = {x["id"]: x for x in d["benchmarks"]}
assert set(b) == {"Work/alloc", "Work/in place", "Work/consume"}, b.keys()
alloc = b["Work/alloc"]
# 100 ints and an array header: a dead allocation would be 0 bytes and ~0 ns
assert alloc["bytes_per_op"] >= 400, alloc
assert alloc["median_ns"] > 1, alloc
assert len(alloc["samples_ns"]) == 5, alloc
# the setup's array is built outside the timing and is not counted
assert b["Work/in place"]["bytes_per_op"] < 4000, b["Work/in place"]
# 1000 volatile stores are not nothing
assert b["Work/consume"]["median_ns"] > 100, b["Work/consume"]
PY
grep -q "Work/alloc" err || fail "json: the table should be on stderr"

echo "== glob filter"
"$SCALINO" bench --list --only 'W*/in*' > list 2>/dev/null
[[ "$(cat list)" == "Work/in place" ]] || fail "glob: $(cat list)"

echo "== --save / --compare"
"$SCALINO" bench "${QUICK[@]}" --only Fib --save base > out 2> err || { cat out err >&2; fail "save"; }
[[ -f .scalino-build/bench/base.tsv ]] || fail "no baseline file"
grep -q "^FibBench/fib 90	" .scalino-build/bench/base.tsv || fail "baseline: $(cat .scalino-build/bench/base.tsv)"
"$SCALINO" bench "${QUICK[@]}" --only Fib --compare base > out 2> err || { cat out err >&2; fail "compare"; }
grep -q "compared with base" out || fail "compare header: $(cat out)"
grep -Eq "FibBench/fib 90 .*[+-][0-9.]+% (\(no change\)|faster|slower)" out || fail "compare column: $(cat out)"
set +e
"$SCALINO" bench --compare nope > out 2>&1; code=$?
set -e
[[ $code == 1 ]] && grep -q "no baseline named 'nope'.*saved: base, last" out || fail "unknown baseline: $(cat out)"

echo "== --fail-on-regression"
set +e
"$SCALINO" bench --fail-on-regression > out 2>&1; code=$?
set -e
[[ $code == 1 ]] && grep -q "fail-on-regression needs a baseline" out || fail "--fail-on-regression without --compare: $(cat out)"
mkdir -p "$WORK/r/bench" && cd "$WORK/r"
spin() {
  cat > bench/Spin.scala <<SCALA
object Spin extends scalino.bench.Benchmarks:
  @volatile var seed = 1L
  def spin(n: Int): Long =
    var x = seed
    var i = 0
    while i < n do
      x = x * 6364136223846793005L + 1442695040888963407L
      i += 1
    x
  bench("work")(spin($1))
SCALA
}
spin 1000
"$SCALINO" bench "${QUICK[@]}" --save fast > out 2> err || { cat out err >&2; fail "save fast"; }
spin 20000
set +e
"$SCALINO" bench "${QUICK[@]}" --compare fast --fail-on-regression > out 2> err; code=$?
set -e
[[ $code == 1 ]] || { cat out err >&2; fail "a 20x slowdown should fail, got exit $code"; }
grep -Eq "^Spin/work .*\+[0-9.]+% slower" out || fail "slowdown not reported: $(cat out)"
grep -Eq "regressed against fast: Spin/work \(\+[0-9.]+%\)" out || fail "regression list: $(cat out)"
"$SCALINO" bench "${QUICK[@]}" --save slow > out 2> err || { cat out err >&2; fail "save slow"; }
spin 1000
"$SCALINO" bench "${QUICK[@]}" --compare slow --fail-on-regression > out 2> err || { cat out err >&2; fail "a speedup should not fail"; }
grep -Eq "^Spin/work .*-[0-9.]+% faster" out || fail "speedup not reported: $(cat out)"

echo "== Scala.js"
"$SCALINO" bench --js "${QUICK[@]}" --format json > json 2> err || { cat err >&2; fail "js run"; }
grep -q "Running benchmarks (Scala.js fullLinkJS on node)" err || fail "js mode: $(cat err | tail -3)"
python3 - json <<'PY' || fail "js json: $(cat json)"
import json, sys
d = json.load(open(sys.argv[1]))
assert d["platform"] == "js", d
(b,) = d["benchmarks"]
assert b["id"] == "Spin/work" and b["bytes_per_op"] is None and b["median_ns"] > 0, b
PY
head -1 .scalino-build/bench/last.tsv | grep -q "^scalino-bench 1 js$" || fail "last.tsv platform: $(head -1 .scalino-build/bench/last.tsv)"
set +e
"$SCALINO" bench --js --compare fast > out 2>&1; code=$?
set -e
[[ $code == 1 ]] && grep -q "baseline 'fast' was measured on Scala Native, and this run is Scala.js" out || fail "js vs native baseline: $(cat out)"
# V8 drops an allocation nobody reads (about 1ns here instead of 6): the runner's store must keep it
cat > bench/Alloc.scala <<'SCALA'
object Alloc extends scalino.bench.Benchmarks:
  var k = 3
  bench("tuple")((k, k + 1))
SCALA
"$SCALINO" bench --js --time 200ms --warmup 500ms --samples 5 --only Alloc --format json > json 2> err || { cat err >&2; fail "js alloc run"; }
python3 - json <<'PY' || fail "js tuple: $(cat json)"
import json, sys
(b,) = json.load(open(sys.argv[1]))["benchmarks"]
assert b["median_ns"] > 2.0, b
PY

echo "== Scala.js: a process for each benchmark"
mkdir -p "$WORK/js/bench" && cd "$WORK/js"
cat > bench/Pids.scala <<'SCALA'
import scala.scalajs.js
// each process that runs a benchmark of the group initializes it, and says so
object Pids extends scalino.bench.Benchmarks:
  val fs = js.Dynamic.global.process.getBuiltinModule("fs")
  fs.appendFileSync("pids", s"${js.Dynamic.global.process.pid}\n")
  bench("a")(1 + 1)
  bench("b")(2 + 2)
object Broken extends scalino.bench.Benchmarks:
  bench("throws")(throw new IllegalStateException("boom"))
  bench("fine")(3 + 3)
SCALA
set +e
"$SCALINO" bench --js "${QUICK[@]}" --format json > json 2> err; code=$?
set -e
[[ $code == 1 ]] || { cat json err >&2; fail "js: a throwing benchmark should make the exit code 1, got $code"; }
grep -q "Broken/throws.*failed: java.lang.IllegalStateException: boom" err || fail "js failure not reported: $(cat err)"
python3 - json <<'PY' || fail "js json: $(cat json)"
import json, sys
d = json.load(open(sys.argv[1]))
assert sorted(b["id"] for b in d["benchmarks"]) == ["Broken/fine", "Pids/a", "Pids/b"], d
PY
# the listing, then a and b each in their own process: three different processes initialized Pids
[[ "$(sort -u pids | wc -l | tr -d ' ')" == 3 ]] || fail "js: expected 3 processes to initialize Pids, got: $(cat pids)"
grep -c "" .scalino-build/bench/last.tsv | grep -q '^4$' || fail "js last.tsv: $(cat .scalino-build/bench/last.tsv)"
cd "$WORK/p"

echo "== an edited benchmark file next to a main file of the same name"
echo "// edited" >> bench/Fib.scala
"$SCALINO" bench --list > list 2> log || { tail -20 log >&2; fail "rebuild after edit"; }
grep -q "FibBench/fib 90" list || fail "after edit: $(cat list)"
echo "// edited" >> test/Fib.scala
"$SCALINO" test -q . > log 2>&1 || { tail -20 log >&2; fail "test after edits"; }

echo "OK"

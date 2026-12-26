#!/usr/bin/env bash
# End-to-end checks for `--profile` (cli/Profile.scala and the runtime's profiler.c, patch
# scala-native-0015), run against dist/ (build/07 first):
# - a program that spends a known share of its CPU time in each of two functions is profiled in
#   about those shares, with demangled names, and the three report files are written and parse;
# - with debug info, frames and the hottest lines have file and line numbers;
# - every busy thread of a multithreaded program is sampled, at the same rate;
# - `--profile=alloc` attributes allocated bytes to the functions that allocate them;
# - the profile is written when the program calls System.exit, and its exit code is kept;
# - --profile-rate sets the rate;
# - a program started from a profiled one is not profiled into the same file;
# - a packaged binary run with SCALANATIVE_PROFILE writes a profile `scalino profile` reports;
# - `test --profile` profiles the test run.
# Needs network (munit) and python3.
#
# Usage: tests/profile/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0 NO_COLOR=1
PY="$(command -v python3 || command -v python)"
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [[ "$1" == *"$2"* ]] || fail "expected '$2' in: $1"; }

# The share of the total in profile/<mode>.speedscope.json of samples whose stack has a frame
# matching each regex, as integer percentages.
shares() {
  "$PY" - "$@" <<'PY'
import json, re, sys
path, pats = sys.argv[1], sys.argv[2:]
d = json.load(open(path))
frames = [f["name"] for f in d["shared"]["frames"]]
total = 0
hits = [0] * len(pats)
for p in d["profiles"]:
    for s, w in zip(p["samples"], p["weights"]):
        total += w
        names = [frames[i] for i in s]
        for k, pat in enumerate(pats):
            if any(re.search(pat, n) for n in names):
                hits[k] += w
print(" ".join(str(round(100 * h / total)) for h in hits))
PY
}

echo "== CPU: two functions, 70% and 30% of the CPU time"
mkdir -p "$WORK/cpu" && cd "$WORK/cpu"
cat > Main.scala <<'SCALA'
import scala.scalanative.unsafe.*
import scala.scalanative.posix.time.*

object Main:
  def cpuNanos(): Long =
    val ts = stackalloc[timespec]()
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, ts)
    ts._1.toLong * 1000000000L + ts._2.toLong

  def fib(n: Int): Int = if n < 2 then n else fib(n - 1) + fib(n - 2)

  // Not inlined into main: the profile is to show them
  @noinline def fibRounds(): Long = fib(27)

  @noinline def sortRounds(): Long =
    val a = Array.tabulate(200000)(i => (i * 7919) % 200003)
    java.util.Arrays.sort(a)
    a(a.length / 2)

  // A millisecond or more per round, so that reading the clock costs nothing next to it
  def main(args: Array[String]): Unit =
    var start = cpuNanos()
    var s = 0L
    while cpuNanos() - start < 1400000000L do s += fibRounds()
    start = cpuNanos()
    while cpuNanos() - start < 600000000L do s += sortRounds()
    println(s"done $s")
SCALA
out="$("$SCALINO" run . --profile 2>&1)" || fail "run --profile failed: $out"
echo "$out"
expect "$out" "done "
expect "$out" "CPU profile: "
expect "$out" "Main\$.fib"
expect "$out" "Flamegraph: ./profile/cpu.html"
for f in profile/cpu.html profile/cpu.speedscope.json profile/cpu.folded; do [[ -s "$f" ]] || fail "missing $f"; done
grep -q 'Main\$.fib' profile/cpu.html || fail "the flamegraph has no Main\$.fib"
read -r fib sort <<<"$(shares profile/cpu.speedscope.json 'Main\$\.fibRounds' 'Main\$\.sortRounds')"
echo "fib $fib%, sortRounds $sort%"
(( fib >= 60 && fib <= 80 )) || fail "fib has $fib% of the CPU time, expected about 70%"
(( sort >= 20 && sort <= 40 )) || fail "sortRounds has $sort% of the CPU time, expected about 30%"
# The folded stacks start at the thread, then the program's own frames
head -1 profile/cpu.folded | grep -q '^main thread;Main' || fail "unexpected folded stack: $(head -1 profile/cpu.folded)"

echo "== CPU: file and line numbers from the debug info"
set +e
out="$("$SCALINO" run . --profile --native-debug-info 2>&1)"
code=$?
set -e
if [[ $code != 0 && "$out" == *"MatchError"*"linking failed"* ]]; then
  # Scala Native's debug info did not link with 4-byte object headers before patch 0014
  echo "SKIP: this toolchain can't link with --native-debug-info"
else
[[ $code == 0 ]] || fail "run --profile --native-debug-info failed: $out"
echo "$out"
expect "$out" "Main\$.fib(Int) Main.scala:10"
expect "$out" "  line"
# the hottest line is in fib
echo "$out" | grep -A1 '  line$' | tail -1 | grep -q 'Main.scala:10  *Main\$.fib(Int)' || fail "expected Main.scala:10 as the hottest line"
grep -q 'Main\$.fibRounds Main.scala:13' profile/cpu.folded || fail "no Main.scala:13 for fibRounds in the folded stacks"
"$PY" - profile/cpu.speedscope.json <<'PY' || fail "speedscope frames have no file and line"
import json, sys
d = json.load(open(sys.argv[1]))
f = [f for f in d["shared"]["frames"] if f["name"] == "Main$.fibRounds"]
assert f and f[0]["file"].endswith("Main.scala") and f[0]["line"] == 13, f
PY
read -r fib sort <<<"$(shares profile/cpu.speedscope.json 'Main\$\.fibRounds' 'Main\$\.sortRounds')"
echo "fib $fib%, sortRounds $sort%"
(( fib >= 60 && fib <= 80 && sort >= 20 && sort <= 40 )) || fail "fib $fib% / sortRounds $sort%: expected about 70% / 30%"
fi

echo "== CPU: every busy thread is sampled"
mkdir -p "$WORK/threads" && cd "$WORK/threads"
cat > Main.scala <<'SCALA'
object Main:
  @volatile var sink = 0L
  @noinline def spinA(): Unit =
    val end = System.nanoTime() + 800000000L
    var x = 0L
    while System.nanoTime() < end do x += x * 31 + 7
    sink += x
  @noinline def spinB(): Unit =
    val end = System.nanoTime() + 800000000L
    var x = 1L
    while System.nanoTime() < end do x ^= x << 13
    sink += x
  def main(args: Array[String]): Unit =
    val ts = List(new Thread(() => spinA()), new Thread(() => spinB()), new Thread(() => spinA()))
    ts.foreach(_.start())
    ts.foreach(_.join())
    println("joined")
SCALA
out="$("$SCALINO" run . --profile 2>&1)" || fail "run --profile (threads) failed: $out"
echo "$out"
expect "$out" "joined"
threads="$("$PY" -c 'import json,sys; d=json.load(open(sys.argv[1])); print(sum(1 for p in d["profiles"] if p["name"] != "main thread" and sum(p["weights"]) > 200e6))' profile/cpu.speedscope.json)"
(( threads >= 3 )) || fail "expected 3 threads with 200ms+ of samples, found $threads"
read -r a b <<<"$(shares profile/cpu.speedscope.json 'spinA' 'spinB')"
echo "spinA $a%, spinB $b%"
(( a >= 50 && b >= 20 )) || fail "spinA $a% / spinB $b%: expected about 2/3 and 1/3"

echo "== CPU: eight busy threads are sampled at the same rate"
mkdir -p "$WORK/fair" && cd "$WORK/fair"
cat > Main.scala <<'SCALA'
import scala.scalanative.unsafe.*
import scala.scalanative.posix.time.*

object Main:
  @volatile var sink = 0L
  def cpuNanos(): Long =
    val ts = stackalloc[timespec]()
    clock_gettime(CLOCK_THREAD_CPUTIME_ID, ts)
    ts._1.toLong * 1000000000L + ts._2.toLong
  // 400 ms of the thread's own CPU time, however many cores there are
  @noinline def burn(): Unit =
    val start = cpuNanos()
    var x = 1L
    while cpuNanos() - start < 400000000L do
      var i = 0
      while i < 10000 do { x = x * 31 + i; i += 1 }
    sink += x
  def main(args: Array[String]): Unit =
    val ts = List.fill(8)(new Thread(() => burn()))
    ts.foreach(_.start())
    ts.foreach(_.join())
    println("joined")
SCALA
out="$("$SCALINO" run . --profile 2>&1)" || fail "run --profile (fair) failed: $out"
echo "$out"
"$PY" - profile/cpu.speedscope.json "$(uname -s)" <<'PY' || fail "the threads are not sampled alike"
import json, sys
d = json.load(open(sys.argv[1]))
ps = [p for p in d["profiles"] if p["name"] != "main thread" and sum(p["weights"]) > 100e6]
# per thread: samples, the CPU time they add up to, and samples per CPU second
ts = sorted((len(p["samples"]), round(sum(p["weights"]) / 1e6)) for p in ps)
rates = [round(n * 1000 / ms) for n, ms in ts]
print("samples, CPU ms per thread:", ts, " samples per CPU second:", rates)
assert len(ps) == 8, len(ps)
# Every thread burns 400 ms of CPU, and its samples must add up to about that.
# Not exactly: macOS's sampler (one thread, a round over all threads every
# 1/hz s) runs late when 8 busy threads share 4 cores, and a thread's CPU
# before its first round and after its last is not counted.
assert all(n >= 5 for n, _ in ts), ts
assert all(150 <= ms <= 500 for _, ms in ts), ts
# On Linux each thread has a timer on its own CPU clock: the same number of
# samples per CPU second. macOS's rounds sample each thread that ran since the
# last one, weighted by its CPU time, so the count per CPU second varies.
if sys.argv[2] == "Linux":
    assert min(rates) >= 0.6 * max(rates), rates
PY

echo "== alloc: bytes go to the functions that allocate them"
mkdir -p "$WORK/alloc" && cd "$WORK/alloc"
cat > Main.scala <<'SCALA'
object Main:
  var keep: AnyRef = null
  @noinline def big(): Unit = keep = new Array[Long](1024)   // 8 KiB
  @noinline def small(): Unit = keep = new Array[Long](256)  // 2 KiB
  def main(args: Array[String]): Unit =
    for _ <- 0 until 200000 do { big(); small() }
    println("allocated")
SCALA
out="$("$SCALINO" run . --profile=alloc 2>&1)" || fail "run --profile=alloc failed: $out"
echo "$out"
expect "$out" "Allocation profile: "
expect "$out" "sampled every 512.0 KiB"
[[ -s profile/alloc.html ]] || fail "missing profile/alloc.html"
read -r big small <<<"$(shares profile/alloc.speedscope.json 'Main\$\.big' 'Main\$\.small')"
echo "big $big%, small $small%"
(( big >= 70 && big <= 90 && small >= 10 && small <= 30 )) || fail "big $big% / small $small%: expected about 80% / 20%"

echo "== System.exit: the profile is written and the exit code kept"
mkdir -p "$WORK/exit" && cd "$WORK/exit"
cat > Main.scala <<'SCALA'
object Main:
  def fib(n: Int): Int = if n < 2 then n else fib(n - 1) + fib(n - 2)
  def main(args: Array[String]): Unit =
    println(fib(32))
    // a child program sees no SCALANATIVE_PROFILE: it would overwrite this profile
    println("child env: " + Option(System.getenv("SCALANATIVE_PROFILE")).getOrElse("none"))
    System.exit(3)
SCALA
set +e
out="$("$SCALINO" run . --profile --profile-dir prof --profile-rate 1000 2>&1)"
code=$?
set -e
echo "$out"
[[ $code == 3 ]] || fail "expected exit code 3, got $code"
expect "$out" "child env: none"
expect "$out" "Flamegraph: ./prof/cpu.html"
[[ -s prof/cpu.speedscope.json ]] || fail "missing prof/cpu.speedscope.json"
grep -qx 'hz 1000' .scalino-build/profile/raw.txt || fail "--profile-rate 1000 did not set the rate"
out="$("$SCALINO" run . --profile=alloc --profile-rate 10 2>&1)" && fail "--profile=alloc --profile-rate should fail"
expect "$out" "--profile-rate sets the rate of CPU samples"

echo "== a packaged binary, profiled by the environment, reported by \`scalino profile\`"
cd "$WORK/cpu"
"$SCALINO" package . -o prog --native-mode release-fast >/dev/null 2>&1 || fail "package failed"
SCALANATIVE_PROFILE="$WORK/cpu/raw.txt" ./prog >/dev/null
head -1 raw.txt | grep -q '^scalino-profile 2$' || fail "unexpected raw profile: $(head -1 raw.txt)"
out="$("$SCALINO" profile raw.txt --profile-dir packaged 2>&1)" || fail "scalino profile failed: $out"
echo "$out"
expect "$out" "Main\$.fib"
[[ -s packaged/cpu.html ]] || fail "missing packaged/cpu.html"

echo "== test --profile"
mkdir -p "$WORK/tests/test" && cd "$WORK/tests"
cat > project.scala <<'SCALA'
//> using test.dep org.scalameta::munit::1.0.4
SCALA
cat > Work.scala <<'SCALA'
object Work:
  def fib(n: Int): Int = if n < 2 then n else fib(n - 1) + fib(n - 2)
SCALA
cat > test/WorkTest.scala <<'SCALA'
class WorkTest extends munit.FunSuite:
  test("fib") { assertEquals(Work.fib(38), 39088169) }
SCALA
out="$("$SCALINO" test --profile 2>&1)" || fail "test --profile failed: $out"
echo "$out"
expect "$out" "1 passed"
expect "$out" "Work\$.fib"
[[ -s profile/cpu.html ]] || fail "missing profile/cpu.html"

echo "== --profile is refused where it can't work"
out="$("$SCALINO" run . --profile --interpret 2>&1)" && fail "--profile --interpret should fail"
expect "$out" "--profile: the interpreter"

echo "OK: profile"

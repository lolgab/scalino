#!/usr/bin/env bash
# Incremental compilation (cli/ScalinoCli.scala, compileToClasses) on a project with many outputs: a
# chain of files where each one uses the previous, every file holding dozens of nested classes.
#
# - Which files an edit recompiles: an edit at the end of the chain recompiles that file alone, one in
#   the middle recompiles it and the files after it (they mention its names), told by which outputs
#   the compile rewrote.
# - That the outputs after each incremental compile are exactly those of a clean build: renamed and
#   removed classes and files leave nothing behind.
# - That an incremental compile that recompiles every file is not much slower than a clean build
#   (purging the old outputs used to list the package directory once per name, which made that
#   compile take twice as long as a full one).
#
# Usage: tests/incremental/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
# Timings without a warm compiler in between; the daemon has tests/dotc-daemon of its own.
export SCALINO_DOTC_DAEMON=off
cleanup() { rm -rf "$WORK"; }
trap cleanup EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }

N=40
CLASSES=.scalino-build/_scratch/classes
mkdir -p "$WORK/p" && cd "$WORK/p"

gen() { # gen <i> <value expression>
  local i=$1 prev=$(( $1 > 0 ? $1 - 1 : 0 ))
  {
    echo "package chain"
    echo
    echo "object M$i:"
    echo "  def value: Int = $2"
    for k in $(seq 0 5); do
      echo "  case class C${i}x$k(a: Int, b: String):"
      echo "    def show = s\"\$a \$b\""
      echo "  def f$k(xs: List[Int]): Int = xs.map(_ + $k).foldLeft($( (( i > 0 )) && echo "M$prev.value" || echo 0 ))(_ + _)"
    done
    # many small classes: many names and outputs, cheap to compile
    for k in $(seq 0 59); do echo "  class K${i}x$k(val a: Int)"; done
  } > "M$i.scala"
}
gen 0 "1"
for i in $(seq 1 $((N - 1))); do gen "$i" "M$((i - 1)).value + 1"; done

now() { python3 -c 'import time; print(time.time())'; }
compile() { "$SCALINO" compile . > "$WORK/log" 2>&1 || { cat "$WORK/log" >&2; fail "compile: $1"; }; }
outputs() { (cd "$CLASSES" && find . -type f | LC_ALL=C sort); }
# The source files whose outputs the last compile wrote (the marker is touched just before it).
rewritten() { (cd "$CLASSES/chain" && find . -name 'M*.nir' -newer "$WORK/marker" | sed -E 's|^\./(M[0-9]+).*|\1|' | LC_ALL=C sort -u | tr '\n' ' '); }
mark() { touch "$WORK/marker"; sleep 1; }
# Outputs of a clean build of the current sources, in a copy of the project.
clean_outputs() {
  rm -rf "$WORK/clean" && mkdir "$WORK/clean" && cp ./*.scala "$WORK/clean/"
  (cd "$WORK/clean" && "$SCALINO" compile . > "$WORK/clean.log" 2>&1) || { cat "$WORK/clean.log" >&2; fail "clean build"; }
  (cd "$WORK/clean/$CLASSES" && find . -type f | LC_ALL=C sort)
}
same_as_clean() { diff <(outputs) <(clean_outputs) > "$WORK/diff" || { cat "$WORK/diff" >&2; fail "$1: outputs differ from a clean build"; }; }

echo "== clean build"
t0=$(now); compile "clean build"; full=$(python3 -c "print($(now) - $t0)")
[[ $(outputs | wc -l) -gt 2000 ]] || fail "expected thousands of outputs, got $(outputs | wc -l)"

echo "== nothing changed: nothing recompiled"
mark; compile "no change"
[[ -z "$(rewritten)" ]] || fail "no change rewrote: $(rewritten)"

echo "== an edit at the end of the chain recompiles that file only"
gen $((N - 1)) "M$((N - 2)).value + 2"
mark; compile "leaf edit"
[[ "$(rewritten)" == "M$((N - 1)) " ]] || fail "leaf edit rewrote: $(rewritten)"

echo "== an edit in the middle recompiles it and the files after it"
mid=$((N / 2))
gen $mid "M$((mid - 1)).value + 2"
mark; compile "middle edit"
expected="$(for i in $(seq $mid $((N - 1))); do echo "M$i"; done | LC_ALL=C sort | tr '\n' ' ')"
[[ "$(rewritten)" == "$expected" ]] || fail "middle edit rewrote: $(rewritten), expected: $expected"

echo "== an edit at the root recompiles everything, in about the time of a clean build"
gen 0 "2"
mark; t0=$(now); compile "root edit"; root=$(python3 -c "print($(now) - $t0)")
[[ $(rewritten | wc -w) -eq $N ]] || fail "root edit rewrote $(rewritten | wc -w) files, expected $N"
echo "   clean build ${full}s, root edit ${root}s"
python3 -c "import sys; sys.exit(0 if $root <= 1.5 * $full + 1 else 1)" ||
  fail "recompiling every file took ${root}s, a clean build ${full}s"
same_as_clean "root edit"

echo "== a renamed nested class leaves no outputs behind"
sed -i.bak -e 's/case class C5x3(/case class C5x3Renamed(/' M5.scala && rm M5.scala.bak
compile "rename"
[[ -z "$(ls "$CLASSES/chain" | grep -F 'C5x3$' || true)" ]] || fail "outputs of the old C5x3 left behind"
same_as_clean "rename"

echo "== a removed file leaves no outputs behind, and a reference to it fails"
rm "M$((N - 1)).scala"
compile "remove the last file"
[[ -z "$(ls "$CLASSES/chain" | grep -E "^M$((N - 1))[.\$]" || true)" ]] || fail "outputs of the removed file left behind"
same_as_clean "remove"
echo "object Uses { def v = chain.M$((N - 1)).value }" > Uses.scala
"$SCALINO" compile . > "$WORK/log" 2>&1 && fail "a reference to the removed file compiled"
rm Uses.scala
compile "after removing the bad reference"
same_as_clean "after the error"

echo "OK"

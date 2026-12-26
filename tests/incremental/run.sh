#!/usr/bin/env bash
# Incremental compilation (cli/ScalinoCli.scala, compileToClasses) on a project with many outputs: a
# chain of files where each one uses the previous one and the first, every file holding dozens of
# nested classes; and a few small files for what counts as an API change.
#
# - Which files an edit recompiles, told by which outputs the compile rewrote: an edit to a method
#   body recompiles that file alone; one to its API also recompiles the files using it, which
#   recompile their own users only if their API changed in turn.
# - What counts as an API change (the hash scalino-dotc reports, patch scala3-0083): a public
#   signature, an inline method's body, a default argument, a new sealed child (whose users get their
#   exhaustivity warnings), the members of a class another file reaches only through a type, the
#   members a class inherits; not a method's body, private or public. A file expanding a macro,
#   which can read any tree, recompiles on any edit to a file it uses.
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

gen() { # gen <i> <value expression> [<another member>]
  local i=$1 prev=$(( $1 > 0 ? $1 - 1 : 0 ))
  {
    echo "package chain"
    echo
    echo "object M$i:"
    echo "  def value: Int = $2"
    if (( i == 0 )); then echo "  def base: Int = 0"; fi
    if [[ -n "${3:-}" ]]; then echo "  $3"; fi
    for k in $(seq 0 5); do
      echo "  case class C${i}x$k(a: Int, b: String):"
      echo "    def show = s\"\$a \$b\""
      echo "  def f$k(xs: List[Int]): Int = xs.map(_ + $k).foldLeft($( (( i > 0 )) && echo "M0.base + M$prev.value" || echo "base" ))(_ + _)"
    done
    # many small classes: many names and outputs, cheap to compile
    for k in $(seq 0 59); do echo "  class K${i}x$k(val a: Int)"; done
  } > "M$i.scala"
}
gen 0 "1"
for i in $(seq 1 $((N - 1))); do gen "$i" "M$((i - 1)).value + 1"; done

now() { python3 -c 'import time; print(time.time())'; }
compile() { "$SCALINO" compile . > "$WORK/log" 2>&1 || { cat "$WORK/log" >&2; fail "compile: $1"; }; }
must_fail() { if "$SCALINO" compile . > "$WORK/log" 2>&1; then fail "$1: compiled"; fi; }
outputs() { (cd "$CLASSES" && find . -type f | LC_ALL=C sort); }
# The source files whose outputs the last compile wrote (the marker is touched just before it).
rewritten() { (cd "$CLASSES/chain" && find . -name 'M*.nir' -newer "$WORK/marker" | sed -E 's|^\./(M[0-9]+).*|\1|' | LC_ALL=C sort -u | tr '\n' ' '); }
# The files of package `api` whose outputs the last compile wrote, by the object each one holds.
rewritten_api() { (cd "$CLASSES/api" && find . -name '*$.nir' -newer "$WORK/marker" | sed -E 's|^\./([A-Za-z]+)\$\.nir|\1|' | grep -E '^(Lib|User|Maker|Reach|UsesMac)$' | LC_ALL=C sort -u | tr '\n' ' '); }
mark() { touch "$WORK/marker"; sleep 1; }
# Outputs of a clean build of the current sources, in a copy of the project.
clean_outputs() {
  rm -rf "$WORK/clean" && mkdir "$WORK/clean" && cp ./*.scala "$WORK/clean/"
  if [[ -d api ]]; then cp -R api "$WORK/clean/"; fi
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

echo "== a body edit in the middle recompiles that file only"
mid=$((N / 2))
gen $mid "M$((mid - 1)).value + 2"
mark; compile "middle body edit"
[[ "$(rewritten)" == "M$mid " ]] || fail "middle body edit rewrote: $(rewritten)"

echo "== an API change in the middle recompiles it and the file using it"
gen $mid "M$((mid - 1)).value + 2" "def extra: Int = 1"
mark; compile "middle API change"
[[ "$(rewritten)" == "M$mid M$((mid + 1)) " ]] || fail "middle API change rewrote: $(rewritten)"

echo "== a body edit at the root recompiles that file only"
gen 0 "2"
mark; compile "root body edit"
[[ "$(rewritten)" == "M0 " ]] || fail "root body edit rewrote: $(rewritten)"

echo "== an API change at the root recompiles everything, in about the time of a clean build"
gen 0 "2" "def extra: Int = 1"
mark; t0=$(now); compile "root API change"; root=$(python3 -c "print($(now) - $t0)")
[[ $(rewritten | wc -w) -eq $N ]] || fail "root API change rewrote $(rewritten | wc -w) files, expected $N"
echo "   clean build ${full}s, root API change ${root}s"
python3 -c "import sys; sys.exit(0 if $root <= 1.5 * $full + 1 else 1)" ||
  fail "recompiling every file took ${root}s, a clean build ${full}s"
same_as_clean "root API change"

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

echo "== what counts as an API change"
mkdir -p api
cat > api/Lib.scala <<'SRC'
package api
sealed trait Shape
case class Sq(s: Int) extends Shape
object Lib:
  def pub(x: Int): Int = x + helper
  private def helper: Int = 1
  inline def twice(x: Int): Int = x * 2
  def withDefault(a: Int = 5): Int = a
SRC
cat > api/User.scala <<'SRC'
package api
object User:
  def use: Int = Lib.pub(1) + Lib.twice(2) + Lib.withDefault()
  def area(s: Shape): Int = s match
    case Sq(x) => x * x
SRC
# Reach gets a Cls from Maker.make and calls its m, never naming Cls.
cat > api/Cls.scala <<'SRC'
package api
class Cls:
  def m: Int = 1
SRC
cat > api/Maker.scala <<'SRC'
package api
object Maker:
  def make: Cls = new Cls
SRC
cat > api/Reach.scala <<'SRC'
package api
object Reach:
  def use: Int = Maker.make.m
SRC
compile "api files"
edit() { python3 - "$@" <<'PY'
import sys
path, old, new = sys.argv[1:4]
s = open(path).read()
assert old in s, (path, old)
open(path, "w").write(s.replace(old, new, 1))
PY
}

edit api/Lib.scala "def pub(x: Int): Int = x + helper" "def pub(x: Int): Int = x + helper + 1"
mark; compile "public method body"
[[ "$(rewritten_api)" == "Lib " ]] || fail "a public method's body rewrote: $(rewritten_api)"

edit api/Lib.scala "private def helper: Int = 1" "private def helper: Int = 2"
mark; compile "private method body"
[[ "$(rewritten_api)" == "Lib " ]] || fail "a private method's body rewrote: $(rewritten_api)"

edit api/Lib.scala "def pub(x: Int): Int = x + helper + 1" "def pub(x: Long): Int = x.toInt + helper + 1"
mark; compile "public signature"
[[ "$(rewritten_api)" == "Lib User " ]] || fail "a public signature change rewrote: $(rewritten_api)"

edit api/Lib.scala "x * 2" "x * 3"
mark; compile "inline body"
[[ "$(rewritten_api)" == "Lib User " ]] || fail "an inline body change rewrote: $(rewritten_api)"

edit api/Lib.scala "a: Int = 5" "a: Int = 6"
mark; compile "default argument"
[[ "$(rewritten_api)" == "Lib User " ]] || fail "a default argument change rewrote: $(rewritten_api)"

edit api/Lib.scala "case class Sq(s: Int) extends Shape" "case class Sq(s: Int) extends Shape
case class Ci(r: Int) extends Shape"
mark; compile "new sealed child"
[[ "$(rewritten_api)" == "Lib User " ]] || fail "a new sealed child rewrote: $(rewritten_api)"
grep -q "not be exhaustive" "$WORK/log" || { cat "$WORK/log" >&2; fail "no exhaustivity warning for the new sealed child"; }

edit api/Cls.scala "def m: Int = 1" 'def m: String = "1"'
must_fail "a member's type changed under a file reaching it through a type"
edit api/Cls.scala 'def m: String = "1"' "def m: Int = 1"
compile "after reverting Cls"

# Leaf names Mid only: Base's new abstract member reaches it through Mid's inherited members.
printf 'package api\ntrait Base:\n  def greet: String = "hi"\n' > api/Base.scala
printf 'package api\ntrait Mid extends Base\n' > api/Mid.scala
printf 'package api\nobject Leaf extends Mid\n' > api/Leaf.scala
compile "inheritance files"
edit api/Base.scala 'def greet: String = "hi"' 'def greet: String = "hi"
  def name: String'
must_fail "a new abstract member two parents up"
edit api/Base.scala '  def name: String' '  def name: String = "x"'
compile "after implementing the new member"

cat > api/Mac.scala <<'SRC'
package api
import scala.quoted.*
object Mac:
  inline def code(inline x: Int): String = ${ impl('x) }
  def impl(x: Expr[Int])(using Quotes): Expr[String] = Expr(x.show)
SRC
cat > api/UsesMac.scala <<'SRC'
package api
object UsesMac:
  def s: String = Mac.code(Maker.make.m)
SRC
compile "macro files"
edit api/Maker.scala "def make: Cls = new Cls" "def make: Cls = { val c = new Cls; c }"
mark; compile "body edit under a macro"
[[ "$(rewritten_api)" == "Maker UsesMac " ]] || fail "a body edit in a file a macro expansion uses rewrote: $(rewritten_api)"
same_as_clean "api files"

echo "OK"

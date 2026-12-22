#!/usr/bin/env bash
# End-to-end checks for `scalino lint` and `scalino migrate` (cli/Lint.scala), run against dist/
# (build/07 first): lint reports the compiler's -Wall warnings for main and test sources and exits
# with 1, @nowarn and `//> using lint.options "-Wconf:..."` silence warnings, a clean project exits
# with 0, --fix removes unused imports (also in a script) and reports what is left, the normal build
# is untouched by lint, GitHub annotations, --max-warnings/--warn-only/lint.maxWarnings, incremental
# lint (cached warnings, and a change in one file that leaves an import in another unused), setup-ide
# giving the editor the lint options, and migrate rewrites Scala 2 code (through
# -source:3.0-migration) and stops on what it can't rewrite. Needs network (munit).
#
# Usage: tests/lint/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0 NO_COLOR=1
unset GITHUB_ACTIONS
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [[ "$1" == *"$2"* ]] || fail "expected '$2' in: $1"; }
reject() { [[ "$1" != *"$2"* ]] || fail "did not expect '$2' in: $1"; }
# runs scalino, keeping its output in $out and its exit code in $code
sc() { set +e; out="$("$SCALINO" "$@" 2>&1)"; code=$?; set -e; }

# ---- lint -----------------------------------------------------------------------------------------
mkdir -p "$WORK/p/test" && cd "$WORK/p"
cat > project.scala <<'SCALA'
//> using test.dep org.scalameta::munit::1.0.4
SCALA
cat > Main.scala <<'SCALA'
import scala.collection.mutable.ListBuffer
import java.util.{UUID, Random}

object Main:
  private val unused = 42

  def compute(xs: List[Int]): Int =
    xs.map(_ * 2)
    xs.sum

  @annotation.nowarn("msg=unused private member")
  private val quiet = 1

  def greet(name: Option[String]) = s"hi $name"

  def main(args: Array[String]): Unit =
    println(compute(List(1, 2, 3)) + new Random(1).nextInt(1))
SCALA
cat > test/MainSuite.scala <<'SCALA'
import scala.concurrent.Future

class MainSuite extends munit.FunSuite:
  test("compute") { assertEquals(Main.compute(List(1, 2)), 3) }
SCALA

sc lint
[[ $code == 1 ]] || fail "lint with warnings: exit $code"
expect "$out" "./Main.scala:8:11"
expect "$out" "unused value of type List[Int]"
expect "$out" "./Main.scala:5:15"
expect "$out" "unused private member"
expect "$out" "interpolation uses toString"
expect "$out" "./test/MainSuite.scala:1:25"
reject "$out" "./Main.scala:12"   # @nowarn
expect "$out" "6 warnings in 2 files (3 can be fixed with \`scalino lint --fix\`)"
echo "ok: lint reports"

# lint compiles into its own directory: the next plain build is incremental, not a full one
"$SCALINO" compile . >/dev/null 2>&1
sc lint
sc compile -v .
reject "$out" "Compiling project"
echo "ok: build state untouched"

# GitHub Actions annotations, on stdout
set +e; ann="$(GITHUB_ACTIONS=true GITHUB_WORKSPACE="$WORK" "$SCALINO" lint 2>/dev/null)"; set -e
expect "$ann" "::warning file=p/Main.scala,line=5,col=15::unused private member"
echo "ok: annotations"

# how many warnings fail
sc lint --max-warnings 6
[[ $code == 0 ]] || fail "--max-warnings 6 with 6: exit $code"
expect "$out" "6 warnings in 2 files, 6 allowed"
sc lint --max-warnings=5
[[ $code == 1 ]] || fail "--max-warnings 5 with 6: exit $code"
expect "$out" "more than the 5 allowed"
sc lint --warn-only
[[ $code == 0 ]] || fail "--warn-only: exit $code"
expect "$out" "6 warnings in 2 files"
sc lint --max-warnings -1
[[ $code != 0 ]] || fail "--max-warnings -1: exit 0"
expect "$out" "expected a number of warnings"
cp project.scala project.scala.orig
echo '//> using lint.maxWarnings 10' >> project.scala
sc lint
[[ $code == 0 ]] || fail "lint.maxWarnings 10: exit $code: $out"
reject "$out" "Unsupported directive"
cp project.scala.orig project.scala
echo "ok: max warnings"

# setup-ide: the editor gets lint's options, the build doesn't
"$SCALINO" setup-ide . >/dev/null
grep -q '"-Wall"' .scalino-build/scalino-lsp.json || fail "setup-ide without -Wall: $(cat .scalino-build/scalino-lsp.json)"
sc compile -v .
reject "$out" "unused"
echo "ok: setup-ide"

cp Main.scala Main.scala.orig
sc lint --fix
[[ $code == 1 ]] || fail "lint --fix with warnings left: exit $code"
expect "$out" "Fixed 2 files:"
expect "$out" "./Main.scala  -2 +1"
expect "$out" "+ import java.util.Random"
expect "$out" "./test/MainSuite.scala  -1 +0"
expect "$out" "3 warnings in 1 file"
reject "$out" "[patched file"
[[ "$(head -1 Main.scala)" == "import java.util.Random" ]] || fail "imports not rewritten: $(head -2 Main.scala)"
grep -q 'scala.concurrent.Future' test/MainSuite.scala && fail "test import not removed"
echo "ok: lint --fix"

# incremental: nothing changed, the same warnings without compiling
sc lint
expect "$out" "3 warnings in 1 file"
reject "$out" "Compiling"
# a change in one file can leave an import in another unused: the other file is compiled again,
# and a file nothing changed for keeps its warnings
mkdir -p "$WORK/i" && cd "$WORK/i"
printf 'class Box(val v: Int)\nobject Exts:\n  extension (b: Box) def double: Int = b.v * 2\n' > Box.scala
printf 'import Exts.double\n\nobject B:\n  def main(args: Array[String]): Unit = println(Box(2).double + C.x)\n' > B.scala
printf 'import scala.util.Random\n\nobject C:\n  val x = 1\n' > C.scala
sc lint
expect "$out" "./C.scala:1:19"
expect "$out" "1 warning in 1 file"
touch "$WORK/marker"
printf 'class Box(val v: Int):\n  def double: Int = v * 2\nobject Exts:\n  extension (b: Box) def double: Int = b.v * 2\n' > Box.scala
sc lint
expect "$out" "./B.scala:1:13"
expect "$out" "./C.scala:1:19"
expect "$out" "3 warnings in 3 files"   # and Box's extension that is never selected
[[ -z "$(find .scalino-build/_scratch/lint-classes/C.tasty -newer "$WORK/marker")" ]] || fail "C was compiled again"
[[ -n "$(find .scalino-build/_scratch/lint-classes/B.tasty -newer "$WORK/marker")" ]] || fail "B was not compiled again"
# a full compile agrees
sc lint --no-incremental
expect "$out" "3 warnings in 3 files"
cd "$WORK/p"
echo "ok: incremental"

# lint.options: silence the rest, then there is nothing to report
cat >> project.scala <<'SCALA'
//> using lint.options "-Wconf:msg=unused value:s" "-Wconf:msg=unused private member:s"
//> using lint.options "-Wconf:msg=interpolation uses toString:s"
SCALA
sc lint
[[ $code == 0 ]] || fail "lint after silencing: exit $code: $out"
expect "$out" "No warnings in 3 files"
reject "$out" "Unsupported directive"
echo "ok: lint.options"

# a compile error fails lint and --fix leaves the file alone
printf 'import scala.util.Random\nobject Broken:\n  val x: Int = "a"\n' > Broken.scala
sc lint --fix
[[ $code == 1 ]] || fail "lint --fix on an error: exit $code"
expect "$out" "Required: Int"
grep -q 'import scala.util.Random' Broken.scala || fail "--fix rewrote a file that did not compile"
rm Broken.scala
echo "ok: errors"

# a script: rewrites go back to the .sc file
mkdir -p "$WORK/s" && cd "$WORK/s"
printf 'import scala.util.Random\nimport java.util.UUID\nval n = new Random(1).nextInt(10)\nprintln(n)\n' > hello.sc
sc lint --fix hello.sc
[[ $code == 0 ]] || fail "lint --fix on a script: exit $code: $out"
expect "$out" "./hello.sc  -1 +0"
[[ "$(cat hello.sc)" == $'import scala.util.Random\nval n = new Random(1).nextInt(10)\nprintln(n)' ]] || fail "script not rewritten: $(cat hello.sc)"
sc run hello.sc
expect "$out" "5"
echo "ok: scripts"

# ---- migrate --------------------------------------------------------------------------------------
mkdir -p "$WORK/m" && cd "$WORK/m"
cat > Old.scala <<'SCALA'
object Old {
  def f(x: List[_]): Int = x.size
  def proc() { println("hi") }
  implicit val ord: Ordering[Int] = Ordering.Int
  def sorted(l: List[Int])(implicit o: Ordering[Int]) = l.sorted(o)
  val s = sorted(List(2, 1))(ord)
  def h = for (i <- List(1)) yield i
  def main(args: Array[String]): Unit = { proc(); val z = 'sym; println(z) }
}
SCALA
sc migrate
[[ $code == 0 ]] || fail "migrate: exit $code: $out"
expect "$out" "Rewrote 1 file:"
grep -q 'def f(x: List\[?\])' Old.scala || fail "_ not rewritten: $(cat Old.scala)"
grep -q 'def proc(): Unit = {' Old.scala || fail "procedure syntax not rewritten"
grep -q 'sorted(List(2, 1))(using ord)' Old.scala || fail "explicit implicit argument not rewritten"
grep -q 'Symbol("sym")' Old.scala || fail "symbol literal not rewritten"
grep -q 'for (i <- List(1))' Old.scala || fail "for rewritten without --future"
sc migrate --future
[[ $code == 0 ]] || fail "migrate --future: exit $code: $out"
grep -q 'for i <- List(1) yield i' Old.scala || fail "--future did not rewrite the for"
grep -q '(using o: Ordering\[Int\])' Old.scala || fail "--future did not rewrite the implicit parameter"
sc run Old.scala
expect "$out" "hi"
echo "ok: migrate"

mkdir -p "$WORK/b" && cd "$WORK/b"
printf 'object Bad {\n  def proc() { println(1) }\n  val x: Int = "a"\n}\n' > Bad.scala
sc migrate
[[ $code == 1 ]] || fail "migrate of code that needs a hand: exit $code"
expect "$out" "Required: Int"
expect "$out" "need changing by hand"
grep -q 'def proc() {' Bad.scala || fail "migrate rewrote code that did not compile"
echo "ok: migrate stops on errors"

echo "OK: lint"

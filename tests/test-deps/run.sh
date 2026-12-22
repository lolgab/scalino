#!/usr/bin/env bash
# `scalino test` on Scala Native resolves the main and test dependencies in one resolution, so the
# test binary gets one version of a library both need. http4s wants scala-java-time 2.7.0 and
# cats-mtl 1.7.0, munit-cats-effect 2.6.0 and 1.6.0: resolved apart, both versions of each ended up
# on the test class path. Checks `test`, the editor's test project (setup-ide), the lockfile and an
# offline `test` from it. Libraries from Maven Central.
#
# Usage: tests/test-deps/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
export SCALINO_AUDIT=0  # no osv.dev check after `package`/`deps lock`
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0 NO_COLOR=1
fail() { echo "FAIL: $*" >&2; exit 1; }

mkdir -p "$WORK/app/test" && cd "$WORK/app"
cat > project.scala <<'SCALA'
//> using dep org.http4s::http4s-ember-server::1.0.0-M50
//> using test.dep org.typelevel::munit-cats-effect::2.2.1
SCALA
printf '@main def main() = println(java.time.LocalDate.of(2026, 12, 22))\n' > Main.scala
cat > test/DateSuite.scala <<'SCALA'
class DateSuite extends munit.CatsEffectSuite:
  test("a date")(cats.effect.IO(assertEquals(java.time.LocalDate.of(2026, 12, 22).getDayOfMonth, 22)))
SCALA

# the number of jars of `artifact` on a class path, one entry per line on stdin
count() { grep -c "/$1/" || true; }

echo "== test"
out="$("$SCALINO" test . 2>&1)" || { echo "$out" >&2; fail "test"; }
grep -q "1 passed, 0 failed" <<<"$out" || { echo "$out" >&2; fail "test: unexpected output"; }

echo "== the editor's test project"
"$SCALINO" setup-ide . >/dev/null 2>&1 || fail "setup-ide"
python3 - .scalino-build/scalino-lsp.json <<'PY' > test-cp.txt
import json, sys
d = json.load(open(sys.argv[1]))
projects = d if isinstance(d, list) else d.get("projects", d)
test = [p for p in projects if p["id"] == "test"][0]
print("\n".join(test["dependencyClasspath"]))
PY
for a in scala-java-time_native0.5_3 cats-mtl_native0.5_3; do
  n="$(count "$a" < test-cp.txt)"
  [[ "$n" == 1 ]] || { grep "/$a/" test-cp.txt >&2; fail "setup-ide: $n versions of $a in the test class path"; }
done

echo "== lock, then test --offline from it"
"$SCALINO" deps lock . >/dev/null 2>&1 || fail "lock"
python3 - <<'PY'
import json
sets = json.load(open("scalino.lock.json"))["sets"]
both = [s for s in sets.values() if "org.typelevel::munit-cats-effect::2.2.1" in s["deps"]]
assert len(both) == 1, list(sets)
assert "org.http4s::http4s-ember-server::1.0.0-M50" in both[0]["deps"], both[0]["deps"]
n = sum("/scala-java-time_native0.5_3/" in a["path"] for a in both[0]["artifacts"])
assert n == 1, n
PY
out="$("$SCALINO" test . --offline 2>&1)" || { echo "$out" >&2; fail "test --offline"; }
grep -q "1 passed, 0 failed" <<<"$out" || { echo "$out" >&2; fail "test --offline: unexpected output"; }
! grep -q "not covered by" <<<"$out" || { echo "$out" >&2; fail "test --offline: the lockfile does not cover the test set"; }

echo "OK: test-deps"

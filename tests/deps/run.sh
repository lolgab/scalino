#!/usr/bin/env bash
# `scalino deps tree` and `scalino deps why`: the graph a build resolves, evictions, `(*)`, --depth,
# --test, --duplicates, --json, Scala.js, `dependsOn` modules and --offline. The libraries come
# from Maven Central (POMs only).
#
# Usage: tests/deps/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export NO_COLOR=1
fail() { echo "FAIL: $*" >&2; exit 1; }
has() { grep -qF -- "$2" <<<"$1" || { echo "$1" >&2; fail "$3: no '$2'"; }; }
hasnt() { ! grep -qF -- "$2" <<<"$1" || { echo "$1" >&2; fail "$3: unexpected '$2'"; }; }

mkdir -p "$WORK/app/test" && cd "$WORK/app"
cat > project.scala <<'SCALA'
//> using dep org.typelevel::cats-effect::3.7.1
//> using dep io.circe::circe-generic::0.14.12
//> using dep org.typelevel::cats-core::2.12.0
//> using test.dep org.scalameta::munit::1.2.1
//> using test.dep org.typelevel::cats-kernel::2.12.0
SCALA
printf '@main def main() = ()\n' > Main.scala
printf 'class S extends munit.FunSuite\n' > test/S.scala

echo "== tree"
out="$("$SCALINO" deps tree 2>&1)" || { echo "$out" >&2; fail "tree"; }
has "$out" "Dependencies (Scala Native):" tree
has "$out" "org.typelevel::cats-effect::3.7.1" tree
has "$out" "├── org.typelevel::cats-effect-kernel::3.7.1" tree
has "$out" "org.typelevel::cats-core::2.12.0 -> 2.13.0" "tree: the eviction"
has "$out" "org.typelevel::cats-core::2.13.0 (*)" "tree: a repeated subtree"
hasnt "$out" "munit" "tree without --test"
hasnt "$out" "nativelib" "tree: the runtime scalino brings"
[[ "$("$SCALINO" deps 2>&1)" == "$out" ]] || fail "deps alone is deps tree"

echo "== --depth 1 and --test"
out="$("$SCALINO" deps tree --depth 1 --test 2>&1)" || { echo "$out" >&2; fail "depth"; }
expected="Dependencies (Scala Native):
org.typelevel::cats-effect::3.7.1
io.circe::circe-generic::0.14.12
org.typelevel::cats-core::2.12.0 -> 2.13.0

Test dependencies (Scala Native):
org.scalameta::munit::1.2.1
org.typelevel::cats-kernel::2.12.0"
[[ "$out" == "$expected" ]] || { echo "$out" >&2; fail "--depth 1 --test"; }

echo "== why"
out="$("$SCALINO" deps why cats-kernel 2>&1)" || { echo "$out" >&2; fail "why"; }
has "$out" "org.typelevel::cats-kernel::2.13.0" why
has "$out" "└── org.typelevel::cats-core::2.13.0 (dep, asks for 2.12.0)" why
has "$out" "io.circe::circe-generic::0.14.12 (dep)" why
has "$out" "Test dependencies (Scala Native):" "why: the test dependencies too"
has "$out" "org.typelevel::cats-kernel::2.12.0 (test.dep)" "why: in the test dependencies"
out="$("$SCALINO" deps why 'org.typelevel:cats-eff*-std' 2>&1)" || { echo "$out" >&2; fail "why with a glob"; }
[[ "$(head -1 <<<"$out")" == "org.typelevel::cats-effect-std::3.7.1" ]] || { echo "$out" >&2; fail "why with a glob"; }
if out="$("$SCALINO" deps why cats-kernal 2>&1)"; then fail "why: no match should fail"; fi
has "$out" "did you mean cats-kernel?" "why: no match"

echo "== --duplicates"
out="$("$SCALINO" deps tree --duplicates 2>&1)" || { echo "$out" >&2; fail "duplicates"; }
expected="org.typelevel::cats-kernel::2.12.0  test dependencies
org.typelevel::cats-kernel::2.13.0  dependencies"
[[ "$out" == "$expected" ]] || { echo "$out" >&2; fail "--duplicates"; }

echo "== --json"
"$SCALINO" deps tree --test --json > tree.json
python3 - <<'PY'
import json
d = json.load(open("tree.json"))
assert d["platform"] == "scala-native", d["platform"]
main, test = d["sets"]
assert [s["label"] for s in d["sets"]] == ["dependencies", "test dependencies"]
core = [r for r in main["roots"] if r["module"] == "org.typelevel:cats-core_native0.5_3"][0]
assert core == {"module": "org.typelevel:cats-core_native0.5_3", "requested": "2.12.0", "version": "2.13.0", "scope": "dep"}, core
arts = {a["module"]: a for a in main["artifacts"]}
assert arts["io.circe:circe-core_native0.5_3"]["dependencies"][-1]["module"] == "org.typelevel:cats-core_native0.5_3"
assert not any("nativelib" in m for m in arts)
assert [r["scope"] for r in test["roots"]] == ["test.dep", "test.dep"]
PY

echo "== Scala.js"
out="$("$SCALINO" deps tree --js --test --depth 2 2>&1)" || { echo "$out" >&2; fail "js"; }
has "$out" "Dependencies and test dependencies (Scala.js):" js
has "$out" "org.scalameta::munit::1.2.1 (test.dep)" "js: test roots are marked"
has "$out" "└── org.typelevel::cats-kernel::2.13.0" js
hasnt "$out" "scala3-library" "js: the library scalino brings"

echo "== dependsOn"
mkdir -p "$WORK/multi/core" && cd "$WORK/multi"
printf '//> using dep com.lihaoyi::upickle::4.1.0\npackage core\ndef greet = "hi"\n' > core/Core.scala
printf '//> using dependsOn core\n//> using dep com.lihaoyi::os-lib::0.11.4\n@main def m() = println(core.greet)\n' > Main.scala
out="$("$SCALINO" deps tree Main.scala --depth 1 2>&1)" || { echo "$out" >&2; fail "dependsOn"; }
has "$out" "com.lihaoyi::upickle::4.1.0 (from core)" dependsOn
has "$out" "com.lihaoyi::os-lib::0.11.4" dependsOn

echo "== --offline"
cd "$WORK/app"
out="$("$SCALINO" deps tree --offline --depth 1 2>&1)" || { echo "$out" >&2; fail "offline from the cache"; }
has "$out" "org.typelevel::cats-core::2.12.0 -> 2.13.0" offline
mkdir -p "$WORK/empty-cache"
if out="$(SCALINO_CACHE="$WORK/empty-cache" COURSIER_REPOSITORIES=central "$SCALINO" deps tree --offline 2>&1)"; then
  fail "offline with an empty cache should fail"
fi
has "$out" "offline: the POMs must already be in the cache" "offline, empty cache"

echo "OK: deps"

#!/usr/bin/env bash
# `scalino deps tree` and `scalino deps why`: the graph a build resolves, evictions, `(*)`, --depth,
# --test, --duplicates, --json, --charset, Scala.js, `dependsOn` modules, --offline, and the graph
# `scalino deps lock` records, read back from a cache that has only the lockfile's jars (as Nix
# builds one). Also: the other commands live under `deps`. Libraries from Maven Central.
#
# Usage: tests/deps/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
export SCALINO_AUDIT=0  # no osv.dev check after `package`/`deps lock`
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
# one resolution, as `scalino test` makes
expected="Dependencies and test dependencies (Scala Native):
org.typelevel::cats-effect::3.7.1
io.circe::circe-generic::0.14.12
org.typelevel::cats-core::2.12.0 -> 2.13.0
org.scalameta::munit::1.2.1 (test.dep)
org.typelevel::cats-kernel::2.12.0 -> 2.13.0 (test.dep)"
[[ "$out" == "$expected" ]] || { echo "$out" >&2; fail "--depth 1 --test"; }

echo "== why"
out="$("$SCALINO" deps why cats-kernel 2>&1)" || { echo "$out" >&2; fail "why"; }
has "$out" "org.typelevel::cats-kernel::2.13.0" why
has "$out" "└── org.typelevel::cats-core::2.13.0 (dep, asks for 2.12.0)" why
has "$out" "io.circe::circe-generic::0.14.12 (dep)" why
has "$out" "org.typelevel::cats-kernel::2.13.0 (test.dep, asks for 2.12.0)" "why: a test dependency"
out="$("$SCALINO" deps why 'org.typelevel:cats-eff*-std' 2>&1)" || { echo "$out" >&2; fail "why with a glob"; }
[[ "$(head -1 <<<"$out")" == "org.typelevel::cats-effect-std::3.7.1" ]] || { echo "$out" >&2; fail "why with a glob"; }
if out="$("$SCALINO" deps why cats-kernal 2>&1)"; then fail "why: no match should fail"; fi
has "$out" "did you mean cats-kernel?" "why: no match"

echo "== --duplicates"
out="$("$SCALINO" deps tree --duplicates 2>&1)" || { echo "$out" >&2; fail "duplicates: none, exit 0"; }
[[ "$out" == "no library comes in twice" ]] || { echo "$out" >&2; fail "--duplicates"; }
mkdir -p "$WORK/dup" && cd "$WORK/dup"
printf '//> using dep org.typelevel::cats-effect::3.7.1\n//> using compileOnly.dep org.typelevel::cats-core::2.12.0\n' > project.scala
printf '@main def main() = ()\n' > Main.scala
if out="$("$SCALINO" deps tree --duplicates 2>&1)"; then echo "$out" >&2; fail "duplicates found: exit 1"; fi
expected="org.typelevel::cats-core::2.12.0  compile-only dependencies
org.typelevel::cats-core::2.13.0  dependencies

org.typelevel::cats-kernel::2.12.0  compile-only dependencies
org.typelevel::cats-kernel::2.13.0  dependencies"
[[ "$out" == "$expected" ]] || { echo "$out" >&2; fail "--duplicates"; }
cd "$WORK/app"

echo "== --charset"
ascii="$(LANG=C LC_ALL= LC_CTYPE= "$SCALINO" deps tree --depth 3 2>&1)"
has "$ascii" "|-- org.typelevel::cats-effect-kernel::3.7.1" "ascii in the C locale"
has "$ascii" "|   |-- io.github.cquiroz::scala-java-time::2.6.0" "ascii in the C locale"
hasnt "$ascii" "├" "ascii in the C locale"
out="$(LANG=C LC_ALL= LC_CTYPE= "$SCALINO" deps tree --depth 3 --charset utf8 2>&1)"
has "$out" "├── org.typelevel::cats-effect-kernel::3.7.1" "--charset utf8"
out="$(LANG=en_US.UTF-8 "$SCALINO" deps tree --depth 3 --charset ascii 2>&1)"
[[ "$out" == "$ascii" ]] || { echo "$out" >&2; fail "--charset ascii"; }

echo "== --json"
"$SCALINO" deps tree --test --json > tree.json
python3 - <<'PY'
import json
d = json.load(open("tree.json"))
assert d["platform"] == "scala-native", d["platform"]
[main] = d["sets"]
assert main["label"] == "dependencies and test dependencies", main["label"]
core = [r for r in main["roots"] if r["module"] == "org.typelevel:cats-core_native0.5_3"][0]
assert core == {"module": "org.typelevel:cats-core_native0.5_3", "requested": "2.12.0", "version": "2.13.0", "scope": "dep"}, core
arts = {a["module"]: a for a in main["artifacts"]}
assert arts["io.circe:circe-core_native0.5_3"]["dependencies"][-1]["module"] == "org.typelevel:cats-core_native0.5_3"
assert not any("nativelib" in m for m in arts)
assert [r["scope"] for r in main["roots"]] == ["dep", "dep", "dep", "test.dep", "test.dep"]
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
has "$out" "offline: the POMs must be in the cache, or the set in scalino.lock.json" "offline, empty cache"

echo "== deps lock: the graph, from a cache with the lockfile's jars only"
# resolved, before there is a lockfile
online="$("$SCALINO" deps tree --test 2>&1)"
"$SCALINO" deps lock . >/dev/null 2>&1 || fail "deps lock"
cp scalino.lock.json first.lock.json
"$SCALINO" deps lock . >/dev/null 2>&1 || fail "deps lock, again"
cmp -s scalino.lock.json first.lock.json || { diff first.lock.json scalino.lock.json >&2; fail "deps lock is not deterministic"; }
rm first.lock.json
# mkScalinoCache: every artifact at its path, and nothing else (no POMs)
python3 - "$WORK/lock-cache" <<'PY'
import json, os, shutil, sys
d = json.load(open("scalino.lock.json"))
assert d["version"] == 2, d["version"]
root = os.environ.get("COURSIER_CACHE") or os.path.expanduser(
    "~/Library/Caches/Coursier/v1" if sys.platform == "darwin" else "~/.cache/coursier/v1")
for s in d["sets"].values():
    g = s["graph"]
    assert g["roots"] and g["dependencies"], s["deps"]
    assert list(g["dependencies"]) == sorted(g["dependencies"])
    for a in s["artifacts"]:
        dst = os.path.join(sys.argv[1], a["path"])
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copy(os.path.join(root, a["path"]), dst)
PY
[[ -z "$(find "$WORK/lock-cache" -name '*.pom')" ]] || fail "the lock-only cache has POMs"
out="$(SCALINO_CACHE="$WORK/lock-cache" "$SCALINO" deps tree --test --offline 2>&1)" || { echo "$out" >&2; fail "tree from the lockfile"; }
[[ "$out" == "$online" ]] || { diff <(echo "$online") <(echo "$out") >&2; fail "the lockfile's tree differs from the resolved one"; }
out="$(SCALINO_CACHE="$WORK/lock-cache" "$SCALINO" deps why cats-kernel --offline 2>&1)" || { echo "$out" >&2; fail "why from the lockfile"; }
has "$out" "└── org.typelevel::cats-core::2.13.0 (dep, asks for 2.12.0)" "why from the lockfile"
# a lockfile from a newer scalino
sed 's/"version": 2/"version": 3/' scalino.lock.json > newer.json && mv newer.json scalino.lock.json
if out="$("$SCALINO" deps tree 2>&1)"; then fail "a version 3 lockfile should fail"; fi
has "$out" "scalino.lock.json is version 3, from a newer scalino" "version 3 lockfile"
rm scalino.lock.json

echo "== the commands under deps"
if out="$("$SCALINO" add com.lihaoyi::upickle 2>&1)"; then fail "top-level add should be gone"; fi
has "$out" 'did you mean `scalino deps add`?' "top-level add"
"$SCALINO" deps add com.lihaoyi::upickle::4.1.0 >/dev/null 2>&1 || fail "deps add"
grep -q '//> using dep com.lihaoyi::upickle::4.1.0' project.scala || fail "deps add: no line"
"$SCALINO" deps remove upickle >/dev/null 2>&1 || fail "deps remove"
! grep -q upickle project.scala || fail "deps remove: line still there"
has "$("$SCALINO" deps add --help 2>&1)" "scalino deps add <dep>..." "deps add --help"
has "$("$SCALINO" help deps lock 2>&1)" "scalino deps lock <sources...>" "help deps lock"

echo "OK: deps"

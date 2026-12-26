#!/usr/bin/env bash
# `scalino deps audit` against a small offline OSV database (made-up advisories, so the test never
# asks osv.dev anything), and `scalino deps sbom` / `package --sbom`. Dependencies come from Maven
# Central.
#
# Usage: tests/audit/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0
# nothing in this test may reach osv.dev: an unreachable API makes any slip fail loudly
export SCALINO_OSV_API=http://127.0.0.1:9 SCALINO_OSV_DB="$WORK/no-default-db"
unset GITHUB_ACTIONS CI SCALINO_AUDIT
fail() { echo "FAIL: $*" >&2; exit 1; }
cd "$WORK"

# One advisory per way OSV says what is affected. All name the JVM artifact, as GitHub's do.
mkdir db
advisory() { # id summary severity-json affected-json
  cat > "db/$1.json" <<JSON
{"schema_version": "1.6.0", "id": "$1", "aliases": ["CVE-0000-${1##*-}"], "summary": "$2", $3
 "affected": [$4]}
JSON
}
pkg='"package": {"ecosystem": "Maven", "name": "com.lihaoyi:sourcecode_3"}'
advisory TEST-0001 "range, fixed in a milestone" '"database_specific": {"severity": "HIGH"},' \
  "{$pkg, \"ranges\": [{\"type\": \"ECOSYSTEM\", \"events\": [{\"introduced\": \"0\"}, {\"fixed\": \"0.4.3-M1\"}]}]}"
advisory TEST-0002 "last_affected, milestone" '"database_specific": {"severity": "LOW"},' \
  "{$pkg, \"ranges\": [{\"type\": \"ECOSYSTEM\", \"events\": [{\"introduced\": \"0.4.0-M1\"}, {\"last_affected\": \"0.4.2\"}]}]}"
advisory TEST-0003 "explicit versions, severity from CVSS" \
  '"severity": [{"type": "CVSS_V3", "score": "CVSS:3.1/AV:N/AC:L/PR:N/UI:N/S:U/C:H/I:H/A:H"}],' \
  "{$pkg, \"versions\": [\"0.4.1\", \"0.4.2\"]}"
advisory TEST-0004 "fixed before our version" '"database_specific": {"severity": "CRITICAL"},' \
  "{$pkg, \"ranges\": [{\"type\": \"ECOSYSTEM\", \"events\": [{\"introduced\": \"0\"}, {\"fixed\": \"0.4.2-RC1\"}]}]}"
advisory TEST-0005 "another library" '"database_specific": {"severity": "CRITICAL"},' \
  '{"package": {"ecosystem": "Maven", "name": "com.lihaoyi:upickle_3"}, "ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "0"}]}]}'

# a second database: an advisory without a severity, and one for a library only a test
# dependency pulls in
mkdir db2
cat > db2/TEST-0006.json <<'JSON'
{"schema_version": "1.6.0", "id": "TEST-0006", "summary": "no severity given",
 "affected": [{"package": {"ecosystem": "Maven", "name": "com.lihaoyi:sourcecode_3"}, "versions": ["0.4.2"]}]}
JSON
cat > db2/TEST-0007.json <<'JSON'
{"schema_version": "1.6.0", "id": "TEST-0007", "summary": "transitive", "database_specific": {"severity": "HIGH"},
 "affected": [{"package": {"ecosystem": "Maven", "name": "org.scalameta:munit-diff_3"}, "ranges": [{"type": "ECOSYSTEM", "events": [{"introduced": "0"}]}]}]}
JSON

mkdir proj && cd proj
cat > Main.scala <<'SCALA'
//> using dep com.lihaoyi::sourcecode::0.4.2
//> using test.dep org.scalameta::munit::1.2.1

object Main:
  def main(args: Array[String]): Unit = println(sourcecode.Name())
SCALA

echo "== the Scala Native artifact matches advisories naming the JVM one"
set +e; "$SCALINO" deps audit --db ../db > out 2> err; code=$?; set -e
[[ $code == 1 ]] || { cat out err >&2; fail "vulnerable: exit $code, expected 1"; }
grep -q 'com.lihaoyi::sourcecode::0.4.2' out || { cat out >&2; fail "the dependency is not named"; }
for id in TEST-0001 TEST-0002 TEST-0003; do grep -q "$id" out || { cat out >&2; fail "$id not reported"; }; done
for id in TEST-0004 TEST-0005; do ! grep -q "$id" out || { cat out >&2; fail "$id reported, it does not apply"; }; done
grep -q 'CRITICAL TEST-0003' out || { cat out >&2; fail "TEST-0003: CVSS 9.8 is critical"; }
grep -q 'fixed in 0.4.3-M1' out || { cat out >&2; fail "no fixed version for TEST-0001"; }
grep -q '^3 vulnerabilities in 1 of' out || { cat out >&2; fail "summary line"; }

echo "== --severity and --ignore"
set +e; "$SCALINO" deps audit --db ../db --severity critical --ignore TEST-0003 > out 2> err; code=$?; set -e
[[ $code == 0 ]] || { cat out err >&2; fail "nothing critical left: exit $code"; }
grep -q 'ignored TEST-0003' out || { cat out >&2; fail "the ignored advisory is not listed"; }
grep -q '2 below --severity critical' out || { cat out >&2; fail "the ones below the threshold are not counted"; }

echo "== //> using audit.ignore, by CVE id, with a reason; a stale one is reported"
cat > ignore.scala <<'SCALA'
//> using audit.ignore "CVE-0000-0001: only in the build tool, never at run time"
//> using audit.ignore "CVE-0000-0002" "CVE-0000-0003"
//> using audit.ignore "GHSA-gone-gone-gone"
SCALA
set +e; "$SCALINO" deps audit --db ../db > out 2> err; code=$?; set -e
[[ $code == 0 ]] || { cat out err >&2; fail "all ignored: exit $code"; }
grep -q 'ignored TEST-0001 in com.lihaoyi::sourcecode::0.4.2: only in the build tool' out || { cat out >&2; fail "reason"; }
grep -q 'GHSA-gone-gone-gone is ignored but no dependency has it' err || { cat err >&2; fail "stale ignore"; }
rm ignore.scala

echo "== --format json"
set +e; "$SCALINO" deps audit --db ../db --format json > out.json 2> err; code=$?; set -e
[[ $code == 1 ]] || { cat out.json err >&2; fail "json: exit $code"; }
python3 - <<'PY' || fail "json shape"
import json
d = json.load(open("out.json"))
assert d["database"] == "offline" and d["platform"] == "scala-native", d
ids = sorted(v["id"] for v in d["vulnerabilities"])
assert ids == ["TEST-0001", "TEST-0002", "TEST-0003"], ids
v = next(v for v in d["vulnerabilities"] if v["id"] == "TEST-0001")
assert v["dependency"].startswith("com.lihaoyi:sourcecode_native") and v["direct"] is True, v
assert v["advisory_package"] == "com.lihaoyi:sourcecode_3" and v["fixed"] == ["0.4.3-M1"], v
assert v["severity"] == "high" and v["aliases"] == ["CVE-0000-0001"], v
PY

echo "== GitHub annotations"
set +e; GITHUB_ACTIONS=true "$SCALINO" deps audit --db ../db --severity high > out 2> err; set -e
grep -q '^::error title=TEST-0001 (high)::com.lihaoyi:sourcecode_native' out || { cat out >&2; fail "error annotation"; }
grep -q '^::warning title=TEST-0002 (low)::' out || { cat out >&2; fail "warning annotation below the threshold"; }

echo "== --test adds the test dependencies"
n_main="$("$SCALINO" deps audit --db ../db --format json 2> /dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin)["dependencies"])' || true)"
n_test="$("$SCALINO" deps audit --db ../db --test --format json 2> /dev/null | python3 -c 'import json,sys; print(json.load(sys.stdin)["dependencies"])' || true)"
[[ -n "$n_main" && -n "$n_test" && "$n_test" -gt "$n_main" ]] || fail "--test: $n_main vs $n_test dependencies"

echo "== an advisory without a severity counts as medium"
set +e; "$SCALINO" deps audit --db ../db2 --severity high > out 2> err; code=$?; set -e
[[ $code == 0 ]] || { cat out err >&2; fail "no severity, --severity high: exit $code"; }
grep -q 'no severity given: counted as medium' out || { cat out >&2; fail "not said that it counts as medium"; }
grep -q '1 with no severity, counted as medium' out || { cat out >&2; fail "summary"; }
set +e; "$SCALINO" deps audit --db ../db2 --severity medium > out 2> err; code=$?; set -e
[[ $code == 1 ]] || { cat out err >&2; fail "no severity, --severity medium: exit $code"; }

echo "== no database: exit 2, not 1"
set +e; "$SCALINO" deps audit --offline > out 2> err; code=$?; set -e
[[ $code == 2 ]] || { cat out err >&2; fail "missing database: exit $code"; }
grep -q 'update-db' err || { cat err >&2; fail "missing database: no hint"; }

echo "== a fixed version clears it"
sed -i.bak 's/sourcecode::0.4.2/sourcecode::0.4.4/' Main.scala
"$SCALINO" deps audit --db ../db > out 2> err || { cat out err >&2; fail "0.4.4 should be clean"; }
grep -q '^No known vulnerabilities' out || { cat out >&2; fail "clean summary"; }
mv Main.scala.bak Main.scala

echo "== deps lock and package warn, never fail, and can be told not to"
SCALINO_OSV_DB=../db2 "$SCALINO" deps lock > out 2> err || { cat out err >&2; fail "deps lock"; }
grep -q 'warning: 1 known vulnerability in the dependencies (1 with no severity, counted as medium)' err || { cat err >&2; fail "deps lock: no warning"; }
grep -q 'com.lihaoyi::sourcecode::0.4.2: TEST-0006 (no severity)$' err || { cat err >&2; fail "deps lock: what"; }
SCALINO_OSV_DB=../db2 "$SCALINO" deps lock --no-audit > out 2> err || fail "deps lock --no-audit"
! grep -q 'vulnerab' err || { cat err >&2; fail "--no-audit still checks"; }
SCALINO_OSV_DB=../db2 CI=true "$SCALINO" deps lock > out 2> err || fail "deps lock on CI"
! grep -q 'vulnerab' err || { cat err >&2; fail "checks on CI"; }
SCALINO_OSV_DB=../db2 CI=true SCALINO_AUDIT=1 "$SCALINO" deps lock > out 2> err || fail "deps lock on CI, SCALINO_AUDIT=1"
grep -q 'known vulnerability' err || { cat err >&2; fail "SCALINO_AUDIT=1 on CI does not check"; }
echo '//> using audit.warn false' > nowarn.scala
SCALINO_OSV_DB=../db2 "$SCALINO" deps lock > out 2> err || fail "deps lock, audit.warn false"
! grep -q 'vulnerab' err || { cat err >&2; fail "audit.warn false still checks"; }
rm nowarn.scala
# no database here, and osv.dev is the dead port: a one-line note, exit 0
"$SCALINO" deps lock > out 2> err || { cat out err >&2; fail "deps lock without a way to check"; }
[[ "$(grep -c 'Not checked for known vulnerabilities' err)" == 1 ]] || { cat err >&2; fail "no one-line note"; }

echo "== the lockfile's graph gives the path, with an empty cache and --offline"
set +e; SCALINO_CACHE="$WORK/empty-cache" "$SCALINO" deps audit --db ../db2 --test --offline > out 2> err; code=$?; set -e
[[ $code == 1 ]] || { cat out err >&2; fail "from the lockfile: exit $code"; }
grep -q 'org.scalameta::munit-diff::1.2.1  (via org.scalameta::munit::1.2.1)' out || { cat out err >&2; fail "no path from the lockfile's graph"; }

echo "== deps sbom and package --sbom: CycloneDX 1.5 with purls, hashes and the dependency graph"
"$SCALINO" deps sbom -o bom.json 2> err || { cat err >&2; fail "deps sbom"; }
"$SCALINO" package --sbom . -o bin/app > log 2>&1 || { tail -20 log >&2; fail "package --sbom"; }
grep -q 'Not checked for known vulnerabilities' log || { tail -20 log >&2; fail "package: no note"; }
[[ "$(./bin/app)" == "main" ]] || fail "the packaged binary"
for f in bom.json bin/app.cdx.json; do
  python3 - "$f" <<'PY' || fail "$f"
import json, re, sys
d = json.load(open(sys.argv[1]))
assert d["bomFormat"] == "CycloneDX" and d["specVersion"] == "1.5" and d["version"] == 1, d
assert re.fullmatch(r"urn:uuid:[0-9a-f-]{36}", d["serialNumber"]), d["serialNumber"]
assert re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ", d["metadata"]["timestamp"])
cs = {c["purl"]: c for c in d["components"]}
src = next(c for p, c in cs.items() if p.startswith("pkg:maven/com.lihaoyi/sourcecode_native"))
assert src["version"] == "0.4.2" and src["scope"] == "required", src
assert re.fullmatch(r"[0-9a-f]{64}", src["hashes"][0]["content"]), src
assert any(p.startswith("pkg:maven/org.scala-native/nativelib_native") for p in cs), "no runtime"
assert not any("munit" in p for p in cs), "test dependencies are not in the binary"
refs = set(cs) | {"project"}
for dep in d["dependencies"]:
    assert dep["ref"] in refs and all(x in refs for x in dep["dependsOn"]), dep
root = next(x for x in d["dependencies"] if x["ref"] == "project")
assert src["purl"] in root["dependsOn"], root
PY
done

echo "OK: audit"

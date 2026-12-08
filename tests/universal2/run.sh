#!/usr/bin/env bash
# universal2-apple-darwin: builds tests/targets/Stress.scala, tests/cross/Zip.scala and tests/cosmo/Net.scala as one
# Mach-O each holding an x86_64 and an arm64 program, checks the fat header, then (on a Mac) runs them and runs
# `scalino run` and `scalino test` with the same target. Any machine builds them (the two darwin sysroots, lld off a
# Mac): ci.yml builds them on Linux and Windows and runs the Linux-built files on an arm64 and an Intel Mac, which
# between them run both halves natively.
#
# Usage: tests/universal2/run.sh [path/to/scalino] [out dir]     RUN=0: build only
#        tests/universal2/run.sh --run [out dir]                 run binaries built earlier
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

mains=(stress zipRoundTrip net)
triple=universal2-apple-darwin
scalino=""
if [[ "${1:-}" == --run ]]; then
  out="${2:-universal2-out}"
else
  scalino="$(cd "$(dirname "${1:-dist/scalino}")" && pwd)/$(basename "${1:-dist/scalino}")"
  out="${2:-universal2-out}"
  rm -rf "$out"
  mkdir -p "$out"
  "$scalino" package tests/targets/Stress.scala tests/cross/Zip.scala tests/cosmo/Net.scala \
    --main-class "$(IFS=,; echo "${mains[*]}")" --native-target-triple "$triple" -o "$out"
  for b in "${mains[@]}"; do
    # fat_header: magic 0xcafebabe, then the number of architectures, both big-endian
    header="$(head -c 8 "$out/$b" | od -An -tx1 | tr -d ' \n')"
    [[ "$header" == cafebabe00000002 ]] || { echo "$out/$b is not a universal binary of two architectures ($header)"; exit 1; }
  done
  [[ "${RUN:-1}" == 0 ]] && { echo "OK: built ${mains[*]} in $out"; exit 0; }
fi

[[ "$(uname -s)" == Darwin ]] || { echo "universal binaries run on macOS only"; exit 1; }
expect() { # <name> <output> <expected substring>
  echo "$2" | tail -2
  [[ "$2" == *"$3"* ]] || { echo "FAILED: $1 printed no '$3'"; exit 1; }
}
for b in "${mains[@]}"; do
  # CI artifacts lose the exec bit
  chmod +x "$out/$b"
  output="$("$out/$b" 2>&1)" || { echo "$output"; echo "FAILED: $b"; exit 1; }
  case "$b" in
    stress) expect "$b" "$output" "stress ok" ;;
    zipRoundTrip) expect "$b" "$output" "zip ok" ;;
    net) expect "$b" "$output" "net ok" ;;
  esac
done
# the half that is not this Mac's own: through Rosetta on Apple silicon, where it's installed
if [[ "$(uname -m)" == arm64 ]] && arch -x86_64 /usr/bin/true 2>/dev/null; then
  output="$(arch -x86_64 "$out/stress" 2>&1)" || { echo "$output"; echo "FAILED: stress under Rosetta"; exit 1; }
  expect "stress (x86_64)" "$output" "arch=x86_64"
fi

if [[ -n "$scalino" ]]; then
  output="$("$scalino" run tests/cosmo/Net.scala --native-target-triple "$triple" 2>&1)" || { echo "$output"; echo "FAILED: scalino run"; exit 1; }
  expect "scalino run" "$output" "net ok"
  output="$(cd tests/universal2/suite && "$scalino" test . --native-target-triple "$triple" 2>&1)" || { echo "$output"; echo "FAILED: scalino test"; exit 1; }
  expect "scalino test" "$output" "1 passed, 0 failed"
fi
echo "OK: the universal binaries run on $(uname -sm)"

#!/usr/bin/env bash
# Cosmopolitan libc (`--native-target-triple cosmo`): builds tests/targets/Stress.scala, tests/cross/Zip.scala and
# tests/cosmo/Net.scala as one Actually Portable Executable each (x86_64 + aarch64, for Linux, macOS, Windows and
# the BSDs), then runs them on this machine, and runs `scalino run` and `scalino test` with the same target. ci.yml
# builds the three files once and runs them on every OS, and also runs this whole script on each OS it has a
# scalino for.
#
# Usage: tests/cosmo/run.sh [path/to/scalino] [out dir]     RUN=0: build only
#        tests/cosmo/run.sh --run [out dir]                 run binaries built earlier
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

mains=(stress zipRoundTrip net)
scalino=""
if [[ "${1:-}" == --run ]]; then
  out="${2:-cosmo-out}"
else
  scalino="$(cd "$(dirname "${1:-dist/scalino}")" && pwd)/$(basename "${1:-dist/scalino}")"
  out="${2:-cosmo-out}"
  rm -rf "$out"
  mkdir -p "$out"
  "$scalino" package tests/targets/Stress.scala tests/cross/Zip.scala tests/cosmo/Net.scala \
    --main-class "$(IFS=,; echo "${mains[*]}")" --native-target-triple cosmo -o "$out"
  for b in "${mains[@]}"; do
    # An APE starts as a shell script that is also a Windows PE ("MZqFpD")
    [[ "$(head -c 6 "$out/$b")" == "MZqFpD" ]] || { echo "$out/$b is not an APE"; exit 1; }
  done
  [[ "${RUN:-1}" == 0 ]] && { echo "OK: built ${mains[*]} in $out"; exit 0; }
fi

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) windows=1 ;;
  *) windows=0 ;;
esac
run() { # <binary>: its output
  if [[ $windows == 1 ]]; then
    # Windows runs a PE by its extension
    cp "$out/$1" "$out/$1.com"
    "$out/$1.com"
  else
    # The APE finds itself with `command -v "$0"`, which macOS's sh answers only for an executable file, and CI
    # artifacts lose the exec bit
    chmod +x "$out/$1"
    # through sh: an APE is a shell script first (binfmt_misc may hand it to Wine otherwise, see cosmocc's README)
    sh "$out/$1"
  fi
}
expect() { # <name> <output> <expected substring>
  echo "$2" | tail -3
  [[ "$2" == *"$3"* ]] || { echo "FAILED: $1 printed no '$3'"; exit 1; }
}
for b in "${mains[@]}"; do
  output="$(run "$b" 2>&1)" || { echo "$output"; echo "FAILED: $b"; exit 1; }
  case "$b" in
    stress) expect "$b" "$output" "stress ok" ;;
    zipRoundTrip) expect "$b" "$output" "zip ok" ;;
    net) expect "$b" "$output" "net ok" ;;
  esac
done

if [[ -n "$scalino" ]]; then
  # `run` and `test` build for the target like `package` does, then run the result here
  output="$("$scalino" run tests/cosmo/Net.scala --native-target-triple cosmo 2>&1)" || { echo "$output"; echo "FAILED: scalino run"; exit 1; }
  expect "scalino run" "$output" "net ok"
  output="$(cd tests/cosmo/suite && "$scalino" test . --native-target-triple cosmo 2>&1)" || { echo "$output"; echo "FAILED: scalino test"; exit 1; }
  expect "scalino test" "$output" "1 passed, 0 failed"
fi
echo "OK: the Cosmopolitan binaries run on $(uname -sm)"

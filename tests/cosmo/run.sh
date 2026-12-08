#!/usr/bin/env bash
# Cosmopolitan libc (`--native-target-triple cosmo`): builds tests/targets/Stress.scala and tests/cross/Zip.scala as
# one Actually Portable Executable each (x86_64 + aarch64, for Linux, macOS, Windows and the BSDs), then runs them on
# this machine. The same two files are meant to run everywhere: ci.yml builds them once and runs them on every OS.
#
# Usage: tests/cosmo/run.sh [path/to/scalino] [out dir]     RUN=0: build only
#        tests/cosmo/run.sh --run [out dir]                 run binaries built earlier
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

if [[ "${1:-}" == --run ]]; then
  out="${2:-cosmo-out}"
else
  scalino="$(cd "$(dirname "${1:-dist/scalino}")" && pwd)/$(basename "${1:-dist/scalino}")"
  out="${2:-cosmo-out}"
  rm -rf "$out"
  mkdir -p "$out"
  "$scalino" package tests/targets/Stress.scala tests/cross/Zip.scala --main-class stress,zipRoundTrip \
    --native-target-triple cosmo -o "$out"
  for b in stress zipRoundTrip; do
    # An APE starts as a shell script that is also a Windows PE ("MZqFpD")
    [[ "$(head -c 6 "$out/$b")" == "MZqFpD" ]] || { echo "$out/$b is not an APE"; exit 1; }
  done
  [[ "${RUN:-1}" == 0 ]] && { echo "OK: built $out/stress and $out/zipRoundTrip"; exit 0; }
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
stress="$(run stress 2>&1)" || { echo "$stress"; echo "FAILED: stress"; exit 1; }
echo "$stress" | tail -3
zip="$(run zipRoundTrip 2>&1)" || { echo "$zip"; echo "FAILED: zipRoundTrip"; exit 1; }
echo "$zip" | tail -3
[[ "$stress" == *"stress ok"* && "$zip" == *"zip ok"* ]] || { echo "unexpected output"; exit 1; }
echo "OK: the Cosmopolitan binaries run on $(uname -sm)"

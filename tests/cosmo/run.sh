#!/usr/bin/env bash
# Cosmopolitan libc (`--native-target-triple cosmo`): builds tests/targets/Stress.scala, tests/cross/Zip.scala and
# tests/cosmo/Net.scala as one Actually Portable Executable each (x86_64 + aarch64, for Linux, macOS, Windows and
# the BSDs), and Stress.scala once more with --native-mode release-fast (stress-release-fast: the GC's safepoints are
# traps there, page faults whose signal differs per OS). Then it runs them on this machine, and runs `scalino run`
# and `scalino test` with the same target. ci.yml builds the APEs once and runs them on every OS, and also runs this
# whole script on each OS it has a scalino for.
#
# Usage: tests/cosmo/run.sh [path/to/scalino] [out dir]     RUN=0: build only
#        tests/cosmo/run.sh --run [out dir]                 run binaries built earlier
# ROSETTA=1 (Apple silicon): run the x86_64 halves under Rosetta 2 instead of the arm64 ones. TIMEOUT: seconds per binary
# STRESS_RUNS: how many times to run stress-release-fast (default 1); whether a safepoint trap races is a matter of timing
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

mains=(stress zipRoundTrip net runtime)
apes=("${mains[@]}" stress-release-fast)
scalino=""
if [[ "${1:-}" == --run ]]; then
  out="${2:-cosmo-out}"
else
  scalino="$(cd "$(dirname "${1:-dist/scalino}")" && pwd)/$(basename "${1:-dist/scalino}")"
  out="${2:-cosmo-out}"
  rm -rf "$out"
  mkdir -p "$out"
  "$scalino" package tests/targets/Stress.scala tests/cross/Zip.scala tests/cosmo/Net.scala tests/cosmo/Runtime.scala \
    --main-class "$(IFS=,; echo "${mains[*]}")" --native-target-triple cosmo -o "$out"
  "$scalino" package tests/targets/Stress.scala --main-class stress --native-target-triple cosmo \
    --native-mode release-fast -o "$out/stress-release-fast"
  for b in "${apes[@]}"; do
    # An APE starts as a shell script that is also a Windows PE ("MZqFpD")
    [[ "$(head -c 6 "$out/$b")" == "MZqFpD" ]] || { echo "$out/$b is not an APE"; exit 1; }
  done
  [[ "${RUN:-1}" == 0 ]] && { echo "OK: built ${apes[*]} in $out"; exit 0; }
fi

case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*) windows=1 ;;
  *) windows=0 ;;
esac
limit() { # <seconds> <command...>: fail a hang instead of stalling the job
  "${@:2}" & local pid=$!
  # no output from the watchdog: its sleep would hold the caller's $(...) open
  ( sleep "$1"; kill -9 $pid ) >/dev/null 2>&1 &
  local watchdog=$!
  local rc=0
  wait $pid || rc=$?
  kill $watchdog 2>/dev/null || true
  [[ $rc != 137 ]] || echo "killed after $1 s" >&2
  return $rc
}
run() { # <binary>: its output
  if [[ "${ROSETTA:-0}" == 1 ]]; then
    chmod +x "$out/$1"
    # a fresh TMPDIR: the APE caches its loader in $TMPDIR/.ape-*, and an arm64 one from an earlier run would be used
    TMPDIR="$(mktemp -d)" limit "${TIMEOUT:-600}" arch -x86_64 /bin/sh "$out/$1"
  elif [[ $windows == 1 ]]; then
    # Windows runs a PE by its extension
    cp "$out/$1" "$out/$1.com"
    limit "${TIMEOUT:-600}" "$out/$1.com"
  else
    # The APE finds itself with `command -v "$0"`, which macOS's sh answers only for an executable file, and CI
    # artifacts lose the exec bit
    chmod +x "$out/$1"
    # through sh: an APE is a shell script first (binfmt_misc may hand it to Wine otherwise, see cosmocc's README)
    limit "${TIMEOUT:-600}" sh "$out/$1"
  fi
}
expect() { # <name> <output> <expected substring>
  echo "$2" | tail -3
  [[ "$2" == *"$3"* ]] || { echo "FAILED: $1 printed no '$3'"; exit 1; }
}
for b in "${apes[@]}"; do
  runs=1
  [[ "$b" == stress-release-fast ]] && runs="${STRESS_RUNS:-1}"
  for ((i = 1; i <= runs; i++)); do
    (( runs == 1 )) || echo "$b: run $i of $runs"
    output="$(run "$b" 2>&1)" || { echo "$output"; echo "FAILED: $b"; exit 1; }
    case "$b" in
      stress|stress-release-fast) expect "$b" "$output" "stress ok" ;;
      zipRoundTrip) expect "$b" "$output" "zip ok" ;;
      net) expect "$b" "$output" "net ok" ;;
      runtime) expect "$b" "$output" "runtime ok" ;;
    esac
  done
done

if [[ -n "$scalino" && "${ROSETTA:-0}" != 1 ]]; then
  # `run` and `test` build for the target like `package` does, then run the result here
  output="$("$scalino" run tests/cosmo/Net.scala --native-target-triple cosmo 2>&1)" || { echo "$output"; echo "FAILED: scalino run"; exit 1; }
  expect "scalino run" "$output" "net ok"
  output="$(cd tests/cosmo/suite && "$scalino" test . --native-target-triple cosmo 2>&1)" || { echo "$output"; echo "FAILED: scalino test"; exit 1; }
  expect "scalino test" "$output" "1 passed, 0 failed"
fi
echo "OK: the Cosmopolitan binaries run on $(uname -sm)$([[ "${ROSETTA:-0}" == 1 ]] && echo " (x86_64 under Rosetta 2)")"

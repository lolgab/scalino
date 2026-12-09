#!/usr/bin/env bash
# The flake's mkScalinoApp with the scalino in dist/: builds tests/nix/app for cosmo and for
# universal2-apple-darwin as a user's flake would, then runs what this machine can run. The sysroots
# come from the release's scalino and the hashes in sysroot-sources.json, the app's build from dist/,
# so this checks what the next release's Nix users get (v0.0.39 shipped a stripped, broken APE).
#
# Usage: tests/nix/run.sh [path/to/dist]
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."

dist="$(cd "${1:-dist}" && pwd)"
nix=(nix --extra-experimental-features "nix-command flakes")
build() { # <attr>: prints the output path
  "${nix[@]}" build --impure --no-link --print-out-paths -L -f tests/nix/apps.nix \
    --argstr repo "$PWD" --argstr dist "$dist" "$1"
}
expect() { # <name> <output>
  echo "$2"
  [[ "$2" == *"nix app ok"* ]] || { echo "FAILED: $1 printed no 'nix app ok'"; exit 1; }
}

cosmo="$(build cosmo)/bin/hello"
[[ "$(head -c 6 "$cosmo")" == MZqFpD ]] || { echo "$cosmo is not an APE"; exit 1; }
expect cosmo "$(sh "$cosmo" 2>&1)"

mac="$(build universal2)/bin/hello"
header="$(head -c 8 "$mac" | od -An -tx1 | tr -d ' \n')"
[[ "$header" == cafebabe00000002 ]] || { echo "$mac is not a universal binary of two architectures ($header)"; exit 1; }
if [[ "$(uname -s)" == Darwin ]]; then
  expect universal2 "$("$mac" 2>&1)"
  if [[ "$(uname -m)" == arm64 ]] && arch -x86_64 /usr/bin/true 2>/dev/null; then
    expect "universal2 (x86_64)" "$(arch -x86_64 "$mac" 2>&1)"
  fi
fi
echo "OK: mkScalinoApp builds cosmo and universal2-apple-darwin on $(uname -sm)"

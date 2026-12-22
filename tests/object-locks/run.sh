#!/usr/bin/env bash
# Object monitors (synchronized, wait/notify) in every lock state: fast locks
# with recursion past the 8-entry lock stack, nesting, contention that inflates,
# wait/notify, exceptions unwinding, static objects (classes, string literals),
# thousands of inflated monitors becoming garbage (MonitorTable rebuilds),
# virtual threads. Lightweight locking (LockStack, MonitorTable) in the 4-byte
# header; with evacuation too, since inflated objects must not move.
#
# Usage: tests/object-locks/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
export SCALINO_AUDIT=0  # no osv.dev check after `package`/`deps lock`
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }

cp "$ROOT/tests/object-locks/Locks.scala" "$WORK/"
cd "$WORK"
for opts in "--native-mode debug" "--native-mode release-fast"; do
  # shellcheck disable=SC2086 # $opts is several words
  "$SCALINO" package Locks.scala -o locks -q $opts >/dev/null 2>&1 || fail "package $opts"
  for env in "" "SCALANATIVE_EVAC_ENABLE=1 GC_INITIAL_HEAP_SIZE=4M"; do
    echo "== $opts ${env:-(no evac)}"
    out="$(env $env ./locks 2>&1)" || fail "$opts $env exited non-zero:
$out"
    echo "$out" | grep -E "bench|virtual" || true
    [[ "$out" == *"ALL OK"* ]] || fail "$opts $env:
$out"
  done
done

# A lock kept in a map and held across a jar extraction, with evacuation (HeldLock.scala): the
# linkdriver's IO.unzip threw IllegalMonitorStateException when the lock moved while held.
LIB="$(dirname "$SCALINO")/lib"
cp "$ROOT/tests/object-locks/HeldLock.scala" "$WORK/"
echo "== lock held across an extraction, evacuating"
"$SCALINO" package HeldLock.scala -o held-lock -q >/dev/null 2>&1 || fail "package HeldLock"
out="$(SCALANATIVE_EVAC_ENABLE=1 ./held-lock "$WORK/extracted" "$LIB/nativelib_native0.5_3.jar" "$LIB/javalib-tasty.jar" 2>&1)" \
  || fail "HeldLock exited non-zero:
$out"
[[ "$out" == *"ALL OK"* ]] || fail "HeldLock:
$out"

# The generational collector: a lock inflated on an object that is already old, then minor
# collections, then the lock again (OldMonitor.scala). A monitor once referenced only from the header
# of the object was freed by minor collections (the Windows toolchain died in its first link).
# GC_VERIFY_REMSET makes the collector check
# every reference of an old object after each minor collection, lock words included.
cp "$ROOT/tests/object-locks/OldMonitor.scala" "$WORK/"
for opts in "--native-mode debug" "--native-mode release-fast"; do
  echo "== old object's monitor, generational, $opts"
  # shellcheck disable=SC2086
  SCALANATIVE_GC_GENERATIONAL=1 "$SCALINO" package OldMonitor.scala -o oldmonitor -q $opts >/dev/null 2>&1 || fail "package OldMonitor $opts"
  for i in 1 2 3; do
    out="$(SCALANATIVE_GC_GENERATIONAL=1 GC_VERIFY_REMSET=1 ./oldmonitor 2>&1)" || fail "OldMonitor $opts exited non-zero:
$out"
    [[ "$out" == *"ALL OK"* ]] || fail "OldMonitor $opts:
$out"
  done
done
echo "PASS"

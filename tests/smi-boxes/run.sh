#!/usr/bin/env bash
# Boxed Boolean/Byte/Short/Char/Int/Float are tagged immediates (nir.Type.Smi: tag in bit 63,
# discriminant in bits 58-62), not heap objects. Object#getClass and the monitor check read that
# tag in the runtime (nativelib's Object.scala and runtime/package.scala); both tested bit 0, an
# earlier layout, so getClass on a boxed Char dereferenced the word and crashed with SIGSEGV (seen
# as scalino-dotc crashing on neotype's `comptime('b'.toUpper)`). Debug and release-fast.
#
# Usage: tests/smi-boxes/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0
fail() { echo "FAIL: $*" >&2; exit 1; }
cd "$WORK"

cat > Boxes.scala <<'SCALA'
@main def main() =
  // through `Any`, so each one is boxed: the tagged-immediate path, not a primitive
  val boxes: List[Any] = List(true, 1.toByte, 2.toShort, 'b', 42, 1.5f, -7, 'Z'.toUpper)
  println(boxes.map(_.getClass.getName).mkString(" "))
  val lock: AnyRef = Char.box('x')
  val monitor =
    try { lock.synchronized(()); "no error" }
    catch case e: RuntimeException => e.getMessage.takeWhile(_ != '(').trim
  println(monitor)
SCALA
expected=$'java.lang.Boolean java.lang.Byte java.lang.Short java.lang.Character java.lang.Integer java.lang.Float java.lang.Integer java.lang.Character\nMonitor operations'

for mode in debug release-fast; do
  echo "== $mode"
  "$SCALINO" package Boxes.scala -o boxes -q --native-mode "$mode" || fail "$mode: package"
  out="$(./boxes)" || fail "$mode: run"
  [[ "$out" == "$expected"* ]] || fail "$mode: unexpected output: $out"
done
echo "OK"

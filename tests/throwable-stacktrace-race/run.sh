#!/usr/bin/env bash
# Throwable.getStackTrace racing setStackTrace on another thread (patch scala-native-0031): on
# arm64 the unlocked read could see the array setStackTrace published before its elements, and
# return nulls. cats-effect hits it whenever fibers on several workers raise one shared exception:
# Tracing.augmentThrowable gets and sets the trace, calls getClassName on a null frame, and the
# NPE kills the fiber, so parTraverse_ waits forever (0% CPU, every worker parked). 8 fibers, a
# shared exception, 8 runs; any run past the timeout is a hang. The 0.0.39 dist hung 6 runs in 6.
#
# Usage: tests/throwable-stacktrace-race/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
export SCALINO_AUDIT=0  # no osv.dev check after `package`/`deps lock`
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0
fail() { echo "FAIL: $*" >&2; exit 1; }
cd "$WORK"

cat > Main.scala <<'SCALA'
//> using dep "org.typelevel::cats-effect::3.7.1"
import cats.effect.*
import cats.syntax.all.*

val Boom = new Exception("boom")

object Main extends IOApp.Simple:
  def loop(i: Int, ref: Ref[IO, Long]): IO[Unit] =
    if i == 0 then IO.unit
    else
      IO.raiseError[Int](Boom).handleErrorWith(_ => IO.pure(0)).attempt.void >>
        ref.update(_ + 1) >> loop(i - 1, ref)

  val run = for
    ref <- Ref[IO].of(0L)
    _ <- (1 to 8).toList.parTraverse_(_ => loop(500_000, ref))
    n <- ref.get
    _ <- IO.println(s"n=$n")
  yield ()
SCALA

"$SCALINO" package Main.scala -o main -q --native-mode release-fast
for run in 1 2 3 4 5 6 7 8; do
  ./main > out.txt 2> err.txt & pid=$!
  t=0
  while kill -0 $pid 2>/dev/null && [ $t -lt 600 ]; do sleep 0.1; t=$((t + 1)); done
  if kill -0 $pid 2>/dev/null; then
    kill -INFO $pid 2>/dev/null || true; sleep 1   # cats-effect fiber dump goes to stderr
    kill -9 $pid; wait $pid 2>/dev/null || true
    head -20 err.txt >&2
    fail "run $run hung (no result after 60s)"
  fi
  wait $pid || fail "run $run exited with $?: $(head -5 err.txt)"
  grep -qx 'n=4000000' out.txt || fail "run $run printed '$(cat out.txt)', expected n=4000000"
done
echo OK

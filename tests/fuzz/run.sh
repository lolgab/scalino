#!/usr/bin/env bash
# End-to-end checks for `scalino fuzz` (cli/Fuzz.scala), run against dist/ (build/07 first):
#  - fuzz scope: `run .` leaves fuzz/ and *.fuzz.scala out; `fuzz --list` names the targets; with two
#    targets and none named, it asks for one
#  - a Scala exception escaping a target (a decoder trusting a length byte) is found with the default
#    settings, written to fuzz/artifacts/<target>/, and the command says how to replay it; replaying
#    the crash fails with the exception, replaying a harmless input passes
#  - an index behind two magic bytes is found with libFuzzer's value profile (`-- -use_value_profile=1`)
#  - a correct target that allocates on every input runs for 15s without a false crash, with its
#    memory flat (GC and libFuzzer in one process, input after input), and its corpus and coverage grow
#  - AddressSanitizer by default: a stackalloc overflow behind a 4-byte magic tag is found, reported
#    with Scala names; --minimize shrinks the crashing input to the smallest one that still overflows,
#    and on an input that is already the smallest it keeps that one
#  - `--sanitize none` builds without it, and the hints say so
#  - `fuzz` refuses Scala.js and -w
# Linux needs clang's compiler-rt (libclang-rt-<N>-dev on Debian/Ubuntu: libFuzzer and the sanitizers).
#
# Usage: tests/fuzz/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0 NO_COLOR=1
case "$OSTYPE" in msys*|cygwin*) echo "skipped: scalino fuzz isn't supported on Windows"; exit 0 ;; esac
fail() { echo "FAIL: $*" >&2; exit 1; }
expect() { [[ "$1" == *"$2"* ]] || fail "expected '$2' in: $1"; }
reject() { [[ "$1" != *"$2"* ]] || fail "did not expect '$2' in: $1"; }
# runs scalino, keeps stdout+stderr in $out and the exit code in $code
run() { set +e; out="$("$SCALINO" "$@" 2>&1)"; code=$?; set -e; }

mkdir -p "$WORK/p/fuzz" && cd "$WORK/p"
cat > Record.scala <<'SCALA'
import scala.scalanative.unsafe.*

object Tlv:
  /** Type-length-value records: a type byte, a length byte, then that many bytes. Trusts the length. */
  def decode(data: Array[Byte]): List[(Int, Array[Byte])] =
    val out = List.newBuilder[(Int, Array[Byte])]
    var i = 0
    while i + 1 < data.length do
      val tpe = data(i) & 0xff
      val len = data(i + 1) & 0xff
      out += tpe -> Array.tabulate(len)(k => data(i + 2 + k))
      i += 2 + len
    out.result()

object Record:
  /** A tag byte, then fields. 'S' then 'N' reads the field at the offset in byte 2, unchecked: the bug. */
  def decode(data: Array[Byte]): List[String] =
    if data.isEmpty then Nil
    else if data(0) == 'S' && data.length > 2 && data(1) == 'N' then List(data(data(2) & 0xff).toString)
    else data.grouped(3).map(g => new String(g, "ISO-8859-1")).toList

  /** Allocates on every call: words, a map, sorted strings. Never throws. */
  def words(data: Array[Byte]): Int =
    val s = new String(data, "ISO-8859-1")
    val ws = s.split(' ').toList.filter(_.nonEmpty)
    val counts = ws.groupBy(identity).view.mapValues(_.size).toMap
    val sorted = ws.sorted.map(_.reverse)
    counts.size + sorted.headOption.map(_.length).getOrElse(0) + List.fill(50)(s.take(8)).mkString.length

object Header:
  /** A 4-byte tag, a length byte, then that many bytes copied to a 16-byte buffer. The "FUZZ" tag skips
   *  the length check: the bug, which only a sanitizer sees (the write lands past a stackalloc). */
  def read(data: Array[Byte]): Int =
    if data.length < 5 then return 0
    val checked = !(data(0) == 'F' && data(1) == 'U' && data(2) == 'Z' && data(3) == 'Z')
    val len = data(4) & 0xff
    if checked && len > 16 then throw new IllegalArgumentException(s"record of $len bytes")
    val buf = stackalloc[Byte](16)
    var i = 0
    while i < len && 5 + i < data.length do
      buf(i) = data(5 + i)
      i += 1
    buf(0).toInt

@main def hello(): Unit = println(Record.decode("abcdef".getBytes).mkString(","))
SCALA
cat > fuzz/Targets.scala <<'SCALA'
object TlvFuzz extends scalino.fuzz.FuzzTarget:
  def fuzz(data: Array[Byte]): Unit = Tlv.decode(data)

object DecodeFuzz extends scalino.fuzz.FuzzTarget:
  def fuzz(data: Array[Byte]): Unit = Record.decode(data)

object WordsFuzz extends scalino.fuzz.FuzzTarget:
  def fuzz(data: Array[Byte]): Unit =
    val in = scalino.fuzz.Input(data)
    val n = in.int(0, 3)
    var k = 0
    while k <= n do
      Record.words(in.bytes(64))
      k += 1
SCALA
cat > Header.fuzz.scala <<'SCALA'
object HeaderFuzz extends scalino.fuzz.FuzzTarget:
  def fuzz(data: Array[Byte]): Unit =
    try Header.read(data)
    catch case _: IllegalArgumentException => () // a refused record is fine
SCALA

# ---- scope -----------------------------------------------------------------------------------
run run -q .
[[ $code == 0 ]] || fail "run . (fuzz sources left out) exited $code: $out"
expect "$out" "abc,def"
run fuzz -q --list
[[ $code == 0 ]] || fail "fuzz --list exited $code: $out"
[[ "$(echo "$out" | grep -E '^[A-Za-z]+Fuzz$' | tr '\n' ' ')" == "DecodeFuzz HeaderFuzz TlvFuzz WordsFuzz " ]] || fail "fuzz --list: $out"
run fuzz -q --time 5s
[[ $code != 0 ]] || fail "fuzz with four targets and none named should fail"
expect "$out" "name the target to run"
expect "$out" "DecodeFuzz, HeaderFuzz, TlvFuzz, WordsFuzz"

# --sanitize address (the default) turns debug info on; without the debug-info fixes (patch
# scala-native-0014) linking with it fails in MetadataCodeGen: go on without
nodebug=()
run fuzz -q TlvFuzz --time 120s
if [[ "$out" == *"MetadataCodeGen"* ]]; then
  echo "note: --native-debug-info fails to link here (needs patch scala-native-0014)"
  nodebug=(--native-debug-info=false)
  run fuzz -q TlvFuzz --time 120s ${nodebug[@]+"${nodebug[@]}"}
fi
if [[ "$out" == *"has no libFuzzer"* ]]; then fail "this clang has no libFuzzer: $out"; fi

# ---- an exception escaping the target, default settings --------------------------------------
[[ $code == 1 ]] || fail "fuzz TlvFuzz: expected exit 1, got $code: $out"
expect "$out" "scalino fuzz: the target threw java.lang.ArrayIndexOutOfBoundsException"
# no stack traces in an AddressSanitizer build: the replay with --sanitize none below has it
expect "$out" "replay the input with --sanitize none"
# libFuzzer's report of the abort that follows (its stack trace, a note to use a sanitizer) is dropped
reject "$out" "deadly signal"
expect "$out" "Test unit written to fuzz/artifacts/TlvFuzz/crash-"
expect "$out" "TlvFuzz failed, the input is in fuzz/artifacts/TlvFuzz/crash-"
expect "$out" "replay it:   scalino fuzz TlvFuzz "
crash="$(ls fuzz/artifacts/TlvFuzz/crash-* | head -1)"
run fuzz -q TlvFuzz "$crash" ${nodebug[@]+"${nodebug[@]}"}
[[ $code == 1 ]] || fail "replaying the crash: expected exit 1, got $code: $out"
expect "$out" "ArrayIndexOutOfBoundsException"
expect "$out" "TlvFuzz crashed on $crash"
printf '\001\002ab' > harmless
run fuzz -q TlvFuzz harmless ${nodebug[@]+"${nodebug[@]}"}
[[ $code == 0 ]] || fail "replaying a harmless input: expected exit 0, got $code: $out"
echo "OK: exception found, written, replayed"

# ---- a magic value compared byte by byte: value profile ---------------------------------------
run fuzz -q DecodeFuzz --time 120s ${nodebug[@]+"${nodebug[@]}"} -- -use_value_profile=1
[[ $code == 1 ]] || fail "fuzz DecodeFuzz -use_value_profile=1: expected exit 1, got $code: $out"
expect "$out" "the target threw java.lang.ArrayIndexOutOfBoundsException"
crash="$(ls fuzz/artifacts/DecodeFuzz/crash-* | head -1)"
[[ "$(head -c 2 "$crash")" == "SN" ]] || fail "the crash input should start with SN: $(xxd "$crash" | head -2)"
echo "OK: value profile finds the magic bytes"

# ---- a correct target under GC pressure -------------------------------------------------------
run fuzz -q WordsFuzz --time 15s ${nodebug[@]+"${nodebug[@]}"}
[[ $code == 0 ]] || fail "fuzz WordsFuzz (no bug) exited $code: $out"
reject "$out" "deadly signal"
reject "$out" "the target threw"
reject "$out" "ERROR: AddressSanitizer"
[[ -z "$(ls fuzz/artifacts/WordsFuzz)" ]] || fail "a correct target left artifacts: $(ls fuzz/artifacts/WordsFuzz)"
inputs="$(ls fuzz/corpus/WordsFuzz | wc -l | tr -d ' ')"
(( inputs > 20 )) || fail "the corpus should grow, has $inputs inputs: $out"
cov0="$(echo "$out" | sed -n 's/.*INITED cov: \([0-9]*\).*/\1/p' | head -1)"
cov1="$(echo "$out" | sed -n 's/.*DONE   cov: \([0-9]*\).*/\1/p' | tail -1)"
(( cov1 > cov0 )) || fail "coverage should rise during the run ($cov0 -> $cov1): $out"
rss="$(echo "$out" | sed -n 's/.*DONE .* rss: \([0-9]*\)Mb.*/\1/p' | tail -1)"
(( rss < 600 )) || fail "memory should stay flat, ended at ${rss}MB: $out"
runs="$(echo "$out" | sed -n 's/^Done \([0-9]*\) runs.*/\1/p')"
echo "OK: correct target: $runs inputs in 15s, corpus $inputs, cov $cov0 -> $cov1, rss ${rss}MB"

# ---- AddressSanitizer, the default -------------------------------------------------------------
run fuzz -q HeaderFuzz --time 120s ${nodebug[@]+"${nodebug[@]}"}
[[ $code == 1 ]] || fail "fuzz HeaderFuzz: expected exit 1, got $code: $out"
expect "$out" "ERROR: AddressSanitizer: stack-buffer-overflow"
expect "$out" "Header\$.read"
expect "$out" "HeaderFuzz failed, the input is in fuzz/artifacts/HeaderFuzz/crash-"
crash="$(ls fuzz/artifacts/HeaderFuzz/crash-* | head -1)"
[[ "$(head -c 4 "$crash")" == "FUZZ" ]] || fail "the crash input should start with FUZZ: $(xxd "$crash" | head -2)"
run fuzz -q HeaderFuzz --minimize "$crash" --time 30s ${nodebug[@]+"${nodebug[@]}"}
[[ $code == 0 ]] || fail "--minimize exited $code: $out"
expect "$out" "Smallest crashing input: fuzz/artifacts/HeaderFuzz/minimized-from-"
small="$(echo "$out" | sed -n 's/^Smallest crashing input: \([^ ]*\) .*/\1/p')"
size="$(wc -c < "$small" | tr -d ' ')"
# 4 tag bytes, a length, and 17 bytes: one past the buffer
(( size <= 22 )) || fail "--minimize left $size bytes (22 is the smallest that overflows): $out"
[[ "$(ls fuzz/artifacts/HeaderFuzz | grep -c minimized-from)" == 1 ]] || fail "--minimize should keep only the smallest: $(ls fuzz/artifacts/HeaderFuzz)"
echo "OK: AddressSanitizer report, minimized $(wc -c < "$crash" | tr -d ' ') -> $size bytes"
# a crash fuzzing found can already be the smallest (CI found a 22-byte one): nothing to shrink is no error
run fuzz -q HeaderFuzz --minimize "$small" --time 10s ${nodebug[@]+"${nodebug[@]}"}
[[ $code == 0 ]] || fail "--minimize of the smallest input exited $code: $out"
expect "$out" "already the smallest"
rm -f fuzz/artifacts/HeaderFuzz/minimized-from-minimized-from-*

# ---- --sanitize none ---------------------------------------------------------------------------
rm -rf fuzz/artifacts/TlvFuzz
run fuzz -q TlvFuzz --sanitize none --time 120s
[[ $code == 1 ]] || fail "fuzz TlvFuzz --sanitize none: expected exit 1, got $code: $out"
expect "$out" "the target threw java.lang.ArrayIndexOutOfBoundsException"
expect "$out" "at Tlv\$.decode"
reject "$out" "_ZN6fuzzer" # the frames below the target's are cut
reject "$out" "no stack trace with AddressSanitizer"
expect "$out" "replay it:   scalino fuzz TlvFuzz --sanitize none fuzz/artifacts/TlvFuzz/crash-"
echo "OK: --sanitize none, with the exception's stack trace"

# ---- refusals --------------------------------------------------------------------------------
run fuzz --js TlvFuzz --time 5s
[[ $code != 0 ]] || fail "fuzz --js should be refused"
expect "$out" "Scala.js is not supported"
run fuzz -w TlvFuzz
[[ $code != 0 ]] || fail "fuzz -w should be refused"
expect "$out" "-w is not supported"

echo "OK: fuzz"

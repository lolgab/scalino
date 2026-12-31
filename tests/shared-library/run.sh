#!/usr/bin/env bash
# Shared libraries (`--native-target dynamic`, `//> using nativeTarget library-dynamic`) in a host process.
# Builds tests/shared-library/one (release-fast) and two (debug, named after its directory, with a
# `//> using nativeLinking` option), checks that each exports its @exported functions and ScalaNativeInit
# only, then runs host.c: it loads them, calls them from its loading thread and from 4 threads of its own
# while they collect, unloads them, and loads one again. Then the host crashes in its own code with the
# library loaded, which must end the process as a plain SIGSEGV, without a Scala Native report. On a Mac
# also universal2-apple-darwin, both halves signed and run (the x86_64 one through Rosetta where it is there).
#
# With MUSL=1 on Linux, also a musl build of both, loaded by a host in an Alpine container.
#
# Usage: [MUSL=1] tests/shared-library/run.sh [path/to/scalino] [out dir]
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
root="$PWD"

scalino="$(cd "$(dirname "${1:-dist/scalino}")" && pwd)/$(basename "${1:-dist/scalino}")"
out="${2:-shared-library-out}"
rm -rf "$out"
mkdir -p "$out"
out="$(cd "$out" && pwd)"

case "$(uname -s)" in
  Darwin) os=macos; ext=dylib; prefix=lib ;;
  MINGW*|MSYS*|CYGWIN*) os=windows; ext=dll; prefix= ;;
  *) os=linux; ext=so; prefix=lib ;;
esac
fail() { echo "FAILED: $*"; exit 1; }

# Built in a copy: the test leaves the sources as they are
cp -R tests/shared-library/one tests/shared-library/two "$out/"
case $os in
  # PE has no rpath: a preferred load address, which llvm-readobj shows
  windows) linking='-Wl,--image-base,0x7ff650000000' ;;
  *) linking='-Wl,-rpath,/scalino-shared-library-test' ;;
esac
echo "//> using nativeLinking \"$linking\"" > "$out/two/project.scala"

one="$out/${prefix}one.$ext"
two="$out/two/${prefix}two.$ext"
# release-fast: where the GC would stop threads with memory traps in a program, a library polls instead
"$scalino" package "$out/one" --native-mode release-fast -o "$one"
(cd "$out/two" && "$scalino" package .)
[[ -f "$two" ]] || fail "no -o: expected $two, named after the project directory"

if output="$("$scalino" run "$out/one" 2>&1)"; then fail "run of a library succeeded"; fi
[[ "$output" == *"has no main to run"* ]] || { echo "$output"; fail "run of a library: unexpected message"; }

# The C toolchain for the host: on Windows the llvm-mingw scalino downloaded for the builds above
if [[ $os == windows ]]; then
  tools="$(ls -d "$(cygpath -u "$LOCALAPPDATA")"/scalino/sysroots/tools/llvm-mingw-*/bin | head -1)"
  cc="$tools/clang.exe"
  # scalino unpacks only what a build runs from llvm-mingw, so llvm-readobj comes from the host's LLVM
  readobj="$(command -v llvm-readobj || ls "/c/Program Files/LLVM/bin/llvm-readobj.exe" 2>/dev/null || echo "$tools/llvm-readobj")"
else
  cc="$(command -v cc || command -v clang)"
fi

exports() {
  case $os in
    macos) nm -gU "$1" | awk '{print $3}' | sed 's/^_//' ;;
    linux) nm -D --defined-only "$1" | awk '{print $3}' ;;
    windows) "$readobj" --coff-exports "$1" | sed -n 's/^ *Name: //p' ;;
  esac | sort | tr '\n' ' '
}
expected="ScalaNativeInit sl_check sl_collect sl_name sl_work "
for lib in "$one" "$two"; do
  got="$(exports "$lib")"
  echo "$(basename "$lib") exports: $got"
  [[ "$got" == "$expected" ]] || fail "$lib should export $expected"
done
case $os in
  macos) otool -l "$two" | grep -q /scalino-shared-library-test || fail "the nativeLinking rpath is not in $two" ;;
  linux) readelf -d "$two" | grep -q /scalino-shared-library-test || fail "the nativeLinking rpath is not in $two" ;;
  windows) "$readobj" --file-headers "$two" | grep -q 'ImageBase: 0x7FF650000000' || fail "the nativeLinking option did not reach $two" ;;
esac
if [[ $os != windows ]] && nm "$one" | grep -q SafepointTrapHandler; then
  fail "$one handles GC safepoint traps: a library should poll"
fi

host="$out/host"
case $os in
  windows)
    # scalino unpacks only clang from llvm-mingw, without its mingw libraries: link against the sysroot
    # scalino's own builds use (the host's arch from the toolchain scalino picked: Git Bash may be x86_64
    # under emulation on an ARM64 runner)
    triple="${tools%/bin}"; triple="${triple##*-windows-}-pc-windows-gnu"
    sysroot="$("$scalino" sysroot path "$triple" | tr -d '\r')"
    # the headers every mingw arch shares are in generic-w64-mingw32/include, as in cli/SysrootBuild.scala
    "$cc" --target="$triple" --sysroot="$sysroot" -idirafter "$sysroot/generic-w64-mingw32/include" \
      -rtlib=compiler-rt -unwindlib=libunwind -fuse-ld=lld -O1 -o "$host.exe" tests/shared-library/host.c ;;
  linux) "$cc" -O1 -pthread -o "$host" tests/shared-library/host.c -ldl ;;
  *) "$cc" -O1 -o "$host" tests/shared-library/host.c ;;
esac

# The host is a Windows program there: it wants D:/a/... paths, not /d/a/...
hostPath() { if [[ $os == windows ]]; then cygpath -m "$1"; else echo "$1"; fi; }
one="$(hostPath "$one")"
two="$(hostPath "$two")"

expect() { # <what> <output> <expected substring>
  echo "$2"
  [[ "$2" == *"$3"* ]] || fail "$1 printed no '$3'"
}
output="$("$host" "$one" 2>&1)" || { echo "$output"; fail "host with one library"; }
expect "host with one library" "$output" "shared library ok"
output="$("$host" "$one" "$two" 2>&1)" || { echo "$output"; fail "host with two libraries"; }
expect "host with two libraries" "$output" "shared library ok"
# The runtime started by the first calls, from 4 threads at once: how it always starts on Windows (not in
# DllMain), elsewhere when the constructor is turned off
output="$(SCALANATIVE_NO_DYLIB_CTOR=1 "$host" --threads-first "$one" "$two" 2>&1)" ||
  { echo "$output"; fail "host starting the runtimes from its threads"; }
expect "host starting the runtimes from its threads" "$output" "shared library ok"

if [[ $os != windows ]]; then
  set +e
  output="$("$host" --crash "$one" 2>&1)"
  status=$?
  set -e
  echo "$output"
  echo "host --crash exited with $status"
  [[ $status == 139 ]] || fail "the host's own NULL dereference should end it with SIGSEGV (139), got $status"
  [[ "$output" != *ScalaNative* && "$output" != *"Unhandled signal"* ]] || fail "the library reported the host's crash"
fi

if [[ $os == macos ]]; then
  universal="$out/universal/libone.dylib"
  "$scalino" package "$out/one" --native-target-triple universal2-apple-darwin -o "$universal"
  for arch in x86_64 arm64; do
    codesign -v -a "$arch" "$universal" || fail "the $arch half of $universal is not signed"
  done
  output="$("$host" "$universal" "$two" 2>&1)" || { echo "$output"; fail "host with the universal library"; }
  expect "host with the universal library" "$output" "shared library ok"
  if [[ "$(uname -m)" == arm64 ]] && arch -x86_64 /usr/bin/true 2>/dev/null; then
    "$cc" -arch x86_64 -O1 -o "$host-x86_64" tests/shared-library/host.c
    output="$(arch -x86_64 "$host-x86_64" "$universal" 2>&1)" || { echo "$output"; fail "x86_64 host under Rosetta"; }
    expect "x86_64 host under Rosetta" "$output" "shared library ok"
  fi
fi
# MUSL=1 (Linux with Docker): the library linked for musl, loaded by a host built in Alpine
if [[ $os == linux && ${MUSL:-0} == 1 ]]; then
  triple="$(uname -m | sed 's/arm64/aarch64/')-unknown-linux-musl"
  "$scalino" sysroot build "$triple"
  "$scalino" package "$out/one" --native-target-triple "$triple" -o "$out/musl/libone.so"
  (cd "$out/two" && "$scalino" package . --native-target-triple "$triple" -o "$out/musl/libtwo.so")
  cp tests/shared-library/host.c "$out/musl/"
  output="$(docker run --rm -v "$out/musl:/w" -w /w alpine:3.22 sh -c '
    apk add -q gcc musl-dev >/dev/null && gcc -O1 -o host host.c && ./host ./libone.so ./libtwo.so' 2>&1)" ||
    { echo "$output"; fail "musl host"; }
  expect "musl host" "$output" "shared library ok"
fi
echo "OK: shared libraries in a host process on $(uname -sm)"

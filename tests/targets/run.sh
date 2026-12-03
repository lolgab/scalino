#!/usr/bin/env bash
# Cross-builds tests/targets/Stress.scala and tests/cross/Zip.scala for the targets Scala Native 0.5.13 added
# (32-bit and RISC-V Linux, Android, the BSDs, iOS/tvOS/watchOS), each against the sysroot `scalino sysroot build`
# assembles, checks every binary's format, and runs the Linux and Android ones in Docker (QEMU for the foreign
# architectures: binfmt handlers must be installed, e.g. docker/setup-qemu-action). The BSD and Apple binaries
# only run in a VM or simulator (ci.yml's bsd and ios-simulator jobs).
#
# Usage: tests/targets/run.sh [path/to/scalino] [out dir]     RUN=0: link and check only
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/../.."
scalino="$(cd "$(dirname "${1:-dist/scalino}")" && pwd)/$(basename "${1:-dist/scalino}")"
out="${2:-target-out}"
mkdir -p "$out" && out="$(cd "$out" && pwd)"

linux=(riscv64-unknown-linux-musl riscv64-unknown-linux-gnu i686-unknown-linux-gnu
  armv7-unknown-linux-gnueabihf armv6-unknown-linux-gnueabihf)
android=(aarch64-linux-android x86_64-linux-android armv7a-linux-androideabi)
bsd=(x86_64-unknown-freebsd aarch64-unknown-freebsd x86_64-unknown-netbsd aarch64-unknown-netbsd
  x86_64-unknown-openbsd aarch64-unknown-openbsd)
apple=(aarch64-apple-ios aarch64-apple-ios-simulator x86_64-apple-ios-simulator aarch64-apple-tvos
  aarch64-apple-tvos-simulator aarch64-apple-watchos-simulator)
triples=(${TRIPLES:-${linux[*]} ${android[*]} ${bsd[*]} ${apple[*]}})

rm -rf "$out"
mkdir -p "$out"
# A few triples per `package`: one linkdriver process linking all 40 binaries got a 16 GB CI runner
# shut down at the 38th.
batch=4
for ((i = 0; i < ${#triples[@]}; i += batch)); do
  part=("${triples[@]:i:batch}")
  "$scalino" package tests/targets/Stress.scala tests/cross/Zip.scala --main-class stress,zipRoundTrip \
    --native-target-triple "$(IFS=,; echo "${part[*]}")" -o "$out"
  # package names the outputs <main>-<triple> only for several triples
  if [[ ${#part[@]} == 1 ]]; then
    for m in stress zipRoundTrip; do mv "$out/$m" "$out/$m-${part[0]}"; done
  fi
done

check() { # <file> <pattern in `file` output>
  local f="$out/$1" desc
  [[ -f "$f" ]] || { echo "missing $f"; exit 1; }
  desc="$(file "$f")"; echo "$desc"
  [[ "$desc" =~ $2 ]] || { echo "wrong format for $f"; exit 1; }
}
for t in "${triples[@]}"; do
  case "$t" in
    x86_64-linux-android) p='ELF 64-bit.*x86-64.*/system/bin/linker64' ;;
    aarch64-linux-android) p='ELF 64-bit.*aarch64.*/system/bin/linker64' ;;
    armv7a-*android*) p='ELF 32-bit.*ARM.*/system/bin/linker' ;;
    riscv64-*) p='ELF 64-bit.*RISC-V' ;;
    i686-*) p='ELF 32-bit.*Intel' ;;
    armv*) p='ELF 32-bit.*ARM' ;;
    x86_64-*bsd) p='ELF 64-bit.*x86-64.*(FreeBSD|NetBSD|OpenBSD)' ;;
    aarch64-*bsd) p='ELF 64-bit.*aarch64.*(FreeBSD|NetBSD|OpenBSD)' ;;
    x86_64-apple-*) p='Mach-O 64-bit.*x86_64' ;;
    aarch64-apple-*) p='Mach-O 64-bit.*arm64' ;;
    *) echo "no expected format for $t"; exit 1 ;;
  esac
  check "stress-$t" "$p"
  check "zipRoundTrip-$t" "$p"
done

[[ "${RUN:-1}" == 0 ]] && { echo "OK: linked ${#triples[@]} targets"; exit 0; }

run() { # <triple> <docker run args...>
  local t="$1"; shift
  echo "== $t"
  local log
  log="$(docker run --rm -v "$out:/o" "$@" sh -c "/o/stress-$t && /o/zipRoundTrip-$t" 2>&1)" || { echo "$log"; echo "FAILED: $t"; exit 1; }
  echo "$log" | tail -3
  [[ "$log" == *"stress ok"* && "$log" == *"zip ok"* ]] || { echo "unexpected output from $t"; exit 1; }
}
# Termux runs as a user whose home is the only writable place, and binaries can't run from a volume there
runTermux() { # <triple> <termux-docker tag>
  local t="$1" tag="$2" log
  echo "== $t"
  log="$(docker run --rm --security-opt seccomp=unconfined -v "$out:/o" "termux/termux-docker:$tag" bash -c \
    "cp /o/stress-$t /o/zipRoundTrip-$t \$HOME/ && \$HOME/stress-$t && \$HOME/zipRoundTrip-$t" 2>&1)" || { echo "$log"; echo "FAILED: $t"; exit 1; }
  echo "$log" | tail -3
  [[ "$log" == *"stress ok"* && "$log" == *"zip ok"* ]] || { echo "unexpected output from $t"; exit 1; }
}
chmod -R a+rX "$out"
for t in "${triples[@]}"; do
  case "$t" in
    riscv64-unknown-linux-musl) run "$t" --platform linux/riscv64 alpine:3.22 ;;
    riscv64-unknown-linux-gnu) run "$t" --platform linux/riscv64 debian:13 ;;
    i686-unknown-linux-gnu) run "$t" --platform linux/386 debian:11 ;;
    armv7-unknown-linux-gnueabihf) run "$t" --platform linux/arm/v7 debian:11 ;;
    # Raspbian's userland (ARMv6 hard float)
    armv6-unknown-linux-gnueabihf) run "$t" --platform linux/arm/v6 balenalib/raspberry-pi-debian:bullseye ;;
    aarch64-linux-android) runTermux "$t" aarch64 ;;
    x86_64-linux-android) runTermux "$t" x86_64 ;;
    # bionic's 32-bit libc sets the PER_LINUX32 personality, which an arm64 kernel without AArch32 refuses
    armv7a-linux-androideabi) [[ "$(uname -m)" == x86_64 ]] && runTermux "$t" arm || echo "== $t: not run (needs an x86_64 host)" ;;
  esac
done
echo "OK: ${#triples[@]} targets linked, the Linux and Android ones ran"

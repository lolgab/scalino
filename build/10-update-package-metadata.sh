#!/usr/bin/env bash
# Run by a maintainer (or a CI step) after a release has ACTUALLY been
# published (release.yml's tag push already ran) -- downloads that
# release's tarballs, computes their sha256, and rewrites the version+hash
# fields in the third-party packaging metadata that can't fetch them at
# eval/build time on its own:
#   packaging/arch/PKGBUILD        (pkgver, sha256sums_x86_64/_aarch64), and the .SRCINFO the AUR wants next to it
#   packaging/nix/sources.json     (version, all 4 platform sha256, stdlib sources jars)
#   packaging/homebrew/scalino.rb  (version, all 4 platform sha256)
#   packaging/scoop/scalino.json   (version, the 2 Windows zips' sha256)
#   packaging/winget/*.yaml        (version, the 2 Windows zips' sha256)
#
# Usage: build/10-update-package-metadata.sh vX.Y.Z
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

tag="${1:?usage: 10-update-package-metadata.sh vX.Y.Z}"
version="${tag#v}"
repo="lolgab/scalino"
base_url="https://github.com/$repo/releases/download/$tag"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

sha256_of() {
  local target="$1"
  local out="$work/scalino-$tag-$target.tar.gz"
  curl -fsSL "$base_url/scalino-$tag-$target.tar.gz" -o "$out" >&2
  (sha256sum "$out" 2>/dev/null || shasum -a 256 "$out") | cut -d' ' -f1
}

echo "Fetching release assets for $tag..." >&2
sha_linux_x86_64="$(sha256_of linux-x86_64)"
sha_linux_arm64="$(sha256_of linux-arm64)"
sha_macos_x86_64="$(sha256_of macos-x86_64)"
sha_macos_arm64="$(sha256_of macos-arm64)"

# --- packaging/arch/PKGBUILD ---
sed -i.bak \
  -e "s/^pkgver=.*/pkgver=$version/" \
  -e "s/^sha256sums_x86_64=.*/sha256sums_x86_64=('$sha_linux_x86_64')/" \
  -e "s/^sha256sums_aarch64=.*/sha256sums_aarch64=('$sha_linux_arm64')/" \
  packaging/arch/PKGBUILD
rm -f packaging/arch/PKGBUILD.bak

# --- packaging/arch/.SRCINFO ---
# What `makepkg --printsrcinfo` prints for the PKGBUILD (the AUR reads this file, not the PKGBUILD).
# Written here because makepkg only exists on Arch; .github/workflows/packaging.yml checks the two agree.
srcinfo_field() { sed -n "s/^$1=//p" packaging/arch/PKGBUILD | head -1 | sed -e 's/^"//' -e 's/"$//'; }
{
  echo "pkgbase = scalino-bin"
  printf '\tpkgdesc = %s\n' "$(srcinfo_field pkgdesc)"
  printf '\tpkgver = %s\n' "$version"
  printf '\tpkgrel = %s\n' "$(srcinfo_field pkgrel)"
  printf '\turl = https://github.com/%s\n' "$repo"
  printf '\tarch = x86_64\n\tarch = aarch64\n'
  printf '\tlicense = Apache-2.0\n'
  printf '\tdepends = clang\n'
  printf '\toptdepends = nodejs: run Scala.js programs (`scalino run --js`)\n'
  printf '\tprovides = scalino\n'
  printf '\tconflicts = scalino\n'
  printf '\tsource_x86_64 = %s/scalino-%s-linux-x86_64.tar.gz\n' "$base_url" "$tag"
  printf '\tsha256sums_x86_64 = %s\n' "$sha_linux_x86_64"
  printf '\tsource_aarch64 = %s/scalino-%s-linux-arm64.tar.gz\n' "$base_url" "$tag"
  printf '\tsha256sums_aarch64 = %s\n' "$sha_linux_arm64"
  echo
  echo "pkgname = scalino-bin"
} > packaging/arch/.SRCINFO

# --- packaging/nix/sources.json ---
# Also pins the stdlib -sources.jar files (scalino-lsp's go-to-definition into
# scala-library/scala3-library): the Nix package installs them next to the
# stdlib jars, since a store path can't be filled in by the CLI at run time.
# SCALA_VERSION is the one this release was built with (the release may be
# older than the checkout, so prefer the tag's own versions.env).
scala_version="$(curl -fsSL "https://raw.githubusercontent.com/$repo/$tag/versions.env" | sed -n 's/^SCALA_VERSION=//p')"
sha_src() {
  curl -fsSL "https://repo1.maven.org/maven2/org/scala-lang/$1/$scala_version/$1-$scala_version-sources.jar" -o "$work/$1-src.jar" >&2
  (sha256sum "$work/$1-src.jar" 2>/dev/null || shasum -a 256 "$work/$1-src.jar") | cut -d' ' -f1
}
sha_src_scala_library="$(sha_src scala-library)"
sha_src_scala3_library="$(sha_src scala3-library_3)"
cat > packaging/nix/sources.json <<EOF
{
  "version": "$version",
  "linux-x86_64": { "sha256": "$sha_linux_x86_64" },
  "linux-arm64":  { "sha256": "$sha_linux_arm64" },
  "macos-x86_64": { "sha256": "$sha_macos_x86_64" },
  "macos-arm64":  { "sha256": "$sha_macos_arm64" },
  "scalaVersion": "$scala_version",
  "stdlibSources": {
    "scala-library":     { "sha256": "$sha_src_scala_library" },
    "scala3-library_3":  { "sha256": "$sha_src_scala3_library" }
  }
}
EOF

# --- packaging/homebrew/scalino.rb ---
sed -i.bak \
  -e "s/^  version \".*\"/  version \"$version\"/" \
  packaging/homebrew/scalino.rb
# The 4 sha256 lines appear in a fixed on_macos/on_intel,on_arm then
# on_linux/on_intel,on_arm order -- replace them positionally, 1st..4th.
python3 - "$sha_macos_x86_64" "$sha_macos_arm64" "$sha_linux_x86_64" "$sha_linux_arm64" <<'PYEOF'
import re, sys
path = "packaging/homebrew/scalino.rb"
shas = sys.argv[1:5]
text = open(path).read()
it = iter(shas)
text = re.sub(r'sha256 "[0-9a-f]{64}"', lambda _: f'sha256 "{next(it)}"', text)
open(path, "w").write(text)
PYEOF
rm -f packaging/homebrew/scalino.rb.bak

# --- packaging/scoop/scalino.json, packaging/winget/*.yaml ---
# The Windows zips are cross-linked by one leg of the release; without them these two keep their version.
win_sha() { curl -fsSL "$base_url/scalino-$tag-windows-$1.zip.sha256" 2>/dev/null | cut -d' ' -f1; }
sha_windows_x86_64="$(win_sha x86_64 || true)"
sha_windows_arm64="$(win_sha arm64 || true)"
if [[ ${#sha_windows_x86_64} == 64 && ${#sha_windows_arm64} == 64 ]]; then
  python3 - "$version" "$sha_windows_x86_64" "$sha_windows_arm64" <<'PYEOF'
import json, re, sys
version, x64, arm64 = sys.argv[1:4]
base = f"https://github.com/lolgab/scalino/releases/download/v{version}"

path = "packaging/scoop/scalino.json"
m = json.load(open(path))
m["version"] = version
for key, arch, sha in (("64bit", "x86_64", x64), ("arm64", "arm64", arm64)):
    m["architecture"][key] = {
        "url": f"{base}/scalino-v{version}-windows-{arch}.zip",
        "hash": sha,
        "extract_dir": f"scalino-v{version}-windows-{arch}",
    }
open(path, "w").write(json.dumps(m, indent=4) + "\n")

# winget: every version, the two hashes in order (x64, then arm64), upper case as wingetcreate writes them
for name in ("lolgab.scalino.yaml", "lolgab.scalino.locale.en-US.yaml", "lolgab.scalino.installer.yaml"):
    path = f"packaging/winget/{name}"
    text = open(path).read()
    text = re.sub(r"^PackageVersion: .*$", f"PackageVersion: {version}", text, flags=re.M)
    text = re.sub(r"/releases/(download|tag)/v[0-9][^/\s]*", lambda mo: f"/releases/{mo.group(1)}/v{version}", text)
    text = re.sub(r"scalino-v[0-9][0-9A-Za-z.]*-windows-", f"scalino-v{version}-windows-", text)
    shas = iter((x64.upper(), arm64.upper()))
    text = re.sub(r"^(  InstallerSha256: ).*$", lambda mo: mo.group(1) + next(shas), text, flags=re.M)
    open(path, "w").write(text)
PYEOF
else
  echo "WARNING: no Windows zips in $tag -- packaging/scoop and packaging/winget not updated" >&2
fi

echo "OK: updated packaging/{arch/PKGBUILD,arch/.SRCINFO,nix/sources.json,homebrew/scalino.rb,scoop/scalino.json,winget/*.yaml} for $tag"
echo "  linux-x86_64:  $sha_linux_x86_64"
echo "  linux-arm64:   $sha_linux_arm64"
echo "  macos-x86_64:  $sha_macos_x86_64"
echo "  macos-arm64:   $sha_macos_arm64"
echo "Review the diff, then commit."

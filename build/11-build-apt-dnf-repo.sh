#!/usr/bin/env bash
# Builds a static apt repo (dists/+pool/) and dnf repo (per-arch repodata/)
# from the .deb/.rpm of the latest GitHub Release, signed
# with the GPG key in $APT_GPG_PRIVATE_KEY. Output goes to $1 (default:
# ./site), ready to hand to actions/upload-pages-artifact.
#
# Rebuilds the whole tree every run (via `gh release download` across the latest $keep_releases
# tags): a Pages deploy replaces the full tree, so there is no durable partial state anyway.
#
# One release only: GitHub Pages caps a site at 1 GB, and a release is about 790 MB of packages
# (a .deb and an .rpm for each of two architectures). With two releases the tree was 1.53 GB.
#
# Requires on PATH: gh (authenticated), gpg, dpkg-scanpackages (dpkg-dev),
# apt-ftparchive (apt-utils), createrepo_c, gzip.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."

repo="lolgab/scalino"
url="https://lolgab.github.io/scalino"
site="${1:-site}"
keep_releases=1
: "${APT_GPG_PRIVATE_KEY:?APT_GPG_PRIVATE_KEY env var (armored private key) must be set}"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
export GNUPGHOME="$work/gnupg"
mkdir -m 700 "$GNUPGHOME"

echo "$APT_GPG_PRIVATE_KEY" | gpg --batch --import
key_id="$(gpg --list-secret-keys --with-colons | awk -F: '/^sec/ { print $5; exit }')"
gpg --export --armor "$key_id" > "$work/pubkey.asc"
fingerprint="$(gpg --list-secret-keys --with-colons | awk -F: '/^fpr/ { print $10; exit }')"

# rpm --addsign calls gpg directly, not via GNUPGHOME; point it at the same key/homedir. The
# default %__gpg (/usr/bin/gpg2) doesn't exist on Debian/Ubuntu, so override it too.
cat > "$HOME/.rpmmacros" <<EOF
%_signature gpg
%_gpg_name $key_id
%_gpg_path $GNUPGHOME
%__gpg /usr/bin/gpg
EOF

rm -rf "$site"
mkdir -p "$site/apt/pool/main/s/scalino" "$site/dnf/x86_64" "$site/dnf/aarch64" "$work/raw"

echo "Fetching .deb/.rpm assets from the latest $keep_releases published release(s) of $repo..."
tags="$(gh release list --repo "$repo" --exclude-drafts --limit "$keep_releases" --json tagName -q '.[].tagName' || true)"
if [ -z "$tags" ]; then
  echo "No published releases yet -- publishing an EMPTY apt/dnf repo (valid, just has nothing installable)."
fi
for tag in $tags; do
  gh release download "$tag" --repo "$repo" --dir "$work/raw" --pattern '*.deb' --pattern '*.rpm' --clobber || true
done

find "$work/raw" -name '*.deb' -exec cp -t "$site/apt/pool/main/s/scalino/" {} + 2>/dev/null || true
find "$work/raw" -name '*-*.x86_64.rpm' -exec cp -t "$site/dnf/x86_64/" {} + 2>/dev/null || true
find "$work/raw" -name '*-*.aarch64.rpm' -exec cp -t "$site/dnf/aarch64/" {} + 2>/dev/null || true

# --- apt repo ---
(
  cd "$site/apt"
  for arch in amd64 arm64; do
    mkdir -p "dists/stable/main/binary-$arch"
    dpkg-scanpackages --arch "$arch" pool /dev/null > "dists/stable/main/binary-$arch/Packages" 2>/dev/null
    gzip -9c "dists/stable/main/binary-$arch/Packages" > "dists/stable/main/binary-$arch/Packages.gz"
  done
  apt-ftparchive \
    -o APT::FTPArchive::Release::Origin=scalino \
    -o APT::FTPArchive::Release::Label=scalino \
    -o APT::FTPArchive::Release::Suite=stable \
    -o APT::FTPArchive::Release::Codename=stable \
    -o APT::FTPArchive::Release::Architectures="amd64 arm64" \
    -o APT::FTPArchive::Release::Components=main \
    release dists/stable > dists/stable/Release
  gpg --batch --local-user "$key_id" --clearsign -o dists/stable/InRelease dists/stable/Release
  gpg --batch --local-user "$key_id" -abs -o dists/stable/Release.gpg dists/stable/Release
)

# --- dnf repo ---
for arch in x86_64 aarch64; do
  find "$site/dnf/$arch" -maxdepth 1 -name '*.rpm' -exec rpm --addsign {} +
  createrepo_c "$site/dnf/$arch"
  gpg --batch --local-user "$key_id" --detach-sign --armor -o "$site/dnf/$arch/repodata/repomd.xml.asc" "$site/dnf/$arch/repodata/repomd.xml"
done

cp "$work/pubkey.asc" "$site/scalino-signing-key.pub.asc"

# One file to drop into /etc/apt/sources.list.d: the repo and its key together (deb822 with the armored
# key inline, apt >= 2.4: Debian 12, Ubuntu 22.04). Nothing to dearmor, so a bare Debian image needs
# only curl and ca-certificates.
{
  cat <<EOF
Types: deb
URIs: $url/apt
Suites: stable
Components: main
Signed-By:
EOF
  sed -e 's/^$/./' -e 's/^/ /' "$work/pubkey.asc"
} > "$site/apt/scalino.sources"

# The same for /etc/yum.repos.d (or `zypper addrepo`). dnf imports the key from gpgkey= on first use.
cat > "$site/dnf/scalino.repo" <<EOF
[scalino]
name=scalino
baseurl=$url/dnf/\$basearch
enabled=1
gpgcheck=1
repo_gpgcheck=1
gpgkey=$url/scalino-signing-key.pub.asc
EOF

# The main site (docs/) owns the Pages root and a deploy replaces the whole tree, so every deploy
# (pages.yml on a docs change, release.yml on a release) runs this script and merges the two.
cp -a docs/. "$site/"

cat > "$site/install.html" <<HTML
<!doctype html><meta charset="utf-8"><title>scalino package repos</title>
<h1>scalino apt/dnf repos</h1>
<h2>Debian/Ubuntu</h2>
<pre>
sudo curl -fsSLo /etc/apt/sources.list.d/scalino.sources $url/apt/scalino.sources
sudo apt update &amp;&amp; sudo apt install scalino
</pre>
<h2>Fedora/RHEL</h2>
<pre>
sudo curl -fsSLo /etc/yum.repos.d/scalino.repo $url/dnf/scalino.repo
sudo dnf install scalino
</pre>
<h2>openSUSE</h2>
<pre>
sudo zypper addrepo $url/dnf/scalino.repo
sudo zypper install scalino
</pre>
<p>Packages and repo metadata are signed with <a href="scalino-signing-key.pub.asc">this key</a>
(fingerprint $fingerprint).</p>
HTML

echo "OK: $site ready (apt/ with scalino.sources, dnf/ with scalino.repo, scalino-signing-key.pub.asc, install.html, docs/ merged in)"

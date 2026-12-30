#!/usr/bin/env bash
# Builds Scala Native from vendor/scala-native (upstream main at $SCALA_NATIVE_REF plus
# patches/scala-native-*.patch) with its own sbt build and publishes every module the
# toolchain consumes to ~/.ivy2/local/org.scala-native as $SCALA_NATIVE_VERSION. 01-fetch-deps.sh
# resolves them from there, so no released Scala Native jar is used anywhere.
#
# sbt compiles nscplugin against the *published* scala3-compiler, so the hunks that only
# compile against this project's self-hosted dotc (patches/scala-native-*-selfhost.patch) are
# reverted for the duration of the build and restored right after, success or failure.
#
# Also keeps javalib's .tasty files as javalib-tasty.jar next to the published jar: javalib's
# published jar is NIR-only (project/Settings.scala's NIROnlySettings), but the .tasty files
# carry every method body, which the macro interpreter reads for JDK classes
# (Interpreter's JavalibOverlay).
#
# SCALINO_REUSE_PUBLISHED=1 (set by ci.yml on a cache hit for ~/.ivy2/local/org.scala-native,
# keyed on everything that determines these jars) skips the sbt build.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")"
source ./00-env.sh

require sbt

VENDOR="$ROOT/vendor/scala-native"
[[ -d "$VENDOR/.git" ]] || { echo "missing $VENDOR -- run 00b-setup-vendor.sh first" >&2; exit 1; }

IVY="$HOME/.ivy2/local/org.scala-native"
# Modules the toolchain needs (see 01-fetch-deps.sh): the compiler plugin, the runtime libraries,
# and the build/link tools for both the JVM and Scala Native platforms.
PROJECTS=(
  nscplugin3
  util3 utilJVM3 nir3 nirJVM3 tools3 toolsJVM3
  nativelib3 javalibintf javalib3 auxlib3 clib3 posixlib3 windowslib3 scala3lib3
)

if [[ "${SCALINO_REUSE_PUBLISHED:-}" == 1 \
      && -f "$IVY/javalib_native0.5_3/$SCALA_NATIVE_VERSION/jars/javalib-tasty.jar" \
      && -f "$IVY/tools_native0.5_3/$SCALA_NATIVE_VERSION/jars/tools_native0.5_3.jar" ]]; then
  echo "reusing cached Scala Native build from $IVY"
  exit 0
fi

cd "$VENDOR"
REVERTED=()
for p in "$ROOT"/patches/scala-native-*-selfhost.patch; do
  [[ -e "$p" ]] || continue
  git apply -R "$p"
  REVERTED+=("$p")
done

# cd explicitly: an EXIT trap runs after this script's own `cd -` below has left $VENDOR, and a
# failing `git apply` inside a trap does not flip the script's exit code, so a cwd mistake here
# would silently leave the tree unpatched while still reporting success.
restore() {
  cd "$VENDOR"
  for p in "${REVERTED[@]}"; do
    git apply "$p"
  done
}
trap restore EXIT

# project/ScalaNativeBuildInfo.scala reads GITHUB_REF_TYPE/GITHUB_REF_NAME (for Scala Native's own
# release CI: it asserts the pushed tag equals its own version) and CI (stamps "<base>-<date>-<hash>-
# SNAPSHOT"). Our CI sets all of them, which would trip the assertion or change the version that
# versions.env pins, so unset them for this subprocess only.
#
# --server runs sbt in this process instead of handing the commands to a background sbt server
# through sbtn (sbt 2's default). A reused server keeps its own environment (the `env -u` above
# would not reach it), its session settings from earlier runs (a `++` from a previous call
# sticks), and its JVM even after the JDK under it was upgraded in place.
#
# `++ $SCALA_VERSION` builds the Scala 3 modules with our Scala instead of the newest one Scala
# Native supports (ScalaVersions.scala3), which publishes nscplugin_<that version> and scala3lib
# <that version>+...: neither resolves for a toolchain on another Scala (at the v0.5.13 tag both are 3.10.1).
# No `!`: that would also force it onto the Scala 2 projects (scalalib2_13, whose jar scalalib3
# copies specialized classes from), which then fail to compile.
#
# sbt's caches key the libraries' compiles on the compiler plugin's path, not its content: after
# a change to nscplugin, both zinc and sbt's disk cache handed back nativelib/javalib/... compiled
# by the old plugin. So this build has a disk cache of its own, and when the plugin's sources
# change it starts over: that cache wiped, and `clean`.
SBT_CACHE="$VENDOR/.scalino-sbt-cache"
plugin_sources="$(find nscplugin/src -type f -print0 | sort -z | xargs -0 shasum | shasum | cut -d' ' -f1)"
CLEAN=""
if [[ "$(cat "$SBT_CACHE.nscplugin" 2>/dev/null)" != "$plugin_sources" ]]; then
  rm -rf "$SBT_CACHE"
  CLEAN="clean; "
fi
#
# No scaladoc jar for the tools: Scaladoc for Scala 3.10.1 fails to read their TASTy ("illegal
# modifier tag"), upstream main as well, and nothing here uses the docs.
NO_TOOLS_DOC='set LocalProject("tools3") / Compile / packageDoc / publishArtifact := false; set LocalProject("toolsJVM3") / Compile / packageDoc / publishArtifact := false; '
env -u GITHUB_REF_TYPE -u GITHUB_REF_NAME -u GITHUB_REF -u CI \
  sbt --server -batch "set Global / localCacheDirectory := file(\"$SBT_CACHE\"); ++ $SCALA_VERSION; $NO_TOOLS_DOC$CLEAN$(printf '%s/publishLocal; ' "${PROJECTS[@]}")"
echo "$plugin_sources" > "$SBT_CACHE.nscplugin"

_TASTY_CLASSES="$(ls -d javalib/.3/target/scala-*/classes javalib/target/out/native*/scala-*/javalib/classes 2>/dev/null | head -1 || true)"
if [[ -z "$_TASTY_CLASSES" ]]; then
  # sbt 2 keeps outputs under target/out/...; find the javalib classes dir that has .tasty files
  _TASTY_CLASSES="$(find target/out -type d -path '*javalib*' -name classes 2>/dev/null | while read -r d; do
    [[ -n "$(find "$d" -name '*.tasty' -print -quit)" ]] && echo "$d" && break
  done)"
fi
[[ -n "$_TASTY_CLASSES" ]] || { echo "no javalib classes dir with .tasty files under $VENDOR" >&2; exit 1; }
_TASTY_LIST="$(mktemp)"
(cd "$_TASTY_CLASSES" && find . -name '*.tasty' | sed 's|^\./||' | sort) > "$_TASTY_LIST"
[[ -s "$_TASTY_LIST" ]] || { echo "no .tasty files in $_TASTY_CLASSES" >&2; exit 1; }
mkdir -p "$IVY/javalib_native0.5_3/$SCALA_NATIVE_VERSION/jars"
(cd "$_TASTY_CLASSES" && "$JAR" cf "$IVY/javalib_native0.5_3/$SCALA_NATIVE_VERSION/jars/javalib-tasty.jar" @"$_TASTY_LIST")
rm -f "$_TASTY_LIST"
cd - > /dev/null

for m in nscplugin_$SCALA_VERSION nativelib_native0.5_3 javalib_native0.5_3 auxlib_native0.5_3 \
         posixlib_native0.5_3 clib_native0.5_3 tools_native0.5_3 tools_3 nir_native0.5_3 util_native0.5_3; do
  [[ -f "$IVY/$m/$SCALA_NATIVE_VERSION/jars/$m.jar" ]] \
    || { echo "publishLocal succeeded but $IVY/$m/$SCALA_NATIVE_VERSION/jars/$m.jar is missing" >&2; exit 1; }
done
[[ -f "$IVY/scala3lib_native0.5_3/$SN_COMBINED_VERSION/jars/scala3lib_native0.5_3.jar" ]] \
  || { echo "scala3lib_native0.5_3 $SN_COMBINED_VERSION was not published" >&2; exit 1; }
echo "OK: Scala Native $SCALA_NATIVE_VERSION (patched, from source) published to $IVY"

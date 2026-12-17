# tests/nix/run.sh: the flake's mkScalinoApp, as a user's flake calls it, with the scalino in `dist`
# (the commit's, not the release's) and a target that builds the same from any system.
# ./sysroot-sources.json: the hashes of the sysroots whose pins changed since the release
# (build/12-update-nix-sysroot-hashes.sh's, run with this dist), over packaging/nix's. release.yml
# empties it when it updates packaging/nix/sysroot-sources.json for the release.
{ repo, dist }:
let
  flake = builtins.getFlake "path:${repo}/packaging/nix";
  lib = flake.lib.${builtins.currentSystem};
  scalino = lib.mkScalinoPackage (builtins.path { path = /. + dist; name = "scalino-dist"; });
  released = builtins.fromJSON (builtins.readFile "${repo}/packaging/nix/sysroot-sources.json");
  changed = builtins.fromJSON (builtins.readFile ./sysroot-sources.json);
  app = triple: lib.mkScalinoApp {
    inherit scalino;
    sysrootSourceHashes = released // changed;
    pname = "hello";
    src = ./app;
    nativeTargetTriples = [ triple ];
  };
in
{
  cosmo = app "cosmo";
  universal2 = app "universal2-apple-darwin";
}

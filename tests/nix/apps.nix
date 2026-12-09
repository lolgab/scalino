# tests/nix/run.sh: the flake's mkScalinoApp, as a user's flake calls it, with the scalino in `dist`
# (the commit's, not the release's) and a target that builds the same from any system.
{ repo, dist }:
let
  flake = builtins.getFlake "path:${repo}/packaging/nix";
  lib = flake.lib.${builtins.currentSystem};
  scalino = lib.mkScalinoPackage (builtins.path { path = /. + dist; name = "scalino-dist"; });
  app = triple: lib.mkScalinoApp {
    inherit scalino;
    pname = "hello";
    src = ./app;
    nativeTargetTriples = [ triple ];
  };
in
{
  cosmo = app "cosmo";
  universal2 = app "universal2-apple-darwin";
}

// Built by tests/nix/run.sh through the flake's mkScalinoApp
@main def hello(): Unit =
  println(s"nix app ok: ${System.getProperty("os.name")} ${System.getProperty("os.arch")}")

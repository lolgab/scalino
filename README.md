# scalino

[![CI](https://github.com/lolgab/scalino/actions/workflows/ci.yml/badge.svg)](https://github.com/lolgab/scalino/actions/workflows/ci.yml)

scalino builds and runs Scala 3 without a JVM. It is a small
[scala-cli](https://scala-cli.virtuslab.org/) for
[Scala Native](https://scala-native.org/) and [Scala.js](https://www.scala-js.org/):
the commands and the `//> using` directives are the ones you know, but the
compiler, the linker, the build tool and the language server are native
executables. Nothing in a build runs bytecode, and the machine doesn't need
`java`.

```console
$ cat Hello.scala
@main def hello() = println("Hello from native Scala!")

$ scalino Hello.scala
Compiling project (Scala 3.10.1, Scala Native 0.5.13-SNAPSHOT)
Compiled project (Scala 3.10.1, Scala Native 0.5.13-SNAPSHOT)
[info] Linking (multithreadingEnabled=true) (1843 ms)
...
[info] Total (8682 ms)
Hello from native Scala!

$ scalino package Hello.scala -o hello
$ ./hello
Hello from native Scala!
```

dotc is a Scala program, so in principle Scala Native can compile it. In
practice that took the fixes logged in [`docs/findings.md`](docs/findings.md),
and now `scalino-dotc` is dotc compiled by dotc into a native binary. The linker
(`scalino-linkdriver`), the Scala.js linker (`scalino-jslink`), the language
server (`scalino-lsp`) and `scalino` itself are built the same way, from the
patched sources in this repository. The one thing that could not be carried
over is macro expansion: dotc runs a macro by loading its bytecode into the
compiler's own JVM. Here a TASTy interpreter runs it instead.

The compiler, the linker and the language server are profile-guided builds,
which makes them about 11–14% faster ([`docs/pgo.md`](docs/pgo.md)).

## scalino or scala-cli?

If you use scala-cli you already know scalino. `run`, `test`, `package`,
`setup-ide`, `-w`, `--dep` and the `//> using` directives mean the same thing
here, wherever they are implemented, and `scalino-lsp` plays the part of Metals.

What you give up:

- The choice of versions. A scalino release is built from one Scala, one Scala
  Native and one Scala.js, and those are the ones you get. `scalino version`
  prints them.
- The JVM target. Every dependency has to be published for Scala Native or for
  Scala.js.
- Most of scala-cli's commands. The list in [Use](#use) is the whole tool.

What you get is a toolchain with no JDK in it, on your laptop and in CI.
Scala.js builds don't need a JVM either (`//> using platform js` or `--js`),
and a Scala Native server can carry its Scala.js client inside the binary, as
[`examples/client-server`](examples/client-server) does.

## Install

```sh
curl -fsSL https://raw.githubusercontent.com/lolgab/scalino/main/install.sh | bash
```

The script downloads the latest [release](https://github.com/lolgab/scalino/releases)
for your OS and architecture, verifies its checksum and installs `scalino` to
`~/.local/bin`. `$SCALINO_INSTALL_DIR`, `$SCALINO_BIN_DIR` and
`$SCALINO_VERSION` override where it goes and which version it takes.

`scalino upgrade` later replaces it with the latest release (`scalino upgrade
0.0.37` with that one, `--check` only looks). A scalino from Homebrew, apt,
dnf or Nix is upgraded by them.

From v0.0.36 on, every release file also has a signed build provenance
attestation, which says which commit and workflow run built it. To check a file
you downloaded yourself, run `gh attestation verify <file> --repo lolgab/scalino`.

On Windows (x86_64 and arm64), from PowerShell:

```powershell
irm https://raw.githubusercontent.com/lolgab/scalino/main/install.ps1 | iex
```

This installs into `%LOCALAPPDATA%\scalino` and adds it to your `PATH`. It
needs no administrator rights. More in [Windows](#windows).

With [Scoop](https://scoop.sh), install from the manifest that every release
updates:

```powershell
scoop install https://raw.githubusercontent.com/lolgab/scalino/main/packaging/scoop/scalino.json
```

### GitHub Actions

On any runner (Linux, macOS, Windows):

```yaml
- uses: lolgab/scalino/setup-scalino@main
- run: scalino test
```

It installs the latest release, or the one `with: version: 0.0.37` names, puts
`scalino` on the `PATH`, and caches the dependencies and cross-compilation
sysroots scalino downloads (`with: cache: false` turns that off). The cache key
follows `scalino.lock.json`, so commit one ([Hermetic builds](#hermetic--nix-builds))
to get a new cache when the dependencies change; the step's `cache-hit` output
says whether it was restored. Linux and macOS runners already have clang.

### Docker

`ghcr.io/lolgab/scalino` is Debian with scalino and clang, for `linux/amd64`
and `linux/arm64`. Tags are the release versions and `latest`. A static binary
needs nothing around it, so the image you ship can be empty:

```dockerfile
FROM ghcr.io/lolgab/scalino AS build
COPY . .
RUN scalino package . -o /app --native-target-triple "$(uname -m)-unknown-linux-musl"

FROM scratch
COPY --from=build /app /app
ENTRYPOINT ["/app"]
```

For the `app` template of `scalino init` that is a 4 MB image.

### apt and dnf

On Debian and Ubuntu, add the apt repository and install from it:

```sh
sudo curl -fsSLo /etc/apt/sources.list.d/scalino.sources https://lolgab.github.io/scalino/apt/scalino.sources
sudo apt update && sudo apt install scalino
```

On Fedora and RHEL, the same with dnf:

```sh
sudo curl -fsSLo /etc/yum.repos.d/scalino.repo https://lolgab.github.io/scalino/dnf/scalino.repo
sudo dnf install scalino
```

On openSUSE it is `sudo zypper addrepo https://lolgab.github.io/scalino/dnf/scalino.repo`
and then `sudo zypper install scalino`.

The package depends on `clang`, so there is nothing else to install. It goes
to `/usr/lib/scalino/` with symlinks in `/usr/bin/`, for x86_64 and arm64, and
`apt upgrade` or `dnf upgrade` picks up new releases. Packages and metadata are
signed with [this key](https://lolgab.github.io/scalino/scalino-signing-key.pub.asc).
The `.sources` file has the key inside it, which needs apt 2.4 or newer
(Debian 12, Ubuntu 22.04).

This is the install to use in CI on a Debian or Ubuntu image. On a GitHub
Actions `ubuntu` runner:

```yaml
- name: Install scalino
  run: |
    sudo curl -fsSLo /etc/apt/sources.list.d/scalino.sources https://lolgab.github.io/scalino/apt/scalino.sources
    sudo apt-get update
    sudo apt-get install -y scalino
```

In a `debian` Docker image, which has neither `curl` nor CA certificates:

```dockerfile
FROM debian:stable-slim
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl ca-certificates \
 && curl -fsSLo /etc/apt/sources.list.d/scalino.sources https://lolgab.github.io/scalino/apt/scalino.sources \
 && apt-get update \
 && apt-get install -y scalino
```

The repositories hold the latest release only, so they cannot pin an older
version. To stay on one version, use `install.sh` with `$SCALINO_VERSION`.

### What else you need

Every Scala Native build links through clang, so Linux and macOS need
`clang`/`clang++`. macOS has them with the Xcode Command Line Tools; elsewhere
it is `apt install clang` or the equivalent. Windows needs nothing, because
scalino downloads llvm-mingw's clang on the first build.

Scala.js builds need no C toolchain, only `node` (or `deno`, or `bun`) to run
the output. The Scala.js base libraries ship in the tarball, so plain programs
build offline.

You don't need coursier. scalino bundles its `cs` launcher under the name
`scalino-cs` and resolves dependencies with it.

### Other ways to install

Each release has a self-contained tarball for Linux and macOS (x86_64 and
arm64) and a `.zip` for Windows (x86_64 and arm64). It holds the compiler, the
linker, the Scala.js linker, `scalino` and `scalino-lsp`. Extract it and run
`dist/scalino`.

The `.deb` and `.rpm` files that the apt and dnf repositories serve are on
the release page too, if you would rather install one by hand.

With Homebrew, on macOS or Linux:

```sh
brew tap lolgab/tap
brew install lolgab/tap/scalino
```

The formula lives in [lolgab/homebrew-tap](https://github.com/lolgab/homebrew-tap)
and every release updates it.

On Arch, [`scalino-bin`](https://aur.archlinux.org/packages/scalino-bin) is on
the AUR, and every release updates it:

```sh
yay -S scalino-bin    # or paru, or makepkg -si in a clone of the package
```

For Nix there is a [flake](packaging/nix/flake.nix). scalino is not in nixpkgs,
so name the flake:

```sh
nix run 'github:lolgab/scalino?dir=packaging/nix' -- run Hello.scala
nix profile install 'github:lolgab/scalino?dir=packaging/nix'
```

The brew, apt, dnf, Arch and Nix packages install bash, zsh and fish
completions. With `install.sh` or a tarball, `scalino completions install`
writes the script of your shell into your home, and tells you what to add to
`~/.zshrc` or `~/.bashrc` when the shell needs it:

```console
$ scalino completions install
wrote ~/.local/share/zsh/site-functions/_scalino
zsh loads it once ~/.zshrc has these lines (the first one before any compinit):
  fpath=(~/.local/share/zsh/site-functions $fpath)
  autoload -Uz compinit && compinit
```

The first time you run scalino on a terminal with no completions for your
shell, it says so, once. `scalino completions <bash|zsh|fish>` prints a script
to put somewhere else.

## Use

```sh
scalino examples/Hello.scala                                                # run is the default command
scalino run examples/macro-hello/Test.scala examples/macro-hello/Foo.scala  # a real macro
scalino run examples/ --main-class Hello                                    # a whole directory
scalino run examples/Hello.scala -w                                         # watch mode
scalino run examples/Hello.scala --interpret                                # no link step: run on the interpreter
scalino run hello.sc -- some args                                           # a script
scalino repl --dep com.lihaoyi::os-lib::0.11.3                              # REPL, no JVM
scalino test                                                                # munit/utest/scalatest/zio-test
scalino test --coverage --coverage-report html,lcov                         # statement and branch coverage
scalino package examples/Hello.scala -o hello && ./hello
scalino package . --main-class Server,Worker -o bin/                        # one binary per main, each with its own link cache
```

| command | does |
|---|---|
| `run` (default) | compile, link and run |
| `compile` | compile only, no link |
| `package` | link a native binary (or, with `--js`, a JavaScript bundle); `--format` also wraps it as a deb/rpm/tar/docker/brew package ([Packaging](#packaging)) |
| `test` | compile main + test scope, run the tests; `--coverage` measures them ([Coverage](#coverage)) |
| `coverage` | the coverage reports again from the last `--coverage` run |
| `repl` | interactive Scala REPL, interpreted ([REPL and the interpreter](#repl-and-the-interpreter)) |
| `setup-ide` | write the LSP config ([Editor support](#editor-support)) |
| `init` | write the files of a new project from a template ([Starting a project](#starting-a-project)) |
| `deps` | the dependency tree, `why`; `add`, `remove`, `outdated`, `update` edit the `//> using dep` lines ([Dependencies](#dependencies)); `lock` writes `scalino.lock.json` ([Hermetic builds](#hermetic--nix-builds)) |
| `fmt` | format the sources with scalafmt ([Formatting](#formatting)) |
| `publish-local`, `publish` | publish a library to `~/.ivy2/local` or Maven Central ([Publishing libraries](#publishing-libraries)) |
| `sysroot build` | set up a cross-compilation sysroot ([Cross-compilation](#cross-compilation)) |
| `upgrade` | install the latest release ([Install](#install)) |
| `doctor` | check the installation, clang and the caches; its output belongs in a bug report |
| `clean`, `version`, `completions` | what they say |

`scalino --help` lists the commands. `scalino <command> --help` and
`scalino --help-full` list every flag and directive. A mistyped command or
option gets the closest one suggested. The rest of this section is the part
worth reading once.

### Build output

On a terminal a build shows one status line (`Compiling project`,
`Optimizing`, `Linking native code`) that is erased when the step is done, so
a build that works prints nothing but warnings. `-v` prints the whole log, and
so does a redirected stderr, as in CI.

The log goes to stderr, never to stdout: `scalino run . | jq` and
`out="$(scalino run .)"` get only what the program printed.

### Sources

Pass files or directories, in any order. scalino finds the entry point by
itself, whether it is an `@main`, an `extends App` or a `def main`. Files under
`test/` or `src/test/scala/`, and files called `<name>.test.scala`, are test
scope, as in scala-cli. Files under `bench/` and files called
`<name>.bench.scala` are [benchmarks](#benchmarks), files under `fuzz/` and
files called `<name>.fuzz.scala` are [fuzz targets](#fuzzing).

A directory brings in every `.scala` file below it. To leave some out, put
`exclude` in a source, usually `project.scala`:

```scala
//> using exclude data
//> using exclude "**/fixtures"
```

A plain path drops a file or a whole directory. A glob (`*`, `**`, `?`) drops
every file whose path, or one of whose directories, matches it. Both are
relative to the file holding the directive, so they work from any directory.
A file you name on the command line is built even if excluded, so
`scalino run data/build-data.scala` still runs that script on its own.

### Directives

The `//> using` directives include `dep`, `test.dep`, `scala`, `mainClass`,
`options`, `repository`, `resourceDir` and the `native*` family. Each has a
flag that does the same (`--dep`, `-S`, `-O`, `--main-class`, `-w`, `-o`,
`-- <args...>` and so on). Values go unquoted, as in current scala-cli, though
quotes are still accepted:

```scala
//> using dep com.lihaoyi::os-lib::0.11.3
//> using options -Wunused:all -deprecation
//> using nativeMode release-fast
```

`//> using dependsOn ../core` splits a project into modules, each compiled on
its own with its own dependencies. See [Modules](#modules).

### Starting a project

```console
$ scalino init hello
created Main.scala, test/MainTest.scala, .gitignore in hello

  cd hello
  scalino run .
  scalino test
  scalino package . -o hello
```

On a terminal `init` asks which template, with the arrow keys. `-t` names one
and `-y` takes the first:

| template | what you get |
|---|---|
| `app` | a program and a munit test |
| `fullstack` | a Scala Native server with a Scala.js client embedded in its binary ([Server and client without a JVM](#server-and-client-without-a-jvm)) |

Without a directory it writes into the current one. Files that already exist
are left alone.

### Dependencies

A dependency is a `//> using dep` line. You can write it, or let scalino look
the version up:

```console
$ scalino deps add com.lihaoyi::upickle
added com.lihaoyi::upickle::4.4.3 to project.scala
$ scalino deps add --test org.scalameta::munit
added org.scalameta::munit::1.3.6 to project.scala
$ scalino deps add com.lihaoyi::os-lib::0.10.0
added com.lihaoyi::os-lib::0.10.0 to project.scala
$ scalino deps outdated
dependency           current  latest   in
com.lihaoyi::os-lib  0.10.0   0.11.10  project.scala

`scalino deps update` moves them to the latest version
$ scalino deps update
com.lihaoyi::os-lib 0.10.0 -> 0.11.10 in project.scala
$ scalino deps remove os-lib
removed com.lihaoyi::os-lib::0.11.10 from project.scala
```

`org::name` is a Scala library for the platform the project builds for (Scala
Native, or Scala.js with `//> using platform js`), and `org:name` a Java one.
Without a version, `deps add` takes the latest stable one; with a version it also
changes a dependency that is already there. The line goes into `project.scala`
if there is one, into the only source file if there is just one, and into a new
`project.scala` otherwise. `deps outdated` and `deps update` never suggest a release
candidate or a milestone, and leave `toolkit` lines alone.

`scalino deps tree` shows what each dependency pulls in, and `scalino deps why`
shows what pulls a library in:

```console
$ cat project.scala
//> using dep org.typelevel::cats-effect::3.7.1
//> using dep io.circe::circe-generic::0.14.12
//> using dep org.typelevel::cats-core::2.12.0
$ scalino deps tree
Dependencies (Scala Native):
org.typelevel::cats-effect::3.7.1
├── org.typelevel::cats-effect-kernel::3.7.1
│   ├── io.github.cquiroz::scala-java-time::2.6.0
│   │   ├── io.github.cquiroz::scala-java-locales::1.5.4
│   │   │   └── io.github.cquiroz::cldr-api::4.5.0
│   │   │       └── org.portable-scala:portable-scala-reflect_native0.5_2.13:1.1.3
│   │   └── org.portable-scala:portable-scala-reflect_native0.5_2.13:1.1.3
│   ├── org.typelevel::cats-core::2.13.0
│   │   └── org.typelevel::cats-kernel::2.13.0
│   └── org.typelevel::cats-mtl::1.6.0
│       └── org.typelevel::cats-core::2.13.0 (*)
├── org.typelevel::cats-effect-std::3.7.1
│   └── org.typelevel::cats-effect-kernel::3.7.1 (*)
└── org.typelevel::cats-mtl::1.6.0 (*)
io.circe::circe-generic::0.14.12
└── io.circe::circe-core::0.14.12
    ├── io.circe::circe-numbers::0.14.12
    └── org.typelevel::cats-core::2.13.0 (*)
org.typelevel::cats-core::2.12.0 -> 2.13.0 (*)
$ scalino deps why cats-kernel
org.typelevel::cats-kernel::2.13.0
└── org.typelevel::cats-core::2.13.0 (dep, asks for 2.12.0)
    ├── io.circe::circe-core::0.14.12
    │   └── io.circe::circe-generic::0.14.12 (dep)
    ├── org.typelevel::cats-effect-kernel::3.7.1
    │   ├── org.typelevel::cats-effect-std::3.7.1
    │   │   └── org.typelevel::cats-effect::3.7.1 (dep)
    │   └── org.typelevel::cats-effect::3.7.1 (dep)
    └── org.typelevel::cats-mtl::1.6.0
        ├── org.typelevel::cats-effect-kernel::3.7.1 (*)
        └── org.typelevel::cats-effect::3.7.1 (dep)
```

`2.12.0 -> 2.13.0` means that 2.12.0 was asked for and the build gets 2.13.0,
because something else needs the newer one. `(*)` marks a library whose own
dependencies are already shown higher up. `--depth 1` shows only the
dependencies you wrote, `--test` adds the test ones, and `--json` prints the
whole graph for a script. `why` takes `org::name`, `org:name` or just the name,
with `*` if you like (`scalino deps why 'cats-*'`), and looks at the test
dependencies too.

`scalino test` resolves the test dependencies together with the main ones, so a
test gets one version of each library, and `--test` shows that resolution.
`--duplicates` lists the libraries a build still gets twice: a compile-only
dependency at another version than the one the program runs with, or a library
you get for both Scala 3 and 2.13. It exits with 1 when it finds any, so it can
fail a CI job:

```console
$ cat project.scala
//> using dep org.typelevel::cats-effect::3.7.1
//> using compileOnly.dep org.typelevel::cats-core::2.12.0
$ scalino deps tree --duplicates
org.typelevel::cats-core::2.12.0  compile-only dependencies
org.typelevel::cats-core::2.13.0  dependencies

org.typelevel::cats-kernel::2.12.0  compile-only dependencies
org.typelevel::cats-kernel::2.13.0  dependencies
```

The tree comes from the same resolution a build does (coursier, with the same
repositories, and `--offline` works the same way). It only reads POM files, so
it doesn't download any jars, and with a `scalino.lock.json` it reads the graph
recorded there. Libraries scalino brings in itself (the Scala Native runtime,
and the Scala.js library on Scala.js) are left out. When the locale isn't UTF-8
(`LANG=C`), or in the old Windows console, the tree is drawn with `|--` and
`` `-- `` instead; `--charset utf8` or `--charset ascii` picks one.

### Known vulnerabilities

`scalino deps audit` looks every dependency of the build up in the
[OSV database](https://osv.dev), which carries GitHub's security advisories for
Maven artifacts:

```console
$ scalino deps audit
Checking 41 dependencies (Scala Native) against osv.dev (only their group:artifact:version is sent)

org.http4s::http4s-ember-core::0.23.34  (via org.http4s::http4s-ember-server::0.23.34)
  CRITICAL GHSA-8h4c-x2wg-6xp8 (CVE-2026-69204)  Http4s Ember accepts Transfer-Encoding combined with Content-Length (CL.TE request smuggling)
           fixed in 0.23.35, 1.0.0-M47 -- https://osv.dev/vulnerability/GHSA-8h4c-x2wg-6xp8
  HIGH     GHSA-6m4x-pp6q-5jmm (CVE-2026-69202)  Http4s Ember HTTP/2: unbounded inbound body buffering
           fixed in 0.23.35, 1.0.0-M47 -- https://osv.dev/vulnerability/GHSA-6m4x-pp6q-5jmm
...
org.http4s::http4s-ember-server::0.23.34  (dependency)
  HIGH     GHSA-fm4g-76c9-7w69 (CVE-2026-69208)  Http4s: DigestAuth nonce map grows unbounded
           fixed in 0.23.35, 1.0.0-M47 -- https://osv.dev/vulnerability/GHSA-fm4g-76c9-7w69
...
16 vulnerabilities in 4 of 41 dependencies (1 critical, 11 high, 4 medium)
```

Advisories name the JVM artifact (`http4s-ember-core_3`). The code of
`http4s-ember-core_native0.5_3` is the same library built for another platform,
so scalino looks a Scala Native or Scala.js artifact up under both names. The
versions are the ones `scalino.lock.json` pins, or else a fresh resolution; the
Scala Native runtime and Scala library that scalino adds are checked too.
`--test` adds the test dependencies.

It exits with 1 when it finds something, and with 2 when it could not check
(no network, no database), so CI can tell the two apart. `--severity high` fails
only from high up (an advisory that gives no severity counts as medium). To accept one,
give its GHSA or CVE id to `--ignore`, or write it down with the reason in a
source file:

```scala
//> using audit.ignore "GHSA-9xww-74xv-gjfp: we don't use DigestAuth"
```

An ignore that no longer matches anything is pointed out. `--format json` is
for scripts, and on GitHub Actions each finding is also an annotation.

What goes to osv.dev is the group, artifact and version of each dependency, and
nothing else: no project name, no paths. To send nothing at all, download OSV's
Maven database once (about 11 MB) and check against that copy:

```console
$ scalino deps audit --update-db
Downloaded 7372 advisories into ~/.cache/scalino/osv
$ scalino deps audit --offline
```

`--db <dir>` points at a copy somewhere else (`all.zip` and `index.tsv` as
`--update-db` writes them, or a directory of OSV `.json` files, such as an
internal mirror). The check itself is the same as osv.dev's: the two gave the
same 16 findings on the project above.

`scalino deps sbom` prints a [CycloneDX](https://cyclonedx.org) 1.5 bill of
materials, and `scalino package --sbom -o app` writes `app.cdx.json` next to the
binary. Each dependency is there with its purl and the SHA-256 of its jar (from
the lockfile, or the coursier cache), as is the runtime scalino links in, and
which artifact depends on which. Test dependencies are not part of the binary
and are left out (`deps sbom --test` adds them).

`scalino deps lock` and `scalino package` run the same check when they are done,
as a warning:

```console
$ scalino deps lock
scalino: locking org.http4s::http4s-ember-server::0.23.34, org.http4s::http4s-dsl::0.23.34
Wrote scalino.lock.json (32 artifacts in 1 dependency set(s))
scalino: warning: 16 known vulnerabilities in the dependencies (1 critical, 11 high, 4 medium)
  org.http4s::http4s-ember-core::0.23.34: GHSA-8h4c-x2wg-6xp8 (critical) and 11 more, fixed in 0.23.35
  org.http4s::http4s-core::0.23.34: GHSA-3j86-pj9g-jchr (high) and 1 more, fixed in 0.23.35
  org.http4s::http4s-ember-server::0.23.34: GHSA-fm4g-76c9-7w69 (high), fixed in 0.23.35
  org.http4s::http4s-server::0.23.34: GHSA-crq5-92j2-j7wv (medium), fixed in 0.23.35
  `scalino deps audit` for the details, `--no-audit` or `//> using audit.warn false` to not check here
```

They never fail because of it, and when the check can't be made (no network)
they say so in one line. They use the downloaded database when there is one,
and osv.dev otherwise, with a short timeout. They don't check on CI (when `CI` is set),
where `deps audit` is the step to run; `SCALINO_AUDIT=1` turns it on there, and
`--no-audit`, `SCALINO_AUDIT=0` or this line in a source file turn it off:

```scala
//> using audit.warn false
```

### Formatting

`scalino fmt` is scalafmt. scalafmt is published for Scala Native, so scalino
links the version your `.scalafmt.conf` names into a binary the first time you
use it (about a minute) and keeps it in `~/.cache/scalino/tools`. After that
there is nothing to wait for.

```console
$ cat .scalafmt.conf
version = "3.11.5"
runner.dialect = scala3
$ scalino fmt --list
Main.scala
$ scalino fmt
$ scalino fmt --test
All files are formatted with scalafmt :)
```

The options are scalafmt's own: `--test` for CI, `--list`, `--stdin`,
`--mode changed`, files and directories. Without a `.scalafmt.conf` the latest
scalafmt formats with its defaults for Scala 3. scalafmt has a Scala Native
build from 3.8.4 on, so an older `version` does not work here.

### Lint

`scalino lint` compiles the main and test sources with the compiler's own
checks turned on (`-Wall -deprecation -feature`) and fails if there is any
warning. That covers unused imports, privates, locals, parameters and pattern
variables, discarded non-Unit values, `toString` in string interpolations,
`@nowarn` that silences nothing, deprecations and the rest of `-Wall`.

```console
$ scalino lint
[warn] ./Main.scala:8:22
[warn] unused value of type List[Int]
[warn]     List(1, 2, 3).map(_ * 2)
[warn]     ^^^^^^^^^^^^^^^^^^^^^^^^
[warn] ./Main.scala:1:33
[warn] unused import
[warn] import scala.collection.mutable.ListBuffer
[warn]                                 ^^^^^^^^^^
...
[warn] ./Main.scala:13:22
[warn] interpolation uses toString
[warn]     println(s"hello $user, you rolled ${roll(new Random)}")
[warn]                      ^^^^
5 warnings in 1 file (2 can be fixed with `scalino lint --fix`)
$ echo $?
1
$ scalino lint --fix
Fixed 1 file:
  ./Main.scala  -2 +1
       1 - import scala.collection.mutable.ListBuffer
       2 - import java.util.{UUID, Random}
       1 + import java.util.Random
...
3 warnings in 1 file
```

`--fix` applies what the compiler knows how to rewrite (for now, that's
removing unused imports), then reports what is left. A file is only rewritten
when the whole project compiles.

To add a check or silence one for the whole project:

```scala
//> using lint.options -Wsafe-init
//> using lint.options "-Wconf:msg=interpolation uses toString:s"
```

and `@nowarn("msg=...")` for a single place. Your `//> using options` apply
too. Under GitHub Actions each warning also becomes an annotation on the pull
request.

Any warning fails the command. To get there step by step, allow some:

```console
$ scalino lint --max-warnings 5
...
3 warnings in 3 files, 5 allowed (2 can be fixed with `scalino lint --fix`)
$ echo $?
0
```

`//> using lint.maxWarnings 5` does the same from a source file, and
`--warn-only` reports without ever failing.

`scalino setup-ide` gives the editor the same options, so it shows these
warnings as you type, and the compiler's fixes (removing an unused import)
come up as quick fixes. `scalino compile` and `run` don't see them.

Lint compiles into a directory of its own, so it doesn't throw away the
incremental state of your normal build, and it is incremental itself: it
compiles the files that changed and every file that uses something they
define, and shows the warnings it found last time for the rest. On an 80-file
project a second run with nothing changed takes half a second instead of 30.
`--no-incremental` compiles everything.

There is no scalafix: it runs on the JVM only, and its rules load classes at
run time, which a native binary can't do.

`scalino migrate` moves Scala 2 code, or code written for an older Scala 3, to
this version with the compiler's migration rewrites:

```console
$ scalino migrate
Rewrote 1 file:
  ./Shapes.scala  -5 +5
       2 -   def area(shapes: List[_]): Int = shapes.size
       3 -   def log(msg: String) { println(msg) }
       4 -   def largest(xs: List[Int])(implicit ord: Ordering[Int]) = xs.max(ord)
       2 +   def area(shapes: List[?]): Int = shapes.size
       3 +   def log(msg: String): Unit = { println(msg) }
       4 +   def largest(xs: List[Int])(implicit ord: Ordering[Int]) = xs.max(using ord)
       6 -     log("max " + largest(List(3, 1, 2))(Ordering.Int))
       7 -     println('done)
       6 +     log("max " + largest(List(3, 1, 2))(using Ordering.Int))
       7 +     println(Symbol("done"))
```

It changes the files in place, so commit first. What it can't rewrite (a type
error, say) is reported, and nothing is changed until that is fixed by hand.
`--future` goes one step further, to what the next Scala versions will
deprecate (`(using ord: Ordering[Int])`, `for x <- xs yield ...`).

### Tests

The test framework is detected from the classpath, so anything with a Scala
Native port works.

```console
$ cat test/FibSuite.scala
//> using test.dep org.scalameta::munit::1.2.1

class FibSuite extends munit.FunSuite:
  test("fib(10) is 55"):
    assertEquals(fib(10), BigInt(55))
  test("fib(0) is 0"):
    assertEquals(fib(0), BigInt(0))

$ scalino test .
...
FibSuite:
  + fib(10) is 55 0.000s
  + fib(0) is 0 0.000s
scalino: 2 passed, 0 failed, 0 errored, 0 skipped
```

`--test-only <glob>` leaves the other suites out of the link altogether, and
anything after `--` goes to the framework.

### Benchmarks

`scalino bench` is the `cargo bench` of a scalino project. Benchmarks live in
`<name>.bench.scala` files or under `bench/` (or `benches/`), which `run`,
`test` and `package` leave out. A group of them is an object extending
`scalino.bench.Benchmarks`, a small library `bench` compiles in with them:

```console
$ cat bench/Sorting.scala
import scalino.bench.*

object Sorting extends Benchmarks:
  val data = Array.fill(10_000)(scala.util.Random.nextInt())
  bench("sorted")(data.sorted)
  bench("sort in place", data.clone())(a => java.util.Arrays.sort(a))

object Fib extends Benchmarks:
  bench("fib(1000)")(fib(1000))

$ scalino bench --save main
...
Running benchmarks (release-fast)
Fib/fib(1000)             30.50 µs/op  ±0.8%   126.2 KiB/op
Sorting/sorted            307.5 µs/op  ±0.9%    89.9 KiB/op
Sorting/sort in place     305.9 µs/op  ±1.2%    50.8 KiB/op
Saved as 'main' (.scalino-build/bench/main.tsv)

$ scalino bench --only Sorting --compare main
...
compared with main
Sorting/sorted            309.8 µs/op  ±1.5%    90.2 KiB/op  +0.7% (no change)
Sorting/sort in place     309.7 µs/op  ±1.5%    51.1 KiB/op  +1.2% (no change)
```

The second form of `bench` builds a fresh input for every call, outside the
timing, for a body that changes what it gets. What a body returns is kept, so
the optimizer can't throw the work away; inside a body,
`Blackhole.consume(x)` keeps a value the same way (it costs about a
nanosecond).

Each benchmark is warmed up for 300ms, then timed for 1s in 20 samples
(`--warmup`, `--time`, `--samples`). The table has the median time per call,
the spread of the samples and the bytes allocated per call. The program is
linked in `release-fast` mode, as timings of a debug build tell you little; a
`//> using nativeMode` or `--native-mode` wins.

Every run is kept as the baseline `last`, and `--save <name>` keeps one under
a name, in `.scalino-build/bench/` (an upgrade of scalino keeps them, `scalino
clean` doesn't). `--compare <name>` adds the change of the median: it counts as
faster or slower when it is over 2% (`--noise`) and the two runs' samples differ
by a Mann-Whitney test. Under `bench -w` each run is compared with the one
before. `--only` takes part of an id (`Sorting/`) or a glob (`'*/sort*'`),
`--list` prints the ids, and `--format json` writes the results to stdout, with
the table on stderr.

In CI, `--fail-on-regression` makes `--compare` exit with 1 when a benchmark
got slower by a change that counts, and names it. Here `sorted` now sorts
twice:

```console
$ scalino bench --only Sorting --compare main --fail-on-regression
...
compared with main
Sorting/sorted            600.0 µs/op  ±1.0%   179.6 KiB/op  +97.9% slower
Sorting/sort in place     296.9 µs/op  ±1.5%    50.7 KiB/op  -1.7% (no change)
regressed against main: Sorting/sorted (+97.9%)
```

A shared CI runner is noisy, so give it a wider `--noise` than your laptop.

`--js` runs the benchmarks on node (or `--js-runtime`), linked with
fullLinkJS. Each one runs in a node process of its own, as JMH forks a JVM:
in a shared process, V8 compiles a later benchmark's code with what it learned
from the earlier ones, and its times depend on the order. That costs a node
start per benchmark, about 90ms on a laptop. The warm-up is 1s there, to leave V8
time to optimize, and there is no allocation column:

```console
$ scalino bench --js --only Sorting
...
Running benchmarks (Scala.js fullLinkJS on node)
Sorting/sorted            2.177 ms/op  ±0.2%
Sorting/sort in place     2.177 ms/op  ±0.3%
```

A baseline remembers its platform, and a Scala.js run won't compare with a
Scala Native one.

### Coverage

`--coverage` builds the program with the Scala 3 compiler's coverage
instrumentation (`-coverage-out`, the data format scoverage reads), runs it and
prints what ran:

```console
$ scalino test --coverage
...
calc.CalcTest:
  + abs 0.00s
  + classify 0.00s
scalino: 2 passed, 0 failed, 0 errored, 0 skipped

File        Stmts  Miss  Branch  BrMiss  Cover  Missing
-------------------------------------------------------
Calc.scala     18     8       6       3  55.6%  9, 11-13
Main.scala      3     3       0       0   0.0%  3
-------------------------------------------------------
TOTAL          21    11       6       3  47.6%
Branches: 3/6 (50.0%), lines: 4/9 (44.4%)
```

The suites themselves are not measured: sources under a `test` directory,
`*.test.scala` files and any file declaring a test class are compiled without
instrumentation. `dependsOn` modules are measured along with the project, and
`run --coverage` does the same for a plain program run. Instrumented classes
live next to the normal ones, so going back and forth between `scalino test`
and `scalino test --coverage` doesn't throw away either incremental build.

`--coverage-report` writes files into `coverage/` (`--coverage-dir` to move
it): `html`, `lcov` (`lcov.info`), `cobertura` (`cobertura.xml`), `scoverage`
(`scoverage.xml`, the same report sbt-scoverage writes) and `json`. The first
four are what Codecov, Codacy, Coveralls, GitLab and the editor coverage
plugins read. `scalino coverage` prints the table and writes the reports again
from the last run without rebuilding anything.

`--coverage-fail-under 80` makes the command exit with 1 when statement
coverage is below 80%, and so do `--coverage-fail-under-branches` (branches)
and `--coverage-fail-under-file` (any single file). Each has a directive, so a
project can carry its own policy:

```scala
//> using coverage.failUnder 80
//> using coverage.report html lcov
//> using coverage.exclude "generated/**"
//> using coverage.excludeClass ".*BuildInfo"
```

Code between `// $COVERAGE-OFF$` and `// $COVERAGE-ON$` is left out. scala-cli
has no coverage command of its own (it passes `-coverage-out` through), so the
flags follow cargo-llvm-cov and coverage.py instead.

Scala.js is measured too (`--js`, on node, bun or deno), with the same
statements as on Scala Native. Under `run -w --coverage` the table is printed
each time the program ends: on its own, when it is stopped for a rebuild, or on
Ctrl+C, which suits a server you poke at by hand. `--interpret` isn't supported.

### Profiling

`--profile` runs the program with Scala Native's sampling profiler switched on
and writes a flamegraph when it exits. Nothing else to install, and no root:

```console
$ scalino run . --profile
...
done 332946716

CPU profile: 1.99 s on 4 threads, 262 samples
    self   total  function
   69.3%   69.3%  Main$.fib(Int)
   12.4%   21.6%  java.util.ArraysSpecializedMethods.pdqPartitionRight(Array[Int], Int, Int, Ptr, Ptr)
    8.4%   30.1%  java.util.ArraysSpecializedMethods.pdqLoop(Array[Int], Int, Int, Int, Boolean, Ptr, Ptr)
    5.7%    5.7%  scala.scalanative.unsafe.Ptr.rawptr
    1.5%    2.3%  scalanative_GC_alloc_small
...
Flamegraph: ./profile/cpu.html
Also ./profile/cpu.speedscope.json (speedscope.app) and ./profile/cpu.folded
For file and line numbers, build with --native-debug-info
```

`profile/cpu.html` is a self-contained flamegraph: click a frame to zoom in,
type a regex to see how much time matches it. The same samples go to
`cpu.speedscope.json`, which [speedscope](https://www.speedscope.app) opens
with its time-order and left-heavy views, and to `cpu.folded`, the collapsed
stacks `flamegraph.pl` and inferno read. `--profile-dir` puts them somewhere
else.

Every 10 ms of CPU time a thread uses, the profiler records its stack,
weighing the sample by the CPU time the thread used since its last one. That
is Go's rate, 100 a second, and costs one or two percent; for a short run that
gives too few samples, `--profile-rate 1000` takes ten times as many. Threads
that are blocked don't show up, so this is where the CPU goes, not where the
program waits. The program is built in `release-fast` unless `--native-mode`
says otherwise: a debug build's profile says little about the optimized one.
Without debug info, inlined methods are part of their caller's frame.

With `--native-debug-info` the functions get the file and line they start
at, and a second table shows the lines the samples are on. Methods inlined
by LLVM come back as frames of their own:

```console
$ scalino run . --profile --native-debug-info
...
CPU profile: 1.99 s on 8 threads, 277 samples
    self   total  function
   69.7%   69.7%  Main$.fib(Int) Main.scala:10
    9.9%   28.9%  java.util.ArraysSpecializedMethods.pdqLoop(Array[Int], Int, Int, Int, Boolean, Ptr, Ptr) ArraysSpecializedMethods.scala:2951
    9.3%   19.0%  java.util.ArraysSpecializedMethods.pdqPartitionRight(Array[Int], Int, Int, Ptr, Ptr) ArraysSpecializedMethods.scala:2846
    7.8%    7.8%  scala.scalanative.unsafe.Ptr.rawptr Ptr.scala:21
...
    self  line
   69.7%  Main.scala:10                        Main$.fib(Int)
    3.9%  Ptr.scala:25                         scala.scalanative.unsafe.Ptr.rawptr
    3.9%  ArraysSpecializedMethods.scala:2700  java.util.ArraysSpecializedMethods.pdqLoop(Array[Int], Int, Int, Int, Boolean, Ptr, Ptr)
```

The lines come from `llvm-symbolizer`, or from `atos` on macOS and
`addr2line` on Linux when it isn't installed. Debug info makes the link
slower (by about half on a small program), so `--profile` doesn't turn it on.

`--profile=alloc` records where memory is allocated instead, about every
512 KiB a thread allocates, and the table and flamegraph count bytes:

```console
$ scalino run . --profile=alloc
...
Allocation profile: 1.91 GiB allocated on 1 thread, sampled every 512.0 KiB (3877 samples)
    self   total  function
   80.7%   80.7%  Main$.big
   19.2%   19.2%  Main$.small
```

`scalino test --profile` profiles the test run. The profile is written when
the program exits: at the end of `main`, on `System.exit`, or on Ctrl+C; a
program killed with SIGKILL leaves none. Under `run -w` you get one each time
the program ends, also when it is restarted after an edit.

The profiler is part of the runtime and starts when `SCALANATIVE_PROFILE`
names a file, so a binary from `scalino package` can be profiled too, wherever
it runs:

```console
$ SCALANATIVE_PROFILE=prof.txt ./myapp
$ scalino profile prof.txt
```

`scalino profile` with no file reports the last `--profile` run again.
`SCALANATIVE_PROFILE_HZ=<n>` sets the rate there, and
`SCALANATIVE_PROFILE_ALLOC=<bytes>` samples allocations instead. It works on macOS and Linux, on arm64 and x86_64. Not on
Windows, Cosmopolitan binaries or Scala.js; for the latter, node's
`--cpu-prof` writes a profile Chrome's DevTools open.

### Sanitizers

`--sanitize address`, `--sanitize thread` and `--sanitize undefined` build the
program with one of clang's sanitizers, for `run`, `test` and `package`.
`run` and `test` print the reports with Scala names. `--sanitize` also turns on
debug info, so the reports point at file and line (`--native-debug-info=false`
leaves it out):

```console
$ scalino run --sanitize address Main.scala
==58856==ERROR: AddressSanitizer: heap-buffer-overflow on address 0x6040000003f8 at pc 0x000104c112f0 bp 0x00016b39e640 sp 0x00016b39e638
WRITE of size 4 at 0x6040000003f8 thread T0
    #0 0x000104c112ec in Main$.fill(Ptr, Int)+0xd0 (bin:arm64+0x1001b12ec)
    #1 0x000104c11364 in Main$.main(Array[String])+0x40 (bin:arm64+0x1001b1364)
    #2 0x000104c11210 in Main.main(Array[String])+0x14 (bin:arm64+0x1001b1210)
    #3 0x000104c11460 in main+0x9c (bin:arm64+0x1001b1460)
    #4 0x00019bb86b94 in start+0x17b8 (dyld:arm64e+0x6b94)

0x6040000003f8 is located 0 bytes after 40-byte region [0x6040000003d0,0x6040000003f8)
...
```

That is `fill` writing one `Int` past the 40 bytes it got from `malloc`. What
each one is good for:

- **address** catches out-of-bounds accesses and use-after-free on memory from
  `malloc`, `stackalloc` and C code, through `Ptr` or `@extern` calls. It
  doesn't look into the GC's heap: Scala objects and arrays are bounds-checked
  anyway. `Zone` allocates small blocks out of bigger ones, so an overflow
  inside a zone goes unnoticed; a large `alloc` is its own `malloc` and is
  checked. Exceptions have no stack traces in these builds. Exits with 1.
- **thread** reports data races: two threads touching the same field or array
  element, at least one writing, with nothing ordering them. `@volatile`,
  atomics, `synchronized`, locks, `Thread.start`/`join` and the like count as
  ordering. Exits with 66.
- **undefined** checks the project's own C code (signed overflow, shifts out of
  range, misaligned pointers and the rest of clang's list). Scala code has
  nothing for it to check, and Scala Native's runtime C is left out. It stops
  at the first error and exits with 1; `UBSAN_OPTIONS=halt_on_error=0` reports
  each one and goes on.

```console
$ scalino run --sanitize thread Main.scala
==================
WARNING: ThreadSanitizer: data race (pid=59179)
  Read of size 4 at 0x00030000a234 by thread T2:
    #0 Main$package$.$anonfun$1$$anonfun$1$$anonfun$1(Counter, Int) <null> (bin:arm64+0x10014c474)
    #1 Main$package$$$Lambda$4.apply$mcVI$sp(Int) <null> (bin:arm64+0x10014ca88)
    #2 scala.runtime.java8.JFunction1$mcVI$sp.apply(Object) <null> (bin:arm64+0x1002a1580)
    #3 scala.collection.immutable.Range.foreach(Function1) <null> (bin:arm64+0x1000f2474)
...
  Previous write of size 4 at 0x00030000a234 by thread T1:
    #0 Main$package$.$anonfun$1$$anonfun$1$$anonfun$1(Counter, Int) <null> (bin:arm64+0x10014c48c)
...
1345334
ThreadSanitizer: reported 2 warnings
```

That's two threads doing `c.n += 1` on one `var` a million times each, ending
at 1345334 instead of 2000000. `scalino test --sanitize thread` runs the
suites the same way, so a race in the code under test fails the build in CI
even when the assertions pass.

What they cost in CPU time, on a program with four threads that allocates,
sorts arrays and fills `malloc`ed memory (Apple M-series, and Linux arm64 under
Docker on the same machine):

| | debug | release-fast |
|---|---|---|
| address | 1.4x (macOS), 1.6x (Linux) | 1.8x (macOS), 3.7x (Linux) |
| undefined | no difference | 1.1-1.2x |
| thread | 10x | 30-50x |

Thread costs the most where a release build is fastest: in a tight loop over
an array each element access becomes a call into the sanitizer's runtime.

`ASAN_OPTIONS`, `TSAN_OPTIONS` and `UBSAN_OPTIONS` work as usual. `//> using nativeSanitize thread` does the same as the flag. Builds are
for this machine only (no `--native-target-triple`), not on Windows, and not
for Scala.js. On Linux, clang's sanitizer runtimes are a separate package on
some distributions: `apt install libclang-rt-18-dev` on Ubuntu 24.04.

### Fuzzing

`scalino fuzz` is the `cargo fuzz` of a scalino project, on LLVM's libFuzzer.
Fuzz targets live in `<name>.fuzz.scala` files or under `fuzz/`, which `run`,
`test` and `package` leave out. A target is an object extending
`scalino.fuzz.FuzzTarget`, a small library `fuzz` compiles in with them, and
its `fuzz` method should take any input without failing:

```console
$ cat Tlv.scala
object Tlv:
  /** Type-length-value records: a type byte, a length byte, then that many bytes. */
  def decode(data: Array[Byte]): List[(Int, Array[Byte])] =
    val out = List.newBuilder[(Int, Array[Byte])]
    var i = 0
    while i + 1 < data.length do
      val tpe = data(i) & 0xff
      val len = data(i + 1) & 0xff
      out += tpe -> Array.tabulate(len)(k => data(i + 2 + k))
      i += 2 + len
    out.result()

$ cat fuzz/TlvFuzz.scala
object TlvFuzz extends scalino.fuzz.FuzzTarget:
  def fuzz(data: Array[Byte]): Unit = Tlv.decode(data)

$ scalino fuzz
...
Fuzzing TlvFuzz (corpus fuzz/corpus/TlvFuzz, release-fast, --sanitize address; Ctrl+C stops)
...
#2	INITED cov: 10 ft: 10 corp: 1/1b exec/s: 0 rss: 45Mb
scalino fuzz: the target threw java.lang.ArrayIndexOutOfBoundsException: Index 2 out of bounds for length 2
	(no stack trace with AddressSanitizer: replay the input with --sanitize none for one)
...
artifact_prefix='fuzz/artifacts/TlvFuzz/'; Test unit written to fuzz/artifacts/TlvFuzz/crash-71853c6197a6a7f222db0f1978c7cb232b87c5ee
Base64: Cgo=
fuzz: TlvFuzz failed, the input is in fuzz/artifacts/TlvFuzz/crash-71853c6197a6a7f222db0f1978c7cb232b87c5ee
  replay it:   scalino fuzz TlvFuzz fuzz/artifacts/TlvFuzz/crash-71853c6197a6a7f222db0f1978c7cb232b87c5ee
  shrink it:   scalino fuzz TlvFuzz --minimize fuzz/artifacts/TlvFuzz/crash-71853c6197a6a7f222db0f1978c7cb232b87c5ee

$ scalino fuzz TlvFuzz --sanitize none fuzz/artifacts/TlvFuzz/crash-71853c6197a6a7f222db0f1978c7cb232b87c5ee
...
scalino fuzz: the target threw java.lang.ArrayIndexOutOfBoundsException: Index 2 out of bounds for length 2
	at scala.scalanative.runtime.package$.throwOutOfBounds(Unknown Source)
	at Tlv$.decode(Unknown Source)
fuzz: TlvFuzz crashed on fuzz/artifacts/TlvFuzz/crash-71853c6197a6a7f222db0f1978c7cb232b87c5ee
```

Two bytes were enough: type 10, a length of 10, and nothing after them. The
decoder trusts the length byte. The build has AddressSanitizer (more on that
below), and Scala Native has no stack traces in such a build, hence the replay
with `--sanitize none`.

libFuzzer calls `fuzz` with input after input, keeps the ones that reach code
no earlier input reached, and builds new ones from those. Coverage comes from
clang's instrumentation of the whole program, the standard library included;
Scala Native's runtime and GC are left out, as when a collection runs has
nothing to do with the input. An exception escaping `fuzz` stops the run, and so do a
crash, a sanitizer report, an input that takes longer than libFuzzer's
`-timeout` (1200s unless you pass a smaller one) and running out of memory.
The input that did it goes to `fuzz/artifacts/<target>/`. `scalino fuzz
<target> <files...>` runs the target once on each file, `--minimize` looks
for a smaller input that fails the same way (for 60s, or `--time`).

The inputs worth keeping are the corpus, `fuzz/corpus/<target>/`. Each run
starts from it, so commit it, and put seed inputs there: a few real files
get libFuzzer much further than starting from nothing. Without `--time` or
`--runs` a run goes on until Ctrl+C. `--jobs <n>` fuzzes in n processes
sharing the corpus, and anything after `--` goes to libFuzzer: `-- -dict=fuzz/keywords.dict` for a
dictionary, `-- -timeout=5` for a tighter time limit per input.

For a target that needs more than bytes, `scalino.fuzz.Input` reads typed
values off the front of the input, and gives zeros and empty values once it
runs out:

```scala
object QueryFuzz extends scalino.fuzz.FuzzTarget:
  def fuzz(data: Array[Byte]): Unit =
    val in = scalino.fuzz.Input(data)
    val limit = in.int(0, 100)
    val desc = in.boolean()
    Query.parse(in.string(64)).sorted(desc).take(limit)
```

The program is linked in `release-fast` mode, with AddressSanitizer, as
cargo fuzz does: memory errors in C code and in `Ptr`, `stackalloc` and
`Zone` code are bugs it finds too (see [Sanitizers](#sanitizers) for what
that does and doesn't cover). Here a four-byte tag turns off a length check
before a copy into a 16-byte `stackalloc` buffer:

```console
$ scalino fuzz HeaderFuzz
...
Fuzzing HeaderFuzz (corpus fuzz/corpus/HeaderFuzz, release-fast, --sanitize address; Ctrl+C stops)
...
=================================================================
==4915==ERROR: AddressSanitizer: stack-buffer-overflow on address 0x00016ce19bf0 at pc 0x000103218fe4 bp 0x00016ce19b70 sp 0x00016ce19b68
WRITE of size 1 at 0x00016ce19bf0 thread T0
    #0 0x000103218fe0 in Header$.read(Array[Byte]) /private/tmp/claude-501/s/646750587720/scratchpad/fz2/.scalino-build/ScalinoCliFuzzMain/link/native/sources/nativelib_native0.5_3/scala/scalanative/unsafe/Tag.scala:111:16
    #1 0x0001032192c0 in HeaderFuzz$.fuzz(Array[Byte]) /private/tmp/claude-501/s/646750587720/scratchpad/fz2/Header.fuzz.scala:3:20
...
SUMMARY: AddressSanitizer: stack-buffer-overflow /private/tmp/claude-501/s/646750587720/scratchpad/fz2/.scalino-build/ScalinoCliFuzzMain/link/native/sources/nativelib_native0.5_3/scala/scalanative/unsafe/Tag.scala:111:16 in Header$.read(Array[Byte])
...
fuzz: HeaderFuzz failed, the input is in fuzz/artifacts/HeaderFuzz/crash-33a4a6c700d8d3a8be956a0b8d5d3dd8b23d9566
  replay it:   scalino fuzz HeaderFuzz fuzz/artifacts/HeaderFuzz/crash-33a4a6c700d8d3a8be956a0b8d5d3dd8b23d9566
  shrink it:   scalino fuzz HeaderFuzz --minimize fuzz/artifacts/HeaderFuzz/crash-33a4a6c700d8d3a8be956a0b8d5d3dd8b23d9566

$ scalino fuzz HeaderFuzz --minimize fuzz/artifacts/HeaderFuzz/crash-33a4a6c700d8d3a8be956a0b8d5d3dd8b23d9566
...
Smallest crashing input: fuzz/artifacts/HeaderFuzz/minimized-from-d32323b0b4d47282cad68b4f3be6b306ddbd8515 (22 bytes, from 55)
```

Four tag bytes, a length and 17 bytes: one more than the buffer holds. (The
`Tag.scala` line is where `buf(i) = ...` ends up, inlined from Scala Native's
`Ptr` update.)

`--sanitize undefined` builds with that sanitizer instead, and
`--sanitize none` with none, for 10-15% more inputs a second; `--native-mode`
picks another mode.

libFuzzer finds most bugs from coverage alone, but two kinds of comparison
hold it up. Bytes compared with constants, a format's magic number say, may
take libFuzzer's value profile, `-- -use_value_profile=1`, which counts a
comparison that comes closer to equal as progress. A keyword compared as a
`String` takes a dictionary entry (`-- -dict=fuzz/keywords.dict`) or a seed
input that has it: Scala strings are UTF-16, and what libFuzzer learns from
`memcmp` doesn't map back to the input's bytes.

How fast it goes depends on the target. On an M-series Mac, a target that
splits, groups and sorts strings for every input runs about 17,000 inputs a
second, a small one that looks at a few bytes about 75,000; with
`--sanitize none`, 10-15% more. libFuzzer comes with clang's compiler-rt:
Homebrew's llvm has it, Apple's clang doesn't, and on Debian and Ubuntu it is
in `libclang-rt-<version>-dev`. Linux and macOS, for this machine, not
Scala.js.

### Toolkits

`//> using toolkit default` adds the [Scala Toolkit](https://docs.scala-lang.org/toolkit/introduction.html)
(os-lib, upickle, sttp) to the build and `toolkit-test` (munit) to the tests,
so the examples from the toolkit tutorials build as they are. The syntax is
scala-cli's: a version, `default` (a version pinned in scalino, 0.9.2 for now)
or `latest`, optionally prefixed by an organization. `typelevel:` is short for
`org.typelevel`, the [Typelevel Toolkit](https://typelevel.org/toolkit/):

```scala
//> using toolkit default             // org.scala-lang::toolkit::0.9.2
//> using toolkit typelevel:default   // org.typelevel::toolkit::0.2.0
//> using toolkit com.example:1.0     // com.example::toolkit::1.0 and toolkit-test
//> using test.toolkit default        // only toolkit-test, in test scope
```

On the Typelevel Toolkit, three macros don't expand yet: circe's
`derives Codec.AsObject`, http4s's `uri"..."` literal, and weaver's test
source positions, which leaves weaver suites unusable for now. Write the codec
with `Codec.forProduct*` and parse the URI with `Uri.unsafeFromString`; the
rest (cats-effect, fs2, decline, the Ember client) runs.

The Scala Toolkit's sttp links libcurl and libidn2. On Linux, install their
development packages (`apt install libcurl4-openssl-dev libidn2-dev`).

### Incremental builds and the warm compiler

Sources that didn't change are reused from the last build (`--no-incremental`
turns that off). Resolved classpaths and build output are cached in
`.scalino-build/`.

Builds compile through a background `scalino-dotc` that keeps the compiler and
the loaded dependencies in memory. It serves `-w` rebuilds and separate
commands alike, so a small edit recompiles in a fraction of the cold time.
There is one per build directory, each exits after 15 idle minutes, and at most
3 run at once. `scalino daemon status` lists them, `scalino daemon stop` stops
the ones building the current directory and `scalino daemon stop all` every
one. `--no-daemon` or `SCALINO_DOTC_DAEMON=0` turns the daemon off, and it is
off by default when `$CI` is set.

`.scalino-build/` belongs to the scalino that made it. After an upgrade the
next build empties it and starts over, since classes and object files from two
versions do not mix.

### Debug info

Binaries carry no source-level debug info (DWARF) unless you ask. Pass
`--native-debug-info` or `//> using nativeDebugInfo true` and lldb, gdb and
profilers show Scala sources and line numbers.

On macOS the debug info is not in the binary but in a `.dSYM` directory next
to it: `scalino package -o app --native-debug-info` writes `app` and
`app.dSYM`, and the two go together. The dSYM also carries Scala Native's LLDB
script, which LLDB offers to load when it opens `app`; say yes once with
`settings set target.load-script-from-symbol-file true` in `~/.lldbinit`. On
Linux the debug info stays inside the binary, and the script is
`share/lldb/ScalaNativeLLDBFormatter.py` in the scalino installation:
`command script import` it. The `tar`, `deb`, `rpm` and other `--format`
archives hold the binary only.

### Debugging

`scalino debug` builds with debug info, in debug mode and without the
optimizer, and runs the program under LLDB. It loads Scala Native's LLDB
script, so values show up by their runtime class and backtraces have Scala
names. `--break` takes a line or a method and starts the program:

```console
$ scalino debug Main.scala --break Main.scala:18
...
* thread #1, queue = 'com.apple.main-thread', stop reason = breakpoint 1.1
    frame #0: 0x00000001001e3a94 bin`Main$.main(args=Array()) at Main.scala:18:21
   15  	    val boxed: Any = 42L
   16  	    val v = Vector("a", "b")
   17  	    val m = Map("k" -> 1)
-> 18  	    val total = area(p, 7L)
    	                    ^
   19  	    println(s"$greeting $nums $opt $p ${arr.mkString(",")} $boxed $v $m $total")
(lldb) frame variable
(Main$ *) this = 0x000000030000aad0 Main
(scala.Array[java.lang.String] *) args = 0x0000000300009fd0 Array()
(java.lang.String *) greeting = 0x00000001004dc998 "hello debugger"
(scala.collection.immutable.List *) nums = 0x000000030000aaf0 List(1, 2, 3)
(scala.Some *) opt = 0x00000001004dc9da Some("inside")
(Point *) p = 0x000000030000abf0 Point(3, 4, "origin-ish")
(scala.Array[int] *) arr = 0x000000030000ac10 Array(10, 20, 30)
(java.lang.Long *) boxed = 0xa40000000000002a 42
(scala.collection.immutable.Vector *) v = 0x0000000300016300 Vector("a", "b")
(scala.collection.immutable.Map *) m = 0x00000003000163d0 Map("k" -> 1)
(long) total = 0
(lldb) sn bt
* thread #1, stop reason = breakpoint 1.1
    frame #0: Main$.main(args=Array()) at Main.scala:18
    frame #1: Main.main() at Main.scala:9
    frame #2: main at unknown:1
    frame #3: start in dyld
```

`sn help` lists the other Scala commands: `sn break Calc.add` stops in a
method, `sn catch` on a thrown exception, `sn print p.label` reads a field,
`sn threads` shows every thread's Scala frames.

`--test` debugs the tests instead, and `--test-only` narrows them down:

```console
$ scalino debug --test . --break Calc.add
...
    frame #0: 0x00000001001a7b0c bin`Calc$.add(a=2, b=3) at Calc.scala:3:15
   1   	object Calc:
   2   	  def add(a: Int, b: Int): Int =
-> 3   	    val sum = a + b
    	              ^
   4   	    sum
(lldb) sn bt 3
    frame #0: Calc$.add(a=2, b=3) at Calc.scala:3
    frame #1: CalcSuite.$init$$$anonfun$1() at CalcSuite.scala:4
    frame #2: CalcSuite$$Lambda$1.apply() at CalcSuite.scala:6
```

`--lldb-command` adds more commands and `--batch` quits when they are done,
which is handy in scripts. `--native-mode release-fast` debugs an optimized
build. Expect variables to be optimized away there. Release builds stop
threads for the GC by making them fault on a guard page; the script resumes
those stops, so you only see the ones you asked for.

LLDB comes with the Xcode Command Line Tools on macOS and with the `lldb`
package on Linux. `scalino doctor` says which one it found, and
`SCALINO_LLDB` picks another. Only Scala Native programs can be debugged, not
Scala.js ones.

#### From an editor

`scalino debug --dap` is a debug adapter (the Debug Adapter Protocol, which
VS Code, Zed, Neovim and others speak). It starts `lldb-dap`, and when the
editor launches a program it builds it first, with the build's output in the
debug console. A launch configuration names what to build:

```json
{
  "type": "scalino",
  "request": "launch",
  "name": "Debug",
  "cwd": "${workspaceFolder}",
  "args": ["--port", "8080"]
}
```

The other fields are `sources`, `mainClass`, `env`, `test`, `testOnly` and
`scalinoArgs` (more build options, like `["--native-mode", "release-fast"]`).
Anything else goes to lldb-dap unchanged (`stopOnEntry`, `initCommands`, ...).

- VS Code: the extension registers the `scalino` debug type, so F5 on a Scala
  file just works, and puts Run and Debug links over main methods and test
  classes.
- Zed: the extension registers the `scalino` debug adapter; put the
  configuration above in `.zed/debug.json` with `"adapter": "scalino"`.
- Neovim, with nvim-dap:
  ```lua
  local dap = require("dap")
  dap.adapters.scalino = { type = "executable", command = "scalino", args = { "debug", "--dap" } }
  dap.configurations.scala = {
    { type = "scalino", request = "launch", name = "Debug", cwd = "${workspaceFolder}" },
    { type = "scalino", request = "launch", name = "Debug tests", cwd = "${workspaceFolder}", test = true },
  }
  ```

## REPL and the interpreter

The TASTy tree interpreter that expands macros (it lives in `scalino-dotc`) can
also run whole programs, so some things need no link step at all:

- **`scalino repl [sources...]`**: a Scala 3 REPL. Each input is compiled in one
  warm `scalino-dotc` and run on the interpreter, with the given sources and
  `--dep`s on the classpath. Commands: `:help`, `:quit`, `:type <expr>`,
  `:imports`, `:reset`, `:load <file>`. `--repl-init-script <code>` runs code
  first, `--repl-quit-after-init` exits after it. Values print with pprint and
  definitions are highlighted, as in the stock REPL. In a terminal the input is
  edited in place: Tab completes, Up/Down walk the lines of a multi-line input
  and the history (`~/.scalino_history`), Enter on an unfinished input starts a
  new line (Alt-Enter always does, an empty line submits). Ctrl-C drops the
  input but can't stop a running evaluation: it ends the session.
- **`scalino run --interpret`**: compiles as usual, then interprets `main`
  instead of linking: the edit-run loop skips the link step. Works with `-w`
  (there it never falls back to linking: rerun without `--interpret`).
- **Scripts:** a `.sc` file passed as a source runs its top-level statements in
  order, with the program arguments as `args`, linked or (`--interpret`)
  interpreted. Directories never pick up `.sc` files.

The interpreter has no native runtime: code using `@extern`,
`scala.scalanative.unsafe`, threads or `Future` is linked instead
(`run --interpret` says so on stderr and falls back by itself). When the
interpreter meets something it doesn't support while running, `run` also
falls back to linking, unless the program already printed something; then it
stops with an error naming the unsupported call. An uncaught exception prints
its message and the interpreted call stack, without line numbers. It is
slower than a linked binary for long computations: it is meant for the
edit-run loop and for scripts, not benchmarks.

## Modules

A directory can depend on other directories, each a module with its own sources
and `//> using` lines. There is no build file, and scala-cli has no equivalent.

```
app/Main.scala      //> using dependsOn ../core
core/Core.scala     //> using dependsOn ../util
                    //> using dep com.lihaoyi::upickle::4.0.2
util/Util.scala
```

```sh
scalino run app        # compiles util, then core, then app; links all three
scalino test app       # app's tests, with core and util on the class path
scalino test core      # core's own tests
```

- **Paths:** relative to the declaring file, else to the current directory, as
  for `jsClient`. A module's directory is left out of every other module's
  sources, so `scalino run .` over a tree of modules builds the one at the top.
- **Compilation:** modules compile in dependency order, each into its own
  directory under `.scalino-build/modules/` and incrementally. After an edit to
  a module, its dependents recompile only the files that mention a top-level
  class, trait, object or enum declared in an edited file.
- **Directives passed down:** `dep`, `jar`, `resourceDir` and `repository`
  (sbt's `dependsOn` semantics). Each module's `compileOnly.dep`, `options` and
  test scope stay its own. Link and package settings (`mainClass`, `native*`,
  `js*`, `postLink`, `runEnv`, `package*`) count only in the module you build.
  `--option`s from the command line apply to every module.
- **Platform:** a module without `//> using platform` builds for the platform of
  whatever depends on it. One `model` module can serve a Scala Native server and
  its Scala.js `jsClient`. A module that declares a different platform than its
  dependent is an error, and so is a cycle.
- `run`, `compile`, `package`, `test`, `-w` (every module is watched), `deps lock` and
  `setup-ide` (one editor project per module) all handle modules.

## Scala.js

Scala.js is a second target next to Scala Native, with scala-cli's flags and
defaults (a plain script, no source maps). The compiler is `dotc -scalajs`. The
linker is `scalino-jslink`, which is the Scala.js linker compiled with Scala
Native. So there is no JVM and no C toolchain involved, and all you need to run
the result is `node` (or `deno`, or `bun`).

```sh
scalino run --js Hello.scala                                  # or //> using platform js
scalino test --js                                             # munit etc. on node
scalino package --js --js-mode release -o app.js Hello.scala  # fullLinkJS: optimizer + minifier
scalino package --js --js-module-kind esmodule -o app.mjs
```

| flag | directive | does |
|---|---|---|
| `--js`, `--platform scala-js` | `platform js` | build for Scala.js |
| `--js-mode dev\|release` | `jsMode` | `fastLinkJS` (default) or `fullLinkJS` |
| `--js-module-kind <kind>` | `jsModuleKind` | `commonjs`, `esmodule` (writes `.mjs`), `nomodule` (default) or `wasm` |
| `--js-emit-wasm` | `jsEmitWasm` | link to WebAssembly: `main.wasm`, loaded by `main.mjs` |
| `--js-emit-source-maps` | `jsEmitSourceMaps` | emit source maps (off by default) |
| `--js-runtime node\|deno\|bun` | | what `run` and `test` execute with |

`--js-no-opt`, `--js-es-version` and a few other linker flags are listed in
`scalino run --help`.

`--js-module-kind wasm` links a standalone WebAssembly module with no
JavaScript in it, which is where `@WasmImport` and `@WasmExport` work:

```scala
//> using platform js
//> using jsModuleKind wasm
import scala.scalajs.wasm
import scala.scalajs.wasm.annotation.*

object host:
  @WasmImport("./host.mjs", "log")
  def log(x: Int): Unit = wasm.native

object Main:
  @WasmExport("triple")
  def triple(x: Int): Int = x * 3

  def main(args: Array[String]): Unit = host.log(triple(14))
```

`scalino run` instantiates it on node the way Scala.js's own test runner does,
importing a relative module name such as `./host.mjs` from the directory you
run in, and `scalino package -o lib.wasm` writes the module alone. With no
JavaScript there is no `println`: output goes through imports. `scalino test`
needs `--js-emit-wasm` instead, which keeps the JavaScript interop.

A dependency written as `//> using dep org::name::version` resolves to its
`_sjs1_3` artifact. Test frameworks need a Scala.js port (munit and utest have
one). Under `-w` one linker process stays alive between rebuilds, and
`scalino setup-ide` adds Scala.js projects to the LSP config. The one thing
missing is `package --format`.

### Server and client without a JVM

A Scala Native server can embed a Scala.js frontend:

```scala
//> using jsClient ../client   // a Scala.js project
//> using shared ../shared     // sources compiled into both sides
```

A client can also share code through a [module](#modules) without `//> using platform`
(`//> using dependsOn ../model` in both the server and the client). The module
is compiled once for each platform, and its own dependencies come with it.

`scalino run` builds the client and embeds it in the server binary as the
resource `/client/main.js`. The client is linked with fastLinkJS, or with
fullLinkJS when the server is built in a `release-*` native mode (`--js-mode`
overrides this). [`examples/client-server`](examples/client-server) is a
complete example.

If something else serves the client (FreeUnit's `share` action, nginx, a CDN),
add `//> using jsClientOut ../client-dist` or pass `--js-client-out <dir>`.
The Scala.js linker then writes straight into that directory and nothing is
embedded in the binary. Each file goes through a temporary name and a rename,
so a server hosting the directory never sees a half-written file. The entry
point, the file names and their sizes are recorded in `manifest.json`. Other
files in the directory are left alone: scalino only removes what a previous
manifest listed and the new build no longer produces.

For a client split into many ES modules, use scala-cli's options:
`--js-module-kind esmodule --js-module-split-style smallestmodules` (also
`fewestmodules`, and `smallmodulesfor` with `--js-small-module-for-package <pkg>`;
the directives are `jsModuleSplitStyleStr` and `jsSmallModuleForPackage`). A
split client is many files, so it needs `jsClientOut` and cannot be embedded.
The manifest lists every module.

## Editor support

`scalino-lsp` is built on dotty's presentation compiler and runs without a
JVM. It does completion, hover, signature help, go to definition, type
definition and implementation, references, rename, document and workspace
symbols, highlights, inlay hints, semantic tokens, selection ranges, code
actions and diagnostics.

1. Run `scalino setup-ide <sources...>`. It writes
   `.scalino-build/scalino-lsp.json` with one project for the main scope and,
   when there are `test/` sources, a second one that depends on it. Test
   dependencies (`//> using test.dep`) are only visible to the test project.
   Every [module](#modules) is a project too, which `dependsOn` the modules it
   depends on, so definitions, references and rename work across modules.
   Each project gets its own compiler, started on first use. The file is an
   array of `{id, platform, dependsOn, compilerArguments, sourceDirectories,
   dependencyClasspath}`, so further targets (say a js frontend) are more
   entries, not a new format.
2. Install the client for your editor (each directory's README has the steps):
   - Zed: [`zed-extension/`](zed-extension/), installed as a dev extension (not in
     Zed's gallery yet).
   - VS Code: [`vscode-extension/`](vscode-extension/), on the Marketplace as "Scalino"
     (`lolgab.scalino`).
   - Neovim: [`neovim-extension/`](neovim-extension/), a `vim.lsp` config. No plugin needed.

## Packaging

`scalino package --format` wraps the native binary for distribution. It needs
neither fpm nor dpkg. `.rpm` uses `rpmbuild`, and docker uses `docker` or
`podman`:

```sh
scalino package --format tar,deb,rpm,docker -o packages --pkg-version 1.2.3
scalino package --format brew --release-url https://github.com/me/app/releases/download/v1.2.3
```

| format | output | notes |
|---|---|---|
| `tar` | `<name>-<ver>-<triple>.tar.gz` + `.sha256` | Linux and macOS |
| `deb` | `<name>_<ver>_<arch>.deb` | Linux/glibc |
| `rpm` | `<name>-<ver>-1.<arch>.rpm` | Linux/glibc, needs `rpmbuild` |
| `docker` | `docker/Dockerfile` + image | `debian:stable-slim` base (`alpine` on musl) |
| `brew` | `<name>.rb` | covers every tarball found in the output dir |

The package metadata comes from these directives:
`//> using packageName|packageVersion|packageDescription|packageMaintainer|packageLicense|packageHomepage|packageDep|packageFile|packageDockerBase|packageDockerImage|packageReleaseUrl`
(see `scalino package --help`).

`--sbom` also writes a CycloneDX bill of materials next to the output (see
[Known vulnerabilities](#known-vulnerabilities)).

With [cross-compilation](#cross-compilation) one machine can build every target
into the same output directory. Building each OS and architecture on its own CI
runner works too. Either way, run `--format brew` last.

## Shared libraries

`--native-target dynamic`, or `//> using nativeTarget library-dynamic`, makes
`scalino package` link a shared library instead of a program: a `.so`,
`.dylib` or `.dll` that a C program, or a plugin host such as a DAW, loads and
calls. Its entry points are the functions marked `@exported`. It has no main
class.

```scala
//> using platform native
//> using nativeTarget library-dynamic
import scala.scalanative.unsafe.*

object Gain:
  @exported("gain_apply")
  def apply(samples: Ptr[CFloat], n: CInt, gain: CFloat): Unit =
    for i <- 0 until n do samples(i) = samples(i) * gain

  @exported("gain_version")
  def version(): CString = c"gain 1.0"
```

```c
#include <stdio.h>

void gain_apply(float *samples, int n, float gain);
const char *gain_version(void);

int main(void) {
    float buf[4] = {0.1f, 0.2f, 0.3f, 0.4f};
    gain_apply(buf, 4, 2.0f);
    printf("%s: %.1f %.1f %.1f %.1f\n", gain_version(), buf[0], buf[1], buf[2], buf[3]);
    return 0;
}
```

```console
$ scalino package gain
Compiling project (Scala 3.10.1, Scala Native 0.5.14-SNAPSHOT)
Compiled project (Scala 3.10.1, Scala Native 0.5.14-SNAPSHOT)
Wrote /Users/me/gain-demo/libgain.dylib
$ nm -gU libgain.dylib
00000000000fba0c T _ScalaNativeInit
000000000021dee8 T _gain_apply
000000000021dfd4 T _gain_version
$ cc host.c -L. -lgain -Wl,-rpath,@executable_path -o host && ./host
gain 1.0: 0.2 0.4 0.6 0.8
```

The file is named after `-o` if you give one (`-o libgain.so`, `-o gain.dll`),
else after `//> using packageName`, else after the project directory:
`libNAME.so` on Linux and the BSDs, `libNAME.dylib` on Apple platforms,
`NAME.dll` on Windows. It works with `--native-target-triple` like a program
does: several triples write `libgain-<triple>.so` and so on, and
`universal2-apple-darwin` writes one dylib with both Mac halves.
`--native-target static` writes `libNAME.a` (`NAME.lib` on Windows) for
linking into a C program instead.

What the library exports is the `@exported` functions and `ScalaNativeInit`,
nothing else. The Scala Native runtime, libunwind, libc++ and compiler-rt are
inside but hidden: on Linux a version script ends in `local: *;` and the
library is linked with `-Bsymbolic`, so its calls never resolve to a symbol of
the host or of another library with the same name. Two Scala Native libraries
can be loaded into one process, each with its own runtime and heap. Mac
libraries are ad-hoc signed, both halves of a universal one too.

The runtime starts when the library is loaded (a constructor runs
`ScalaNativeInit`) on Linux, macOS and the BSDs. On Windows it starts on the
first call to an `@exported` function, because `DllMain` runs under the
loader lock, where waiting for another thread deadlocks. Setting
`SCALANATIVE_NO_DYLIB_CTOR` in the environment turns the constructor off, and
the runtime then starts on the first call everywhere. A host that wants to
choose when can call `int ScalaNativeInit(void)` (0 means started), once and
before anything else, where no constructor ran: on Windows or with the
variable set.

Any thread may call the exported functions, also threads the library has never
seen: the first call from a thread attaches it to the runtime, and it is
detached when it exits. While a thread is inside Scala code, a collection waits
for it to reach a safepoint. In a library the compiler polls for safepoints
instead of using memory-protection traps, even in the release modes, so the
library installs no `SIGSEGV`/`SIGBUS` handler. A crash in the host's own code
goes to the host's handler, or kills the process as it would without the
library.

Once its runtime has started, a library cannot be unloaded: `dlclose` and
`FreeLibrary` leave it in place until the process exits. Its GC threads,
thread exit callbacks and exception handlers point into its code, so unmapping
it would crash the process later. If you know the library never started a
thread and want it unloadable anyway, compile with
`//> using nativeCompile -DSCALANATIVE_NO_DYLIB_PIN`. On macOS that changes
nothing: dyld never unloads a library with thread-local variables, and the
runtime has some.

Link options work as for a program, e.g. `//> using nativeLinking -lsndfile`
for a C library the plugin uses. `scalino run` refuses a library
target; `scalino test` and `bench` build a test program from the same
sources.

## Publishing libraries

`scalino publish-local` publishes the library in the current directory to
`~/.ivy2/local`, where any other scalino project (or sbt, Mill, scala-cli)
resolves it with no extra repository. `scalino publish` sends it to Maven
Central through the Sonatype Central Portal. Both read scala-cli's
`//> using publish.*` directives:

```scala
//> using publish.organization io.github.me
//> using publish.name mylib
//> using publish.version 1.2.3          // or: publish.computeVersion git:tag
//> using publish.description "What it does"
//> using publish.url https://github.com/me/mylib
//> using publish.license Apache-2.0
//> using publish.versionControl github:me/mylib
//> using publish.developer "me|My Name|https://github.com/me"
```

```sh
scalino publish-local                   # -> mylib_native0.5_3; --js for mylib_sjs1_3
# in another project:  //> using dep io.github.me::mylib::1.2.3

SONATYPE_USERNAME=... SONATYPE_PASSWORD=... scalino publish   # signs with gpg
```

The main jar holds the `.tasty` plus the `.nir` (Scala Native) or `.sjsir`
(Scala.js) that dotc wrote, and the resource directories. It has no `.class`
files, since there is no JVM backend. A sources jar, an empty javadoc jar and
the POM go with it. The POM lists the platform runtime libraries as sbt does,
at the last released Scala Native version.

| target | how |
|---|---|
| `publish-local` | ivy layout in `~/.ivy2/local` (`--ivy2-home`); `--m2` for `~/.m2/repository` |
| `publish` (`-R central`, default) | one signed bundle to the Central Portal, published once it validates (`--manual-release`: you publish it from the portal); `-SNAPSHOT` versions go to Central's snapshots repository |
| `publish -R https://...` | Maven deploy by HTTP PUT (`--user`/`--password`) |
| `publish -R <dir>` | Maven layout written to a directory |

Credentials and keys take scala-cli's `env:NAME` / `file:path` / `value:text`
forms. They default to `$SONATYPE_USERNAME`/`$SONATYPE_PASSWORD` (the portal's
user token) and to `$PGP_SECRET`/`$PGP_PASSPHRASE`. A `$PGP_SECRET` key is
imported into a temporary GNUPGHOME, so your keyring is left alone; `--gpg-key`
signs with a key from your keyring instead. `--dummy` builds and signs
everything but uploads nothing. See `scalino publish --help`.

## Cross-compilation

One command can build for several platforms:

```console
$ scalino package Hello.scala -o hello \
    --native-target-triple x86_64-unknown-linux-musl,aarch64-unknown-linux-musl
Wrote hello-x86_64-unknown-linux-musl
Wrote hello-aarch64-unknown-linux-musl

$ file hello-*
hello-aarch64-unknown-linux-musl: ELF 64-bit LSB executable, ARM aarch64, version 1 (SYSV), statically linked, with debug_info, not stripped
hello-x86_64-unknown-linux-musl:  ELF 64-bit LSB executable, x86-64, version 1 (SYSV), statically linked, with debug_info, not stripped
```

That was run on a Mac. `//> using nativeTargetTriple ...` works too, and
`--format tar,...` packages each target. All targets are compiled in one linker
process, so the program is parsed only once.

| target | from | needs |
|---|---|---|
| `x86_64-unknown-linux-musl`, `aarch64-unknown-linux-musl` | any host | a sysroot, built for you on first use |
| `x86_64-unknown-linux-gnu`, `aarch64-unknown-linux-gnu` | any host | the same; glibc 2.31 from Debian 11, so it runs on any distro with glibc >= 2.31 |
| `x86_64-apple-darwin`, `aarch64-apple-darwin` | any host | a sysroot, built for you on first use (on a Mac too) |
| `universal2-apple-darwin` | any host | both of the above: one file for Intel and Apple silicon Macs, see [One binary for both Macs](#one-binary-for-both-macs) |
| `x86_64-pc-windows-gnu`, `aarch64-pc-windows-gnu` | any host | `scalino sysroot build <triple>`, plus `lld` |
| `riscv64-unknown-linux-musl`, `riscv64-unknown-linux-gnu` | any host | a sysroot; the gnu one has glibc 2.41 from Debian 13, the oldest Debian with riscv64 |
| `i686-unknown-linux-gnu`, `armv7-unknown-linux-gnueabihf` | any host | a sysroot (Debian 11's glibc 2.31) |
| `armv6-unknown-linux-gnueabihf` | any host | a sysroot (Raspbian 11's glibc 2.31), for the Raspberry Pi 1 and Zero |
| `aarch64-linux-android`, `x86_64-linux-android`, `armv7a-linux-androideabi` | any host | a sysroot; the binaries run in [Termux](https://termux.dev), Android 7 (API level 24) or later |
| `x86_64-unknown-freebsd`, `aarch64-unknown-freebsd` | any host | a sysroot (FreeBSD 14.4); runs on 14.4 and later |
| `x86_64-unknown-netbsd`, `aarch64-unknown-netbsd` | any host | a sysroot (NetBSD 10.1); runs on 10.1 and later. Exceptions have no stack traces, as in Scala Native |
| `x86_64-unknown-openbsd`, `aarch64-unknown-openbsd` | any host | a sysroot (OpenBSD 8.0); runs on OpenBSD 8.0 only, as OpenBSD changes its ABI every release. A stack overflow on the main thread is a segfault, not a `StackOverflowError` |
| `aarch64-apple-ios`, `aarch64-apple-tvos`, and `-simulator` variants (also `x86_64-apple-ios-simulator`, `aarch64-apple-watchos-simulator`) | any host | a sysroot, like macOS's; iOS 16, tvOS 16, watchOS 9 or later |
| `cosmo` (one architecture: `x86_64-unknown-cosmo`, `aarch64-unknown-cosmo`) | any host | a sysroot (Cosmopolitan libc 5.1.0), see [One binary for every OS](#one-binary-for-every-os) |

The musl targets are fully static, so one binary runs on every distro. There
is no 32-bit musl target: musl's `time_t` is 64-bit on every architecture and
Scala Native's POSIX bindings assume a C `long`. The static C libraries below
(OpenSSL and friends) exist only for the targets in the first four rows.

The iOS-family binaries are plain executables, which a simulator runs with
`xcrun simctl spawn`. Shipping on a device means an app bundle and code
signing, which is Xcode's job.

Cross links use `ld.lld`. If none is on `PATH`, scalino downloads one from the
llvm-mingw release and caches it next to the sysroots. `scalino sysroot lld`
fetches it ahead of time.

`run` and `test` build for the host, because the result has to run on this
machine. `cosmo` and, on a Mac, `universal2-apple-darwin` run here too, so
they take those.

### One binary for both Macs

`--native-target-triple universal2-apple-darwin` links the program for x86_64
and for ARM64 and writes both into one file, as Apple's `lipo` does. macOS
runs the half for its CPU.

```console
$ scalino package Hello.scala -o hello --native-target-triple universal2-apple-darwin
$ file hello
hello: Mach-O universal binary with 2 architectures: [x86_64:Mach-O 64-bit executable x86_64] [arm64]
$ ./hello
Hello from Mac OS X on aarch64
$ arch -x86_64 ./hello
Hello from Mac OS X on x86_64
```

Each half is linked as if it were the target, with its own sysroot and static
C libraries, so this works from Linux and Windows too and needs no Mac tools.
`--format tar,brew` writes one tarball and a formula that uses it on every
Mac.

### One binary for every OS

`--native-target-triple cosmo` links against
[Cosmopolitan libc](https://github.com/jart/cosmopolitan) and writes an
[Actually Portable Executable](https://justine.lol/ape.html): one file that runs
on Linux, macOS, Windows, FreeBSD, NetBSD and OpenBSD, on x86_64 and ARM64.

```console
$ scalino package Hello.scala -o hello --native-target-triple cosmo
Wrote /tmp/demo/hello
$ ./hello
Hello from Mac OS X on aarch64
$ docker run --rm --platform linux/arm64 -v $PWD:/w:ro alpine:3.20 sh -c 'cd /w && ./hello'
Hello from Linux on aarch64
```

The file holds an x86_64 and an ARM64 build of the program, both linked on
this machine, and a small loader for each OS. `x86_64-unknown-cosmo` and
`aarch64-unknown-cosmo` build one architecture only, which makes a smaller
file.

`scalino run` and `scalino test` take `--native-target-triple cosmo` too, and
run the program and the tests built that way on this machine. The single
architecture ones work on that architecture.

- On Windows the file needs an `.exe` or `.com` name. Windows on ARM runs the
  x86_64 build, emulated.
- It starts as a shell script, so it runs from a shell. Something that
  `exec`s it directly (Docker's exec form, systemd) needs `sh ./hello`. On
  Apple silicon the first run compiles the loader with the system's `cc`, from
  the Xcode Command Line Tools.
- Scala Native sees the OS `cosmo`: `LinktimeInfo.isLinux`, `isMac` and
  `isWindows` are all false and `LinktimeInfo.isCosmopolitan` is true, so code
  takes its POSIX paths. Cosmopolitan provides POSIX on every OS, Windows
  included. `scala.scalanative.runtime.Platform.isLinux()`, `isMac()`,
  `isWindows()` and the BSD ones tell at runtime which OS the program runs on,
  and `os.name` is the JVM's name for it.
- What Cosmopolitan libc doesn't have (`wordexp`, POSIX timers, mutex
  priority protocols) fails to link if a program uses it.
  `java.net.NetworkInterface` works, but its indexes are scalino's own
  numbering, not the OS's. There are no continuations (virtual threads) and
  no static C libraries (OpenSSL and the others below). A stack overflow on
  the main thread on Linux and Windows is a segfault, not a
  `StackOverflowError`.

### Sysroots

A sysroot holds the target's libc headers and libraries. scalino publishes
none. `scalino sysroot build <triple>` assembles one on your machine from
upstream packages, each checked against a pinned sha256, and installs it under
`~/.cache/scalino/sysroots`. It needs only `curl` and `tar`, and it compiles
nothing. `scalino package --native-target-triple` runs it for any target that
has no sysroot yet.

| target | assembled from |
|---|---|
| musl | Debian's `musl-dev` (unmodified musl) and `libclang-rt-14-dev` (compiler-rt) |
| gnu | Debian 11's glibc 2.31 and kernel headers, plus the same compiler-rt |
| macOS | the open source Darwin libc headers from the Zig project's source tarball, and `libSystem` and `libobjc` stubs generated from them |
| Windows | mingw-w64 with libc++ from the [llvm-mingw](https://github.com/mstorsjo/llvm-mingw) project |
| 32-bit and RISC-V Linux | the same Debian packages for i386, armhf and riscv64 (Debian 13 for riscv64), Raspbian's for ARMv6, plus GCC's `libatomic.a` for 32-bit atomics |
| Android | Termux's packages of the Android NDK (`ndk-sysroot`, `ndk-multilib`), its zlib, `libandroid-posix-semaphore` and `libandroid-wordexp` |
| FreeBSD, NetBSD, OpenBSD | the headers and libraries of the official release sets (`base.txz`; `base` and `comp`) |
| iOS, tvOS, watchOS | the same headers and stubs as macOS, for that platform |
| Cosmopolitan | cosmocc's release zip: Cosmopolitan's headers, libc and linker scripts, its GNU ld and its `apelink`, not its compilers. Only those files are downloaded, about 47 MB of the 444 MB zip |

The BSD sysroots start from whole release sets, so the first build downloads
about 160 MB for FreeBSD, 125 MB for NetBSD and 650 MB for OpenBSD (each
architecture), and keeps only headers and libraries.

The macOS sysroot is a stand-in for Apple's SDK. It is enough for anything that
needs no frameworks, and that includes programs that `dlopen` the frameworks
and drive them through the Objective-C runtime.

A sysroot carries a stamp of the recipe that built it. One built by an older
scalino, or by an edited recipe, is rebuilt on next use.
`$SCALINO_SYSROOT_DIR` changes where sysroots are installed. Downloads are
cached in `<sysroots>/.sources`, or in `$SCALINO_SYSROOT_SOURCES`, and you can
fill that directory in advance to build offline.

Distributions delete a package version when the next one comes out, so every
file is downloaded from a copy scalino keeps (the assets of its
[`sysroot-sources`](https://github.com/lolgab/scalino/releases/tag/sysroot-sources)
release), and from the upstream URL when the copy has no such file. Both are
checked against the same pinned sha256. `SCALINO_SYSROOT_MIRROR=off` uses only
the upstream URLs, and `SCALINO_SYSROOT_MIRROR=<url>` another copy.

### Host builds and target builds

`--native-target-triple` always links against scalino's sysroot, even when the
triple is the machine's own. On a Mac that means the sysroot and not the
installed SDK. The result doesn't depend on the system's libc, so a build that
works locally works on any CI.

Without the flag you get a plain system build that uses the machine's
toolchain, SDK, frameworks and libraries (`--native-pkg-config` and friends).
That is the build to use on a Mac when you want Apple frameworks.

### C libraries

Some Scala Native libraries link a C library, and a cross target has no system
copy to link against. scalino ships static ones for the common cases.

Dependencies that link OpenSSL's `libcrypto` through `@link("crypto")` get a
static OpenSSL 3 for every cross target. That covers `scala-native-crypto`,
`fs2-core`, `http4s-crypto`, `smithy4s-aws-kernel` and `skunk-core`, also when
they are only transitive. It is installed next to the sysroot on first use, or
ahead of time with `scalino sysroot build <triple> --with openssl`. A host
build keeps using the system's OpenSSL. The packages are prebuilt and
checksum-verified: Alpine (musl), Debian 12 (gnu), MSYS2 (Windows, which needs
a `tar` that reads zstd) and Homebrew's `openssl@3` bottle (macOS).

Four more libraries work the same way. They are installed when a classpath
dependency links them, transitively or not, and
`scalino sysroot build <triple> --with <lib>` installs them ahead of time:

- `idn2`, for sttp-model. This is libidn2 with libunistring, from the same
  package sources. It is LGPL, so a program that links it statically must let
  its users relink.
- `s2n`, for fs2-io, and so for skunk and http4s-ember. Not on Windows, where
  s2n-tls has no port.
- `curl`, for sttp's curl backend.
- `utf8proc`, for scala-java-locales (`java.text.Normalizer`), which skunk
  reaches when it logs in with a SCRAM password.

s2n-tls, libcurl and utf8proc have no static packages, so they are compiled on
your machine with the `clang` and `llvm-ar` on your `PATH`. That takes about a
minute per target, once (utf8proc is one file). Both need the OpenSSL addon, which is installed with
them, and both set `SSL_CERT_FILE` to the system's CA bundle at startup unless
you already set it. libcurl is built with HTTP(S) over OpenSSL and zlib only
(on Windows it is MSYS2's full build).

### Smaller things

- The Windows sysroot's libc++ needs clang 21 or newer (Xcode 16's is 17).
  When the `clang` on your `PATH` is older, or there is none, scalino compiles
  the Windows targets with llvm-mingw's own clang, which it downloads once next
  to `ld.lld` in the sysroot cache. Other targets in the same build keep the
  `PATH` one, and `--native-clang`/`--native-clangpp` (or the `nativeClang`
  and `nativeClangPP` directives) always win.
- Programs that call the Objective-C runtime (`objc_msgSend` and so on) and
  `dlopen` the frameworks link against the macOS sysroot's `libobjc` stub.
  `@link("objc")` adds `-lobjc`. C code can autolink it with
  `__asm__(".linker_option \"-lobjc\"")`, which `ld64.lld` honours;
  `#pragma comment(lib)` is not implemented for Mach-O. The frameworks
  themselves are not in the sysroot.
- The macOS sysroot includes a minimal `sys/posix_sem.h`, so `nativeGc commix`
  cross-builds.
- `--native-c-compile` also reaches `.S` files, so guard `-include`d headers
  with `__ASSEMBLER__`.

## Windows

scalino runs natively on Windows 10 and 11, on x86_64 and arm64: `run`, `test`,
`package`, Scala.js and `scalino-lsp` all work. Nothing but scalino has to be
installed. The first build downloads
[llvm-mingw](https://github.com/mstorsjo/llvm-mingw)'s `clang` and `lld`
(about 190 MB) and assembles the mingw-w64 sysroot, both into
`%LOCALAPPDATA%\scalino\sysroots`.

A build on Windows is a cross build to the machine's own `<arch>-pc-windows-gnu`
target, so it links the same way as one from Linux or macOS: statically, with
libc++, and with no dependency on Visual Studio or an MSVC runtime.

- Programs link through llvm-mingw and not MSVC. Libraries that need the MSVC
  ABI, or `.lib` files from a Visual Studio install, are not supported.
- `--native-clang` and `--native-clangpp` replace the downloaded toolchain. The
  target stays MinGW.
- Compact object headers, which Linux and macOS targets use, are off for
  Windows targets, so objects are a little bigger there.
- `$SCALINO_SYSROOT_DIR` moves the cache, and `$SCALINO_SYSROOT_SOURCES` can be
  filled in advance to build offline, as everywhere else.
- The first-time downloads need `tar` (it ships with Windows 10 and later) and
  `curl`.

## Hermetic / Nix builds

A Nix build has no network access. The exception is a fixed-output derivation,
whose hash is declared up front. So dependencies need a lockfile that something
else can fetch beforehand:

```sh
scalino deps lock      # writes scalino.lock.json: per jar, path + URL + sha256
scalino run --offline  # builds from the lock + local cache only, never the network
```

While `scalino.lock.json` exists, builds take their classpath from it instead
of resolving through coursier. It also records each set's dependency graph, so
`scalino deps tree` and `deps why` work in a cache that has only the locked
jars and no POMs, as in a Nix shell. A lockfile from scalino 0.0.41 or older has
no graph: builds still use it, and `deps lock` rewrites it with one. The jar cache lives in `SCALINO_CACHE=<dir>`
(or else `COURSIER_CACHE`), laid out as `<dir>/https/<host>/...`. `--offline`
(or `SCALINO_OFFLINE=1`) forbids any network use. With the flake in
`packaging/nix`:

```nix
scalino.lib.${system}.mkScalinoApp {
  pname = "myapp";
  src = ./.;                       # contains scalino.lock.json
  # extraArgs = [ "--native-mode" "release-fast" ];
  # C libraries: buildInputs puts them in the sandbox, pkgConfig makes scalino
  # run `pkg-config --cflags/--libs` on each module at build time.
  # buildInputs = [ pkgs.gtk4 pkgs.graphene ];
  # pkgConfig = [ "gtk4" ];
}
```

Outside Nix, the same thing is `//> using nativePkgConfig gtk4` or
`--native-pkg-config gtk4`.

The flake fetches every locked jar with `pkgs.fetchurl` and builds offline.
Re-run `scalino deps lock` whenever dependencies change. It supports x86_64 and
aarch64, on Linux and macOS.

### Cross-compiling from Nix

This needs no emulation and no remote builder. The build-platform scalino
compiles for the target using scalino's sysroots, which are fetched (hash-pinned)
and assembled offline:

```nix
scalino.lib.${system}.mkScalinoApp {
  pname = "myapp";
  src = ./.;
  nativeTargetTriples = [ "x86_64-unknown-linux-musl" "aarch64-unknown-linux-musl" ];
  # sysrootAddons = [ "openssl" ];   # static C libs the classpath links, see above
}
# -> bin/myapp-x86_64-unknown-linux-musl, bin/myapp-aarch64-unknown-linux-musl
```

With `nativeTargetTriples`, `buildInputs` and `pkgConfig` are rejected. Those
are the builder's libraries, and the target is linked against the sysroot.
`*-linux-musl` binaries are static and run anywhere. `*-linux-gnu` ones are
dynamic against glibc 2.31, so patchelf them on NixOS.

### A dev shell

`mkScalinoDevShell` provides a `nix develop` shell with the same offline cache,
the locked `-sources.jar`s and the pinned stdlib sources that ship in the
package. In that shell `scalino setup-ide .` and `scalino-lsp` work offline,
go to definition into libraries included:

```nix
devShells.${system}.default = scalino.lib.${system}.mkScalinoDevShell {
  lockFile = ./scalino.lock.json;
};
```

The shell's cache is a read-only store path, and offline mode is on. To change
dependencies, lock again with a writable cache and re-enter the shell:
`SCALINO_OFFLINE=0 SCALINO_CACHE= scalino deps lock .`

## Wrapping scalino

Some tools sit on top of scalino. A deployment CLI that patches the binary is
one example. They can leave rebuilding, restarting and shutting down the
program to `scalino run -w`, and hook into it in two places.

| flag | directive | does |
|---|---|---|
| `--post-link <cmd>` | `//> using postLink <cmd>` | run `<cmd>` on the linked binary, once per link |
| `--run-env KEY=VALUE` | `//> using runEnv KEY=VALUE` | extra environment for the program `run`/`test` start |

```sh
scalino run -w server --post-link "snunit bundle" --run-env PORT=8080 --run-env LOG=debug
```

### `--post-link`

The hook runs after every successful link of a Scala Native executable. That
means `run`, `package`, `test` and each rebuild under `-w`. It runs before the
program starts and, for `package`, before `--format` wraps the binary.

The binary's absolute path is passed as the last argument and as
`$SCALINO_OUTPUT`, so `--post-link "snunit bundle"` runs
`snunit bundle /abs/path/to/bin`. The command is split on whitespace (quotes
group words, nothing is expanded) and runs in the directory scalino was started
in. Repeat the flag to run several hooks in order.

- A non-zero exit fails the build with
  ``post-link command `snunit bundle` failed with exit code 2``, and the binary
  is removed. Under `-w` that is a failed build like a compile error: the
  previous program keeps running.
- The hook always gets a fresh copy of the link output. Relinks and no-change
  rebuilds start from the unhooked file, so a rebuild never hooks a binary
  twice and never skips the hook.
- Each cross target (`--native-target-triple`) is hooked too, with its own
  path.
- A Scala.js build produces a `.js` file and not an executable, so the hook is
  skipped there.

### `--run-env`

The variables are applied on top of scalino's own environment, and again after
each restart under `-w`. A flag wins over a directive for the same key. They
also reach the node process of a Scala.js build.

### Signals under `run -w`

SIGINT and SIGTERM sent to scalino are forwarded to the program. A terminal's
Ctrl+C already reaches the program directly, so SIGINT is only forwarded if the
program is still alive after 2s. scalino then waits for it and exits with its
exit code, or with 128 + the signal if nothing was running. A second signal
kills the program.

A restart sends the old program SIGTERM and waits for it to exit before
starting the new one, so a program that binds a port never overlaps with its
successor. One that ignores SIGTERM for 10s is killed.

## Status

The core toolchain works: Scala 3 to NIR to a native executable, with inline
and quote macros. The interpreter that expands them was written for scalino and
is tested against macro fixtures from upstream's test suite, including
quote-expression and quote-type patterns (`case '{ ... } =>`,
`case '[List[t]] =>`) and case-class/`UnApply` deconstruction.

The LSP has been used on hand-written projects, on a real multi-package
third-party project, and end to end in Zed.

Known gaps:

- The interpreter (`repl`, `run --interpret`) covers common Scala and stdlib
  code, but not all of the JDK: `BigInt`/`BigDecimal` arithmetic, for one, is not
  supported yet.
- Scala.js `package --format`. The deb/rpm/docker/brew wrapping is Native only.
- JUnit-style `@Test` discovery. Test frameworks must use
  `SubclassFingerprint`, as munit, utest, scalatest and zio-test-sbt do.

[`docs/findings.md`](docs/findings.md) has the full list of what is verified,
blocked and pending.

## Build from source

You need JDK 21+, `sbt`, `clang`, `coursier` (`cs`) and `git`. The JVM is for
building scalino. Using it never needs one.

```sh
./build/all.sh
```

This clones `scala/scala3` and `scala-native/scala-native` into `vendor/`, at
the versions pinned in `versions.env`, and applies the patches from `patches/`.
It produces `dist/scalino-dotc`, `dist/scalino-lsp`, `dist/scalino-linkdriver`
and `dist/scalino`.

`bin/scalino-bootstrap` is the plain bash wrapper that `scalino` itself was
bootstrapped from:

```sh
./bin/scalino-bootstrap build examples/Hello.scala -o hello && ./hello
```

## Releasing

Push a `vX.Y.Z` tag. The [release workflow](.github/workflows/release.yml)
builds `dist/` for every supported platform and architecture and publishes a
GitHub Release. If one platform fails, the others still publish.

```sh
git tag vX.Y.Z && git push origin vX.Y.Z
./build/10-update-package-metadata.sh vX.Y.Z   # once assets are published; commit the result
```

## License

Apache License 2.0, see [`LICENSE`](LICENSE). scalino's binaries are built
from patched checkouts of the [Scala 3](https://github.com/scala/scala3) and
[Scala Native](https://github.com/scala-native/scala-native) toolchains, both
Apache-2.0. scalino's changes are in [`patches/`](patches/), and the upstream
NOTICE and attribution content is reproduced in full in [`NOTICE`](NOTICE).

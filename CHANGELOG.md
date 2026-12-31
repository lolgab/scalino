# Changelog

What changed in each scalino release. The section for a version is the body of its GitHub release.

## v0.0.42 (2026-12-31)

### New commands

- `scalino bench` runs benchmarks on Scala Native and Scala.js. A group is an object extending `scalino.bench.Benchmarks` in a `*.bench.scala` file or under `bench/`. It builds in release-fast, warms up, calibrates the iteration count and reports the median time per call, the spread and, on Native, the bytes allocated per call. `--save <name>` and `--compare <name>` keep and check baselines; a change counts when it is over 2% and Mann-Whitney significant, and `--fail-on-regression` exits 1 for CI. On Scala.js each benchmark runs in its own node process.
- `scalino debug` builds with debug info and starts LLDB with Scala Native's LLDB script loaded: `--break File.scala:N`, `--break Calc.add`, `--test`. `scalino debug --dap` is a debug adapter in front of lldb-dap, used by the VS Code extension (Run | Debug over mains and test classes) and Zed (gutter buttons). `package --native-debug-info` writes a `.dSYM` next to the binary on macOS.
- `run --profile` and `test --profile` sample the program at 100 Hz (`--profile-rate` to raise it), print the top functions when it exits, and write a flamegraph to `profile/`. `--profile=alloc` samples allocations instead. With `--native-debug-info` the frames get file and line. Any binary run with `SCALANATIVE_PROFILE=<file>` writes a profile that `scalino profile <file>` renders.
- `--sanitize address|thread|undefined` (or `//> using nativeSanitize`) for `run`, `test` and `package` on Scala Native. Reports show Scala names (`Main$.fill(Ptr, Int)`) and, with debug info on by default, file and line. AddressSanitizer catches out-of-bounds and use-after-free on malloc, stackalloc and C memory; ThreadSanitizer reports races on plain fields and array elements and exits with 66.
- `scalino fuzz` runs coverage-guided fuzzing with libFuzzer. A target is an object extending `scalino.fuzz.FuzzTarget` in a `*.fuzz.scala` file or under `fuzz/`. An exception escaping the target is a crash, written to `fuzz/artifacts/<target>/`; `scalino fuzz <target> <file>` replays it and `--minimize` shrinks it. AddressSanitizer is on by default.
- `scalino lint` compiles main and test sources with `-Wall -deprecation -feature` and exits 1 on any warning: unused imports, privates, locals and parameters, value discard, deprecations and more. `--fix` removes unused imports, `--max-warnings <n>` and `--warn-only` relax it, and only changed files are compiled again. `scalino migrate` moves Scala 2 code, or code written for an older Scala 3, to the current version with the compiler's migration rewrites.

### Dependencies

- Every dependency command is now under `scalino deps`: `deps add`, `remove`, `outdated`, `update` and `lock`. The old names fail with a "did you mean" hint.
- `deps tree` prints the resolved tree with evictions (`2.12.0 -> 2.13.0`); `deps why <dep>` shows which of the project's dependencies pull a library in. `--duplicates` lists libraries the build gets twice and exits 1 if there are any.
- `deps audit` checks the dependencies against osv.dev, sending only their group:artifact:version. Scala Native and Scala.js artifacts are matched to the JVM names advisories use. It exits 1 on a finding at or above `--severity`, and 2 when it could not check. `//> using audit.ignore "GHSA-...: reason"` accepts one.
- `deps sbom` and `package --sbom` write a CycloneDX 1.5 bill of materials.
- `scalino test` on Scala Native resolves the main and test dependencies together. They were resolved separately, so a test binary could get two versions of one library (scala-java-time 2.6.0 and 2.7.0 with http4s-ember-server and munit-cats-effect).

### Shared libraries

`package --native-target dynamic` (or `//> using nativeTarget library-dynamic`) builds a shared library that a host process can load, call from its own threads and unload, as a DAW does with an audio plugin. It needs no main class, exports only the `@exported` functions and `ScalaNativeInit`, and keeps the Scala Native runtime, libunwind and libc++ private, so two Scala Native libraries can live in one process. On Linux the `.so` used to come out empty, and x86_64 dylibs were not signed.

### Faster incremental compiles

- A body-only edit recompiles one file. The files that use it are compiled again only when its API changed, in a second round, as zinc does. On an 80-file project an edit to a method body takes 0.4s instead of 5.5s.
- Recompiling many files is no slower than a clean build. Removing the old outputs listed each package directory once per class name: 4.4s of a 9.7s compile on that project.

### Windows cross builds

Cross-building for Windows from a Mac with Xcode 16 failed on nativelib's `eh.cpp`: the Windows sysroot's libc++ needs clang 21 or newer. When the clang on PATH is too old, scalino now uses the clang from llvm-mingw, which it already downloads for `ld.lld`.

### Fixes

- A program could abort with "Waiting for 1 thread(s) to reach safepoint" after a laptop slept during a collection: the safepoint timeout counted the time asleep. On macOS and Windows it now uses a clock that stops during sleep.
- `fuzz --minimize` exited 1 when the crash was already the smallest input that crashes.

## v0.0.41 (2026-12-19)

### Scala Native's main branch

scalino now builds on Scala Native's main branch (0.5.14-SNAPSHOT) instead of 0.5.13. Lightweight locking and the single-word object header were merged there, so scalino's own versions are gone; scalino still shrinks the header to 4 bytes on top of upstream's.

- Code generation is upstream's: it writes LLVM bitcode for clang. scalino's in-process code generator is gone, and so are `--native-direct-codegen` and `--native-compact-headers`. On an http4s + circe app (24k methods) a release-fast link takes 18.5s instead of 25.9s, and a debug link takes as long as before. The linker binary is 34 MB instead of 132 MB, since it no longer carries LLVM.
- `File.lastModified` has millisecond resolution. With one-second resolution, the lower cache could reuse a stale object file when a source changed twice within a second.

### Scala 3.10.1, Scala.js 1.23 and WebAssembly

- Scala 3.10.1 and Scala.js 1.23.0.
- `--js-emit-wasm` (`//> using jsEmitWasm true`) links to WebAssembly behind an ES module loader. `--js-module-kind wasm` links a standalone module with no JS interop, the only kind where `@WasmImport` and `@WasmExport` link. `run` runs both on node; `package` writes the `.wasm`, plus the loader for the first. Scala.js's WebAssembly needs Node.js 24, and `run` and `test` say so when node is older.

### Cosmopolitan libc 5.1.0

`--native-target-triple cosmo` now uses Cosmopolitan 5.1.0 (it was 4.0.2). What that took, and what it fixed:

- The collector's safepoints work in release modes. In a release mode a thread checks for a safepoint by reading a page the collector protects, and the fault it gets is handled as the safepoint. A cosmo binary built in a release mode died as soon as the collector stopped the world:
  - on macOS, which reports that fault as `SIGBUS`, and only `SIGSEGV` was handled;
  - on Windows, where the main thread's stack was guessed from `RLIMIT_STACK` and the guess ended 116 KiB past its real top: the collector scanned from there and crashed with `SIGSEGV` at `0x6ffffffe3000`. Cosmopolitan records each thread's stack, and scalino now asks it for the exact bounds.
  `tests/cosmo` builds a release-fast stress test and runs it on Linux, macOS (also under Rosetta 2) and Windows, x86_64 and ARM64; on Windows it runs it five times.
- On x86_64, Cosmopolitan 5 no longer rewrites thread-local accesses when the program starts, so they must be rewritten at compile time. scalino does that itself, what cosmocc's `tlscc` does, instead of running `tlscc`, which can't open its own temp files on a Windows host.
- On Windows, every cosmo program would stop at startup with "Cannot setup StackOverflowGuards handler": Cosmopolitan 5 reports the stack limit as unlimited there, and the main thread's stack size was taken from it. It now uses the stack Cosmopolitan allocated.
- On Windows, Cosmopolitan 5 starts every child process detached from the console when it thinks it has none, which is also the case in a hidden console such as a CI runner's. A program run through `cmd /c` then got a console of its own and never read the pipe it was given as stdin. A child is now detached only when there really is no console.

### Fixes

- `run -w` on Scala.js could link the old code after an edit, about half the time on macOS: the linker compared an IR file's modification time and size, and a recompile can write a file of the same size within the same tick. It now compares the bytes.
- The compiler daemon is now one per working directory. A project deleted and cloned again at the same path reached the old daemon, whose working directory was gone, and every compile failed with "'.scalino-build/_scratch/classes' does not exist" until it idled out.
- A macro that calls `toString` or `productPrefix` on an enum value got `$anon()` instead of the value's name. Every benchmark binary of Scala Native's own suite failed with it.
- Nix: `mkScalinoApp` builds an app's sysroots with the scalino that builds the app, not with the latest release's.

## v0.0.40 (2026-12-12)

### More macros compile

The compiler runs macros on its own interpreter, and several popular libraries used something it didn't support yet:

- http4s: `uri"..."` and `path"..."` literals.
- circe: `json"..."` literals.
- jsoniter-scala: field-name mappers such as `JsonCodecMaker.make(CodecMakerConfig.withFieldNameMapper(...))`.
- iron: any use of it, even `val x: Int :| Positive = 5`, made the compiler hang.
- A macro that wraps a parse in `Try`, or catches one exception type and lets others through, did the wrong thing: every exception matched any JDK exception class, so `Try("x".toInt)` never failed and `catch case _: IndexOutOfBoundsException` caught a `NumberFormatException`. circe, jawn and jsoniter-scala ran into this.

The Typelevel toolkit test now derives a circe codec and builds a `uri"..."`, jsoniter-scala now passes the community build, and iron is in it again.

### `run --interpret` with `IOApp`

`scalino run --interpret` failed with "no main(Array[String]) method" on an `object Main extends IOApp.Simple`, or any object that inherits its `main` from a trait. It now finds it. A cats-effect program still needs threads, which the interpreter doesn't have, so scalino says so and links it instead.

### Faster edits under `-w`

`run -w` and `package -w` keep the lowered code of every method between links and only lower again what changed. Saving an edit to an http4s server and getting the new response back took 2.61s and now takes 1.92s. The linker uses about 0.8 GB more memory and the first link is 0.7s slower. `SCALINO_LOWER_CACHE=0` turns it off.

### cats-effect

- Fibers could hang forever on ARM64 (0% CPU, every worker parked). `getStackTrace` read the stack trace without a lock, so a thread could see the array another thread had just stored before its elements, and return nulls. cats-effect gets and sets the trace of every exception it raises, the null frame threw a `NullPointerException` that killed the fiber, and `parTraverse_` waited for it. Scala Native's main branch has the same bug.
- A lambda that captures nothing is now created once, as on the JVM, instead of on every evaluation. A cats-effect benchmark allocates 22.5% fewer objects.

### Fixes

- The linker failed now and then with an `IllegalMonitorStateException` while unpacking jars. `f(a).synchronized { ... }` called `f` three times, and nothing held on to the locked object, so the linker's compacting collector could move it while it was locked. In your programs the receiver of `synchronized` is now evaluated once too.
- `//> using resourceDir` and `//> using jar` are resolved beside the file that declares them, like other paths. Before, a relative `resourceDir` was taken from where scalino ran and its files were embedded under the wrong name, so `getResourceAsStream` returned null.
- Nix: `mkScalinoApp` no longer strips its output, which cut a cosmo binary in half.
- `cosmo`: `Thread.park` could throw an `AssertionError` when a signal arrived while the thread was waiting.

### Cosmopolitan on Intel Macs and under Rosetta

The x86_64 half of a `cosmo` binary had three bugs on macOS, found while porting a GUI toolkit and reproduced under Rosetta 2 on Apple silicon:

- Threads could hang. `pthread_join` waits for a new thread in a loop around `sched_yield`, which Cosmopolitan does with `select()` on macOS, and the copy of it the linker picked passed whatever was in the registers: with no timeout, `select()` sleeps forever. The collector's worker threads, `new Thread(...).start()` and `ProcessBuilder.start()` (Scala Native reaps child processes from a thread under Cosmopolitan) all went through it. Under Rosetta, creating the first thread also crashed or spun inside the kernel call, because Rosetta reads two arguments a real Mac lets Cosmopolitan leave empty.
- `System.nanoTime()` returned 0 on every call: Cosmopolitan has no `CLOCK_MONOTONIC_RAW` there. It now reads `CLOCK_MONOTONIC`, which was itself wrong: Cosmopolitan computed it from the CPU's cycle counter as if every Mac ran at 3 GHz, so under Rosetta (1 GHz) time passed three times too slowly. It now comes from the kernel's `mach_absolute_time`, and so do sleeps and timed waits.
- CI runs the Cosmopolitan tests' x86_64 build under Rosetta on an Apple silicon runner too, and a new test covers the collector's threads, a user thread, a child process and the clocks.

## v0.0.39 (2026-12-08)

### One binary for every OS

`--native-target-triple cosmo` links against [Cosmopolitan libc](https://github.com/jart/cosmopolitan) and writes one file that runs on Linux, macOS, Windows, FreeBSD, NetBSD and OpenBSD, on x86_64 and ARM64:

```console
$ scalino package Hello.scala -o hello --native-target-triple cosmo
$ ./hello
Hello from Mac OS X on aarch64
```

The file holds an x86_64 and an ARM64 build of the program, both linked on your machine with the clang you already have. There is no cosmocc to install: the first build downloads about 44 MB of Cosmopolitan (its headers, libraries, linker and loaders) from scalino's mirror, each file checked against a pinned sha256. `x86_64-unknown-cosmo` and `aarch64-unknown-cosmo` build one architecture, for a smaller file.

- `scalino run` and `scalino test` take the target too and run what they built on your machine.
- In Scala, `LinktimeInfo.isCosmopolitan` is true and `isLinux`, `isMac` and `isWindows` are false. `Platform.isLinux()`, `isMac()` and `isWindows()` tell at run time where the program is, and so does `os.name`.
- The CI builds the tests on Linux, macOS and Windows, x86_64 and ARM64, and runs the same files on all six.
- Nix: `nativeTargetTriples = [ "cosmo" ]` in `mkScalinoApp`.
- On Windows the file needs an `.exe` or `.com` name; Windows on ARM runs the x86_64 build, emulated. On Apple silicon the first run compiles a small loader with the system's `cc`.
- What Cosmopolitan doesn't have (`wordexp`, POSIX timers) fails to link, and there are no virtual threads and no static C libraries such as OpenSSL. The README's "One binary for every OS" has the details.

### One binary for both Macs

`--native-target-triple universal2-apple-darwin` links the program for x86_64 and for ARM64 and writes both into one file, as Apple's `lipo` does, so one download runs on Intel and Apple silicon Macs. Each half is linked as if it were the target, with its own sysroot and static C libraries, which means Linux and Windows build it too, with no Mac tools. `scalino run` and `scalino test` take it on a Mac, `--format tar,brew` writes one tarball and a formula that uses it on every Mac, and Nix builds it as well.

### Build output

When one command links several programs (cosmo's two architectures, `package --main-class a,b`, several targets), the status line says which one it is on: `[2/2] aarch64: Optimizing`, then `Making the APE of x86_64 + aarch64` or `Making the universal binary of x86_64 + aarch64`.

### Faster

- A `java.lang.Long` that fits in 58 bits is no longer allocated: like small `Integer`s, it is kept in the reference itself. The compiler typechecking a project allocated 820,800 of them and now none.
- The linker no longer boxes the ids of local values in its hash maps, 4% of everything it allocated: linking the compiler takes 2.4% fewer instructions.

## v0.0.38 (2026-12-06)

### Windows links again

v0.0.37 on Windows failed in its first link with "... cannot be cast to ObjectMonitor", a segfault or a hang. The toolchain runs on the generational collector since v0.0.37, and a minor collection freed the monitor of an inflated lock (one that was contended, or used with `wait` and `notify`) when the locked object had already survived a collection. Only the regular object header is affected, which Windows targets use by default. Your own programs were affected only when linked with `SCALANATIVE_GC_GENERATIONAL=1` for Windows or with `--native-compact-headers=false`. `GC_VERIFY_REMSET=1` checks lock words now too.

### New commands

- `scalino init [dir]` writes a new project and says what to run next. There are two templates: `app` (a program and a munit test) and `fullstack` (a Scala Native server with a Scala.js client embedded in it). On a terminal it asks which one; `-t` names it and `-y` takes the first.
- `scalino add com.lihaoyi::upickle` looks up the latest stable version and writes the `//> using dep` line, into `project.scala` if there is one. `--test` and `--compile-only` write `test.dep` and `compileOnly.dep`. `remove` takes the dependency out, `outdated` lists the ones with a newer stable version and `update` rewrites them, all or the ones you name.
- `scalino fmt` runs scalafmt without a JVM. scalafmt publishes itself for Scala Native (from 3.8.4 on), so scalino links the version your `.scalafmt.conf` names like any other program and keeps the binary in `~/.cache/scalino/tools`. The first use of a version takes about a minute, later ones start at once. The arguments go to scalafmt as they are (`scalino fmt --test`). Without a `.scalafmt.conf` it formats with the latest scalafmt and its defaults for Scala 3.
- `scalino upgrade` replaces an installation made by `install.sh` or `install.ps1` with the latest release, or with the version you name. `--check` only looks. For a scalino from Homebrew, apt, dnf, Scoop or Nix it says which command upgrades it.
- `scalino doctor` prints the version and how it was installed, checks the tools of the installation, clang and a JavaScript runtime, and shows where the dependency cache and the sysroots are and how big they are. It exits with 1 when something a build needs is missing.
- `scalino completions install` writes the completion script of your shell into your home and says what `~/.zshrc` or `~/.bashrc` still needs. This is for `install.sh` and tarballs; the packages already install the scripts. On a terminal, the first run tells you once when your shell has none. The scripts now complete each command's own options instead of every build option after every command.
- `scalino --help` is the commands and the common options on one screen. `--help-full` is the full text, and `scalino help <command>` works too. A mistyped command or option names the closest one: `rnu` gives `run`, `--wach` gives `--watch`.

`upgrade`, `fmt` and the template question of `init` have not been run on Windows yet.

### Build output

- On a terminal a build is one status line (Compiling, Linking, Optimizing and so on) that is erased when the step is done, where a hello world used to print fourteen lines before its own output. Warnings and errors stay. `-v`, or a stderr that is not a terminal, prints every line as before. Resolving and downloading dependencies and the Scala.js link use the same line.
- The linker's log goes to stderr, so `scalino run . | jq` and `out="$(scalino run .)"` get only what the program prints.
- A build that cannot link (a dependency with no Scala Native artifact, an undefined C symbol) ends with the message and no longer with the linker's stack trace.

### Faster when nothing changed

- A second `scalino test` with nothing changed linked the whole program again. On a project with one suite it took 5.7 seconds and now takes 0.3.
- A Scala.js link always ran. It is now skipped when the class path, the linker's options and the files it wrote are what they were, as a native link already was: the same `scalino test` on Scala.js went from 3.7 seconds to 0.2.

### Installing

- Arch: [`scalino-bin`](https://aur.archlinux.org/packages/scalino-bin) is on the AUR (`yay -S scalino-bin`).
- Windows: `scoop install https://raw.githubusercontent.com/lolgab/scalino/main/packaging/scoop/scalino.json`.
- Docker: `ghcr.io/lolgab/scalino` is Debian with scalino and clang, for amd64 and arm64.
- GitHub Actions: `uses: lolgab/scalino/setup-scalino@main` installs scalino on Linux, macOS and Windows runners and caches the dependencies and sysroots.
- apt and dnf: adding the repository is one download (`apt/scalino.sources` with the signing key inline, `dnf/scalino.repo`), shown in the README. The repositories now hold the latest release only, so `apt install scalino=<older version>` no longer finds one; `install.sh` with `$SCALINO_VERSION` does.
- Every release has a `.tar.xz` next to each `.tar.gz` (143 MB against 181 MB). `install.sh` takes it when the machine has `xz`.

### Fixes

- A file called `<name>.test.scala` outside a `test` directory was main scope, so `scalino run .` next to one failed to compile it. It is test scope wherever it is, as in scala-cli, and the language server typechecks it with the test dependencies.
- A program that reaches `ClassLoader.getResources` did not link ("Unknown method java.lang.ClassLoader.getResources"). sconfig's `ConfigFactory.parseResources` calls it. It returns no resources; embedded resources are still read with `getResourceAsStream`.

## v0.0.37 (2026-12-05)

### Linking uses less memory

A release-fast link of perfect-diet (an http4s and skunk app of about 8000 lines) peaked at 11.4 GB and took 5 minutes 20 seconds on a 16 GB macOS arm64 machine, most of it swapping. It now peaks at 4.9 GB and takes 95 seconds, so release builds fit on a 7 GB CI runner again. What changed:

- A one-shot link (`package`, `run`, `test`) no longer keeps what only the next relink of `run -w` needs: the previous reachability analysis, the optimizer's state and every parsed NIR file.
- Methods are lowered one at a time, right before code generation, instead of the whole program first.
- The linker runs with GC evacuation and grows its heap only when less than 30% of it is free (`GC_MAX_FREE_RATIO=0.7`). Before, a fragmented heap grew on every collection. Exporting `SCALANATIVE_EVAC_ENABLE` or `GC_MAX_FREE_RATIO` overrides these.
- The compiler, linker and language server use a generational collector: a collection usually looks only at objects allocated since the previous one. On the same link it cut the time spent in GC from 11 to about 6.5 seconds.

The generational collector needs write barriers in the generated code, which cost a few percent on programs that hardly collect (7% more instructions on an http4s server). It stays off for your programs; `SCALANATIVE_GC_GENERATIONAL=1` at link time turns it on, and `GC_VERIFY_REMSET=1` at run time checks after each collection that no barrier was missed.

### Faster programs

- `Some`, `Right`, `Success`, cats-effect's `IO.Pure`, `ArraySeq.ofRef` and immutable `HashSet` are no longer allocated when what they hold is a plain object or null: the reference is the object's pointer with a tag in its low bits, as boxed `Int`s already are. The compiler allocates 4% fewer objects. `Some(1)` and `Some(Some(x))` are still allocated.
- A thread coming back from a blocking call (a socket read, `kevent`) no longer takes the lock that every such return shared, and allocation no longer calls `memset` for every object. An http4s hello-world server answers about 15% more requests per second under `wrk`.

As with boxed integers, two `Some(x)` of the same `x` are now the same reference (`eq`), and `synchronized` on one of these objects throws.

### Fixes

- Ctrl+C on `scalino run` no longer gives the prompt back while the program is still shutting down. scalino waits for it to exit and exits with its code, so a server's port is free for the next `scalino run`. A second Ctrl+C kills the program.
- `classOf[Integer].isInstance(42)` crashed with a segfault, also through a `ClassTag` pattern like `case _: T`, and so did a failed cast of a boxed `Int` (`(1: Any).asInstanceOf[String]`). `getClass` on a boxed `Ptr` returned the wrong class, and `synchronized` on one wrote into the memory it points to.

## v0.0.36 (2026-12-04)

### New targets from Scala Native 0.5.13

`--native-target-triple` takes 20 more triples, and `scalino sysroot build` assembles a sysroot for each, so they all link from any host:

- Linux on RISC-V (`riscv64-unknown-linux-musl`, and `-gnu` with Debian 13's glibc 2.41), 32-bit x86 (`i686-unknown-linux-gnu`) and 32-bit ARM (`armv7-unknown-linux-gnueabihf`, and `armv6-unknown-linux-gnueabihf` for the Raspberry Pi 1 and Zero).
- Android, as programs for [Termux](https://termux.dev): `aarch64-linux-android`, `x86_64-linux-android`, `armv7a-linux-androideabi`. Android 7 (API level 24) or later.
- FreeBSD 14.4, NetBSD 10.1 and OpenBSD 8.0, on x86_64 and aarch64. The first build downloads the release sets (160 MB for FreeBSD, 125 MB for NetBSD, 650 MB for OpenBSD) and keeps only headers and libraries.
- iOS, tvOS and watchOS, including the simulators, from the same headers and stubs as the macOS sysroot. The binaries are plain executables that `xcrun simctl spawn` runs; an app bundle and code signing are still Xcode's job.

There is no 32-bit musl target: musl's `time_t` is 64-bit everywhere and Scala Native's POSIX bindings assume a C `long`. The static C libraries (OpenSSL and the rest) are still only for the eight earlier targets. On NetBSD, exceptions have no stack traces, as in Scala Native. On OpenBSD, a stack overflow on the main thread ends the program with a segfault instead of throwing `StackOverflowError`, because OpenBSD doesn't let a program protect a page of that stack.

The Linux and Android binaries are tested under QEMU and in Termux's Docker image, the BSD ones in a VM and the iOS ones in the simulator. Getting the 32-bit targets to run took three fixes: links add `-latomic`, `new UInt(x)` no longer recurses forever, and the GC no longer takes every pointer above 2 GB for a tagged integer and frees what it points to.

### Fixes

- `getClass` on a boxed `Int`, `Char`, `Boolean` and the other small boxes crashed with a segfault since v0.0.35, and `synchronized` on one was not refused. scalino-dotc hit it on neotype's `comptime('b'.toUpper)`.
- `scalino test` no longer overwrites the main build's classes, so the next `scalino run` doesn't recompile everything.
- The compiler runs on a 512 MB stack. Inlining in magnolia on a case class with 254 fields overflowed the 8 MB main thread.
- On Windows, a link could fail with "Failed to create process ... The handle is invalid. (6)" or hang with clang still running. Starting a process with stderr merged into stdout, as the linker runs clang, closed one handle twice, which could close a handle another thread had just opened. The same goes for programs that start processes from several threads with `redirectErrorStream(true)`.
- The heap the GC reserves at startup stays within half the data size limit (`ulimit -d`). On OpenBSD, whose default limit is below the RAM, every program used to exit with "Failed to allocate heap space".

### Installing

`install.sh` refuses to install a release whose `.sha256` it can't download, where it used to warn and go on. Every release file now also has a signed build provenance attestation: `gh attestation verify <file> --repo lolgab/scalino` shows which commit and workflow run built it.

### Language server

- Typing no longer leaves go-to-definition waiting behind a typecheck for every keystroke. The server skips requests the editor cancelled, and semantic tokens, inlay hints, code actions and highlights that a newer edit made stale are answered with `ContentModified` instead of being computed.
- Definition and hover now work on a case class without a companion, on enum cases and their parameters, on the right-hand side of `val (a, b) = ...`, on the first letter of a `derives` type and on `private[pkg]` qualifiers. `C()` on a class from a file you haven't opened no longer reports "Expected a term, but found a type".
- The server no longer keeps about 50 MB per edit, completion after a keyword no longer builds a new compiler each time, and inlay hints no longer compute a full scope for every hint.
- The server recovers from `OutOfMemoryError` and `StackOverflowError` in the compiler instead of going silent, and starts a fresh compiler when idle after 300 edits.

### Macros

The macro interpreter handles more of what libraries do in their macros: closures of up to 8 parameters, `Symbol#tree`, `reflectiveSelectable`, higher-order and name-based extractor patterns, type parameters known only through a `Type` given or context bound, union and intersection type tests, and objects that implement members of their parent class. In the community build, scala-yaml, borer, shapeless3, sourcecode, pprint, tapir, magnolia and ducktape now pass.

## v0.0.35 (2026-11-28)

### Code coverage

`scalino test --coverage` and `scalino run --coverage` build your program with the Scala 3 compiler's coverage instrumentation, run it and print a per-file table.

- `--coverage-report` writes html, lcov, cobertura, scoverage or json.
- `--coverage-fail-under` (plus `-branches` and `-file` variants) fails the command below a threshold.
- `scalino coverage` reports again from the last run.
- Every flag has a `//> using coverage.*` directive, plus `coverage.exclude` and `coverage.excludeClass`.

Works on Scala Native and Scala.js, with `dependsOn` modules, and with `run -w` (a report each time the program ends). The plain build stays incremental: instrumented classes go to their own directories.

### Scala Native 0.5.13 and 4-byte object headers

- Scala Native is now 0.5.13. It brings soft and phantom references and a reworked RTTI.
- Object headers are 4 bytes again. A heap of 5M small objects and 2M Integers takes 279MB, against 399MB without compact headers.
- Locking works like HotSpot's lightweight locking, and the old 1023-thread and 32K-monitor limits are gone. An uncontended lock is 1.8x cheaper than before.
- Breaking: `--native-compact-byte-arrays` and `//> using nativeCompactByteArrays` are gone. Byte arrays always keep their data where jsoniter-scala expects it. An old directive only prints a warning.

### JDK 21 API

Code now compiles against the JDK 21 API instead of JDK 17's, so virtual threads (`Executors.newVirtualThreadPerTaskExecutor()` and friends) are available.

### VS Code extension on the Marketplace

The extension is on the VS Code Marketplace as `lolgab.scalino`, so you no longer need to install a `.vsix` by hand. Its settings and commands moved from `scalino-lsp.*` to `scalino.*`. Rename them in your settings if you set any. Future releases update the extension only when it changes.

The Zed extension is submitted to Zed's gallery as **Scalino** ([zed-industries/extensions#8480](https://github.com/zed-industries/extensions/pull/8480)), and releases update it the same way.

### Cross-compilation

- `scalino sysroot build` no longer breaks when a distribution deletes a package. v0.0.34 failed on a clean machine with a 404 for Alpine's `openssl-libs-static`, which Alpine had replaced with a newer build. Every pinned file is now downloaded from a copy scalino keeps (the [`sysroot-sources`](https://github.com/lolgab/scalino/releases/tag/sysroot-sources) release), then from upstream, and checked against the same sha256. `SCALINO_SYSROOT_MIRROR=off` uses upstream only.
- New static library: `utf8proc`, installed when the classpath has scala-java-locales. skunk needs it to log in with a SCRAM password, and the link used to fail with `unable to find library -lutf8proc`.
- `scalino test --native-target-triple <host triple>` links the tests against the sysroot and runs that binary. It used to fail with `Cannot run program ".scalino-build/ScalinoCliTestMain/bin"`, or run a stale one. On Linux a musl triple of the machine's architecture works too, since the binary is static: `scalino test . --native-target-triple x86_64-unknown-linux-musl` tests what you deploy. The link that finds the test frameworks uses the sysroot as well, so the machine needs none of the project's C libraries.
- A triple with a sysroot is always linked against it, also when it is the host's own. `package` and `test` used to pick up Homebrew's libraries on a Mac.
- macOS targets: no more `ld: warning: no platform load command found` for every object file.

### Release builds

- `--native-mode release-fast` and `release-full` were many times slower than in v0.0.34 on anything large: 13 minutes in "Generating intermediate code" for an http4s server, and hours for the compiler itself. The 4-byte headers keep every class descriptor in one global, and LLVM walked all of it again for each `match` it turned into a table. That global now has an object file of its own.

### Build directory and daemon

- `.scalino-build` remembers which scalino made it. After an upgrade the next build empties it and starts over. Before, object files of the old version could be linked with new ones, and the program ran with wrong field values until `scalino clean`.
- `scalino daemon stop` stops the daemons of the current directory only, and `scalino daemon stop all` every one. A daemon that does not answer is killed.
- `scalino daemon status` no longer waits for a daemon that is compiling: it says what it is busy with and for how long.
- Each daemon logs its requests and how long they took (`~/.cache/scalino/dotc-daemon/<id>.log`). A compile still running after 5 minutes prints the daemon's pid and how to stop it, and on macOS saves a stack sample for a bug report.

### Fixes

- skunk's `sql"..."` with two or more interpolated values failed to compile with a `MatchError` in the macro interpreter.
- `//> using exclude data` drops the whole directory, and patterns are relative to the file with the directive.
- `scalino test` passes `nativePkgConfig` and `nativeLinking` to the link that finds the test frameworks too.
- macOS Intel: multithreaded programs could crash with SIGILL when the GC stopped a thread. The safepoint signal handler overwrote part of the kernel's signal frame.
- `scalino-lsp` no longer fails every request with "Could not find package scala" after `brew upgrade`. It reruns `setup-ide` when its config points at a deleted install, and picks up a new config without a window reload.

## v0.0.34 (2026-11-23)

### Multi-module builds

`//> using dependsOn ../core` splits a project into modules. Each module compiles on its own, with its own dependencies. See the README's Modules section.

### `//> using toolkit`

scala-cli's syntax: `//> using toolkit default` (Scala Toolkit 0.9.2), `latest`, or a version, and `test.toolkit` for test scope. `typelevel:` picks the Typelevel Toolkit.

The Scala Toolkit works as in its tutorials (os-lib, upickle, sttp, munit). On Linux, sttp needs `libcurl4-openssl-dev` and `libidn2-dev`. On the Typelevel Toolkit, circe's `derives Codec.AsObject`, http4s's `uri"..."` and weaver's source positions don't expand in the macro interpreter yet; the README lists workarounds.

### A better `scalino repl`

- Multi-line editing, syntax highlighting as you type, Tab completion, history in `~/.scalino_history`, bracketed paste.
- Values print with pprint: `P(x = 1, name = "a")`, case objects by name, `Range(1, 2, 3)`.
- `scalino run --interpret` works for code in packages.

### Macros

- Macros can read classpath resources (`getClassLoader`, `getResources`), so Dumbo's `withResourcesIn` expands.
- `Position.ofMacroExpansion` is the inline call site. munit's `Location` now points at your test instead of munit's `MacroCompat.scala` (#13).

### Fixes

- `scalino-lsp` no longer crashes with SIGSEGV in release builds (codegen marked pointers that may hold tagged small integers as dereferenceable).
- Regexes accept `\e`. dotc uses it to strip ANSI codes whenever a `@nowarn("msg=...")` or `-Wconf:msg=` filter is in play, so those projects crashed with `PatternSyntaxException`.
- The Windows build of `scalino-dotc` links again.

### Other

- CI builds the compiler and the LSP with a released `scalino-dotc` (#12).

## v0.0.33 (2026-11-22)

### `scalino repl`, `run --interpret` and scripts

- `scalino repl` runs on the macro interpreter, with one warm compiler kept between inputs.
- `scalino run --interpret` runs a program's TASTy on the interpreter instead of linking it. Code that needs native-only features falls back to linking.
- `.sc` scripts work: the body is wrapped in a main method.

An edit-and-run cycle on a small program goes from 3.1s to 0.29s.

### `publish-local` and `publish`

- `scalino publish-local` writes the jar (`.tasty` + `.nir` or `.sjsir`), sources and javadoc jars, POM and `ivy.xml` to `~/.ivy2/local` (or `~/.m2` with `--m2`), so another project can depend on it with `//> using dep org::name::version`.
- `scalino publish` uploads a signed bundle to the Sonatype Central Portal, PUTs to other Maven repositories, or writes a Maven layout to a directory. It reads scala-cli's `publish.*` directives and flags.

### Warm compiler daemon

scalino now keeps a `scalino-dotc` process running per classes directory, so a small edit doesn't reload the classpath. One-file edits go from 0.67s to 0.22s on a mid-sized project. Turn it off with `--no-daemon` or `SCALINO_DOTC_DAEMON=0` (it is off by default under `$CI`). `scalino daemon status|stop` manages it.

### Faster macros

The macro interpreter got several rounds of work: less work and allocation per call, `return` without exceptions, and caches shared across expansions. Projects that use macros heavily compile noticeably faster.

### Faster linking and runtime

- Interflow allocates much less per block: about 20% less time optimizing natively, same output.
- Idle GC mark workers block instead of spinning: around 35% less system time during links.
- Module loads and stack-overflow checks are inlined: about 7% faster on a compiler-heavy workload.
- Direct codegen respects `-f[no-]omit-frame-pointer` from `--native-compile`, so frame-pointer profilers like macOS `sample` show real stacks.
- Fixed `currentSize` going stale in Interflow.

### Other

- The Homebrew formula is published to `lolgab/homebrew-tap`: `brew install lolgab/tap/scalino`.
- New README, editor READMEs and website.

## v0.0.32 (2026-11-16)

### Fixes

- **File descriptor leak in test discovery.** `ZipFile` leaked its file when the constructor threw (for a directory or a non-zip file). Test discovery hit that once per class on a classpath with a resource directory, and a project with ~450 tests ran out of descriptors on macOS: every later process spawn failed with `Could not adddup2 pipe file descriptor 0 [errno=9]`. `walkFileTree` also closes its directory streams now when a visitor returns `TERMINATE` or throws.
- Test discovery skips classpath directories when reading test classes from jars.

### Windows

Direct LLVM codegen now works for the Windows gnu ABI and is on by default there, as on the other platforms.

## v0.0.31 (2026-11-15)

### Windows

scalino now runs on Windows and builds for it, on x86_64 and aarch64 (gnu ABI, llvm-mingw). Install with `install.ps1` or the release zips.

### Several main classes in one `package`

`scalino package --main-class A,B` (or `//> using mainClass A B`) compiles once and links one binary per main class in a single linkdriver process. Each main class keeps its own incremental state, so building one never throws away another's. In watch mode, every main class and target triple now relinks incrementally. `run`, `--format` packaging and Scala.js still take a single main class.

### Faster GC

With multithreading on, Immix now runs marking, sweeping and evacuation on `GC_NPROCS` threads (default: number of processors, capped at 8). It is still stop-the-world. Linking http4s: GC pauses 6.5s -> 2.6s, link 13s -> 9s. The parallel marker also prefetches, which helps most on scattered heaps.

### Cross-compilation

- Linux musl and gnu sysroots include zlib.
- macOS sysroot generates `sys/posix_sem.h`, needed by Commix.
- Sysroots are rebuilt when their recipe changes.
- Windows `time.c` uses the CRT's `*_s` functions under UCRT.
- `connect()` is decided by `SO_ERROR` instead of `POLLIN`.
- `--native-*` flags now win over `//> using` directives.
- Silenced the `llvm-config` probe.

### Other

- The `_2.13` Scala Native runtime jars are excluded from dependencies, like the `_3` ones.

## v0.0.30 (2026-11-11)

### Faster watch mode

- Relinks after a small edit take 0.3-0.4s instead of 1.0-1.4s. The classpath is no longer re-walked on every relink, Interflow really is incremental now (before, every optimized method looked changed), and native-library jars are scanned once per session.
- Fixed a stale binary when two relinks happened within the same second.
- Sources are polled every 50ms instead of every 500ms, and a build starts once files stop changing, so an editor that truncates then writes no longer triggers two builds.
- Opt-in Lower cache: `SCALINO_LOWER_CACHE=1` (or `verify` to check it against a full Lower).

### Faster one-shot links

A warm hello-world link goes from ~1.1s to ~1.0s: faster SHA-1, jar stamps that skip rehashing unchanged native-library jars, zip scans of classpath jars instead of `Files.walk`, and classes from the previous build parsed in parallel before Reach starts (`SCALINO_REACH_PREFETCH=0` turns that off).

### Smaller `.scalino-build`

- Native-library jars are unpacked without `.nir` and `.tasty` files (35MB -> 3.5MB for hello world).
- `link/<main>` is a hard link to the native binary instead of a second copy, and the `bin` copy is a copy-on-write clone where the filesystem supports it.

### Fixes

- Direct codegen no longer gives `externRedirect` wrappers the bare C name.
- `BasicMonitor.inflate` fixed with compact object headers.
- libunwind's arm64 sysctls are cached.

### Other

- Rebased on Scala Native main (ae1823a).
- The VS Code extension is built and published on `vscode-v*` tags.
- Docs and comments cleaned up (#11).

## v0.0.29 (2026-11-05)

- Existing posixlib and clib externs keep their Scala Native 0.5.12 link names.
- Dropped the `CompletableFuture` fix; it is upstream now.

## v0.0.28 (2026-11-04)

- Rebased on Scala Native main and Scala 3.10.0 (#9), with fixes for two 3.10.0 compiler bugs.
- Fixed an escape analysis miscompile: when a caller's memory is collapsed, it must escape.
- The link cache takes link-time `SCALANATIVE_*` environment variables into account.

## v0.0.27 (2026-11-01)

- `--post-link <cmd>` / `//> using postLink` runs a command on every linked native binary.
- `--run-env KEY=VALUE` / `//> using runEnv` sets environment variables for `run` and `test`.
- `run -w` forwards SIGINT/SIGTERM to the program and exits with its exit code.
- Scala.js: `jsClientOut` writes the client to a directory instead of embedding it, with scala-cli's module split styles. A jsClient follows the server's native mode, and `scalino test` builds and embeds it.
- Scala.js is documented in the README and on the website.

## v0.0.26 (2026-10-31)

### Scala.js

scalino can now target Scala.js, with the Scala.js linker compiled to Scala Native (`scalino-jslink`), still no JVM.

- `--js` or `//> using platform js` for `run`, `package`, `compile`, `test`, `setup-ide` and `lock`, with scala-cli's flags, directives and defaults.
- `jsClient`: embed a Scala.js project in a Scala Native server as `/client/main.js`. `shared` sources compile into both.
- Watch mode keeps one Scala.js linker process alive.
- Base libraries are available offline.

### Other

- `run -w` runs the program in the background and restarts it after each successful build. A failed build leaves the old one running.
- Shell completion for the Scala.js option values.

## v0.0.25 (2026-10-28)

- Debug info is opt-in: `--native-debug-info` or `//> using nativeDebugInfo true`.
- `package` writes its output to a temp file and renames it, so an interrupted build never leaves a half-written binary.
- Fewer allocations in the linker, and GC evacuation skips cycles that would free little.

## v0.0.24 (2026-10-22)

- The macro interpreter runs JDK method bodies from Scala Native's javalib TASTy, so it needs far fewer hand-written intrinsics.
- Faster macro interpreter: intrinsics are pre-filtered by method name, partial functions are probed without stack traces, and name checks don't use regexes.
- `scalino-dotc`, `scalino-linkdriver` and `scalino-lsp` are linked with LTO (thin on linux-x86_64, full elsewhere).

## v0.0.23 (2026-10-18)

- chimney 2.x macros work (#7). Fixed an enum crash under `-Yexplicit-nulls`.
- Macro expansions reuse one big-stack thread instead of starting a new one each time.
- Fixed running out of memory in the monitor table: thin lock owner ids are leased per live thread.
- `test` detects the test directory scope correctly. Fixed "File name too long" in cache keys.
- Nix: `mkScalinoApp` installs the binary for host builds.
- The apt/dnf repositories keep only the latest two releases.

## v0.0.22 (2026-10-16)

### Profile-guided builds

`scalino-linkdriver`, `scalino-dotc` and `scalino-lsp` are built with profile-guided optimization, both in LLVM and in Interflow's inlining. The compiler is about 13-14% faster.

### Macros

chimney macros expand now, and the interpreter handles type tests on host arrays.

### Other

- GC: fixed Immix heap growth thrashing on big links. aarch64 safepoint trampoline resumes through sigreturn.
- Nix: cross-compilation works, using scalino's sysroots.
- macOS sysroot generates a `libobjc.tbd` stub, so cross-built macOS programs can link libobjc.

## v0.0.21 (2026-10-10)

- scalino-lsp: main and test sources are separate projects (test dependencies only resolve in test code), and references and rename search the whole workspace.
- Cross builds fetch `ld.lld` when the system doesn't have one.
- macOS sysroot exports plain `realpath`, `syslog` and `dispatch_*` names.

## v0.0.20 (2026-10-10)

- Cross targets get static OpenSSL, libidn2, s2n-tls and libcurl when a dependency on the classpath needs them, or ahead of time with `scalino sysroot build <triple> --with <lib>`.
- scalino-lsp: go-to-definition works for symbols in project files the editor hasn't opened, and the server stays idle in workspaces without `.scalino-build/scalino-lsp.json`.
- Windows: file type probes no longer use POSIX `S_IS*`.

## v0.0.19 (2026-10-08)

- scalino-lsp uses much less memory: 1.8GB -> ~640MB after 300 completions, thanks to GC evacuation, heap growth based on live data, and recycling the presentation compiler when idle.
- Watch mode runs the long-running linkdriver with evacuation on, and Immix returns free blocks to the OS.
- Nix: pkg-config support for native C dependencies.
- Macro interpreter: structural quote type patterns, more of the `quotes.reflect` API, a fix for by-name `Option` defaults, and `Character.getNumericValue`.

## v0.0.18 (2026-10-07)

### Incremental compilation and watch mode

- Stale `.nir` and `.tasty` files are removed when a file is deleted or its declarations change, including `@main` methods.
- Watch mode re-resolves sources on every poll, so renaming, deleting or adding files doesn't crash it.

### Cross-compilation

- `package --native-target-triple` builds missing sysroots automatically.
- Every non-host Linux target links with lld. Fixed cross builds from a Linux host.
- Shell completions cover target triples and sysroot arguments.

### Other

- Escape analysis specializes on exact argument classes.
- Fixed a GC crash on x86_64: the safepoint trampoline now preserves `%r10` and the red zone.
- scalino-lsp: go-to-definition keeps working after you close a jar source buffer.
- `--help` colors directives, inline code and flags like scala-cli.
- `setup-ide` creates `.scalino-build/` first and no longer creates an unused directory.
- Recursive delete doesn't follow symlinks.

## v0.0.17 (2026-10-06)

### Cross-compilation

- `--native-target-triple` builds for glibc and musl Linux, macOS and Windows (mingw), x86_64 and aarch64.
- `scalino sysroot build <triple>` puts the sysroot together on your machine from pinned upstream files (Debian packages, Zig's Darwin headers, llvm-mingw), using only curl and tar.

### Packaging

`scalino package --format deb,rpm,docker,tar,brew`. Metadata comes from `//> using package*` directives or `--pkg-name`/`--pkg-version`/`--release-url`.

### Optimizer

- Escape analysis: objects that don't escape go on the stack. On by default in release modes.
- `--native-prune <class|package|Class#method>` replaces method bodies with a throw at link time and drops whatever only they reached.

### GC

Evacuation fixes: compact headers, large objects, identity-hashed objects, interior pointers, and a safepoint trampoline that keeps the CPU flags.

### Editors

- Editors offer to run `scalino setup-ide`, and fail fast when the LSP can't warm up.
- Inlay hint kinds can be toggled in editor settings.
- scalino-lsp skips hidden and build directories, and no longer fails on a null `rootUri`.
- The editor extensions are now named "Scalino".

### Other

- `package` fails fast when `-o` is a directory.
- A long-running linkdriver restarts after a failed link.
- `install.sh` makes no API call for pinned versions, supports a token, and reports rate limits clearly.
- `Inflater`/`Deflater` fix.

## v0.0.16 (2026-10-03)

### Compact object headers

Objects now start with a single 4-byte header (lock and class id) instead of an rtti pointer plus a lock word. Smaller objects, on by default.

### Hermetic builds

- `scalino lock` writes `scalino.lock.json` with the URL and sha256 of every dependency jar. When the lock is present, dependencies are resolved from it.
- `--offline` / `SCALINO_OFFLINE=1`, and `SCALINO_CACHE`.
- Nix flake helpers: `mkScalinoCache`, `mkScalinoApp`, `mkScalinoDevShell` (#4).

### CLI

- Output wording and colors match scala-cli for compile, watch mode and diagnostics.
- Each command has its own `--help`.
- Boolean flags like `-w` are accepted before the sub-command.
- `test --test-only <glob>` links only the selected test classes.

### Faster watch mode

The linkdriver stays alive across watch-mode rebuilds and keeps its parsed NIR and reachability state in memory.

### Other

- `.tasty` files are written next to `.nir`.
- scalino-lsp reads dependency sources straight from jars.
- GC: one shared yield-point trap page instead of one per thread, and the heap doubles up to 1GB before it grows more slowly.
- `Files.isDirectory`/`isRegularFile`/`isSymbolicLink` call `stat` instead of throwing.

## v0.0.15 (2026-09-29)

- scalino-lsp bundles the javalib and nativelib sources jars, so go-to-definition on `java.*` opens Scala Native's own sources.
- `Ptr[T]` values are boxed as tagged pointers. A null `Ptr` no longer gets corrupted when boxed.
- `ArrayBuilder` use sites avoid boxing through `Array.newBuilder`.
- Commix GC gets the same fixes as Immix.

## v0.0.14 (2026-09-24)

- `--native-optimize=false` (or `//> using nativeOptimize false`) turns off Scala Native's optimizer.
- The GC heap histogram is opt-in, with `--heap-histogram`.
- Closed the remaining gaps in tagged-pointer boxing: no real allocation, and using a tagged box as a monitor throws.
- scalino-lsp improvements.
- Nix: zstd added to the dependencies (#3).

## v0.0.13 (2026-09-23)

### Smaller, faster runtime

- Small boxed primitives (`Boolean`, `Byte`, `Short`, `Char`, `Int`, `Float` and the unsigned types) are tagged pointers instead of heap objects on 64-bit targets.
- `--gc-stw-sweep` keeps threads paused through Commix's parallel sweep, which trades concurrency for throughput. Immix grows its heap more slowly.
- Faster linking: vtable signatures aren't re-sorted on every read, the control-flow graph is built in linear time, and Interflow's maps use `Long` keys.

### CLI

- `scalino completions` writes shell completions. They are included in every package.
- `--no-incremental` turns off Scala Native's incremental linking too.
- Incremental compilation works with direct codegen, and builds no longer bust the cache by being non-deterministic.

### Language server

scalino-lsp shuts down when idle, and Neovim clients reattach when it restarts.

### Other

- Linux CI uses LLVM 20 from apt.llvm.org.
- New heap viewer for GC heap graph dumps (development tool).

## v0.0.12 (2026-09-21)

### Faster linking

- Native-library jars are unpacked without their `.class` files, and the unpacked jars are cached by hash again.
- Less monitor and thread-local contention, found by profiling `scalino package`.
- Hash codes of NIR values, types and instructions are cached, and the linker's hot maps use `Long` keys.
- No thread is spawned per LLVM subprocess call.
- The compiler stops stat'ing the filesystem on every `Symbol#source`.

### Other

- libLLVM is statically linked into `scalino-linkdriver`.
- The multithreading flag is gone: it is always on.

## v0.0.11 (2026-09-19)

- The direct codegen flags dropped "experimental" from their names.
- Direct codegen no longer falls back to `.ll` files, and the "Produced N LLVM IR files" log line is correct.
- CI installs libLLVM for the linkdriver, and release deploys no longer overwrite the home page.

## v0.0.10 (2026-09-18)

### Direct LLVM codegen, on by default

The linker now builds LLVM IR in memory through the LLVM C API instead of writing `.ll` files and running clang on each one. It supports debug info, C++ exceptions and multithreading, so real programs no longer fall back to the old path. Multithreading is on by default too. Both can be turned off with `=false`.

### Macros

Fixed four macro interpreter bugs hit by jsoniter-scala. `writeToString` works now.

## v0.0.9 (2026-09-17)

- `compile` rejects `-o`/`--output`, which only `package` uses.
- Macro interpreter: quote patterns now match lambda-shaped quote bodies.
- New landing page, deployed to GitHub Pages.

## v0.0.8 (2026-09-17)

- Colored output, with a `--color` flag.
- `scalino clean`.
- `scalino version` shows the real scalino and Scala Native versions.
- macOS: `scalino` is re-signed after linking, so the OS no longer kills it on launch.
- Commands that aren't implemented are gone from `--help` and the README.

## v0.0.7 (2026-09-16)

- Neovim support for scalino-lsp.
- scalino-lsp adds type definition, prepare rename, selection range, inlay hints, semantic tokens and code actions.
- Compiler errors show their code as `E###`, with a link to its docs page.

## v0.0.6 (2026-09-15)

- coursier's `cs` launcher is bundled as `scalino-cs`, so `cs` no longer has to be on `PATH`.

## v0.0.5 (2026-09-15)

Release pipeline only: apt/dnf repositories are published from the release workflow, and the Windows build no longer gates releases.

## v0.0.4 (2026-09-15)

- VS Code extension for scalino-lsp.
- `scalino` with no source arguments uses the current directory.
- `setup-ide` puts `scalino-lsp` on `PATH` and no longer writes the editor's `settings.json`.
- scalino-lsp: diagnostics are debounced on edits, completion items carry more fields, and requests wait instead of failing while the presentation compiler is still starting.

## v0.0.3 (2026-09-14)

### Fully native toolchain

`scalino-linkdriver`, `scalino-dotc` and `scalino-lsp` are now built with Scala Native instead of GraalVM native-image. native-image is gone from the build.

### Language server

`scalino-lsp` now runs on the Scala 3 presentation compiler, the same engine Metals uses. Go-to-definition opens the sources jar of a dependency. The log file moved to `.scalino-build/`.

### CLI

- `compile` and `package` are separate commands, as in scala-cli.
- `package` names its output after the main class by default.
- No more busy-waiting in the CLI: multithreading is on.
- Faster change detection for incremental compilation: each file is tokenized once instead of matched with a regex per name.

### Other

- Scala 3.9.0.
- Jars are read through a real `ZipFileSystemProvider` instead of being extracted.
- Fixed a busy-spin in `CompletableFuture`.
- Nix: libz added to the dependencies (#1).

## v0.0.2 (2026-09-08)

- `scalino` and `scalino-dotc` are linked in release-size mode instead of debug, so they are smaller and faster.

## v0.0.1 (2026-09-07)

First release of scalino: a Scala 3 to Scala Native toolchain that runs without a JVM. The compiler, the linker and the CLI are all native binaries.

### What's in it

- `scalino` CLI modelled on scala-cli: `compile`, `run`, `package`, `test`, `setup-ide`, with most of scala-cli's Scala Native options and `//> using` directives (`dep`, `file`, `exclude`, `repository`, `resourceDir`, ...). All three dependency coordinate formats work.
- Macros run on scalino's own TASTy interpreter instead of a JVM. Tested against munit, upickle and jsoniter-scala derivation.
- Incremental compilation: changed files and the files that reference them are recompiled. `--no-incremental` forces a full build.
- `scalino test` runs sbt test-interface frameworks without a JVM. Test sources are kept apart from main sources, as in scala-cli.
- `scalino-lsp`, a language server that runs without a JVM: diagnostics, hover, go-to-definition (including into dependency sources), references, rename, document and workspace symbols.
- Zed extension.
- One-line installer (`install.sh`) and sha256-checksummed release tarballs. Packaging for Linux `.deb`/`.rpm`, Homebrew, Arch and Nix.
- Scala 3.8.4.

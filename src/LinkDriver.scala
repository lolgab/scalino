import scala.scalanative.build._
import scala.scalanative.util.Scope
import java.nio.file.{Path, Paths}

object LinkDriver:
  /** `Logger.default` always prints debug/trace (clang invocations, NativeConfig dumps), so scalino
   *  passes its log level as an optional 6th arg ("quiet"|"info"|"verbose", default "info"). */
  def loggerFor(level: String): Logger = level match
    case "quiet" => Logger.apply(_ => (), _ => (), _ => (), _ => (), msg => System.err.println(s"[error] $msg"))
    case "verbose" => Logger.default
    case _ => Logger.apply(
      _ => (),
      _ => (),
      msg => println(s"[info] $msg"),
      msg => println(s"[warn] $msg"),
      msg => System.err.println(s"[error] $msg")
    )

  /** Everything past the positional args (cp, workDir, mainClass, clang, clang++, logLevel) is a
   *  flag, one per `//> using native*`/`--native-*` option resolved by ScalinoCli's NativeOpts
   *  (see buildBinary in cli/ScalinoCli.scala for the argv). */
  case class Opts(
    mode: Option[String] = None,
    gc: Option[String] = None,
    lto: Option[String] = None,
    target: Option[String] = None,
    targetTriples: List[String] = Nil,
    // triple -> sysroot dir, for cross targets
    sysroots: Map[String, String] = Map.empty,
    // triple -> static library dirs (lib/, include/, optional linkflags), for cross targets
    libAddons: Map[String, List[String]] = Map.empty,
    // ld.lld to link with when the system has none (cli/Sysroot.ensureLld)
    ldPath: Option[String] = None,
    // triple -> clang / clang++ for that target instead of the positional ones (cli/LlvmMingw.windowsClangs)
    targetClangs: Map[String, String] = Map.empty,
    targetClangpps: Map[String, String] = Map.empty,
    embedResources: Boolean = false,
    // Defaults here must match cli/ScalinoCli.scala's NativeOpts: a flag the
    // CLI turns on by default must not need passing to scalino-linkdriver.
    multithreading: Boolean = true,
    gcStwSweep: Boolean = false,
    heapHistogram: Boolean = false,
    debugInfo: Boolean = false,
    // address, thread or undefined: NativeConfig.sanitizer
    sanitize: Option[String] = None,
    incrementalCompilation: Boolean = true,
    optimize: Boolean = true,
    linking: List[String] = Nil,
    compile: List[String] = Nil,
    cCompile: List[String] = Nil,
    cppCompile: List[String] = Nil,
    prune: List[String] = Nil,
    longRunning: Boolean = false
  )

  /** Windows is gated on the target when cross-compiling, else on the host
   *  (same rule as cli/ScalinoCli.scala's resolveNativeOpts). */
  def windowsTarget(o: Opts): Boolean =
    if o.targetTriples.nonEmpty then o.targetTriples.exists(t => t.contains("windows") || t.contains("mingw"))
    else sys.props.getOrElse("os.name", "").toLowerCase.startsWith("windows")

  /** What MinGW lacks of MSVC's C runtime and intrinsics that libraries' `_WIN64` code calls (jsoniter-scala-core's
   *  `multiply_high.c` uses `__mulh`/`__umulh`: MSVC's, and clang's headers only declare them). Weak, so a runtime
   *  that has them wins. A one-directory classpath entry, so it is compiled and linked like a library's C sources. */
  def writeWindowsCompat(workDir: Path): Path =
    val dir = workDir.resolve("windows-compat")
    val src = dir.resolve("scala-native").resolve("scalino_windows_compat.c")
    java.nio.file.Files.createDirectories(src.getParent)
    val text =
      """#if defined(_WIN64)
        |__attribute__((weak)) long long __mulh(long long x, long long y) { return (long long)(((__int128)x * y) >> 64); }
        |__attribute__((weak)) unsigned long long __umulh(unsigned long long x, unsigned long long y) {
        |  return (unsigned long long)(((unsigned __int128)x * y) >> 64);
        |}
        |#endif
        |""".stripMargin
    // aarch64 mingw's headers don't declare them at all (clang's intrin.h only does for x86_64), and C99 makes an
    // implicit declaration an error: -include'd into every C file (and .S, hence __ASSEMBLER__) (see `windowsCompatHeader`)
    val header =
      """#if defined(_WIN64) && !defined(__ASSEMBLER__) && !defined(SCALINO_WINDOWS_COMPAT_H)
        |#define SCALINO_WINDOWS_COMPAT_H
        |#ifdef __cplusplus
        |extern "C" {
        |#endif
        |long long __mulh(long long x, long long y);
        |unsigned long long __umulh(unsigned long long x, unsigned long long y);
        |#ifdef __cplusplus
        |}
        |#endif
        |#endif
        |""".stripMargin
    def write(f: Path, t: String): Unit =
      if !java.nio.file.Files.exists(f) || new String(java.nio.file.Files.readAllBytes(f), "UTF-8") != t then
        java.nio.file.Files.write(f, t.getBytes("UTF-8"))
    write(src, text)
    write(windowsCompatHeader(workDir), header)
    dir

  def windowsCompatHeader(workDir: Path): Path = workDir.resolve("windows-compat").resolve("scalino_windows_compat.h")

  val Usage: String =
    """usage: scalino-linkdriver <classpath> <workDir> <mainClass> <clang> <clang++> [quiet|info|verbose] [flags...]
      |
      |Links compiled Scala Native NIR into an executable. Internal tool: `scalino`
      |builds the argv for you.
      |
      |arguments:
      |  classpath    NIR classes dirs and jars, separated by the OS path separator
      |  workDir      directory for the build output and caches; `{main}` in it is
      |               replaced by the main class (required with several of them)
      |  mainClass    entry point, also the output binary's name; several, separated
      |               by commas, link one binary each in this one process. With
      |               --target dynamic|static: the library's name (libNAME.so...)
      |  clang        path to clang
      |  clang++      path to clang++
      |  log level    quiet, info (default) or verbose
      |
      |flags (defaults match `scalino`'s):
      |  --mode <debug|release-fast|release-size|release-full>   --gc <name>   --lto <name>
      |  --target <app|static|dynamic>
      |  --target-triple <triple>      (repeatable) cross-compile
      |  --sysroot <triple>=<dir>      --lib-addon <triple>=<dir>      --ld-path <path>
      |  --target-clang <triple>=<path>   --target-clangpp <triple>=<path>   that target's compilers
      |  --[no-]multithreading         default: on
      |  --[no-]incremental-compilation  default: on
      |  --no-opt                      disable the optimizer
      |  --embed-resources   --gc-stw-sweep   --heap-histogram   --debug-info   --long-running
      |  --sanitize <address|thread|undefined>   build with a clang sanitizer
      |  --linking <opt>  --compile <opt>  --c-compile <opt>  --cpp-compile <opt>  --prune <name>   (repeatable)
      |  -h, --help                    print this help
      |""".stripMargin

  /** Prints `msg` plus a pointer to --help, and exits 1. */
  def fail(msg: String): Nothing =
    System.err.println(s"scalino-linkdriver: $msg")
    System.err.println("run `scalino-linkdriver --help` for usage")
    sys.exit(1)

  def parseOpts(rest: Array[String]): Opts =
    var o = Opts()
    var i = 0
    // The value of the flag at `i`; exits with a message if it is missing.
    def v: String =
      if i + 1 < rest.length then rest(i + 1) else fail(s"flag '${rest(i)}' needs a value")
    // `<key>=<dir>` flag values
    def kv: (String, String) = v.split("=", 2) match
      case Array(k, d) if k.nonEmpty && d.nonEmpty => (k, d)
      case _ => fail(s"flag '${rest(i)}' expects <triple>=<path>, got '$v'")
    while i < rest.length do
      rest(i) match
        case "--mode" => o = o.copy(mode = Some(v)); i += 1
        case "--gc" => o = o.copy(gc = Some(v)); i += 1
        case "--lto" => o = o.copy(lto = Some(v)); i += 1
        case "--target" => o = o.copy(target = Some(v)); i += 1
        case "--target-triple" => o = o.copy(targetTriples = o.targetTriples :+ v); i += 1
        case "--sysroot" =>
          val (t, d) = kv
          o = o.copy(sysroots = o.sysroots.updated(t, d)); i += 1
        case "--lib-addon" =>
          val (t, d) = kv
          o = o.copy(libAddons = o.libAddons.updated(t, o.libAddons.getOrElse(t, Nil) :+ d)); i += 1
        case "--ld-path" => o = o.copy(ldPath = Some(v)); i += 1
        case "--target-clang" =>
          val (t, c) = kv
          o = o.copy(targetClangs = o.targetClangs.updated(t, c)); i += 1
        case "--target-clangpp" =>
          val (t, c) = kv
          o = o.copy(targetClangpps = o.targetClangpps.updated(t, c)); i += 1
        case "--embed-resources" => o = o.copy(embedResources = true)
        case "--multithreading" => o = o.copy(multithreading = true)
        case "--no-multithreading" => o = o.copy(multithreading = false)
        case "--gc-stw-sweep" => o = o.copy(gcStwSweep = true)
        case "--heap-histogram" => o = o.copy(heapHistogram = true)
        case "--debug-info" => o = o.copy(debugInfo = true)
        case "--sanitize" => o = o.copy(sanitize = Some(v)); i += 1
        case "--incremental-compilation" => o = o.copy(incrementalCompilation = true)
        case "--no-incremental-compilation" => o = o.copy(incrementalCompilation = false)
        case "--no-opt" => o = o.copy(optimize = false)
        case "--linking" => o = o.copy(linking = o.linking :+ v); i += 1
        case "--compile" => o = o.copy(compile = o.compile :+ v); i += 1
        case "--c-compile" => o = o.copy(cCompile = o.cCompile :+ v); i += 1
        case "--cpp-compile" => o = o.copy(cppCompile = o.cppCompile :+ v); i += 1
        case "--prune" => o = o.copy(prune = o.prune :+ v); i += 1
        case "--long-running" => o = o.copy(longRunning = true)
        case other => fail(s"unknown flag '$other'")
      i += 1
    o

  def parseSanitizer(s: String): Sanitizer = s match
    case "address" => Sanitizer.AddressSanitizer
    case "thread" => Sanitizer.ThreadSanitizer
    case "undefined" => Sanitizer.UndefinedBehaviourSanitizer
    case other => throw new IllegalArgumentException(s"unknown sanitizer '$other': expected address, thread or undefined")

  def parseBuildTarget(s: String): BuildTarget = s match
    case "app" | "application" => BuildTarget.application
    case "static" | "library-static" => BuildTarget.libraryStatic
    case "dynamic" | "library-dynamic" => BuildTarget.libraryDynamic
    case other => throw new IllegalArgumentException(s"Unknown native target: '$other' (expected app|static|dynamic)")

  def main(args: Array[String]): Unit =
    if args.exists(a => a == "-h" || a == "--help") then
      println(Usage)
      sys.exit(0)
    if args.length < 5 then
      if args.nonEmpty then System.err.println(s"scalino-linkdriver: expected at least 5 arguments, got ${args.length}")
      System.err.println(Usage)
      sys.exit(2)
    // File.pathSeparator, not ":": a hardcoded ":" splits Windows paths at the drive letter
    // ("C:\..."), giving garbage entries and "Discovered 0 classes".
    val cpArgs = args(0).split(java.io.File.pathSeparator).toSeq.map(s => Paths.get(s))
    // Several main classes share this process: one parse of the classpath's
    // NIR, and in --long-running mode each keeps its own incremental Reach and
    // Interflow (patches/scala-native-0029), each in its own work dir.
    val mainClasses = args(2).split(",").toList.map(_.trim).filter(_.nonEmpty).distinct
    if mainClasses.isEmpty then fail("no main class given")
    if mainClasses.size > 1 && !args(1).contains("{main}") then
      fail(s"several main classes need a work dir with `{main}` in it, got '${args(1)}'")
    def workDirFor(mainClass: String): Path = Paths.get(args(1).replace("{main}", mainClass))
    val workDir = workDirFor(mainClasses.head)
    val mainClass = mainClasses.head
    val logLevel = if args.length > 5 then args(5) else "info"
    if !Set("quiet", "info", "verbose").contains(logLevel) then
      fail(s"unknown log level '$logLevel' (expected quiet, info or verbose); flags go after it")
    val logger = loggerFor(logLevel)
    val opts = parseOpts(if args.length > 6 then args.drop(6) else Array.empty)
    def cpFor(workDir: Path): Seq[Path] = if windowsTarget(opts) then cpArgs :+ writeWindowsCompat(workDir) else cpArgs
    val cp = cpFor(workDir)

    def die(msg: String): Nothing =
      System.err.println(s"scalino-linkdriver: $msg")
      sys.exit(1)

    val mode = try opts.mode.map(Mode.apply).getOrElse(Mode.default) catch case e: IllegalArgumentException => die(e.getMessage)
    val gc = try opts.gc.map(GC.apply).getOrElse(GC.default) catch case e: IllegalArgumentException => die(e.getMessage)
    val lto = try opts.lto.map(LTO.apply).getOrElse(LTO.default) catch case e: IllegalArgumentException => die(e.getMessage)
    val target = try opts.target.map(parseBuildTarget).getOrElse(BuildTarget.default) catch case e: IllegalArgumentException => die(e.getMessage)
    val sanitizer = try opts.sanitize.map(parseSanitizer) catch case e: IllegalArgumentException => die(e.getMessage)
    // A library has no main class: Scala Native then generates ScalaNativeInit, and its entry points are
    // the @exported functions. The name given in the main class's place names the library.
    val isLibrary = target != BuildTarget.application
    if isLibrary && mainClasses.size > 1 then die(s"a library is linked one at a time, got ${mainClasses.mkString(", ")}")
    if isLibrary && opts.targetTriples.exists(t => t == "cosmo" || t.endsWith("-unknown-cosmo")) then
      die("Cosmopolitan libc builds programs, not libraries: drop --target or the cosmo target")
    def withMain(c: Config, m: String): Config = c.withModuleName(m).withMainClass(if isLibrary then None else Some(m))

    val config = withMain(Config.empty, mainClass)
      .withBaseDir(workDir)
      .withClassPath(cp)
      .withLogger(logger)
      .withCompilerConfig(
        _.withClang(Paths.get(args(3)))
          .withClangPP(Paths.get(args(4)))
          // `NativeConfig.empty` has no lib/include dirs: add `Discover`'s defaults (e.g.
          // /opt/homebrew/lib) so system libs like `@link("crypto")` are found. User-supplied
          // `--linking`/`--compile` are appended to them.
          .withLinkingOptions(Discover.linkingOptions() ++ opts.linking)
          .withCompileOptions(Discover.compileOptions() ++ opts.compile)
          // SCALINO_HEAP_HISTOGRAM compiles in the live-heap-histogram GC debug feature
          // (patches/scala-native-0005, 0041); off by default as its ~7.5MB table bloats every binary.
          .withCOptions(opts.cCompile ++ (if opts.heapHistogram then Seq("-DSCALINO_HEAP_HISTOGRAM") else Seq.empty))
          .withCppOptions(opts.cppCompile)
          .withMode(mode)
          .withGC(gc)
          .withLTO(lto)
          .withBuildTarget(target)
          .withEmbedResources(opts.embedResources)
          .withMultithreading(if opts.multithreading then Some(true) else None)
          .withGCStwSweep(opts.gcStwSweep)
          .withSanitizer(sanitizer)
          // Files and FileSystems open jar: URIs and .jar/.zip paths, as on the JVM.
          // Scala Native ships the provider but loads it only when asked to.
          .withServiceProviders(
            Map("java.nio.file.spi.FileSystemProvider" -> Seq("scala.scalanative.nio.fs.zip.ZipFileSystemProvider"))
          )
          // Opt-in (`--debug-info`): off by default.
          // The compiler records source paths relative to its working directory, the
          // project's, which is this one: the debug info then names the files there.
          .withSourceLevelDebuggingConfig(
            if opts.debugInfo then
              SourceLevelDebuggingConfig.enabled.withCustomSourceRoots(Seq(Paths.get("").toAbsolutePath.normalize))
            else SourceLevelDebuggingConfig.disabled
          )
          .withIncrementalCompilation(opts.incrementalCompilation)
          .withOptimize(opts.optimize)
          // `//> using nativePrune`: patterns travel to the linker's Reach
          // (patches/scala-native-0062) as a String link-time property, so
          // they are also part of the config hash and a changed list can
          // never reuse an up-to-date build or an incremental reach.
          .withLinktimeProperties(
            if opts.prune.isEmpty then Map.empty[String, Any]
            else Map[String, Any]("scalino.prune" -> opts.prune.mkString(";"))
          )
      )

    // Cross targets: one Config per `--target-triple`, each in its own
    // `<workDir>/<triple>` so object caches and binaries never mix. All of
    // them are linked by this one process, so the process-global NIR parse
    // cache (patches/scala-native-0047) is shared between targets.
    def normArch(a: String): String = a match
      case "arm64" => "aarch64"
      case "amd64" => "x86_64"
      case other => other
    /** "macos", "ios" (iOS, tvOS, watchOS: every other Apple platform), "android", "linux", "windows",
     *  "freebsd", "netbsd", "openbsd". */
    def osOf(t: String): String =
      if t.contains("darwin") || t.contains("macos") then "macos"
      else if t.contains("apple") then "ios"
      else if t.contains("android") then "android"
      else if t.contains("linux") then "linux"
      else if t.contains("windows") || t.contains("mingw") then "windows"
      else List("freebsd", "netbsd", "openbsd").find(t.contains).getOrElse(t)
    def isApple(t: String): Boolean = osOf(t) == "macos" || osOf(t) == "ios"
    def isMusl(t: String): Boolean = osOf(t) == "linux" && t.split('-').lastOption.exists(_.startsWith("musl"))
    /** Minimum OS versions the Apple and Android targets are built for (what upstream Scala Native tests
     *  with, and Termux's API level). */
    val appleMinVersion = Map("ios" -> "16.0", "tvos" -> "16.0", "watchos" -> "9.0")
    val androidApi = "24"
    /** The triple handed to LLVM and clang: with the deployment target, which the user's triple leaves out. */
    def llvmTripleOf(t: String): String =
      val parts = t.split('-').toList
      osOf(t) match
        case "macos" if t.endsWith("darwin") => t.stripSuffix("darwin") + "macosx11.0.0"
        case "ios" =>
          val arch = if parts.head == "aarch64" then "arm64" else parts.head
          val os = parts(2)
          val env = parts.drop(3).map("-" + _).mkString
          s"$arch-apple-$os${appleMinVersion.getOrElse(os, "")}$env"
        case "android" if !parts.last.exists(_.isDigit) => t + androidApi
        case _ => t
    // Whether `t` is what clang already produces on this machine. Only then
    // are `Discover`'s host library/include dirs (/opt/homebrew/lib...) valid.
    lazy val hostTriple = Discover.targetTriple(Paths.get(args(3)))
    lazy val hasLld: Boolean =
      sys.env.getOrElse("PATH", "").split(java.io.File.pathSeparator).exists { d =>
        d.nonEmpty && List("ld.lld", "ld.lld.exe").exists(n => java.nio.file.Files.isExecutable(Paths.get(d, n)))
      }
    // A given sysroot always makes it a cross target, the host's own triple included: an explicit
    // `--native-target-triple` links against scalino's sysroot and its static addons (OpenSSL...), not
    // /opt/homebrew/lib, so the build is the same on every machine (cli/Sysroot.scala `resolve`).
    // On Windows the host clang's own target is MSVC or MinGW anyway, ours is the mingw sysroot's.
    def isHostTarget(t: String): Boolean =
      normArch(t.takeWhile(_ != '-')) == normArch(hostTriple.takeWhile(_ != '-')) &&
        osOf(t) == osOf(hostTriple) && (osOf(t) != "linux" || isMusl(t) == isMusl(hostTriple)) &&
        !opts.sysroots.contains(t)
    /** `link` as a view of the directory `target`: a symlink, or a copy where those need a privilege (Windows). */
    def linkDir(target: Path, link: Path): Unit =
      import java.nio.file.{Files, LinkOption}
      def rmTree(p: Path): Unit =
        if Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) then Files.list(p).forEach(rmTree(_))
        Files.deleteIfExists(p)
      val stamp = link.resolveSibling(link.getFileName.toString + ".src")
      val current = Files.exists(stamp) && new String(Files.readAllBytes(stamp), "UTF-8") == target.toString
      if !(Files.exists(link) && current) then
        rmTree(link)
        try
          Files.createSymbolicLink(link, target)
          Files.deleteIfExists(stamp)
        catch case _: java.io.IOException | _: UnsupportedOperationException | _: SecurityException =>
          val s = Files.walk(target)
          try s.forEach { src =>
            val dst = link.resolve(target.relativize(src).toString)
            if Files.isDirectory(src) then Files.createDirectories(dst) else Files.copy(src, dst)
          } finally s.close()
          Files.write(stamp, target.toString.getBytes("UTF-8"))

    /** The clang that compiles for `t`. */
    def clangOf(t: String): String = opts.targetClangs.getOrElse(t, args(3))

    /** `-rtlib=compiler-rt -resource-dir=...` for a `scalino sysroot build`
     *  sysroot `d` (layout in cli/SysrootBuild.scala). clang only looks for
     *  compiler-rt's builtins (and crtbegin/crtend) in its own resource dir,
     *  so a private one is assembled next to the build: the target clang's
     *  builtin headers, the sysroot's runtime libs. */
    def compilerRtFlags(d: java.nio.file.Path, targetDir: Path, clang: String): List[String] =
      val rt = d.resolve("resource").resolve("lib")
      if !java.nio.file.Files.isDirectory(rt) then Nil
      else
        def run(cmd: String*): String =
          val p = new ProcessBuilder(cmd*).redirectErrorStream(false).start()
          val out = new String(p.getInputStream.readAllBytes()).trim
          if p.waitFor() != 0 then die(s"`${cmd.mkString(" ")}` failed")
          out
        val hostInclude = Paths.get(run(clang, "-print-resource-dir")).resolve("include")
        // Absolute: clang's own cwd while linking is not ours.
        val res = targetDir.toAbsolutePath.resolve("clang-resource")
        java.nio.file.Files.createDirectories(res)
        linkDir(hostInclude, res.resolve("include"))
        linkDir(rt, res.resolve("lib"))
        List("-rtlib=compiler-rt", s"-resource-dir=$res")

    /** Link flags for a Linux sysroot: musl is linked statically, glibc
     *  dynamically; Scala Native brings its own unwinder. */
    def linuxSysrootLinkFlags(t: String, d: String, targetDir: Path): List[String] =
      val sysrootAbs = Paths.get(d).toAbsolutePath
      val rt = compilerRtFlags(sysrootAbs, targetDir, clangOf(t))
      // 32-bit: 64-bit atomics LLVM can't inline become __atomic_* calls, which only libatomic has
      val is32 = Set("i386", "i486", "i586", "i686").contains(t.takeWhile(_ != '-')) || t.startsWith("arm") && !t.startsWith("arm64")
      // A musl library is loaded by a musl program, whose libc it uses: the sysroot has no libc.so to name, and
      // linking libc.a in would give the process two C libraries.
      val musl =
        if !isMusl(t) then Nil
        else if target == BuildTarget.libraryDynamic then List("-nolibc")
        else List("-static")
      List(s"--sysroot=$sysrootAbs") ++ rt ++ (if rt.nonEmpty then List("--unwindlib=none") else Nil) ++
        musl ++ (if is32 then List("-latomic") else Nil) ++
        // Raspbian's libatomic.a is not position independent: an ARMv6 binary can't be a PIE
        (if t.startsWith("armv6") then List("-no-pie") else Nil)

    /** mingw-w64 sysroot (llvm-mingw's layout): libc++ and libunwind come
     *  with it, since the Windows runtime is built on C++ exceptions. */
    /** Android (Termux's NDK sysroot): bionic is linked dynamically, compiler-rt comes from the
     *  sysroot's resource dir like on Linux, and Scala Native brings its own unwinder. */
    def androidSysrootLinkFlags(t: String, d: String, targetDir: Path): List[String] =
      val sysrootAbs = Paths.get(d).toAbsolutePath
      val rt = compilerRtFlags(sysrootAbs, targetDir, clangOf(t))
      // sem_open & co. (Termux's semaphore.h maps them to libandroid_sem_*) and wordexp: what upstream's Termux CI
      // links too. The semaphore library is static, wordexp's shared (and only kept when used: --as-needed).
      // The rpath: Termux's own libraries (libz.so.1, libandroid-wordexp.so) are in its prefix, where Termux's
      // packages find them the same way.
      List(s"--sysroot=$sysrootAbs") ++ rt ++ (if rt.nonEmpty then List("--unwindlib=none") else Nil) ++
        List("-landroid-posix-semaphore", "-landroid-wordexp", "-Wl,-rpath,/data/data/com.termux/files/usr/lib")

    def windowsSysrootLinkFlags(t: String, d: String, targetDir: Path): List[String] =
      val sysrootAbs = Paths.get(d).toAbsolutePath
      // --stack: the main thread's, 1 MB by default on Windows; the 8 MB of Linux and macOS is what programs expect
      List(s"--sysroot=$sysrootAbs", "-stdlib=libc++", "--unwindlib=libunwind", "-static", "-Wl,--stack,8388608") ++ compilerRtFlags(sysrootAbs, targetDir, clangOf(t))

    def forTriple(config: Config, workDir: Path, t: String): Config =
      val withDir = config.withBaseDir(workDir.resolve(t)).withCompilerConfig(c =>
        c.withClang(Paths.get(clangOf(t))).withClangPP(Paths.get(opts.targetClangpps.getOrElse(t, args(4)))))
      if isHostTarget(t) then withDir.withCompilerConfig(_.withTargetTriple(Some(t)))
      else
        // Cross target: Discover's host-only lib/include dirs (/opt/homebrew...)
        // are dropped, the target's sysroot (if any) takes their place.
        val sysroot = opts.sysroots.get(t)
        // An unversioned darwin triple makes clang assume a pre-10.6 deployment
        // target and ask the linker for crt1.o; pin a modern one.
        val macosVersion =
          if osOf(t) == "macos" && t.endsWith("darwin") then List("-mmacos-version-min=11.0") else Nil
        val llvmTriple = llvmTripleOf(t)
        // Static libraries (OpenSSL's libcrypto...) the sysroot lacks. `linkflags`: system
        // libraries their archives call into, written by `scalino sysroot build`.
        val addons = opts.libAddons.getOrElse(t, Nil).map(Paths.get(_).toAbsolutePath)
        // C sources only: clang warns about an unused -isystem for every .ll file
        val addonCompile = addons.flatMap(d => List("-isystem", d.resolve("include").toString))
        val addonLink = addons.flatMap { d =>
          val flags = d.resolve("linkflags")
          List("-L" + d.resolve("lib")) ++
            (if java.nio.file.Files.exists(flags) then new String(java.nio.file.Files.readAllBytes(flags), "UTF-8").trim.split("\\s+").toList.filter(_.nonEmpty) else Nil)
        }
        val compileFlags = macosVersion ++ sysroot.toList.flatMap(d =>
          if isApple(t) then List("-isysroot", d) else List(s"--sysroot=$d"))
        val linkFlags = macosVersion ++ addonLink ++ sysroot.toList.flatMap(d => osOf(t) match
          case "macos" | "ios" => List("-isysroot", d)
          case "linux" => linuxSysrootLinkFlags(t, d, workDir.resolve(t))
          case "android" => androidSysrootLinkFlags(t, d, workDir.resolve(t))
          case "windows" => windowsSysrootLinkFlags(t, d, workDir.resolve(t))
          // Scala Native links only -lpthread on OpenBSD, whose libm is a library of its own. nobtcfi: OpenBSD
          // enforces IBT/BTI branch targets where the CPU has them, and Scala Native's code has no endbr64/bti.
          case "openbsd" => List(s"--sysroot=$d", "-lm", "-Wl,-z,nobtcfi")
          case _ => List(s"--sysroot=$d"))
        // Scala Native's Windows code declares its own pid_t (MSVC has none);
        // mingw-w64 defines one too unless _PID_T_ says it is already there.
        val cDefines =
          if osOf(t) == "windows" then List("-D_PID_T_", "-include", windowsCompatHeader(workDir).toAbsolutePath.toString)
          else Nil
        // The headers every mingw arch shares live in generic-w64-mingw32/include; <arch>-w64-mingw32/include,
        // the one clang searches, is a symlink to it that a Windows-built sysroot can't have. -idirafter: last,
        // so libc++'s own C wrappers (stdlib.h...) still come first for C++.
        val genericInclude = sysroot.toList.filter(_ => osOf(t) == "windows").flatMap(d =>
          List("-idirafter", Paths.get(d).toAbsolutePath.resolve("generic-w64-mingw32/include").toString))
        // C++ only: libc++'s headers shadow the C ones if added for C files too.
        val cppFlags = sysroot.toList.flatMap(d =>
          if osOf(t) == "windows" then
            List("-stdlib=libc++", "-isystem", Paths.get(d).toAbsolutePath.resolve("generic-w64-mingw32/include/c++/v1").toString)
          // Only the Windows runtime (eh.cpp) needs C++ std headers. Elsewhere
          // the sysroot has none, and clang would fall back to the host's
          // libstdc++ (/usr/include/c++/N on Debian/Ubuntu), which wants glibc's
          // __GLIBC_PREREQ and breaks libunwind against a musl sysroot.
          else List("-nostdinc++"))
        // Apple's ld only exists on a Mac, and can't produce ELF or PE.
        val userPicksLinker = opts.linking.exists(o => o.startsWith("-fuse-ld") || o.startsWith("--ld-path"))
        // Apple's ld (on a Mac) links for every Apple platform; everything else links with lld.
        val needsLld = !userPicksLinker && !(isApple(t) && osOf(hostTriple) == "macos")
        // clang's own "invalid linker name in argument '-fuse-ld=lld'" says nothing useful
        if needsLld && !hasLld && opts.ldPath.isEmpty then
          throw new RuntimeException(
            s"linking for $t needs lld (ld.lld) on PATH: install it (apt install lld, brew install lld) or pass -fuse-ld=/--ld-path via linking options")
        val lld =
          if userPicksLinker then Nil
          // Scala Native turns a literal -fuse-ld=lld into --start-lib/--end-lib,
          // which lld's MinGW mode rejects: pick the same linker by path.
          else if osOf(t) == "windows" then List(s"--ld-path=${opts.ldPath.getOrElse("ld.lld")}")
          // GNU ld is single-arch (an x86_64 host's can't write aarch64 ELF), so
          // every non-host Linux target links with lld too. Apple's ld handles
          // both Mac architectures.
          else if needsLld then "-fuse-ld=lld" :: opts.ldPath.map(p => s"--ld-path=$p").toList
          else Nil
        // A versioned darwin triple: an unversioned one leaves out the platform load command
        // (LC_BUILD_VERSION) of the object files, and Apple's ld then warns "no platform load
        // command found ... assuming: macOS" once per object file.
        withDir.withCompilerConfig(
          _.withTargetTriple(Some(llvmTriple))
            .withLinkingOptions(linkFlags ++ lld ++ opts.linking)
            .withCompileOptions(compileFlags ++ opts.compile)
            .withCppOptions(cDefines ++ cppFlags ++ genericInclude ++ opts.cppCompile)
            .withCOptions(cDefines ++ genericInclude ++ addonCompile ++ opts.cCompile ++ (if opts.heapHistogram then Seq("-DSCALINO_HEAP_HISTOGRAM") else Seq.empty))
        )
    // ---- universal2-apple-darwin ---------------------------------------------------
    // One Mach-O for both Mac architectures, as Apple's `lipo -create` makes it: x86_64-apple-darwin and
    // aarch64-apple-darwin are linked as when each is the target (sysroot, addons, signature), then written
    // after a fat header. Each half keeps its code signature: macOS on Apple silicon runs no unsigned arm64 code.
    val Universal2 = "universal2-apple-darwin"
    val Universal2Parts = List("x86_64-apple-darwin", "aarch64-apple-darwin")
    /** A fat Mach-O at `out` holding the thin Mach-O files `links`: a big-endian `fat_header` and one `fat_arch`
     *  per file (its CPU type and subtype, copied from the file's own header), each file at a 2^14 boundary. */
    def writeFatMachO(links: List[Path], out: Path): Unit =
      import java.nio.{ByteBuffer, ByteOrder}
      import java.nio.file.{Files, StandardCopyOption}
      val align = 14
      val slices = links.map { p =>
        val bytes = Files.readAllBytes(p)
        val h = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        // MH_MAGIC_64: a thin 64-bit Mach-O of this machine's byte order
        if bytes.length < 32 || h.getInt(0) != 0xfeedfacf then throw new BuildException(s"$p is not a 64-bit Mach-O file")
        // the subtype as it is, capability bits too, as lipo copies it: lld marks x86_64 executables
        // CPU_SUBTYPE_LIB64 (0x80000000), and macOS runs no slice whose fat_arch subtype leaves it out
        (bytes, h.getInt(4), h.getInt(8))
      }
      def aligned(n: Long): Long = (n + (1L << align) - 1) & ~((1L << align) - 1)
      val headerSize = 8 + 20 * slices.size
      val offsets = slices.scanLeft(aligned(headerSize)) { case (off, (bytes, _, _)) => aligned(off + bytes.length) }.init
      val header = ByteBuffer.allocate(headerSize).order(ByteOrder.BIG_ENDIAN)
      header.putInt(0xcafebabe).putInt(slices.size)
      for ((bytes, cpu, sub), off) <- slices.zip(offsets) do
        if off + bytes.length > 0xffffffffL then throw new BuildException(s"$out would be over 4 GB, more than a fat Mach-O holds")
        header.putInt(cpu).putInt(sub).putInt(off.toInt).putInt(bytes.length).putInt(align)
      val tmp = out.resolveSibling(out.getFileName.toString + ".tmp")
      Files.createDirectories(out.getParent)
      val ch = java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.CREATE,
        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING, java.nio.file.StandardOpenOption.WRITE)
      try
        header.flip()
        ch.write(header, 0)
        for ((bytes, _, _), off) <- slices.zip(offsets) do ch.write(ByteBuffer.wrap(bytes), off)
      finally ch.close()
      tmp.toFile.setExecutable(true)
      Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING)

    // ---- Cosmopolitan libc ----------------------------------------------------
    // `cosmo`: one Actually Portable Executable (APE) for Linux, macOS, Windows and the BSDs on x86_64 and
    // aarch64. Each architecture is linked to a static ELF as `<arch>-unknown-cosmo` (Scala Native sees the OS
    // `cosmo`), then cosmo's apelink joins them into one file. `x86_64-unknown-cosmo`/`aarch64-unknown-cosmo`
    // make an APE of that architecture only. The C runtime is compiled by this clang against Cosmopolitan's
    // headers with the flags its own compiler driver (cosmocc) uses, and linked with its GNU ld and linker
    // scripts. Everything comes from the sysroot `scalino sysroot build cosmo` installs (cli/SysrootBuild.scala).
    def isCosmo(t: String): Boolean = t == "cosmo" || t.endsWith("-unknown-cosmo")
    val windowsHost = sys.props.getOrElse("os.name", "").toLowerCase.startsWith("windows")
    def cosmoSysroot(t: String): Path =
      opts.sysroots.get(t).orElse(opts.sysroots.get("cosmo")).map(Paths.get(_).toAbsolutePath)
        .getOrElse(die(s"targeting $t needs Cosmopolitan libc: pass --sysroot cosmo=<dir> (`scalino sysroot build cosmo` installs it)"))
    /** Cosmopolitan's tools are APE programs themselves: a PE file on Windows, a shell script elsewhere. */
    def cosmoTool(sysroot: Path, name: String): List[String] =
      val bin = sysroot.resolve("bin")
      if windowsHost then List(bin.resolve(s"$name.exe").toString) else List("/bin/sh", bin.resolve(name).toString)
    def runCosmoTool(cmd: List[String]): Unit =
      logger.debug(cmd.mkString(" "))
      val p = new ProcessBuilder(cmd*).inheritIO().start()
      if p.waitFor() != 0 then throw new BuildException(s"`${cmd.mkString(" ")}` failed")

    /** The link of `t` (`x86_64-unknown-cosmo` or `aarch64-unknown-cosmo`) into `dir`. */
    def cosmoConfig(config: Config, dir: Path, t: String): Config =
      val arch = t.takeWhile(_ != '-')
      val sysroot = cosmoSysroot(t)
      val lib = sysroot.resolve(arch).resolve("lib")
      val include = sysroot.resolve("include")
      // What cosmocc compiles with: on aarch64 x18 (the platform register of macOS and Windows) and x28 (Cosmopolitan's
      // TLS register) are never allocated; on x86_64 no red zone (cosmocc allows one only in its Linux-only mode);
      // frame pointers, for its backtraces; non-PIC code, one static image.
      val (codegenFlags, cArchFlags, script, pageSize, crt) = arch match
        case "x86_64" =>
          // ape.lds plus Scala Native's own data sections, .eh_frame_hdr moved: see SysrootBuild.buildCosmo
          (List("-mno-red-zone"), List("-mno-tls-direct-seg-refs"), lib.resolve("ape-scalanative.lds"), 4096, List(lib.resolve("ape.o"), lib.resolve("crt.o")))
        case "aarch64" =>
          (List("-ffixed-x18", "-ffixed-x28"), List("-fsigned-char"), lib.resolve("aarch64.lds"), 16384, List(lib.resolve("crt.o")))
        case other => die(s"Cosmopolitan libc targets x86_64 and aarch64, not $other")
      // -fno-stack-protector: distro clangs (Ubuntu's) turn it on, and its canary is read at %fs:0x28, which
      // only works on Linux (LLVM.cosmoTlsRewrite rewrites %fs:0 loads only, and Cosmopolitan 5 no longer patches %fs at startup)
      val cFlags = List("-D__COSMOPOLITAN__", "-D__COSMOCC__", "-include", "libc/integral/normalize.inc",
        "-nostdinc", "-isystem", include.toString, "-fno-semantic-interposition", "-fno-stack-protector",
        "-D_GNU_SOURCE") ++ cArchFlags
      val ld = sysroot.resolve("bin").resolve(if windowsHost then s"ld.bfd-$arch.exe" else s"ld.bfd-$arch.sh")
      // --build-id=none: distro clangs (Ubuntu's) ask for a build id, whose note section ape.lds has no place for
      val linkFlags = List("-static", "-nostdlib", "-fuse-ld=bfd", s"--ld-path=$ld", "-Wl,--build-id=none", "-Wl,-z,noexecstack", "-Wl,-z,norelro",
        "-Wl,--gc-sections", "-Wl,--eh-frame-hdr", s"-Wl,-T,$script", s"-Wl,-z,common-page-size=$pageSize",
        "-Wl,-z,max-page-size=16384", s"-L$lib") ++ crt.map(_.toString) :+ "-lcosmo"
      config.withBaseDir(dir).withCompilerConfig(
        _.withTargetTriple(Some(s"$arch-unknown-cosmo"))
          .withCompileOptions(List("-fno-pic", "-fno-omit-frame-pointer") ++ codegenFlags ++ opts.compile)
          .withCOptions(cFlags ++ opts.cCompile ++ (if opts.heapHistogram then Seq("-DSCALINO_HEAP_HISTOGRAM") else Seq.empty))
          .withCppOptions(List("-isystem", include.resolve("third_party/libcxx").toString) ++ cFlags ++ opts.cppCompile)
          .withLinkingOptions(linkFlags ++ opts.linking)
      )

    /** One program at `out` made of the links of `configs`, one per architecture: an APE (cosmo) or a
     *  universal Mach-O (universal2-apple-darwin). */
    trait Join:
      def configs: List[Config]
      def out: Path
      def make(links: List[Path]): Unit
      /** `Making the APE of x86_64 + aarch64`: scalino shows it as its status (cli/Progress.scala). */
      def announce(what: String): Unit =
        logger.info(s"Making the $what of ${configs.flatMap(_.compilerConfig.targetTriple).map(_.takeWhile(_ != '-')).map(a => if a == "arm64" then "aarch64" else a).mkString(" + ")}: $out")
    case class Ape(configs: List[Config], out: Path, sysroot: Path) extends Join:
      def make(links: List[Path]): Unit = makeApe(this, links)
    case class Fat(configs: List[Config], out: Path) extends Join:
      def make(links: List[Path]): Unit =
        announce("universal binary")
        writeFatMachO(links, out)
        logger.info(s"Wrote the universal binary $out")
    def makeApe(ape: Ape, elfs: List[Path]): Unit =
      // fixupobj on the linked ELF as on the objects (cosmocc does both), then apelink with the APE loaders of
      // the architectures it holds (ape-m1.c: the one macOS on Apple silicon compiles on first run)
      for e <- elfs do runCosmoTool(cosmoTool(ape.sysroot, "fixupobj") :+ e.toString)
      val bin = ape.sysroot.resolve("bin")
      val loaders = ape.configs.flatMap(_.compilerConfig.targetTriple).map(_.takeWhile(_ != '-')).distinct
        .flatMap(a => List("-l", bin.resolve(s"ape-$a.elf").toString)) ++
        (if ape.configs.exists(_.compilerConfig.targetTriple.exists(_.startsWith("aarch64"))) then List("-M", bin.resolve("ape-m1.c").toString) else Nil)
      ape.announce("APE")
      java.nio.file.Files.createDirectories(ape.out.getParent)
      val tmp = ape.out.resolveSibling(ape.out.getFileName.toString + ".tmp")
      runCosmoTool(cosmoTool(ape.sysroot, "apelink") ++ loaders ++ List("-o", tmp.toString) ++ elfs.map(_.toString))
      java.nio.file.Files.move(tmp, ape.out, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      logger.info(s"Wrote the Cosmopolitan APE ${ape.out}")

    /** The configs of target `t` for one main class (whose work dir is `dir`), and what joins them. */
    def forTarget(forMain: Config, dir: Path, t: String): (List[Config], Option[Join]) =
      if t == Universal2 then
        // each architecture with its own sysroot and addons, as when it is the target
        val cs = Universal2Parts.map(forTriple(forMain, dir.resolve(t), _))
        // a library: named like each half (libNAME.dylib)
        val name = if isLibrary then cs.head.artifactName else forMain.mainClass.getOrElse(forMain.moduleName)
        (cs, Some(Fat(cs, dir.resolve(t).resolve(name))))
      else if !isCosmo(t) then (List(forTriple(forMain, dir, t)), None)
      else
        val arches = if t == "cosmo" then List("x86_64", "aarch64") else List(t.takeWhile(_ != '-'))
        // ELFs in subdirectories, the APE where the CLI collects the target's binary (<dir>/<t>/<name>)
        val cs = arches.map(a => cosmoConfig(forMain, dir.resolve(t).resolve(s"$a-elf"), s"$a-unknown-cosmo"))
        val name = forMain.mainClass.getOrElse(forMain.moduleName)
        (cs, Some(Ape(cs, dir.resolve(t).resolve(name), cosmoSysroot(t))))

    val (configs: List[Config], joins: List[Join]) =
      val perTarget = mainClasses.flatMap { m =>
        val dir = workDirFor(m)
        val forMain =
          if m == mainClass then config
          else withMain(config, m).withBaseDir(dir).withClassPath(cpFor(dir))
        if opts.targetTriples.isEmpty then List((List(forMain), None)) else opts.targetTriples.distinct.map(forTarget(forMain, dir, _))
      }
      (perTarget.flatMap(_._1), perTarget.flatMap(_._2))
    for t <- opts.targetTriples.find(isCosmo) do
      // compiled C objects get fixupobj too (patches/scala-native: LLVM.cosmoFixupObj)
      System.setProperty("scalanative.cosmo.fixupobj", cosmoTool(cosmoSysroot(t), "fixupobj").last)
    /** What tells `c` apart from the other configs: its main class when there are several, its target. */
    def describe(c: Config): String =
      val main = if mainClasses.size > 1 then c.mainClass.toList else Nil
      // an architecture of cosmo or universal2-apple-darwin: its name says enough
      val joined = joins.exists(_.configs.exists(_ eq c))
      val target = c.compilerConfig.targetTriple.toList.map(t => if joined then t.takeWhile(_ != '-').replace("arm64", "aarch64") else t)
      (main ++ target).mkString(" ")
    /** Links every config, then makes the APEs from their outputs. */
    def linkAll()(using Scope): Unit =
      val outs = configs.zipWithIndex.map { (c, i) =>
        // several links in a row (cosmo's two architectures, several targets or main classes): scalino shows
        // which one the phases belong to (cli/Progress.scala)
        if configs.size > 1 then logger.info(s"Building ${i + 1}/${configs.size}: ${describe(c)}")
        val outPath = Build.buildCachedAwait(c)
        logger.debug(s"LINKED: $outPath")
        c -> outPath
      }
      for j <- joins do j.make(j.configs.map(c => outs.collectFirst { case (k, p) if k eq c => p }.get))
    // SCALINO_LOWER_CACHE keeps one slot per process (patches/scala-native-0029): with several main
    // classes each link would drop the previous one's cache, all cost and no reuse. Set before any link.
    if mainClasses.size > 1 then
      if sys.env.get("SCALINO_LOWER_CACHE").exists(v => v.nonEmpty && v != "0") && logLevel != "quiet" then
        System.err.println("scalino-linkdriver: SCALINO_LOWER_CACHE ignored, several main classes share this process")
      System.setProperty("scalino.lowerCache", "0")

    // The configs share parsed NIR (linker.Link.keepParsedNir)
    if configs.size > 1 then System.setProperty("scalino.severalLinks", "true")
    if opts.longRunning then
      // Keep what makes the next relink incremental (linker.Link.keepForRelink): a one-shot
      // link drops it right after use instead.
      System.setProperty("scalino.longRunning", "true")
      // Same protocol as scala-js-cli's `--longRunning` (scala-js-cli#64): one Scope and process
      // across relinks, so the NIR parse cache (patches/scala-native-0047) survives and jar
      // FileSystems aren't reopened on every build.
      val stdin = new java.io.BufferedReader(new java.io.InputStreamReader(System.in))
      Scope.apply[Unit] { (s: Scope) =>
        given Scope = s
        var continue = true
        while continue do
          // A failed build is reported as SCALINO_LINKING_FAILED. The caller (linkIncremental) then
          // closes stdin and spawns a fresh process, since failed builds can leave global caches
          // half-updated.
          try
            linkAll()
            // Mirrors scala-js-cli's SCALA_JS_LINKING_DONE; watch mode waits for this line.
            println("SCALINO_LINKING_DONE")
          catch
            case e: Exception =>
              System.err.println(s"scalino-linkdriver: ${e.getMessage}")
              println("SCALINO_LINKING_FAILED")
          System.out.flush()
          // A line on stdin triggers the next relink; EOF ends the process.
          continue = stdin.readLine() != null
      }
    else
      try
        Scope.apply[Unit] { (s: Scope) =>
          given Scope = s
          linkAll()
        }
      catch
        // A build that cannot link (a dependency with no Scala Native artifact, a C symbol nobody
        // defines): the log above says what and where, the linker's own stack trace adds nothing.
        case e: (BuildException | scala.scalanative.linker.LinkingException) =>
          System.err.println(s"scalino-linkdriver: ${e.getMessage}")
          sys.exit(1)

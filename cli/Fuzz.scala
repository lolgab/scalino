// `scalino fuzz`: coverage-guided fuzzing for Scala Native, as `cargo fuzz` and `go test -fuzz` do it,
// with LLVM's libFuzzer doing the fuzzing.
//
// A fuzz target is an `object` extending `scalino.fuzz.FuzzTarget` (a small library `fuzz` writes into
// the build directory and compiles with the targets, `apiSource`) in a fuzz-scope source: a
// `<name>.fuzz.scala` file, or one under a `fuzz/` directory (`isFuzzSource`), which `run`, `test`,
// `bench` and `package` leave out. Like `bench`, the command compiles, finds the objects in the compiled
// classes, generates `ScalinoCliFuzzMain` naming them, links one binary for all of them and runs it with
// the target named in $SCALINO_FUZZ_TARGET.
//
// How it is put together:
// - Coverage: every compile, of the generated LLVM IR and of the C sources, gets
//   `-fsanitize=fuzzer-no-link` (inline 8-bit counters, cmp tracing, PC table), and an ignore list
//   (`ignoreList`) keeps the GC and runtime out of it: their branches depend on when collections
//   happen, not on the input, and would make inputs look new that aren't.
// - Entry point: libFuzzer's `fuzzer_no_main` archive and its `LLVMFuzzerRunDriver`, called from the
//   program's own `main`. Scala Native's runtime is set up the usual way before it (GC, main thread,
//   class init), and libFuzzer then calls the target over and over on that same thread, so no input
//   finds a runtime that isn't ready. An exported `LLVMFuzzerTestOneInput` with libFuzzer's `main`
//   would have called into Scala before the runtime existed.
// - A Scala exception escaping the target is a crash: the driver prints it with its stack trace and
//   aborts, which is libFuzzer's cue to write the input to the artifacts directory.
// - Built with AddressSanitizer unless `--sanitize` (or `//> using nativeSanitize`) picks another one
//   or `none`, as cargo fuzz does, and in release-fast mode.
// - The binary's stderr goes through `Sanitize.pump`, which demangles symbols in sanitizer reports and
//   drops libFuzzer's warnings about sanitizer hooks a build without a sanitizer doesn't have.
//
// Files: the corpus of each target is `fuzz/corpus/<target>/` (seeds go there too), crashes,
// timeouts and out-of-memory inputs are written to `fuzz/artifacts/<target>/`. Both are kept between
// runs and meant to be committed (the corpus) or looked at (the artifacts).

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import ScalinoCli.*

object Fuzz:
  val TargetSuperclass = "scalino.fuzz.FuzzTarget"
  val DriverName = "ScalinoCliFuzzMain"

  case class Flags(
    time: Option[Long] = None,
    runs: Option[Long] = None,
    jobs: Option[Int] = None,
    maxLen: Option[Int] = None,
    minimize: Boolean = false,
    list: Boolean = false
  )

  def parseFlags(args: Array[String]): (Flags, Array[String]) =
    var f = Flags()
    val rest = Array.newBuilder[String]
    var i = 0
    def value(flag: String): String =
      if i + 1 >= args.length then die(s"$flag needs a value")
      i += 1
      args(i)
    def positive(flag: String): Long =
      val v = value(flag)
      v.toLongOption.filter(_ > 0).getOrElse(die(s"$flag $v: expected a whole number, 1 or more"))
    var afterDashes = false
    while i < args.length do
      val a = args(i)
      if afterDashes then rest += a
      else a match
        case "--" => afterDashes = true; rest += a
        case "--time" =>
          val ns = Bench.parseDuration(a, value(a))
          if ns < 1000000000L then die(s"--time: libFuzzer counts in whole seconds, give it 1s or more")
          f = f.copy(time = Some(ns / 1000000000L))
        case "--runs" => f = f.copy(runs = Some(positive(a)))
        case "--jobs" => f = f.copy(jobs = Some(positive(a).toInt))
        case "--max-len" => f = f.copy(maxLen = Some(positive(a).toInt))
        case "--minimize" => f = f.copy(minimize = true)
        case "--list" => f = f.copy(list = true)
        case other => rest += other
      i += 1
    (f, rest.result())

  def corpusDir(target: String): Path = Paths.get("fuzz", "corpus", target)
  def artifactsDir(target: String): Path = Paths.get("fuzz", "artifacts", target)

  /** What the positional arguments are: an existing directory or `.scala` file is a source (as for
   *  `run`), another existing file is an input to replay, anything else names the target. */
  private def classify(paths: List[Path]): (List[Path], List[Path], List[String]) =
    val (sources, others) = paths.partition(p => Files.isDirectory(p) || p.toString.endsWith(".scala"))
    val (inputs, names) = others.partition(Files.exists(_))
    (sources, inputs, names.map(_.toString))

  def handle(args: Array[String]): Unit =
    val (flags, rest) = parseFlags(args)
    val o0 = parseRunOpts(rest)
    val (sources0, inputs, names) = classify(o0.sources)
    if names.size > 1 then die(s"fuzz: one target at a time (got ${names.mkString(", ")})")
    val o = defaultToCwd(o0.copy(sources = sources0))
    if o.interpret then die("fuzz: --interpret is not supported: libFuzzer runs native code")
    if o.coverage.enabled then die("fuzz: --coverage is not supported")
    if o.profile.enabled then die("fuzz: --profile is not supported")
    if o.watch then die("fuzz: -w is not supported: a fuzzing run doesn't end by itself")
    if flags.minimize && inputs.size != 1 then die("fuzz: --minimize takes the crash input to make smaller: scalino fuzz <target> --minimize <file>")
    if inputs.nonEmpty && (flags.jobs.isDefined || flags.time.isDefined && !flags.minimize) then
      die("fuzz: replaying inputs runs each once: --jobs and --time don't apply")
    if isWindows then die("fuzz: not supported on Windows")
    if expandSources(o.sources).isEmpty then die("no .scala files found")
    try sys.exit(attempt(flags, o, names.headOption, inputs))
    catch case BuildFailed(msg) => exitBuildFailure(msg)

  private def attempt(flags: Flags, o: RunOpts, targetName: Option[String], inputs: List[Path]): Int =
    val all = expandSources(o.sources)
    // main scope and fuzz targets
    val sources = all.filter(p => isFuzzSource(p) || !isTestSource(p) && !isBenchSource(p))
    val directives0 = parseDirectives(sources)
    if resolvePlatform(directives0, o) == "js" then fail("fuzz: Scala.js is not supported: libFuzzer fuzzes native code")
    jsPlatform = false
    val expanded0 = forPlatform(sources, "native")
    if !expanded0.exists(isFuzzSource) then
      if !o.quiet then println(Color.action("scalino: no fuzz targets found (they go in `<name>.fuzz.scala` files, or under `fuzz/`)", System.out))
      return 0
    val api = writeApiSource()
    val expanded = expanded0 :+ api
    val ownDirectives = if expanded0.size == sources.size then directives0 else parseDirectives(expanded0)
    val (directives, moduleCp) = Modules.prepare(ownDirectives, expanded0, "native", o)
    val repos = (directives.repositories ++ o.cliRepositories).distinct
    val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
    val mainClasspath = resolveDeps((directives.deps ++ o.cliDeps).distinct, depsCache, repos)
    val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
    val classpath = (moduleCp ++ List(mainClasspath) ++ directives.jars ++ directives.resourceDirs).filter(_.nonEmpty).mkString(CP_SEP)
    val options = directives.options ++ o.cliOptions
    val cc = computeCompileClasspath(classpath, extraCompileOnlyClasspath)

    // Pass 1: the sources, to find the targets the driver names.
    val classesDir = Paths.get(".scalino-build", "_scratch", "fuzz-classes")
    compileToClasses(expanded, classesDir, cc, options, !o.noIncremental, js = false)
    val jars = classpath.split(CP_SEP).filter(_.nonEmpty).toList
    val spec = SubclassSpec("", TargetSuperclass, isModule = true, requireNoArgConstructor = false)
    val found = discoverTestClasses(classesDir, List(spec), jars).map(_.className).filterNot(_.startsWith("scalino.fuzz.")).sorted
    if found.isEmpty then
      if !o.quiet then println(Color.action(s"scalino: no fuzz targets found (an `object` extending $TargetSuperclass)", System.out))
      return 0
    val targets = shownNames(found)
    if flags.list then
      targets.foreach((shown, _) => println(shown))
      return 0
    val target = targetName match
      case Some(n) =>
        targets.find(_._1 == n).orElse(targets.find(_._2 == n)).map(_._1).getOrElse(
          fail(s"fuzz: no target named '$n' (the targets: ${targets.map(_._1).mkString(", ")})"))
      case None if targets.size == 1 => targets.head._1
      case None => fail(s"fuzz: name the target to run: scalino fuzz <target> (the targets: ${targets.map(_._1).mkString(", ")})")

    val driverSrc = Paths.get(".scalino-build", "_scratch", s"$DriverName.scala")
    writeIfChanged(driverSrc, driverSource(targets))
    val driverClasses = compileTestDriver(driverSrc, "fuzz-driver-classes", classesDir, cc, options, !o.noIncremental, js = false)

    // release-fast unless the project or --native-mode says otherwise: libFuzzer gets through more
    // inputs a second, and coverage, cmp tracing and the sanitizers work the same in it.
    // AddressSanitizer unless --sanitize or the project says otherwise (`--sanitize none`), as cargo
    // fuzz does: an overflow in C or Ptr code is a bug a fuzzer is there to find, and costs 10-15%.
    val ob = o.copy(
      cliNativeMode = o.cliNativeMode.orElse(directives.nativeMode).orElse(Some("release-fast")),
      cliSanitize = o.cliSanitize.orElse(directives.nativeSanitize).orElse(Some("address")))
    val base = asProgram(resolveNativeOpts(directives, ob))
    if base.targetTriples.nonEmpty then
      fail(s"fuzz: builds for this machine, not for ${base.targetTriples.mkString(", ")}: libFuzzer comes with the host's clang")
    val (clang, _) = hostClangs(base)
    val lib = libFuzzerArchive(clang, "fuzzer_no_main")
    // memcmp, strcmp and friends, which String.equals and startsWith come down to: libFuzzer learns the
    // bytes they compare with. A sanitizer intercepts them already, and tells libFuzzer itself.
    val interceptors = if base.sanitize.isEmpty then List(libFuzzerArchive(clang, "fuzzer_interceptors")) else Nil
    val ignore = writeIgnoreList()
    val nativeOpts = base.copy(
      compile = base.compile ++ List("-fsanitize=fuzzer-no-link", s"-fsanitize-coverage-ignorelist=${ignore.toAbsolutePath}"),
      linking = base.linking ++ (lib :: interceptors).map(_.toString) :+ (if isMac then "-lc++" else "-lstdc++"))
    val binPath = Paths.get(".scalino-build", DriverName, hostBinName)
    buildBinary(expanded, Some(DriverName), classpath, _ => binPath, options, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental,
      nativeOpts, longRunning = false, outForTriple = (_, _) => binPath, classesDir = Some(classesDir), linkOnlyClasspath = List(driverClasses.toString))

    val corpus = corpusDir(target)
    val artifacts = artifactsDir(target)
    Files.createDirectories(corpus)
    Files.createDirectories(artifacts)
    val before = listFiles(artifacts).toSet
    // libFuzzer's defaults otherwise. `-- -use_value_profile=1` is the one worth knowing about (see the
    // README): a byte compared with a constant is often found only with it.
    val libFuzzerArgs =
      List(s"-artifact_prefix=$artifacts/") ++
        flags.maxLen.map(n => s"-max_len=$n") ++
        o.progArgs
    val mode =
      if flags.minimize then
        // libFuzzer runs itself again on smaller and smaller inputs, writing each to the artifacts directory
        List("-minimize_crash=1", s"-max_total_time=${flags.time.getOrElse(60L)}") ++ flags.runs.map(n => s"-runs=$n") ++ inputs.map(_.toString)
      else if inputs.nonEmpty then inputs.map(_.toString)
      else
        flags.time.map(t => s"-max_total_time=$t").toList ++
          flags.runs.map(n => s"-runs=$n") ++
          flags.jobs.map(n => s"-fork=$n") ++
          List(corpus.toString)
    // the binary's own path as libFuzzer sees it: it runs it again for --jobs and --minimize
    val cmd = List(binPath.toAbsolutePath.toString) ++ libFuzzerArgs ++ mode
    // macOS: AddressSanitizer looks up names with atos unless told otherwise, and atos now and then
    // gave up on a fuzzing run's report (1 run in 4 came out as bare addresses, 0 in 6 with this)
    val symbolizer =
      if !nativeOpts.sanitize.contains("address") || sys.env.contains("ASAN_SYMBOLIZER_PATH") then Map.empty
      else Profile.findLlvmSymbolizer.map(p => Map("ASAN_SYMBOLIZER_PATH" -> p)).getOrElse(Map.empty)
    val env = runEnvOf(directives, o) ++ symbolizer ++ Map("SCALINO_FUZZ_TARGET" -> target)
    if !o.quiet then
      val what =
        if flags.minimize then s"Minimizing ${inputs.head}"
        else if inputs.nonEmpty then s"Running $target on ${inputs.size} input${if inputs.size == 1 then "" else "s"}"
        else s"Fuzzing $target (corpus $corpus, ${nativeOpts.mode.getOrElse("debug")}${nativeOpts.sanitize.map(s => s", --sanitize $s").getOrElse("")}; Ctrl+C stops)"
      System.err.println(Color.gray(what))
    val exit = runInheritedOrSignal(cmd, None, env, exitOnSignal = false, filterStderr = true)
    val fresh = listFiles(artifacts).filterNot(before)
    if flags.minimize then
      // the last one written is the smallest
      fresh.sortBy(p => Files.size(p)) match
        case p :: steps =>
          // the steps on the way there are of no use
          steps.foreach(Files.deleteIfExists(_))
          System.err.println(Color.action(s"Smallest crashing input: $p (${Files.size(p)} bytes, from ${Files.size(inputs.head)})"))
          0
        case Nil if exit == 0 && crashesOn(binPath, o.progArgs, inputs.head, env) =>
          // libFuzzer found nothing smaller that crashes: the input is already the smallest
          val p = artifacts.resolve(s"minimized-from-${inputs.head.getFileName}")
          Files.copy(inputs.head, p, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
          System.err.println(Color.action(s"Smallest crashing input: $p (${Files.size(p)} bytes, already the smallest)"))
          0
        case Nil =>
          System.err.println(Color.error(s"fuzz: no smaller input found"))
          if exit == 0 then 1 else exit
    else if inputs.nonEmpty then
      if exit != 0 then System.err.println(Color.error(s"fuzz: $target crashed on ${if inputs.size == 1 then inputs.head.toString else "an input"}"))
      if exit != 0 then 1 else 0
    else
      val crashes = fresh.filterNot(_.getFileName.toString.startsWith("minimized-from-"))
      // the options the crash needs to show again: a bug only a sanitizer sees doesn't crash without it
      val again =
        o.cliSanitize.map(s => s" --sanitize $s").getOrElse("") +
          o.cliNativeMode.map(m => s" --native-mode $m").getOrElse("") +
          o.cliNativeDebugInfo.map(d => s" --native-debug-info=$d").getOrElse("")
      crashes.foreach { p =>
        System.err.println(Color.error(s"fuzz: $target failed, the input is in $p"))
        System.err.println(s"  replay it:   scalino fuzz $target$again $p")
        System.err.println(s"  shrink it:   scalino fuzz $target$again --minimize $p")
      }
      if !o.quiet then System.err.println(Color.gray(s"Corpus: ${listFiles(corpus).size} inputs in $corpus"))
      // 72: stopped by Ctrl+C, which is how a run without --time ends
      if crashes.nonEmpty then 1 else if exit == 72 then 0 else exit

  /** Whether the fuzz binary still fails on `input` alone, its output and crash file thrown away. */
  private def crashesOn(bin: Path, progArgs: List[String], input: Path, env: Map[String, String]): Boolean =
    val scratch = Files.createTempDirectory("scalino-fuzz")
    try
      val args = s"-artifact_prefix=$scratch/" :: progArgs ++ List(input.toString)
      val pb = new ProcessBuilder((bin.toAbsolutePath.toString :: args).asJava)
      pb.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
      env.foreach { case (k, v) => pb.environment().put(k, v) }
      pb.start().waitFor() != 0
    finally deleteRecursively(scratch)

  private def isMac: Boolean = Option(System.getProperty("os.name")).exists(_.toLowerCase.contains("mac"))

  private def listFiles(dir: Path): List[Path] =
    if !Files.isDirectory(dir) then Nil
    else
      val st = Files.list(dir)
      try st.iterator().asScala.filter(Files.isRegularFile(_)).toList finally st.close()

  /** (shown name, class name) of each target: the object's simple name, the full one where two clash. */
  def shownNames(objects: List[String]): List[(String, String)] =
    def simple(name: String) = name.substring(name.lastIndexOf('.') + 1).replace('$', '.')
    val clash = objects.groupBy(simple).filter(_._2.size > 1).keySet
    objects.map(name => (if clash(simple(name)) then name.replace('$', '.') else simple(name)) -> name)

  /** One of libFuzzer's archives from `clang`'s compiler-rt: `fuzzer_no_main` (libFuzzer without its
   *  `main`) or `fuzzer_interceptors`. */
  def libFuzzerArchive(clang: String, name: String): Path =
    val (code, out) =
      try runCaptureStdout(List(clang, "-print-resource-dir"))
      catch case _: java.io.IOException => fail(s"fuzz: can't run $clang")
    val libDir = Paths.get(out.trim).resolve("lib")
    val host = Packaging.detectHost()
    val candidates: List[Path] =
      if code != 0 || !Files.isDirectory(libDir) then Nil
      else
        val st = Files.walk(libDir, 2)
        val all = try st.iterator().asScala.filter(p => p.getFileName.toString.startsWith(s"libclang_rt.$name")).toList finally st.close()
        if isMac then all.filter(_.getFileName.toString == s"libclang_rt.${name}_osx.a")
        else
          // lib/linux/libclang_rt.<name>-<arch>.a, or a per-target lib/<arch>-.../libclang_rt.<name>.a
          all.filter(p =>
            p.getFileName.toString == s"libclang_rt.$name-${host.arch}.a" ||
              p.getFileName.toString == s"libclang_rt.$name.a" && p.getParent.getFileName.toString.startsWith(host.arch + "-"))
    candidates.headOption.getOrElse {
      val hint =
        if isMac then "Apple's clang has none, Homebrew's has (brew install llvm, and put its bin/ first on the PATH or pass --native-clang)"
        else "distributions package it apart from clang (Debian/Ubuntu: apt install libclang-rt-<version>-dev)"
      fail(s"fuzz: $clang has no libFuzzer (libclang_rt.$name under ${libDir}): $hint")
    }

  /** What coverage leaves out: the runtime's C code (the GC first: when it runs depends on the heap, not
   *  on the input) and the Scala Native runtime package. The rest of the standard library is kept, so
   *  reaching new code in it, a different branch of `toInt` say, counts. */
  val ignoreList: String =
    """|# Written by `scalino fuzz`: what -fsanitize-coverage leaves out.
       |src:*/nativelib_native*/*
       |src:*/javalib_native*/*
       |src:*/clib_native*/*
       |src:*/posixlib_native*/*
       |src:*/windowslib_native*/*
       |fun:_SM??scala.scalanative.runtime.*
       |fun:_SM???scala.scalanative.runtime.*
       |fun:_SM??scalino.fuzz.*
       |""".stripMargin

  private def writeIgnoreList(): Path =
    val file = Paths.get(".scalino-build", "fuzz", "coverage-ignore.txt")
    writeIfChanged(file, ignoreList)
    file

  private def writeIfChanged(file: Path, text: String): Unit =
    val bytes = text.getBytes("UTF-8")
    if !Files.exists(file) || !java.util.Arrays.equals(Files.readAllBytes(file), bytes) then
      Files.createDirectories(file.getParent)
      Files.write(file, bytes)

  def writeApiSource(): Path =
    writeIfChanged(apiFile, apiSource)
    apiFile

  def apiFile: Path = Paths.get(".scalino-build", "fuzz-api", "scalino", "fuzz", "FuzzTarget.scala")

  def driverSource(targets: List[(String, String)]): String =
    val entries = targets.map { (shown, name) =>
      // `_root_` has no members from the empty package
      val ref = (if name.contains('.') then "_root_." else "") + name.replace('$', '.')
      s"""      ("$shown", () => $ref)"""
    }.mkString(",\n")
    s"""object $DriverName:
       |  def main(args: Array[String]): Unit =
       |    scalino.fuzz.Driver.main(args, List[(String, () => scalino.fuzz.FuzzTarget)](
       |$entries
       |    ))
       |""".stripMargin

  val apiSource: String =
    """|// Written by `scalino fuzz`, compiled with the fuzz targets: see `scalino fuzz --help`.
       |package scalino.fuzz
       |
       |import scala.scalanative.unsafe.*
       |import scala.scalanative.unsigned.*
       |import scala.scalanative.libc
       |
       |/** A fuzz target: extend it with an `object` whose `fuzz` takes any input without failing.
       | *  An exception it throws, a crash, a sanitizer report or a hang is a bug `scalino fuzz` reports.
       | *  {{{
       | *  object ParseFuzz extends FuzzTarget:
       | *    def fuzz(data: Array[Byte]): Unit =
       | *      Parser.parse(new String(data, "UTF-8"))
       | *  }}}
       | */
       |abstract class FuzzTarget:
       |  def fuzz(data: Array[Byte]): Unit
       |
       |/** Typed values taken off the front of a fuzz input, for targets that need more than bytes:
       | *  `val in = Input(data); val n = in.int(0, 100); val s = in.string(n)`. Past the end of the
       | *  input every value is zero, false or empty: no method throws. */
       |final class Input(data: Array[Byte]):
       |  private var pos = 0
       |
       |  def remaining: Int = data.length - pos
       |  def isEmpty: Boolean = pos >= data.length
       |
       |  def byte(): Byte =
       |    if pos < data.length then
       |      val b = data(pos)
       |      pos += 1
       |      b
       |    else 0
       |
       |  def boolean(): Boolean = (byte() & 1) == 1
       |
       |  def int(): Int =
       |    var r = 0
       |    var k = 0
       |    while k < 4 do
       |      r |= (byte() & 0xff) << (8 * k)
       |      k += 1
       |    r
       |
       |  def long(): Long = (int().toLong & 0xffffffffL) | (int().toLong << 32)
       |
       |  def double(): Double = java.lang.Double.longBitsToDouble(long())
       |
       |  /** An Int from `min` to `max`, both included. */
       |  def int(min: Int, max: Int): Int =
       |    require(min <= max, s"int($min, $max): min is more than max")
       |    val range = max.toLong - min.toLong + 1
       |    (min + java.lang.Long.remainderUnsigned(int().toLong & 0xffffffffL, range)).toInt
       |
       |  /** The next `n` bytes, fewer at the end of the input. */
       |  def bytes(n: Int): Array[Byte] =
       |    val k = math.max(0, math.min(n, remaining))
       |    val r = java.util.Arrays.copyOfRange(data, pos, pos + k)
       |    pos += k
       |    r
       |
       |  /** Up to `maxBytes` bytes read as UTF-8. */
       |  def string(maxBytes: Int): String = new String(bytes(maxBytes), "UTF-8")
       |
       |  def remainingBytes(): Array[Byte] = bytes(remaining)
       |  def remainingString(): String = new String(remainingBytes(), "UTF-8")
       |
       |  def pick[A](choices: collection.IndexedSeq[A]): A =
       |    require(choices.nonEmpty, "pick: no choices")
       |    choices(int(0, choices.size - 1))
       |
       |@extern private object LibFuzzer:
       |  def LLVMFuzzerRunDriver(argc: Ptr[CInt], argv: Ptr[Ptr[CString]], callback: CFuncPtr2[Ptr[Byte], CSize, CInt]): CInt = extern
       |
       |object Driver:
       |  private var target: FuzzTarget = null
       |
       |  // a C function pointer can't hold a closure: the target is a field
       |  @annotation.nowarn("msg=Catching Throwable")
       |  private val callback = CFuncPtr2.fromScalaFunction[Ptr[Byte], CSize, CInt] { (data, size) =>
       |    val n = size.toInt
       |    val bytes = new Array[Byte](n)
       |    if n > 0 then libc.string.memcpy(bytes.at(0), data, size)
       |    try target.fuzz(bytes)
       |    catch
       |      case t: Throwable =>
       |        printTrace(t, "scalino fuzz: the target threw ")
       |        System.err.flush()
       |        // libFuzzer's SIGABRT handler writes the input out
       |        libc.stdlib.abort()
       |    0
       |  }
       |
       |  /** The stack trace down to the target: the frames below are the driver's and libFuzzer's. */
       |  private def printTrace(t: Throwable, prefix: String): Unit =
       |    System.err.println(prefix + t)
       |    val frames = t.getStackTrace
       |    // Scala Native captures no stack traces in an AddressSanitizer build
       |    if scala.scalanative.meta.LinktimeInfo.asanEnabled then
       |      if frames.isEmpty && prefix != "Caused by: " then
       |        System.err.println("\t(no stack trace with AddressSanitizer: replay the input with --sanitize none for one)")
       |    var k = 0
       |    while k < frames.length && !frames(k).getClassName.startsWith("scalino.fuzz.Driver") do
       |      System.err.println("\tat " + frames(k))
       |      k += 1
       |    val cause = t.getCause
       |    if cause != null && (cause ne t) then printTrace(cause, "Caused by: ")
       |
       |  def main(args: Array[String], targets: List[(String, () => FuzzTarget)]): Unit =
       |    val name = System.getenv("SCALINO_FUZZ_TARGET")
       |    val chosen =
       |      if name == null && targets.size == 1 then targets.head
       |      else targets.find(_._1 == name).getOrElse {
       |        System.err.println(s"scalino fuzz: set SCALINO_FUZZ_TARGET to one of: ${targets.map(_._1).mkString(", ")}")
       |        sys.exit(2)
       |      }
       |    target = chosen._2()
       |    // libFuzzer runs argv[0] again for -fork and -minimize_crash: the path this program was started by
       |    val all = scala.scalanative.runtime.filename +: args
       |    val code = Zone {
       |      val argv = alloc[CString](all.length + 1)
       |      var k = 0
       |      while k < all.length do
       |        argv(k) = toCString(all(k))
       |        k += 1
       |      argv(all.length) = null
       |      val argc = stackalloc[CInt]()
       |      !argc = all.length
       |      val argvp = stackalloc[Ptr[CString]]()
       |      !argvp = argv
       |      LibFuzzer.LLVMFuzzerRunDriver(argc, argvp, callback)
       |    }
       |    System.out.flush()
       |    sys.exit(code)
       |""".stripMargin

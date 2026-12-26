// `scalino bench`: benchmarks, as `cargo bench` and `go test -bench` run them, for Scala Native.
//
// JMH needs a JVM, so the benchmark API is a small library of our own, `scalino.bench`, written into
// the build directory and compiled with the project (`apiSource`). A benchmark is an `object` that
// extends `scalino.bench.Benchmarks` in a bench-scope source (`*.bench.scala`, or under `bench/` or
// `benches/`, see `isBenchSource`). The command works like `test`: compile, find the objects in the
// compiled classes, generate `ScalinoCliBenchMain` naming them, link (release-fast unless the project
// or `--native-mode` says otherwise: timings of a debug build mean nothing) and run.
//
// The measuring and the table are the linked program's (`scalino.bench.Runner`, in `apiSource`): it
// times each benchmark and compares with a baseline file. The command keeps the result files: every
// run is merged into `last`, `--save <name>` into `<name>`, under .scalino-build/bench/.
//
// Keeping the work: a benchmark's body is a closure the runner calls through a field, so the optimizer
// never sees which one it is (no inlining, no hoisting out of the loop), and the value it returns is
// stored where the program could read it again, so it escapes (no stack allocation, no dead code).
// `Blackhole.consume` is a volatile store, for values computed inside the body.

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import ScalinoCli.*

object Bench:
  val BenchesSuperclass = "scalino.bench.Benchmarks"
  val DriverName = "ScalinoCliBenchMain"

  case class Flags(
    only: Option[String] = None,
    failOnRegression: Boolean = false,
    save: Option[String] = None,
    compare: Option[String] = None,
    json: Boolean = false,
    list: Boolean = false,
    timeNs: Option[Long] = None,
    warmupNs: Option[Long] = None,
    samples: Option[Int] = None,
    threshold: Option[Double] = None
  )

  /** `2s`, `500ms`, `1.5s`, `100us`, a plain number is seconds. */
  def parseDuration(flag: String, v: String): Long =
    val (num, mult) =
      if v.endsWith("ms") then (v.dropRight(2), 1e6)
      else if v.endsWith("us") || v.endsWith("µs") then (v.dropRight(2), 1e3)
      else if v.endsWith("ns") then (v.dropRight(2), 1.0)
      else if v.endsWith("s") then (v.dropRight(1), 1e9)
      else if v.endsWith("m") then (v.dropRight(1), 60e9)
      else (v, 1e9)
    val d = num.toDoubleOption.getOrElse(die(s"$flag $v: expected a duration like 2s or 500ms"))
    if d < 0 then die(s"$flag $v: expected a duration like 2s or 500ms")
    (d * mult).toLong

  private val NameRe = "[A-Za-z0-9][A-Za-z0-9._-]*".r

  /** Splits the bench options off the rest, which are the build's (`parseRunOpts`). */
  def parseFlags(args: Array[String]): (Flags, Array[String]) =
    var f = Flags()
    val rest = Array.newBuilder[String]
    var i = 0
    def value(flag: String): String =
      if i + 1 >= args.length then die(s"$flag needs a value")
      i += 1
      args(i)
    def name(flag: String): String =
      val v = value(flag)
      if !NameRe.matches(v) then die(s"$flag $v: a baseline name is letters, digits, '.', '_' and '-'")
      v
    var afterDashes = false
    while i < args.length do
      val a = args(i)
      if afterDashes then rest += a
      else a match
        case "--" => afterDashes = true; rest += a
        case "--only" => f = f.copy(only = Some(value(a)))
        case "--fail-on-regression" => f = f.copy(failOnRegression = true)
        case "--save" => f = f.copy(save = Some(name(a)))
        case "--compare" => f = f.copy(compare = Some(name(a)))
        case "--json" => f = f.copy(json = true)
        case "--format" =>
          value(a) match
            case "json" => f = f.copy(json = true)
            case "text" => f = f.copy(json = false)
            case other => die(s"bench: --format $other: expected text or json")
        case "--list" => f = f.copy(list = true)
        case "--time" => f = f.copy(timeNs = Some(parseDuration(a, value(a))))
        case "--warmup" => f = f.copy(warmupNs = Some(parseDuration(a, value(a))))
        case "--samples" =>
          val v = value(a)
          f = f.copy(samples = Some(v.toIntOption.filter(_ >= 2).getOrElse(die(s"--samples $v: expected a whole number, 2 or more"))))
        case "--noise" | "--threshold" =>
          val v = value(a).stripSuffix("%")
          f = f.copy(threshold = Some(v.toDoubleOption.filter(_ >= 0).getOrElse(die(s"$a $v: expected a percentage like 2 or 0.5"))))
        case other => rest += other
      i += 1
    (f, rest.result())

  def benchDir: Path = Paths.get(".scalino-build", "bench")
  def baselineFile(name: String): Path = benchDir.resolve(s"$name.tsv")

  // The result files: a header line `scalino-bench 1 <platform>`, then `id \t iterations per sample \t
  // bytes per op (-1: not measured) \t ns per op of each sample, comma-separated`. Written by the
  // runner, merged here.
  private def header(platform: String) = s"scalino-bench 1 $platform"

  /** The platform a result file was measured on: `native` or `js` (files from before had none: native). */
  def platformOf(file: Path): Option[String] =
    if !Files.exists(file) then None
    else readFile(file).linesIterator.nextOption().map(_.split(' ').lift(2).getOrElse("native"))

  def platformLabel(p: String): String = if p == "js" then "Scala.js" else "Scala Native"

  private def entries(file: Path): List[(String, String)] =
    if !Files.exists(file) then Nil
    else readFile(file).linesIterator.drop(1).filter(_.contains('\t')).map(l => l.takeWhile(_ != '\t') -> l).toList

  /** `into` with the benchmarks of `from` replaced or added, the others kept (a run with `--only`
   *  updates its own). Results of the other platform are not kept: a file is one platform's. */
  def merge(from: Path, into: Path, platform: String): Unit =
    val fresh = entries(from)
    val freshIds = fresh.map(_._1).toSet
    val kept = if platformOf(into).forall(_ == platform) then entries(into).filterNot(e => freshIds(e._1)) else Nil
    Files.createDirectories(into.getParent)
    Files.write(into, (header(platform) :: (kept ++ fresh).map(_._2)).mkString("", "\n", "\n").getBytes("UTF-8"))

  def handle(args: Array[String]): Unit =
    val (flags, rest) = parseFlags(args)
    val o = defaultToCwd(parseRunOpts(rest))
    if o.progArgs.nonEmpty then die("bench: arguments after `--` are not supported")
    if o.interpret then die("bench: --interpret is not supported: timings come from a linked release build")
    if o.coverage.enabled then die("bench: --coverage is not supported")
    if flags.failOnRegression && flags.compare.isEmpty then
      die("bench: --fail-on-regression needs a baseline to compare with: --compare <name> (`last` is the previous run)")
    flags.compare.foreach { c =>
      if !Files.exists(baselineFile(c)) then
        val saved = if Files.isDirectory(benchDir) then
          Files.list(benchDir).toArray.toList.map(_.toString).map(Paths.get(_).getFileName.toString)
            .filter(n => n.endsWith(".tsv") && n != "run.tsv" && n != "previous.tsv").map(_.stripSuffix(".tsv")).sorted
        else Nil
        die(s"bench: no baseline named '$c'" + (if saved.isEmpty then " -- save one with --save <name>" else s" (saved: ${saved.mkString(", ")})"))
    }
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    if expandSources(o.sources).isEmpty then die("no .scala files found")

    // The previous run, read before this one overwrites it: what `-w` compares with.
    var previous: Option[Path] = None

    def attempt(all: List[Path]): Int =
      // main scope and benchmarks, not tests
      val sources = all.filter(p => isBenchSource(p) || !isTestSource(p) && !isFuzzSource(p))
      val directives0 = parseDirectives(sources)
      val platform = resolvePlatform(directives0, o)
      val js = platform == "js"
      jsPlatform = js
      jsRuntime = o.cliJsRuntime.getOrElse("node")
      // a baseline of the other platform says nothing about this one
      flags.compare.foreach { c =>
        platformOf(baselineFile(c)).filter(_ != platform).foreach { p =>
          fail(s"bench: the baseline '$c' was measured on ${platformLabel(p)}, and this run is ${platformLabel(platform)}: save one with --save from a ${platformLabel(platform)} run")
        }
      }
      val expanded0 = forPlatform(sources, platform)
      if !expanded0.exists(isBenchSource) then
        if !o.quiet then println(Color.action("scalino: no benchmarks found (they go in `<name>.bench.scala` files, or under `bench/`)", System.out))
        return 0
      val api = writeApiSource(js)
      val expanded = expanded0 :+ api
      val ownDirectives = if expanded0.size == sources.size then directives0 else parseDirectives(expanded0)
      val (directives, moduleCp) = Modules.prepare(ownDirectives, expanded0, platform, o)
      directives.scalaVersion.orElse(o.cliScala).foreach { v =>
        if !BuildInfo.scalaVersion.startsWith(v) then
          System.err.println(s"scalino: warning: scala \"$v\" requested, but this toolchain only supports ${BuildInfo.scalaVersion} -- ignoring")
      }
      val repos = (directives.repositories ++ o.cliRepositories).distinct
      val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
      val mainClasspath =
        if js then resolveJsDeps((jsBaseDeps ++ directives.deps ++ o.cliDeps).distinct, depsCache, repos)
        else resolveDeps((directives.deps ++ o.cliDeps).distinct, depsCache, repos)
      val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
      val classpath = (moduleCp ++ List(mainClasspath) ++ directives.jars ++ directives.resourceDirs).filter(_.nonEmpty).mkString(CP_SEP)
      val options = directives.options ++ o.cliOptions
      val cc = if js then computeJsCompileClasspath(classpath, extraCompileOnlyClasspath) else computeCompileClasspath(classpath, extraCompileOnlyClasspath)
      // Timings of a debug build say nothing about the program: release-fast (Scala.js: fullLinkJS) unless
      // the project or --native-mode/--js-mode picks a mode (release-full for the last few percent, debug
      // to look at a crash).
      val jsOpts = if js then Some(resolveJsOpts(directives, o, defaultMode = "release")) else None
      if jsOpts.exists(_.wasmModule) then
        fail("bench: --js-module-kind wasm is not supported: the benchmark runner reads the clock and writes its results through JavaScript")

      // Pass 1: the sources, to find the benchmark objects the driver names.
      val classesDir = Paths.get(".scalino-build", "_scratch", if js then "bench-classes-js" else "bench-classes")
      compileToClasses(expanded, classesDir, cc, options, !o.noIncremental, js = js)
      val jars = classpath.split(CP_SEP).filter(_.nonEmpty).toList
      val spec = SubclassSpec("", BenchesSuperclass, isModule = true, requireNoArgConstructor = false)
      val discovered =
        if js then
          val table = jsClassTable(classesDir.toString :: jars)
          matchTestClasses(jsClassTable(List(classesDir.toString)).values.toList, List(spec), table.get)
        else discoverTestClasses(classesDir, List(spec), jars)
      val found = discovered.map(_.className).filterNot(_.startsWith("scalino.bench.")).sorted
      if found.isEmpty then
        if !o.quiet then println(Color.action(s"scalino: no benchmarks found (an `object` extending $BenchesSuperclass)", System.out))
        return 0

      val driverSrc = Paths.get(".scalino-build", "_scratch", s"$DriverName.scala")
      writeIfChanged(driverSrc, driverSource(found))
      val driverClasses = compileTestDriver(driverSrc, if js then "bench-driver-classes-js" else "bench-driver-classes", classesDir, cc, options, !o.noIncremental, js = js)
      val (cmd, modeLabel) = jsOpts match
        case Some(jo) =>
          // no arguments: a Scala.js program's are linked in, so the runner reads $SCALINO_BENCH_ARGS
          val (_, jsFile) = buildJs(expanded, Nil, Some(DriverName), classpath, options, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, jo,
            classesDir = Some(classesDir), linkOnlyClasspath = List(driverClasses.toString))
          (jsRuntimeCommand() :+ jsFile.toString, s"Scala.js ${if jo.mode == "full" then "fullLinkJS" else "fastLinkJS"} on $jsRuntime")
        case None =>
          val ob = o.copy(cliNativeMode = o.cliNativeMode.orElse(directives.nativeMode).orElse(Some("release-fast")))
          val nativeOpts = runnableHere(resolveNativeOpts(directives, ob), classpath, "bench", "benchmarks")
          val binPath = Paths.get(".scalino-build", DriverName, hostBinName)
          buildBinary(expanded, Some(DriverName), classpath, _ => binPath, options, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental,
            nativeOpts, o.watch, outForTriple = (_, _) => binPath, classesDir = Some(classesDir), linkOnlyClasspath = List(driverClasses.toString))
          (if nativeOpts.targetTriples.exists(Sysroot.isCosmo) then apeCommand(binPath) else List(binPath.toString), nativeOpts.mode.getOrElse("release-fast"))

      Files.createDirectories(benchDir)
      val out = benchDir.resolve("run.tsv")
      Files.deleteIfExists(out)
      // -w compares each run with the one before, unless --compare names a baseline
      val baseline = flags.compare.map(baselineFile).orElse(previous)
      val baselineName = flags.compare.getOrElse("previous run")
      val runnerArgs =
        List("--out", out.toAbsolutePath.toString) ++
          flags.only.toList.flatMap(v => List("--only", v)) ++
          baseline.toList.flatMap(b => List("--baseline", b.toAbsolutePath.toString, "--baseline-name", baselineName)) ++
          flags.timeNs.toList.flatMap(v => List("--time-ns", v.toString)) ++
          flags.warmupNs.toList.flatMap(v => List("--warmup-ns", v.toString)) ++
          flags.samples.toList.flatMap(v => List("--samples", v.toString)) ++
          flags.threshold.toList.flatMap(v => List("--threshold", v.toString)) ++
          (if flags.failOnRegression then List("--fail-on-regression") else Nil) ++
          (if flags.json then List("--json") else Nil) ++
          (if flags.list then List("--list") else Nil) ++
          (if o.quiet then List("--quiet") else Nil)
      if !o.quiet && !flags.list then System.err.println(Color.gray(s"Running benchmarks ($modeLabel)"))
      // the runner colors what scalino would (`--color`, NO_COLOR, a terminal)
      val colorEnv = if Color.enabled(if flags.json then System.err else System.out) then Map("CLICOLOR_FORCE" -> "1") else Map("NO_COLOR" -> "1")
      // in the environment, not the command line: Scala.js links a program's arguments in
      def envFor(args: List[String]) = runEnvOf(directives, o) ++ colorEnv ++ Map("SCALINO_BENCH_ARGS" -> args.mkString("\n"))
      val exit =
        if !js || flags.list then runInherited(cmd, extraEnv = envFor(runnerArgs))
        else forked(cmd, envFor, runnerArgs, out)
      if Files.exists(out) then
        // what the next -w run compares with: a copy, as `last` is merged
        if o.watch then
          val prev = benchDir.resolve("previous.tsv")
          Files.copy(out, prev, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
          previous = Some(prev)
        merge(out, baselineFile("last"), platform)
        flags.save.foreach { name =>
          merge(out, baselineFile(name), platform)
          if !o.quiet then System.err.println(Color.gray(s"Saved as '$name' (${baselineFile(name)})"))
        }
      exit

    if o.watch then
      def resolve() =
        val srcs = try expandSources(o.sources.filter(Files.exists(_))) catch case _: java.io.IOException => Nil
        (srcs, try Modules.watchedSources(parseDirectives(srcs.filter(p => isBenchSource(p) || !isTestSource(p) && !isFuzzSource(p)))) catch case _: java.io.IOException => Nil)
      watchLoop(resolve) { current =>
        try attempt(current)
        catch case BuildFailed(msg) => reportBuildFailure(msg)
      }
    else
      try sys.exit(attempt(expandSources(o.sources)))
      catch case BuildFailed(msg) => exitBuildFailure(msg)

  /** Scala.js, JMH-style: each benchmark in a node process of its own, so what V8 learned (inlined, or
   *  deoptimized for being polymorphic) in one can't change the code another one runs. One process
   *  lists them, one per benchmark measures it into a file of its own, and these are `out`; a last one
   *  prints the JSON and the regressions from it. Returns the exit code. */
  private def forked(cmd: List[String], envFor: List[String] => Map[String, String], runnerArgs: List[String], out: Path): Int =
    // the options of the listing: the filter
    def valueOf(flag: String) = runnerArgs.sliding(2).collectFirst { case List(`flag`, v) => v }
    val (listExit, listed) = capture(cmd, envFor(valueOf("--only").toList.flatMap(v => List("--only", v)) :+ "--list"))
    val ids = listed.linesIterator.filter(_.nonEmpty).toList
    // nothing to run: the runner says so
    if ids.isEmpty then return runInherited(cmd, extraEnv = envFor(runnerArgs))
    // what each benchmark's process gets: the measuring and comparing options, not the reporting ones
    val keep = Set("--baseline", "--baseline-name", "--time-ns", "--warmup-ns", "--samples", "--threshold")
    val measuring = runnerArgs.sliding(2).toList.flatMap {
      case List(f, v) if keep(f) => List(f, v)
      case _ => Nil
    } ++ runnerArgs.filter(a => a == "--json" || a == "--quiet")
    val width = ids.map(_.length).max.toString
    var failed = listExit != 0
    val parts = ids.zipWithIndex.map { (id, k) =>
      val part = out.resolveSibling(s"run-$k.tsv")
      Files.deleteIfExists(part)
      val code = runInherited(cmd, extraEnv = envFor(measuring ++ List("--exact", id, "--out", part.toAbsolutePath.toString, "--width", width) ++
        (if k > 0 then List("--no-header") else Nil)))
      if code != 0 then failed = true
      if !Files.exists(part) then
        // it did not get as far as writing its result: killed, out of memory
        System.err.println(Color.error(s"$id: its process exited with code $code"))
      part
    }
    val written = parts.filter(Files.exists(_))
    // no process got as far as writing: nothing to report
    if written.isEmpty then return 1
    val header = readFile(written.head).linesIterator.next()
    val lines = written.flatMap(p => readFile(p).linesIterator.drop(1).filter(_.nonEmpty))
    Files.write(out, (header :: lines).mkString("", "\n", "\n").getBytes("UTF-8"))
    parts.foreach(Files.deleteIfExists(_))
    val wantsReport = runnerArgs.contains("--json") || runnerArgs.contains("--fail-on-regression")
    val reportExit =
      if !wantsReport then 0
      else
        val reporting = runnerArgs.sliding(2).toList.flatMap {
          case List(f, v) if f == "--baseline" || f == "--baseline-name" || f == "--threshold" => List(f, v)
          case _ => Nil
        } ++ runnerArgs.filter(a => a == "--json" || a == "--fail-on-regression" || a == "--quiet")
        runInherited(cmd, extraEnv = envFor(reporting ++ List("--report", out.toAbsolutePath.toString)))
    if failed then 1 else reportExit

  /** The command's stdout, its stderr going to ours. */
  private def capture(cmd: List[String], env: Map[String, String]): (Int, String) =
    val pb = new java.lang.ProcessBuilder(cmd.asJava)
    pb.redirectError(java.lang.ProcessBuilder.Redirect.INHERIT)
    pb.redirectInput(java.lang.ProcessBuilder.Redirect.INHERIT)
    env.foreach((k, v) => pb.environment().put(k, v))
    val proc = pb.start()
    val text = readAll(proc.getInputStream)
    (proc.waitFor(), text)

  private def writeIfChanged(file: Path, text: String): Unit =
    val bytes = text.getBytes("UTF-8")
    if !Files.exists(file) || !java.util.Arrays.equals(Files.readAllBytes(file), bytes) then
      Files.createDirectories(file.getParent)
      Files.write(file, bytes)

  /** The `scalino.bench` sources, in the build directory (rewritten only when they change, so the
   *  incremental compile keeps them). */
  def writeApiSource(js: Boolean): Path =
    val file = apiFile
    writeIfChanged(file, apiSource(js))
    file

  def apiFile: Path = Paths.get(".scalino-build", "bench-api", "scalino", "bench", "Benchmarks.scala")

  def driverSource(objects: List[String]): String =
    // objects nested in objects are `Outer$Inner` in the class files
    def simple(name: String) = name.substring(name.lastIndexOf('.') + 1).replace('$', '.')
    val clash = objects.groupBy(simple).filter(_._2.size > 1).keySet
    val entries = objects.map { name =>
      val shown = if clash(simple(name)) then name.replace('$', '.') else simple(name)
      // `_root_` has no members from the empty package
      val ref = (if name.contains('.') then "_root_." else "") + name.replace('$', '.')
      s"""      ("$shown", () => $ref)"""
    }.mkString(",\n")
    s"""object $DriverName:
       |  def main(args: Array[String]): Unit =
       |    scalino.bench.Runner.main(List[(String, () => scalino.bench.Benchmarks)](
       |$entries
       |    ))
       |""".stripMargin

  /** What the runner needs from the platform: the clock is `System.nanoTime` on both (`performance.now()`
   *  on Scala.js), the rest differs. */
  private val nativePlatformSource: String =
    """|private[bench] object Platform:
       |  def name: String = "native"
       |  def metrics: Boolean = scala.scalanative.meta.LinktimeInfo.isGCMetricsEnabled
       |  def allocatedBytes(): Long =
       |    if scala.scalanative.meta.LinktimeInfo.isGCMetricsEnabled then scala.scalanative.runtime.GC.getTotalAllocatedBytes() else 0L
       |  def defaultWarmupNs: Long = 300000000L
       |  def env(name: String): String = System.getenv(name)
       |  def isTty(fd: Int): Boolean = scala.scalanative.posix.unistd.isatty(fd) != 0
       |  def gc(): Unit = System.gc()
       |  def readFile(path: String): Option[String] =
       |    val p = java.nio.file.Paths.get(path)
       |    if java.nio.file.Files.exists(p) then Some(new String(java.nio.file.Files.readAllBytes(p), "UTF-8")) else None
       |  def writeFile(path: String, text: String): Unit =
       |    java.nio.file.Files.write(java.nio.file.Paths.get(path), text.getBytes("UTF-8"))
       |  def exit(code: Int): Unit = if code != 0 then sys.exit(code)
       |""".stripMargin

  private val jsPlatformSource: String =
    """|import scala.scalajs.js
       |
       |private[bench] object Platform:
       |  private val process: js.Dynamic =
       |    if js.typeOf(js.Dynamic.global.process) == "object" then js.Dynamic.global.process else null
       |  def name: String = "js"
       |  def metrics: Boolean = false
       |  def allocatedBytes(): Long = 0L
       |  // V8 compiles a hot loop in tiers: give it time to reach the last one
       |  def defaultWarmupNs: Long = 1000000000L
       |  def env(name: String): String =
       |    if process == null then null
       |    else process.env.selectDynamic(name).asInstanceOf[js.UndefOr[String]].getOrElse(null)
       |  def isTty(fd: Int): Boolean =
       |    process != null && (if fd == 1 then process.stdout else process.stderr).isTTY.asInstanceOf[js.UndefOr[Boolean]].getOrElse(false)
       |  // only with `node --expose-gc`
       |  def gc(): Unit = if js.typeOf(js.Dynamic.global.gc) == "function" then js.Dynamic.global.gc()
       |  private lazy val fs: js.Dynamic =
       |    if process != null && js.typeOf(process.getBuiltinModule) == "function" then process.getBuiltinModule("fs")
       |    else if js.typeOf(js.Dynamic.global.require) == "function" then js.Dynamic.global.require("fs")
       |    else null
       |  def readFile(path: String): Option[String] =
       |    if fs != null then
       |      if fs.existsSync(path).asInstanceOf[Boolean] then Some(fs.readFileSync(path, "utf8").asInstanceOf[String]) else None
       |    else if js.typeOf(js.Dynamic.global.Deno) == "object" then
       |      try Some(js.Dynamic.global.Deno.readTextFileSync(path).asInstanceOf[String])
       |      catch case _: js.JavaScriptException => None
       |    else None
       |  def writeFile(path: String, text: String): Unit =
       |    if fs != null then fs.writeFileSync(path, text)
       |    else if js.typeOf(js.Dynamic.global.Deno) == "object" then js.Dynamic.global.Deno.writeTextFileSync(path, text)
       |  def exit(code: Int): Unit = if code != 0 && process != null then process.exitCode = code
       |""".stripMargin

  def apiSource(js: Boolean): String = apiCommon + "\n" + (if js then jsPlatformSource else nativePlatformSource)

  private val apiCommon: String =
    """|// Written by `scalino bench`, compiled with the benchmarks: see `scalino bench --help`.
       |package scalino.bench
       |
       |import scala.collection.mutable.ArrayBuffer
       |
       |/** A group of benchmarks: extend it with an `object` and declare them in its body.
       | *  {{{
       | *  object Sorting extends Benchmarks:
       | *    val data = Array.fill(10_000)(scala.util.Random.nextInt())
       | *    bench("sorted")(data.sorted)
       | *    bench("sort in place", data.clone())(a => java.util.Arrays.sort(a))
       | *  }}}
       | */
       |abstract class Benchmarks:
       |  private[bench] val declared = ArrayBuffer.empty[Benchmark]
       |
       |  /** Times `body`. Its result is kept, so the optimizer can't drop the work. */
       |  protected final def bench(name: String)(body: => Any): Unit =
       |    declared += new Benchmark.Plain(name, () => body)
       |
       |  /** Times `body` on a fresh `setup` value each time, building the values outside the timing: for a
       |   *  body that changes its input, like an in-place sort. */
       |  protected final def bench[A](name: String, setup: => A)(body: A => Any): Unit =
       |    declared += new Benchmark.WithSetup(name, () => setup, body.asInstanceOf[Any => Any])
       |
       |/** Keeps values the optimizer would otherwise see as unused. */
       |object Blackhole:
       |  @volatile private var ref: Any = null
       |  @volatile private var long: Long = 0L
       |  @volatile private var double: Double = 0.0
       |  // what the runner stores each call's result in: a plain field, read in `Runner.main`
       |  private[bench] var sink: Any = null
       |  def consume(x: Any): Unit = ref = x
       |  def consume(x: Int): Unit = long = x
       |  def consume(x: Long): Unit = long = x
       |  def consume(x: Double): Unit = double = x
       |  def consume(x: Float): Unit = double = x
       |  def consume(x: Boolean): Unit = long = if x then 1L else 0L
       |  private[bench] def touch(): Int = (if ref == null then 0 else 1) + (if sink == null then 0 else 2) + (long + double).toInt * 0
       |
       |private[bench] abstract class Benchmark(val name: String):
       |  /** Runs `n` times, returns the nanoseconds the timed part took and adds the bytes it allocated
       |   *  to `allocated`. */
       |  def measure(n: Long): Long
       |  var allocated: Long = 0L
       |
       |private[bench] object Benchmark:
       |  // The loops count with an Int: a Long is an object on Scala.js.
       |  private val Chunk = 1 << 30
       |
       |  final class Plain(name: String, body: () => Any) extends Benchmark(name):
       |    def measure(n: Long): Long =
       |      val f = body
       |      val a0 = Platform.allocatedBytes()
       |      val t0 = System.nanoTime()
       |      var left = n
       |      while left > 0 do
       |        val c = math.min(left, Chunk.toLong).toInt
       |        var i = 0
       |        while i < c do
       |          Blackhole.sink = f()
       |          i += 1
       |        left -= c
       |      val t = System.nanoTime() - t0
       |      allocated += Platform.allocatedBytes() - a0
       |      t
       |
       |  final class WithSetup(name: String, setup: () => Any, body: Any => Any) extends Benchmark(name):
       |    private val batch = new Array[Any](256)
       |    def measure(n: Long): Long =
       |      val f = body
       |      var total = 0L
       |      var done = 0L
       |      while done < n do
       |        val b = math.min(n - done, batch.length.toLong).toInt
       |        var j = 0
       |        while j < b do
       |          batch(j) = setup()
       |          j += 1
       |        val a0 = Platform.allocatedBytes()
       |        val t0 = System.nanoTime()
       |        j = 0
       |        while j < b do
       |          Blackhole.sink = f(batch(j))
       |          j += 1
       |        total += System.nanoTime() - t0
       |        allocated += Platform.allocatedBytes() - a0
       |        done += b
       |      java.util.Arrays.fill(batch.asInstanceOf[Array[AnyRef]], null)
       |      total
       |
       |/** Runs the benchmarks of `ScalinoCliBenchMain`, which `scalino bench` generates. */
       |object Runner:
       |  final class Result(val id: String, val iterations: Long, val bytesPerOp: Long, val samples: Array[Double]):
       |    lazy val sorted: Array[Double] = samples.sorted
       |    def median: Double =
       |      val s = sorted
       |      if s.length % 2 == 1 then s(s.length / 2) else (s(s.length / 2 - 1) + s(s.length / 2)) / 2
       |    def mean: Double = samples.sum / samples.length
       |    def stddev: Double =
       |      val m = mean
       |      math.sqrt(samples.map(x => (x - m) * (x - m)).sum / math.max(1, samples.length - 1))
       |    def min: Double = sorted.head
       |    def max: Double = sorted.last
       |
       |  def main(groups: List[(String, () => Benchmarks)]): Unit =
       |    val code = run(groups)
       |    // what the loops stored is read once, so it is never dead
       |    if Blackhole.touch() == 42 then println()
       |    Platform.exit(code)
       |
       |  /** The options come in $SCALINO_BENCH_ARGS, one per line: a Scala.js program's arguments are linked in. */
       |  def run(groups: List[(String, () => Benchmarks)]): Int =
       |    val args = Option(Platform.env("SCALINO_BENCH_ARGS")).filter(_.nonEmpty).map(_.split('\n')).getOrElse(Array.empty[String])
       |    var out: Option[String] = None
       |    var only: Option[String] = None
       |    var baselineFile: Option[String] = None
       |    var baselineName = "baseline"
       |    var timeNs = 1000000000L
       |    var warmupNs = Platform.defaultWarmupNs
       |    var samples = 20
       |    var threshold = 2.0
       |    var failOnRegression = false
       |    var json = false
       |    var list = false
       |    var quiet = false
       |    // Scala.js runs each benchmark in a process of its own (`--exact`), then one more that only
       |    // reports (`--report`): what V8 learned from one benchmark can't change the next one's code.
       |    var exact: Option[String] = None
       |    var report: Option[String] = None
       |    var widthArg = 0
       |    var header = true
       |    var i = 0
       |    while i < args.length do
       |      args(i) match
       |        case "--out" => i += 1; out = Some(args(i))
       |        case "--only" => i += 1; only = Some(args(i))
       |        case "--baseline" => i += 1; baselineFile = Some(args(i))
       |        case "--baseline-name" => i += 1; baselineName = args(i)
       |        case "--time-ns" => i += 1; timeNs = args(i).toLong
       |        case "--warmup-ns" => i += 1; warmupNs = args(i).toLong
       |        case "--samples" => i += 1; samples = args(i).toInt
       |        case "--threshold" => i += 1; threshold = args(i).toDouble
       |        case "--fail-on-regression" => failOnRegression = true
       |        case "--json" => json = true
       |        case "--list" => list = true
       |        case "--quiet" => quiet = true
       |        case "--exact" => i += 1; exact = Some(args(i))
       |        case "--report" => i += 1; report = Some(args(i))
       |        case "--width" => i += 1; widthArg = args(i).toInt
       |        case "--no-header" => header = false
       |        case other => System.err.println("scalino.bench: unknown argument " + other); return 2
       |      i += 1
       |
       |    val colorOn =
       |      Platform.env("NO_COLOR") == null &&
       |      ((Platform.env("CLICOLOR_FORCE") != null && Platform.env("CLICOLOR_FORCE") != "0") ||
       |       (Platform.env("TERM") != "dumb" && Platform.isTty(if json then 2 else 1)))
       |    def paint(code: String, s: String): String = if colorOn then code + s + "\u001b[0m" else s
       |    def red(s: String) = paint("\u001b[31m", s)
       |    def green(s: String) = paint("\u001b[32m", s)
       |    def gray(s: String) = paint("\u001b[90m", s)
       |    def bold(s: String) = paint("\u001b[1m", s)
       |    // the table goes to stderr with --json, so stdout is the JSON alone
       |    val table = if json then System.err else System.out
       |
       |    val matches: String => Boolean = (exact, only) match
       |      case (Some(id), _) => _ == id
       |      case (_, None) => _ => true
       |      case (_, Some(p)) if p.exists(c => c == '*' || c == '?') =>
       |        val re = java.util.regex.Pattern.compile(
       |          p.map { c => if c == '*' then ".*" else if c == '?' then "." else java.util.regex.Pattern.quote(c.toString) }.mkString)
       |        id => re.matcher(id).matches()
       |      case (_, Some(p)) => id => id.contains(p)
       |
       |    var failed = 0
       |    // one benchmark's process initializes its own group only, a report none
       |    val wanted = if report.isDefined then Nil else exact match
       |      case Some(id) => groups.filter(_._1 == id.takeWhile(_ != '/'))
       |      case None => groups
       |    val all = wanted.flatMap { (group, make) =>
       |      try make().declared.toList.map(b => (group + "/" + b.name, b))
       |      catch case e: (Exception | Error) =>
       |        failed += 1
       |        (if list then System.err else table).println(red("error: " + group + " failed to initialize: " + e))
       |        e.printStackTrace()
       |        Nil
       |    }
       |    val twice = all.groupBy(_._1).collect { case (id, bs) if bs.size > 1 => id }.toList.sorted
       |    if twice.nonEmpty then
       |      table.println(red("error: two benchmarks are called " + twice.head + ": the names must differ"))
       |      return 1
       |    val selected = all.filter(e => matches(e._1))
       |    if list then
       |      selected.foreach(e => println(e._1))
       |      return failed.min(1)
       |    if selected.isEmpty && report.isEmpty then
       |      table.println(if all.isEmpty then "no benchmarks declared" else "no benchmark matches " + only.getOrElse(""))
       |      return if all.isEmpty || only.isEmpty then failed.min(1) else 1
       |
       |    def clean(s: String) = s.map(c => if c == '\t' || c == '\n' || c == '\r' then ' ' else c)
       |    def load(file: String): List[Result] = Platform.readFile(file) match
       |      case None => Nil
       |      case Some(text) =>
       |        text.split('\n').toList.drop(1).flatMap { line =>
       |          line.split('\t') match
       |            case Array(id, iters, perOp, ss) =>
       |              try Some(new Result(id, iters.toLong, perOp.toLong, ss.split(',').map(_.toDouble)))
       |              catch case _: NumberFormatException => None
       |            case _ => None
       |        }
       |    val baseline: Map[String, Result] = baselineFile.toList.flatMap(load).map(r => r.id -> r).toMap
       |
       |    def time(ns: Double): String =
       |      def f(v: Double, unit: String) =
       |        val s = if v >= 100 then "%.1f".format(v) else if v >= 10 then "%.2f".format(v) else "%.3f".format(v)
       |        s + " " + unit
       |      if ns < 1e3 then f(ns, "ns") else if ns < 1e6 then f(ns / 1e3, "µs") else if ns < 1e9 then f(ns / 1e6, "ms") else f(ns / 1e9, "s ")
       |    def bytes(b: Long): String =
       |      if b < 10000 then b.toString + " B"
       |      else if b < 10000L * 1024 then "%.1f KiB".format(b / 1024.0)
       |      else if b < 10000L * 1024 * 1024 then "%.1f MiB".format(b / 1048576.0)
       |      else "%.1f GiB".format(b / 1073741824.0)
       |
       |    // Mann-Whitney U test on the samples: are the two runs' times drawn from different
       |    // distributions? Ranks, so a few slow outlier samples don't decide it.
       |    def significant(a: Result, b: Result): Boolean =
       |      val n1 = a.samples.length
       |      val n2 = b.samples.length
       |      val all = (a.samples.map(x => (x, 0)) ++ b.samples.map(x => (x, 1))).sortBy(_._1)
       |      val ranks = new Array[Double](all.length)
       |      var i = 0
       |      while i < all.length do
       |        var j = i
       |        while j + 1 < all.length && all(j + 1)._1 == all(i)._1 do j += 1
       |        var k = i
       |        while k <= j do
       |          ranks(k) = (i + j) / 2.0 + 1
       |          k += 1
       |        i = j + 1
       |      var r1 = 0.0
       |      i = 0
       |      while i < all.length do
       |        if all(i)._2 == 0 then r1 += ranks(i)
       |        i += 1
       |      val u = r1 - n1 * (n1 + 1) / 2.0
       |      val mean = n1 * n2 / 2.0
       |      val sd = math.sqrt(n1 * n2 * (n1 + n2 + 1) / 12.0)
       |      sd > 0 && math.abs(u - mean) / sd >= 1.96
       |
       |    case class Change(pct: Double, verdict: String)
       |    def changeOf(r: Result): Option[Change] = baseline.get(r.id).map { b =>
       |      val pct = (r.median - b.median) / b.median * 100
       |      val verdict =
       |        if math.abs(pct) < threshold || !significant(r, b) then "no change"
       |        else if pct < 0 then "faster" else "slower"
       |      Change(pct, verdict)
       |    }
       |    def pctText(c: Change) = (if c.pct >= 0 then "+" else "") + "%.1f%%".format(c.pct)
       |
       |    val width = math.max(widthArg, if selected.isEmpty then 0 else selected.map(_._1.length).max)
       |    if baselineFile.isDefined && !quiet && header && report.isEmpty then table.println(gray("compared with " + baselineName))
       |    val results = ArrayBuffer.empty[Result]
       |    report.foreach(f => results ++= load(f))
       |    for (id, b) <- selected do
       |      if colorOn then
       |        table.print(gray(id + " ..."))
       |        table.flush()
       |      try
       |        Platform.gc()
       |        // Warm-up: double the iterations until the warm-up time is spent; the last round
       |        // estimates the time of one. Wall time, so a slow `setup` counts too.
       |        var n = 1L
       |        var spent = 0L
       |        var perOp = 0.0
       |        var warming = true
       |        while warming do
       |          val w0 = System.nanoTime()
       |          b.measure(n)
       |          val w = System.nanoTime() - w0
       |          spent += w
       |          perOp = math.max(w.toDouble, 1.0) / n
       |          if spent >= warmupNs then warming = false
       |          else n = math.max(n * 2, math.min(((warmupNs - spent) / perOp).toLong, n * 16))
       |        val budget = math.max(timeNs, 1L).toDouble
       |        // a slow one gets fewer samples (3 at least) of one iteration rather than taking ages
       |        val count = if perOp * samples > budget then math.max(3, math.min(samples, (budget / perOp).toInt)) else samples
       |        val iters = math.max(1L, (budget / count / perOp).toLong)
       |        val ss = new Array[Double](count)
       |        b.allocated = 0L
       |        var s = 0
       |        while s < count do
       |          ss(s) = b.measure(iters).toDouble / iters
       |          s += 1
       |        val r = new Result(id, iters, if Platform.metrics then b.allocated / (iters * count) else -1L, ss)
       |        results += r
       |        if colorOn then table.print("\r\u001b[2K")
       |        val spread = if r.mean == 0 then 0.0 else r.stddev / r.mean * 100
       |        val change = changeOf(r) match
       |          case Some(c) =>
       |            c.verdict match
       |              case "faster" => green(pctText(c) + " faster")
       |              case "slower" => red(pctText(c) + " slower")
       |              case _ => gray(pctText(c) + " (no change)")
       |          case None => if baseline.nonEmpty then gray("new") else ""
       |        val alloc = if Platform.metrics then ("%10s/op").format(bytes(r.bytesPerOp)) else ""
       |        val rest = alloc + (if change.isEmpty then "" else "  " + change)
       |        val spreadText = ("±%.1f%%").format(spread)
       |        table.println(
       |          bold(id.padTo(width, ' ')) + "  " + ("%11s/op").format(time(r.median)) + "  " +
       |            gray(if rest.isEmpty then spreadText else spreadText.padTo(7, ' ')) + rest)
       |      catch case e: (Exception | Error) =>
       |        if colorOn then table.print("\r\u001b[2K")
       |        failed += 1
       |        table.println(bold(id.padTo(width, ' ')) + "  " + red("failed: " + e))
       |        e.printStackTrace()
       |
       |    if exact.isDefined then
       |      // a benchmark's own process: its result is in `--out`, the report process does the rest
       |      out.foreach(f => Platform.writeFile(f, (("scalino-bench 1 " + Platform.name) :: results.toList.map(r =>
       |        clean(r.id) + "\t" + r.iterations + "\t" + r.bytesPerOp + "\t" + r.samples.map(_.toString).mkString(","))).mkString("", "\n", "\n")))
       |      return failed.min(1)
       |    if report.isEmpty then out.foreach { f =>
       |      val lines = ("scalino-bench 1 " + Platform.name) :: results.toList.map(r =>
       |        clean(r.id) + "\t" + r.iterations + "\t" + r.bytesPerOp + "\t" + r.samples.map(_.toString).mkString(","))
       |      Platform.writeFile(f, lines.mkString("", "\n", "\n"))
       |    }
       |    if json then
       |      def str(s: String) =
       |        val sb = new StringBuilder("\"")
       |        s.foreach { c =>
       |          if c == '"' || c == '\\' then sb.append('\\').append(c)
       |          else if c < ' ' then sb.append("\\u%04x".format(c.toInt))
       |          else sb.append(c)
       |        }
       |        sb.append('"').toString
       |      def num(d: Double) = if d.isNaN || d.isInfinite then "null" else d.toString
       |      val items = results.toList.map { r =>
       |        val slash = r.id.indexOf('/')
       |        val cmp = changeOf(r).fold("") { c =>
       |          val b = baseline(r.id)
       |          ", \"baseline\": {\"name\": " + str(baselineName) + ", \"median_ns\": " + num(b.median) +
       |            ", \"change_pct\": " + num(c.pct) + ", \"verdict\": " + str(c.verdict) + "}"
       |        }
       |        "    {\"id\": " + str(r.id) + ", \"group\": " + str(r.id.substring(0, slash)) + ", \"name\": " + str(r.id.substring(slash + 1)) +
       |          ", \"median_ns\": " + num(r.median) + ", \"mean_ns\": " + num(r.mean) + ", \"stddev_ns\": " + num(r.stddev) +
       |          ", \"min_ns\": " + num(r.min) + ", \"max_ns\": " + num(r.max) +
       |          ", \"iterations_per_sample\": " + r.iterations + ", \"samples_ns\": [" + r.samples.map(num).mkString(", ") + "]" +
       |          ", \"bytes_per_op\": " + (if r.bytesPerOp < 0 then "null" else r.bytesPerOp.toString) + cmp + "}"
       |      }
       |      println("{\n  \"platform\": " + str(Platform.name) + ",\n  \"benchmarks\": [\n" + items.mkString(",\n") + "\n  ]\n}")
       |    val regressed = results.toList.flatMap(r => changeOf(r).filter(_.verdict == "slower").map(c => (r.id, c)))
       |    if failOnRegression && regressed.nonEmpty then
       |      table.println(red("regressed against " + baselineName + ": " + regressed.map((id, c) => id + " (" + pctText(c) + ")").mkString(", ")))
       |    if failed > 0 || failOnRegression && regressed.nonEmpty then 1 else 0
       |""".stripMargin

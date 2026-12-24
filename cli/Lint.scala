// `scalino lint` and `scalino migrate`: the Scala 3 compiler's own checks and source rewrites, run by
// scalino-dotc, so no JVM. scalafix has no Scala Native build (its rules load through the JVM's class
// loading and read SemanticDB), which leaves the compiler: `-Wall` covers what scalafix's built-in
// rules mostly catch (unused imports, privates, locals, parameters and pattern variables, discarded
// values, implausible patterns, `toString` in interpolations, unused `@nowarn`), and `-rewrite` applies
// the fixes it knows how to make.
//
// lint: compiles the main and test sources together (like `scalino test`, with the test dependencies
// on the class path) into a directory of its own, so the normal build's incremental state is never
// touched; incrementally, with the warnings of the files it doesn't compile again kept from before
// (see "incremental lint" below). The options are the project's own `//> using options`, then
// `-Wall -deprecation -feature`, then `//> using lint.options`, so a project can add checks
// (`-Wsafe-init`) or silence some (`-Wconf:msg=...:s`); `@nowarn` works as usual. Any warning makes
// the command fail, unless `--max-warnings <n>` (or `//> using lint.maxWarnings <n>`) allows that
// many or `--warn-only` any number. `setup-ide` gives the editor the same options.
//
// lint --fix: a full compile with `-rewrite`, which today removes unused imports, in a directory of
// its own; then the lint compile reports what is left. The compiler only writes the rewritten files
// when the compile has no errors.
//
// migrate: Scala 2 code, or code written for an older Scala 3, to the current version, with the
// compiler's migration rewrites. First `-source:<version>-migration -rewrite`, which applies every
// rewrite of the deprecations up to this version (`_` to `?` in types, `using` for explicit implicit
// arguments, ...); when that does not compile (Scala 2 syntax that Scala 3 rejects: procedure syntax,
// symbol literals, ...), `-source:3.0-migration -rewrite` first and then that again. `--future` goes
// on with `-source:future-migration`. A last compile with the project's own options checks the result.
//
// Scripts (`.sc`) are linted through their wrapper (`wrapScripts`) and rewrites are copied back.

import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable
import ScalinoCli.*

object Lint:

  val DefaultOptions: List[String] = List("-Wall", "-deprecation", "-feature")

  private val OptionKeys = Set("options", "option", "scalacOptions", "scalacOption")

  def isKnownDirective(key: String): Boolean =
    key.startsWith("lint.") && (OptionKeys(key.stripPrefix("lint.")) || key == "lint.maxWarnings")

  private val lintRe = """//>\s*using\s+lint\.(\w+)\b(.*)$""".r
  private val quotedRe = """"([^"]*)"""".r

  /** The values of `//> using lint.<key> ...` lines in `sources`, for any of `keys`. */
  private def directiveValues(sources: List[Path], keys: Set[String]): List[String] =
    for
      src <- sources
      raw <- readFile(src).linesIterator.toList
      line = raw.trim
      if line.startsWith("//>")
      m <- lintRe.findFirstMatchIn(line).toList
      if keys(m.group(1))
      v <- {
        val rest = m.group(2)
        val quoted = quotedRe.findAllMatchIn(rest).map(_.group(1)).toList
        if quoted.nonEmpty then quoted else rest.trim.split("""\s+""").toList.filter(_.nonEmpty)
      }
    yield v

  /** The values of `//> using lint.options ...` in `sources`. */
  def directiveOptions(sources: List[Path]): List[String] = directiveValues(sources, OptionKeys)

  private def parseMax(what: String, v: String): Int =
    v.toIntOption.filter(_ >= 0).getOrElse(die(s"$what $v: expected a number of warnings, 0 or more"))

  /** What one compile of the project needs. `sources` as given (scripts unwrapped), `compiled` what
   *  dotc gets (scripts wrapped). */
  private final case class Project(sources: List[Path], compiled: List[Path], cc: CompileClasspath, options: List[String], js: Boolean)

  /** The main and test sources with everything `scalino test` puts on their class path. */
  private def project(o: RunOpts): Project =
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val expandedIn = expandSources(o.sources)
    if expandedIn.isEmpty then die("no .scala files found")
    val directives0 = parseDirectives(expandedIn)
    val platform = resolvePlatform(directives0, o)
    val js = platform == "js"
    val expanded = forPlatform(expandedIn, platform)
    val own = if expanded.size == expandedIn.size then directives0 else parseDirectives(expanded)
    jsPlatform = js
    val (directives, moduleCp) = Modules.prepare(own, expanded, platform, o)
    val repos = (directives.repositories ++ o.cliRepositories).distinct
    val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
    val compileOnlyCp = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
    val cc =
      if js then
        val deps = (jsBaseDeps ++ directives.deps ++ o.cliDeps ++ directives.testDeps).distinct
        val cp = (moduleCp ++ List(resolveJsDeps(deps, depsCache, repos)) ++ directives.jars ++ directives.resourceDirs).filter(_.nonEmpty)
        computeJsCompileClasspath(cp.mkString(CP_SEP), compileOnlyCp)
      else
        val main = resolveDeps((directives.deps ++ o.cliDeps).distinct, depsCache, repos)
        val test = resolveDeps(directives.testDeps, depsCache, repos)
        val cp = (moduleCp ++ List(main, test) ++ directives.jars ++ directives.resourceDirs).filter(_.nonEmpty)
        computeCompileClasspath(cp.mkString(CP_SEP), compileOnlyCp)
    val options = directives.options ++ o.cliOptions ++ directives.testOptions
    Project(expanded, wrapScripts(expanded), cc, options, js)

  private def classesDir(name: String, js: Boolean): Path =
    Paths.get(".scalino-build", "_scratch", if js then s"$name-js" else name)

  /** A full compile of `p` with `options`; the compiler's output. */
  private def compile(p: Project, dir: String, options: List[String], show: Boolean, daemon: Boolean = true): String =
    compileToClasses(p.compiled, classesDir(dir, p.js), p.cc, options, incremental = false, js = p.js, daemon = daemon,
      showDiagnostics = show).output

  // ---- incremental lint -------------------------------------------------------------------------
  //
  // A warning is only reported while its file is being compiled, so an incremental lint keeps the
  // warnings of every file from the compile that last compiled it (`<classes dir>.warnings`) and
  // shows those of the files it doesn't compile this time. Which files are compiled is
  // compileToClasses's own choice, the one every incremental build makes: the files that changed, and
  // every file that mentions a name one of them declares, transitively; a different class path,
  // compiler or option set compiles everything. A file's warnings only depend on its text and on the
  // definitions it reaches, and those are reached through a chain of mentions, so a file whose
  // warnings could change is compiled again (an edit in A that leaves an import in B unused: B
  // mentions what it imports from A). This makes the cached warnings exactly as fresh as an
  // incremental build's classes. The cache is checked against the sources: a file that wasn't
  // compiled but has no entry for its current text throws both away and compiles everything.

  private val FileMark = "\u0001"

  private def abs(p: Path): String = p.toAbsolutePath.normalize.toString

  private def loadWarnings(f: Path): Option[Map[String, (String, List[String])]] =
    try
      if !Files.isRegularFile(f) then None
      else
        val entries = mutable.LinkedHashMap.empty[String, (String, List[String])]
        var current: Option[(String, String)] = None
        val lines = mutable.ListBuffer.empty[String]
        def flush(): Unit = current.foreach { (path, hash) => entries(path) = (hash, lines.toList) }
        for l <- readFile(f).split("\n", -1) do
          if l.startsWith(FileMark) then
            flush()
            lines.clear()
            val parts = l.drop(1).split("\t", -1)
            current = Some(parts(0) -> parts(1))
          else if current.isDefined && l.nonEmpty then lines += l.drop(1)
        flush()
        Some(entries.toMap)
    catch case _: java.io.IOException | _: IndexOutOfBoundsException => None

  private def saveWarnings(f: Path, entries: List[(String, String, List[String])]): Unit =
    val b = new StringBuilder
    for (path, hash, lines) <- entries do
      b ++= s"$FileMark$path\t$hash\n"
      // every line of a block gets a leading space, so an empty one survives
      lines.foreach(l => b ++= " " ++= l += '\n')
    Files.createDirectories(f.getParent)
    Files.write(f, b.toString.getBytes("UTF-8"))

  /** Compiles `p` with `options` into the lint directory, incrementally unless `full`; the warnings
   *  of every source (those of the files it compiled, the cached ones of the rest) in the compiler's
   *  output format. */
  private def lintCompile(p: Project, options: List[String], full: Boolean): String =
    val dir = classesDir("lint-classes", p.js)
    val cacheFile = dir.resolveSibling(dir.getFileName.toString + ".warnings")
    val cache = if full then None else loadWarnings(cacheFile)
    if cache.isEmpty then deleteRecursively(dir)
    val result = compileToClasses(p.compiled, dir, p.cc, options, incremental = true, js = p.js, showDiagnostics = false)
    // compiled, as their sources (a script's wrapper is compiled for it)
    val sourceOf = p.compiled.zip(p.sources).toMap
    val compiled = result.compiled.map(c => abs(sourceOf.getOrElse(c, c))).toSet
    val hashes = p.sources.map(s => abs(s) -> hashKey(readFile(s)))
    val stale = hashes.exists((path, hash) => !compiled(path) && !cache.flatMap(_.get(path)).exists(_._1 == hash))
    val known = hashes.toMap
    if stale && !full then lintCompile(p, options, full = true)
    else
      val fresh = mutable.LinkedHashMap.empty[String, List[String]]
      val other = mutable.ListBuffer.empty[String]
      for (path, lines) <- Diagnostics.blocks(result.output) do
        path.map(pa => abs(Paths.get(pa))).filter(known.contains) match
          case Some(pa) if compiled(pa) => fresh(pa) = fresh.getOrElse(pa, Nil) ++ lines
          case _ => other ++= lines
      val entries = hashes.map { (path, hash) =>
        (path, hash, if compiled(path) then fresh.getOrElse(path, Nil) else cache.fold(Nil)(_(path)._2))
      }
      saveWarnings(cacheFile, entries)
      (entries.flatMap(_._3) ++ other).mkString("\n")

  // ---- rewrites ---------------------------------------------------------------------------------

  private def snapshot(p: Project): Map[Path, String] = p.sources.map(s => s -> readFile(s)).toMap

  /** The rewrites dotc made to script wrappers, written back to the scripts. */
  private def copyBackScripts(p: Project, before: Map[Path, String], wrappersBefore: Map[Path, String]): Unit =
    val suffix = "\n}}\n"
    for (src, wrapped) <- p.sources.zip(p.compiled) if src != wrapped do
      val w0 = wrappersBefore(wrapped)
      val w1 = readFile(wrapped)
      val prefix = w0.substring(0, w0.length - before(src).length - suffix.length)
      if w1 != w0 && w1.startsWith(prefix) && w1.endsWith(suffix) then
        Files.write(src, w1.substring(prefix.length, w1.length - suffix.length).getBytes("UTF-8"))

  /** Runs `body`, a compile with `-rewrite`, and copies back what it changed in scripts. */
  private def rewriting[A](p: Project)(body: => A): A =
    val before = snapshot(p)
    val wrappers = p.compiled.filterNot(p.sources.contains).map(w => w -> readFile(w)).toMap
    try body finally copyBackScripts(p, before, wrappers)

  /** The lines of `a` and `b` that differ, as (line in a, removed) and (line in b, added). */
  private def lineDiff(a: Vector[String], b: Vector[String]): List[(Int, String, Boolean)] =
    // common prefix and suffix first: rewrites touch few lines of big files
    var start = 0
    while start < a.length && start < b.length && a(start) == b(start) do start += 1
    var endA = a.length
    var endB = b.length
    while endA > start && endB > start && a(endA - 1) == b(endB - 1) do { endA -= 1; endB -= 1 }
    val x = a.slice(start, endA)
    val y = b.slice(start, endB)
    if x.length.toLong * y.length > 4000000L then
      x.indices.map(i => (start + i + 1, x(i), true)).toList ++ y.indices.map(j => (start + j + 1, y(j), false))
    else
      // longest common subsequence of the middle
      val lcs = Array.ofDim[Int](x.length + 1, y.length + 1)
      for i <- x.indices.reverse; j <- y.indices.reverse do
        lcs(i)(j) = if x(i) == y(j) then lcs(i + 1)(j + 1) + 1 else math.max(lcs(i + 1)(j), lcs(i)(j + 1))
      val out = mutable.ListBuffer.empty[(Int, String, Boolean)]
      var i = 0
      var j = 0
      while i < x.length || j < y.length do
        if i < x.length && j < y.length && x(i) == y(j) then { i += 1; j += 1 }
        else if j == y.length || (i < x.length && lcs(i + 1)(j) >= lcs(i)(j + 1)) then { out += ((start + i + 1, x(i), true)); i += 1 }
        else { out += ((start + j + 1, y(j), false)); j += 1 }
      out.toList

  /** Prints what changed in `p`'s sources since `before`; the files that changed. */
  private def printChanges(p: Project, before: Map[Path, String], verb: String): List[Path] =
    val changed = p.sources.filter(s => readFile(s) != before(s))
    if changed.nonEmpty then
      val err = System.err
      err.println(Color.action(s"$verb ${plural(changed.size, "file")}:"))
      for s <- changed do
        val diff = lineDiff(before(s).split("\n", -1).toVector, readFile(s).split("\n", -1).toVector)
        val removed = diff.count(_._3)
        val added = diff.size - removed
        err.println(s"  ${Diagnostics.displayPath(s.toString)}  ${Color.red(s"-$removed")} ${Color.green(s"+$added")}")
        val shown = 20
        for (line, text, isRemoved) <- diff.take(shown) do
          val mark = if isRemoved then Color.red(s"- $text") else Color.green(s"+ $text")
          err.println(f"    $line%4d $mark")
        if diff.size > shown then err.println(Color.gray(s"    ... ${diff.size - shown} more lines"))
    changed

  private def plural(n: Int, what: String): String = if n == 1 then s"1 $what" else s"$n ${what}s"

  // ---- reporting --------------------------------------------------------------------------------

  private def isLintFixable(f: Diagnostics.Found): Boolean = f.message.headOption.exists(_.startsWith("unused import"))
  private def isMigratable(f: Diagnostics.Found): Boolean = f.message.exists(_.contains("can be rewritten automatically under -rewrite"))

  /** GitHub Actions turns these into annotations on the pull request. */
  private def annotate(found: List[Diagnostics.Found]): Unit =
    if Option(System.getenv("GITHUB_ACTIONS")).contains("true") then
      // real paths: the workspace can be reached through a symlink (macOS's /var is /private/var)
      def real(p: Path): Path =
        try p.toRealPath() catch case _: java.io.IOException => p.toAbsolutePath.normalize
      val root = Option(System.getenv("GITHUB_WORKSPACE")).map(w => real(Paths.get(w)))
      for f <- found do
        val abs = real(Paths.get(f.path))
        val file = root.filter(abs.startsWith).map(_.relativize(abs).toString).getOrElse(f.path)
        // `%`, CR and LF are escaped in the message, as the workflow-command syntax asks
        val msg = f.message.mkString("\n").replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        println(s"::${if f.isWarning then "warning" else "error"} file=$file,line=${f.line},col=${f.col}::$msg")

  /** Prints the diagnostics of `output` and a summary; whether there were at most `max` warnings
   *  (and no errors: a compile with errors never gets here). */
  private def report(output: String, p: Project, fixed: Boolean, max: Int): Boolean =
    Diagnostics.render(output).filterNot(_.startsWith("[patched file")).foreach(System.err.println)
    val found = Diagnostics.parse(output).filter(_.isWarning)
    annotate(found)
    if found.isEmpty then
      System.err.println(Color.action(s"No warnings") + s" in ${plural(p.sources.size, "file")}")
      true
    else
      val files = found.map(_.path).distinct.size
      val fixable = found.count(isLintFixable)
      val migratable = found.count(isMigratable)
      val hints =
        (if fixable > 0 && !fixed then List(s"$fixable can be fixed with `scalino lint --fix`") else Nil) ++
        (if migratable > 0 then List(s"$migratable with `scalino migrate`") else Nil)
      val limit =
        if max == Int.MaxValue || max == 0 then ""
        else if found.size > max then s", more than the $max allowed"
        else s", $max allowed"
      val summary = s"${plural(found.size, "warning")} in ${plural(files, "file")}$limit"
      System.err.println((if found.size > max then Color.warn(summary) else summary) +
        (if hints.isEmpty then "" else s" (${hints.mkString(", ")})"))
      found.size <= max

  // ---- commands ---------------------------------------------------------------------------------

  /** `args` minus this command's own flags, and whether each was given. */
  private def ownFlags(args: Array[String], flags: String*): (Array[String], Set[String]) =
    val (before, after) = args.span(_ != "--")
    if after.nonEmpty then die("program arguments (after `--`) are not supported here")
    (before.filterNot(flags.contains), flags.filter(before.contains).toSet)

  def handleLint(args: Array[String]): Unit =
    // `--max-warnings <n>` takes a value: taken out before the build options are parsed
    var maxFlag = Option.empty[Int]
    val withoutMax = mutable.ListBuffer.empty[String]
    var i = 0
    while i < args.length do
      args(i) match
        case "--max-warnings" if i + 1 < args.length => maxFlag = Some(parseMax("--max-warnings", args(i + 1))); i += 1
        case "--max-warnings" => die("--max-warnings: missing value")
        case a if a.startsWith("--max-warnings=") => maxFlag = Some(parseMax("--max-warnings", a.stripPrefix("--max-warnings=")))
        case a => withoutMax += a
      i += 1
    val (rest, flags) = ownFlags(withoutMax.toArray, "--fix", "--warn-only")
    if flags("--warn-only") && maxFlag.isDefined then die("--warn-only and --max-warnings: give one")
    val o = defaultToCwd(parseRunOpts(rest))
    if o.watch then die("lint: --watch is not supported")
    val ok =
      try
        val p = project(o)
        val options = p.options ++ DefaultOptions ++ directiveOptions(p.sources)
        val max =
          if flags("--warn-only") then Int.MaxValue
          else maxFlag.orElse(directiveValues(p.sources, Set("maxWarnings")).lastOption.map(parseMax("//> using lint.maxWarnings", _))).getOrElse(0)
        if flags("--fix") then
          val before = snapshot(p)
          // its own directory: -rewrite would make the incremental lint directory start over
          rewriting(p)(compile(p, "lint-fix-classes", options :+ "-rewrite", show = false))
          val changed = printChanges(p, before, "Fixed")
          if changed.isEmpty then System.err.println(Color.gray("Nothing to fix automatically"))
        report(lintCompile(p, options, full = o.noIncremental), p, flags("--fix"), max)
      catch case BuildFailed(msg) => exitBuildFailure(msg)
    sys.exit(if ok then 0 else 1)

  /** Options that would fight the migration: another `-source`, `-rewrite`, warnings as errors. */
  private def withoutMigrationConflicts(options: List[String]): List[String] =
    val out = mutable.ListBuffer.empty[String]
    var rest = options
    while rest.nonEmpty do
      rest match
        case "-source" :: _ :: tail => rest = tail
        case o :: tail if o.startsWith("-source:") || o == "-rewrite" || o == "-Werror" || o == "-Xfatal-warnings" => rest = tail
        case o :: tail => out += o; rest = tail
        case Nil => ()
    out.toList

  def handleMigrate(args: Array[String]): Unit =
    val (rest, flags) = ownFlags(args, "--future")
    val o = defaultToCwd(parseRunOpts(rest))
    if o.watch then die("migrate: --watch is not supported")
    try
      val p = project(o)
      val base = withoutMigrationConflicts(p.options)
      val current = BuildInfo.scalaVersion.split('.').take(2).mkString(".")
      val before = snapshot(p)
      // Each step is a cold compile: the warm compiler a daemon keeps is no use when -source changes.
      def step(source: String, showErrors: Boolean): Boolean =
        try
          rewriting(p)(compileToClasses(p.compiled, classesDir("migrate-classes", p.js), p.cc, base ++ List(s"-source:$source", "-rewrite"),
            incremental = false, js = p.js, daemon = false, what = s"project with -source $source", showDiagnostics = false, showErrors = showErrors))
          true
        catch case BuildFailed(_) => false
      if !step(s"$current-migration", showErrors = false) then
        // Scala 2 syntax that the current version rejects: 3.0's migration mode accepts and rewrites it
        if !step("3.0-migration", showErrors = true) then
          printChanges(p, before, "Rewrote")
          fail("these need changing by hand before `scalino migrate` can go on")
        if !step(s"$current-migration", showErrors = true) then
          printChanges(p, before, "Rewrote")
          fail(CompilationFailed)
      if flags("--future") && !step("future-migration", showErrors = true) then
        printChanges(p, before, "Rewrote")
        fail(CompilationFailed)
      val changed = printChanges(p, before, "Rewrote")
      if changed.isEmpty then System.err.println(Color.gray("Nothing to rewrite"))
      // the project as it builds: with its own options and this version's defaults
      compile(p, "migrate-classes", p.options, show = true, daemon = false)
      sys.exit(0)
    catch case BuildFailed(msg) => exitBuildFailure(msg)

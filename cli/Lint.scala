// `scalino lint` and `scalino migrate`: the Scala 3 compiler's own checks and source rewrites, run by
// scalino-dotc, so no JVM. scalafix has no Scala Native build (its rules load through the JVM's class
// loading and read SemanticDB), which leaves the compiler: `-Wall` covers what scalafix's built-in
// rules mostly catch (unused imports, privates, locals, parameters and pattern variables, discarded
// values, implausible patterns, `toString` in interpolations, unused `@nowarn`), and `-rewrite` applies
// the fixes it knows how to make.
//
// lint: compiles the main and test sources together (like `scalino test`, with the test dependencies
// on the class path) into a directory of its own, so the normal build's incremental state is never
// touched, and always in full: a warning is only reported while its file is being compiled. The
// options are `-Wall -deprecation -feature`, then the project's own `//> using options`, then
// `//> using lint.options`, so a project can add checks (`-Wsafe-init`) or silence some
// (`-Wconf:msg=...:s`); `@nowarn` works as usual. Any warning makes the command fail.
//
// lint --fix: the same compile with `-rewrite`, which today removes unused imports; then a second
// compile reports what is left. The compiler only writes the rewritten files when the compile has no
// errors.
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

  def isKnownDirective(key: String): Boolean =
    Set("lint.options", "lint.option", "lint.scalacOptions", "lint.scalacOption")(key)

  private val lintOptionsRe = """//>\s*using\s+lint\.(?:options|option|scalacOptions|scalacOption)\b(.*)$""".r
  private val quotedRe = """"([^"]*)"""".r

  /** The values of `//> using lint.options ...` in `sources`. */
  def directiveOptions(sources: List[Path]): List[String] =
    for
      src <- sources
      raw <- readFile(src).linesIterator.toList
      line = raw.trim
      if line.startsWith("//>")
      m <- lintOptionsRe.findFirstMatchIn(line).toList
      v <- {
        val rest = m.group(1)
        val quoted = quotedRe.findAllMatchIn(rest).map(_.group(1)).toList
        if quoted.nonEmpty then quoted else rest.trim.split("""\s+""").toList.filter(_.nonEmpty)
      }
    yield v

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
      showDiagnostics = show)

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

  /** Prints the diagnostics of `output` and a summary; whether there were none. */
  private def report(output: String, p: Project, fixed: Boolean): Boolean =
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
      System.err.println(Color.warn(s"${plural(found.size, "warning")} in ${plural(files, "file")}") +
        (if hints.isEmpty then "" else s" (${hints.mkString(", ")})"))
      false

  // ---- commands ---------------------------------------------------------------------------------

  /** `args` minus this command's own flags, and whether each was given. */
  private def ownFlags(args: Array[String], flags: String*): (Array[String], Set[String]) =
    val (before, after) = args.span(_ != "--")
    if after.nonEmpty then die("program arguments (after `--`) are not supported here")
    (before.filterNot(flags.contains), flags.filter(before.contains).toSet)

  def handleLint(args: Array[String]): Unit =
    val (rest, flags) = ownFlags(args, "--fix")
    val o = defaultToCwd(parseRunOpts(rest))
    if o.watch then die("lint: --watch is not supported")
    val ok =
      try
        val p = project(o)
        val options = p.options ++ DefaultOptions ++ directiveOptions(p.sources)
        if flags("--fix") then
          val before = snapshot(p)
          rewriting(p)(compile(p, "lint-classes", options :+ "-rewrite", show = false))
          val changed = printChanges(p, before, "Fixed")
          if changed.isEmpty then System.err.println(Color.gray("Nothing to fix automatically"))
        report(compile(p, "lint-classes", options, show = false), p, flags("--fix"))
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

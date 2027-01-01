// `scalino deps`: `add`, `remove`, `outdated`, `update` edit the `//> using dep` lines of the
// project in the current directory (`deps add com.lihaoyi::upickle` looks the latest stable version
// up and writes `//> using dep com.lihaoyi::upickle::4.4.3`); `tree` and `why` show the graph a
// build resolves; `lock` is ScalinoCli.handleLock.

import java.nio.file.{Files, Path, Paths}
import ScalinoCli.*

object Deps:
  /** `org::name::version` in its parts: `sep` is `:`, `::` or `:::`, `vsep` is `:` or `::`
   *  (both empty with no version). */
  final case class Coord(org: String, sep: String, name: String, vsep: String, version: String, attrs: String = ""):
    def module: String = s"$org$sep$name"
    def render: String = if version.isEmpty then module + attrs else s"$module$vsep$version$attrs"
    /** `org::name` with no version means the artifact for the platform (`org::name::version`). */
    def withVersion(v: String): Coord = copy(version = v, vsep = if vsep.nonEmpty then vsep else if sep == "::" then "::" else ":")

  // `attrs`: what follows the version from its first comma (`,classifier=tests`, `,exclude=org%name`)
  private val CoordRe = """^([^:\s,]+)(:{1,3})([^:\s,]+?)(?:(:{1,2})([^:\s,]+))?(,[^\s]*)?$""".r

  def parse(s: String): Option[Coord] = s match
    case CoordRe(org, sep, name, vsep, version, attrs) =>
      Some(Coord(org, sep, name, Option(vsep).getOrElse(""), Option(version).getOrElse(""), Option(attrs).getOrElse("")))
    case _ => None

  enum Scope(val key: String, val aliases: List[String]):
    case Main extends Scope("dep", List("dep", "deps", "dependency", "dependencies"))
    case Test extends Scope("test.dep", List("test.dep", "test.deps", "test.dependency", "test.dependencies"))
    case CompileOnly extends Scope("compileOnly.dep", List("compileOnly.dep", "compileOnly.deps", "compileOnly.dependency", "compileOnly.dependencies"))

  /** A dependency as written on line `line` (0-based) of `file`; `token` is its text there. */
  final case class Use(file: Path, line: Int, scope: Scope, coord: Coord, token: String)

  private val UsingRe = """^\s*//>\s*using\s+(\S+)\s+(.*)$""".r
  private val QuotedRe = """"([^"]*)"""".r

  /** The values of a directive line, as `parseDirectives` splits them. */
  private def values(rest: String): List[String] =
    val quoted = QuotedRe.findAllMatchIn(rest).map(_.group(1)).toList
    if quoted.nonEmpty then quoted else rest.trim.split("""\s*,\s+|\s+""").toList.filter(_.nonEmpty)

  private def sources(): List[Path] = expandSources(List(Paths.get(".")))

  private def uses(files: List[Path]): List[Use] =
    for
      file <- files
      (raw, i) <- lines(file).zipWithIndex.toList
      text = raw.stripSuffix("\r")
      (key, rest) <- text match
        case UsingRe(key, rest) => List((key, rest))
        case _ => Nil
      scope <- Scope.values.find(_.aliases.contains(key)).toList
      token <- values(rest)
      coord <- parse(token).toList
    yield Use(file, i, scope, coord, token)

  private def lines(file: Path): Vector[String] = readFile(file).split("\n", -1).toVector
  private def write(file: Path, ls: Vector[String]): Unit =
    Files.write(file, ls.mkString("\n").getBytes(java.nio.charset.StandardCharsets.UTF_8))

  private def shown(file: Path): String = Paths.get("").toAbsolutePath.relativize(file.toAbsolutePath.normalize).toString

  /** What the project builds for, and its extra repositories: they decide which artifact a
   *  `org::name` is and where it is looked up. */
  private def setUp(files: List[Path]): List[String] =
    val d = parseDirectives(files)
    ScalinoCli.jsPlatform = resolvePlatform(d, RunOpts()) == "js"
    d.repositories

  /** The latest stable version of `c`, from the repositories. */
  def latest(c: Coord, repositories: List[String]): Option[String] =
    val asked = toCoursierCoord(c.copy(attrs = "").withVersion("latest.stable").render)
    val prefix = asked.stripSuffix("latest.stable")
    val (_, out) = runCaptureAll(tool("scalino-cs") :: "resolve" :: asked :: repositories.flatMap(r => List("-r", r)))
    out.linesIterator.map(_.trim).find(_.startsWith(prefix)).map(_.substring(prefix.length).takeWhile(_ != ':')).filter(_.nonEmpty)

  private def latestOrDie(c: Coord, repositories: List[String]): String =
    Progress.status(s"Looking up ${c.module}")
    val found = try latest(c, repositories) finally Progress.clear()
    found.getOrElse {
      val artifact = toCoursierCoord(c.copy(attrs = "").withVersion("x").render).split(':').take(2).mkString(":")
      die(s"no version of ${c.module} found (looked for $artifact)")
    }

  /** Where a new directive goes: `project.scala` if there is one, the only source file if there
   *  is just one, else a new `project.scala`. */
  private def target(files: List[Path]): Path =
    val project = Paths.get("project.scala")
    if Files.exists(project) then project
    else files match
      case List(only) => only
      case _ => project

  /** After the last `//> using` line, else at the top (below a `#!` line). */
  private def insertDirective(file: Path, directive: String): Unit =
    if !Files.exists(file) then write(file, Vector(directive, ""))
    else
      val ls = lines(file)
      val last = ls.lastIndexWhere(_.trim.startsWith("//> using"))
      val at = if last >= 0 then last + 1 else if ls.headOption.exists(_.startsWith("#!")) then 1 else 0
      // a file with CRLF line ends keeps them
      val cr = if ls.exists(_.endsWith("\r")) then "\r" else ""
      val blank = if last < 0 && ls.lift(at).exists(_.trim.nonEmpty) then Vector(cr) else Vector.empty
      write(file, ls.take(at) ++ Vector(directive + cr) ++ blank ++ ls.drop(at))

  private def replaceToken(u: Use, to: String): Unit =
    val ls = lines(u.file)
    write(u.file, ls.updated(u.line, ls(u.line).replace(u.token, to)))

  private def noteLock(): Unit =
    if Files.exists(Paths.get(LockFileName)) then
      System.err.println(Color.gray(s"$LockFileName is now out of date: run `scalino deps lock`"))

  def add(args: Array[String]): Unit =
    var scope = Scope.Main
    val specs = args.toList.filter {
      case "--test" | "-t" => scope = Scope.Test; false
      case "--compile-only" => scope = Scope.CompileOnly; false
      case o if o.startsWith("-") => die(s"add: unknown option $o${Suggest.hint(o, List("--test", "--compile-only"))}")
      case _ => true
    }
    if specs.isEmpty then die("add: name a dependency, e.g. `scalino deps add com.lihaoyi::upickle`")
    val coords = specs.map(s => parse(s).getOrElse(die(s"add: '$s' is not a dependency (expected org::name, org::name::version or org:name:version)")))
    for c <- coords do
      val files = sources()
      val repositories = setUp(files)
      val wanted = if c.version.nonEmpty then c else c.withVersion(latestOrDie(c, repositories))
      uses(files).filter(_.coord.module == c.module) match
        case Nil =>
          val file = target(files)
          insertDirective(file, s"//> using ${scope.key} ${wanted.render}")
          println(s"added ${wanted.render} to ${shown(file)}")
        case present =>
          for u <- present do
            if u.coord.version == wanted.version then println(s"${u.coord.render} is already in ${shown(u.file)}")
            else
              replaceToken(u, u.coord.withVersion(wanted.version).render)
              println(s"${c.module} ${u.coord.version} -> ${wanted.version} in ${shown(u.file)}")
    noteLock()

  def remove(args: Array[String]): Unit =
    args.find(_.startsWith("-")).foreach(o => die(s"remove: unknown option $o"))
    if args.isEmpty then die("remove: name a dependency, e.g. `scalino deps remove com.lihaoyi::upickle` (or just `upickle`)")
    for spec <- args do
      val all = uses(sources())
      // `org::name`, or the name alone
      val hits = all.filter(u => parse(spec).fold(u.coord.name == spec)(_.module == u.coord.module))
      if hits.isEmpty then
        die(s"remove: no dependency '$spec' in this project${Suggest.hint(spec, all.flatMap(u => List(u.coord.module, u.coord.name)).distinct)}")
      // Line by line (a line can name the dependency twice), bottom up so that the numbers of the
      // lines still to edit stay right.
      val byLine = hits.groupBy(u => (u.file, u.line)).toList.sortBy { case ((file, line), _) => (file.toString, -line) }
      for ((file, line), gone) <- byLine do
        val ls = lines(file)
        val cr = if ls(line).endsWith("\r") then "\r" else ""
        val edited = ls(line).stripSuffix("\r") match
          case UsingRe(key, rest) =>
            // every other value of the line stays as it is written, a dependency or not
            val left = values(rest).filterNot(gone.map(_.token).contains)
            if left.isEmpty then ls.patch(line, Nil, 1)
            else
              val quote = if rest.contains('"') then "\"" else ""
              ls.updated(line, s"//> using $key ${left.map(v => s"$quote$v$quote").mkString(" ")}$cr")
          case _ => ls
        write(file, edited)
        gone.map(_.coord.render).distinct.foreach(c => println(s"removed $c from ${shown(file)}"))
    noteLock()

  /** Numbers first (`4.10.0` is after `4.9.1`); with the same numbers, a version with a qualifier
   *  (`-RC1`, `-M2`) is before the one without. */
  def isNewer(a: String, b: String): Boolean =
    def nums(v: String) = v.takeWhile(c => c.isDigit || c == '.').split('.').toList.filter(_.nonEmpty).map(s => BigInt(s))
    def qualifier(v: String) = v.dropWhile(c => c.isDigit || c == '.')
    val (na, nb) = (nums(a), nums(b))
    val byNumbers = na.zipAll(nb, BigInt(0), BigInt(0)).collectFirst { case (x, y) if x != y => x > y }
    byNumbers.getOrElse {
      val (qa, qb) = (qualifier(a), qualifier(b))
      if qa.isEmpty || qb.isEmpty then qa.isEmpty && qb.nonEmpty
      else
        // two qualifiers (`-1` and `-2`, `+0.5.12` and `+0.5.13`): their parts in order, numbers as numbers
        def parts(q: String) = q.split("[^0-9A-Za-z]+").toList.filter(_.nonEmpty)
        def cmp(x: String, y: String): Int =
          if x.forall(_.isDigit) && y.forall(_.isDigit) then BigInt(x).compare(BigInt(y)) else x.compareTo(y)
        val (pa, pb) = (parts(qa), parts(qb))
        pa.zip(pb).map(cmp).find(_ != 0).map(_ > 0).getOrElse(pa.length > pb.length)
    }

  /** Every dependency with a version and a newer stable one. */
  private def stale(files: List[Path], only: List[String]): List[(Use, String)] =
    val repositories = setUp(files)
    val fixed = uses(files).filter(u => u.coord.version.nonEmpty && !u.coord.version.startsWith("latest"))
    val asked = if only.isEmpty then fixed else
      only.foreach { s =>
        if !fixed.exists(u => parse(s).fold(u.coord.name == s)(_.module == u.coord.module)) then
          die(s"no dependency '$s' in this project${Suggest.hint(s, fixed.flatMap(u => List(u.coord.module, u.coord.name)).distinct)}")
      }
      fixed.filter(u => only.exists(s => parse(s).fold(u.coord.name == s)(_.module == u.coord.module)))
    val versions = scala.collection.mutable.Map.empty[String, Option[String]]
    try
      asked.flatMap { u =>
        val newest = versions.getOrElseUpdate(u.coord.module + u.coord.vsep, {
          Progress.status(s"Looking up ${u.coord.module}")
          latest(u.coord, repositories)
        })
        newest.filter(isNewer(_, u.coord.version)).map(v => (u, v))
      }
    finally Progress.clear()

  def outdated(args: Array[String]): Unit =
    args.find(_.startsWith("-")).foreach(o => die(s"outdated: unknown option $o"))
    val files = sources()
    val found = stale(files, args.toList)
    if found.isEmpty then println(s"every dependency is at its latest stable version")
    else
      val rows = found.map((u, v) => List(u.coord.module, u.coord.version, v, shown(u.file)))
      val header = List("dependency", "current", "latest", "in")
      val widths = (header :: rows).transpose.map(_.map(_.length).max)
      def row(cells: List[String]) = cells.zip(widths).map((c, w) => c.padTo(w, ' ')).mkString("  ").replaceAll("\\s+$", "")
      println(Color.bold(row(header), System.out))
      rows.foreach(r => println(row(r)))
      println()
      println(Color.ticks("`scalino deps update` moves them to the latest version", System.out))

  def update(args: Array[String]): Unit =
    args.find(_.startsWith("-")).foreach(o => die(s"update: unknown option $o"))
    val found = stale(sources(), args.toList)
    if found.isEmpty then println("nothing to update: every dependency is at its latest stable version")
    else
      for (u, v) <- found do
        replaceToken(u, u.coord.withVersion(v).render)
        println(s"${u.coord.module} ${u.coord.version} -> $v in ${shown(u.file)}")
      noteLock()

  // `scalino deps tree` and `scalino deps why`: the dependency graph a build resolves, from
  // coursier's own `resolve --tree` over the same coordinates, exclusions and repositories (and
  // offline mode) as `resolveDeps`. Only POMs are read, no jars are downloaded.

  /** A dependency as coursier writes it (`org:name_native0.5_3`), asked for at `requested`. */
  final case class Edge(module: String, requested: String)

  /** One resolution. `children` holds every artifact's own dependencies, `versions` what each
   *  artifact resolved to; `scopes` labels the roots (`dep`, `test.dep`, `compileOnly.dep`). */
  final case class Graph(label: String, roots: List[Edge], scopes: Map[String, String],
      versions: Map[String, String], children: Map[String, List[Edge]], origins: Map[String, String] = Map.empty):
    lazy val parents: Map[String, List[Edge]] =
      children.toList.flatMap((p, cs) => cs.map(c => c.module -> Edge(p, c.requested))).groupMap(_._1)(_._2)

  // `├─ org:name:1.0` or `│  └─ org:name:1.0 -> 1.1 (possible incompatibility)`
  private val TreeLineRe = """^([^:\s]+:[^:\s]+):(\S+?)(?: -> (\S+))?(?: \(.*\))?$""".r
  private val Ansi = "\u001b\\[[0-9;]*m"

  /** Parses `cs resolve --tree`: two columns of drawing per level. */
  def parseTree(out: String): (List[Edge], Map[String, String], Map[String, List[Edge]]) =
    val roots = List.newBuilder[Edge]
    val versions = scala.collection.mutable.Map.empty[String, String]
    val children = scala.collection.mutable.LinkedHashMap.empty[String, scala.collection.mutable.LinkedHashMap[String, String]]
    val stack = scala.collection.mutable.ArrayBuffer.empty[String]
    for raw <- out.linesIterator do
      val line = raw.replaceAll(Ansi, "")
      // scalino-cs on Linux writes the box lines as `??` (its stdout isn't UTF-8): same width
      val at = List("├─ ", "└─ ", "?? ").map(line.indexOf).filter(_ >= 0).minOption
      for i <- at do
        val depth = i / 3
        line.substring(i + 3).trim match
          case TreeLineRe(module, requested, resolved) =>
            versions(module) = Option(resolved).getOrElse(requested)
            stack.dropRightInPlace(stack.length - depth)
            if depth == 0 then roots += Edge(module, requested)
            else if stack.nonEmpty then
              children.getOrElseUpdate(stack.last, scala.collection.mutable.LinkedHashMap.empty).getOrElseUpdate(module, requested)
            stack += module
          case _ =>
            // a line we can't read: keep the levels below it out of the graph rather than misplace them
            stack.dropRightInPlace(stack.length - depth)
            stack += ""
    (roots.result().distinct, versions.toMap, children.view.mapValues(_.toList.map(Edge(_, _))).toMap)

  /** `org:name_native0.5_3:1.0` as it is written in a `//> using dep`: `org::name::1.0`. */
  def display(module: String, version: String): String =
    val (org, name) = module.span(_ != ':') match { case (o, n) => (o, n.drop(1)) }
    val crossed = List(s"_native${BuildInfo.nativeBinaryVersion}_3", "_sjs1_3").find(name.endsWith)
    crossed match
      case Some(s) => s"$org::${name.stripSuffix(s)}::$version"
      case None if name.endsWith("_3") => s"$org::${name.stripSuffix("_3")}:$version"
      case None => s"$org:$name:$version"

  /** The library behind an artifact name, without its Scala and platform suffixes. */
  private def baseName(name: String): String =
    name.replaceAll("""_(native[0-9.]+_|sjs1_)?(3|2\.13|2\.12)$""", "")

  /** The graph coursier resolves for a dependency set: `deps` exactly as the build passes it to
   *  `resolveDeps` (the set's key in the lockfile), with the same coordinates, exclusions and
   *  repositories as `csFetchClasspath`. `jsPlatform` must already say which platform. */
  def resolveTree(deps: List[String], repositories: List[String], label: String): RawTree =
    val coords = (deps.map(toCoursierCoord) ::: alwaysIncludedArtifacts).distinct
    val excludes = if jsPlatform then Nil else excludedArtifacts.flatMap(a => List("-E", a))
    val cmd = tool("scalino-cs") :: "resolve" :: "--tree" :: coords ::: excludes ::: repositories.flatMap(r => List("-r", r))
    Progress.status(s"Resolving the $label")
    val (code, out) = try resolveQuietly(cmd) finally Progress.clear()
    if code != 0 then
      // coursier's own report: what was not found where
      out.linesIterator.filterNot(l => l.startsWith("Downloading ") || l.startsWith("Failed to download ")).foreach(System.err.println)
      val hint =
        if offlineMode then s" (offline: the POMs must be in the cache, or the set in $LockFileName: run `scalino deps lock` without --offline)"
        else ""
      fail(s"could not resolve the $label$hint")
    parseTree(out)

  /** `deps`: each dependency with its scope, without what scalino adds itself; `base`: what it adds
   *  (the Scala.js libraries); `from`: the `dependsOn` module a dependency comes from. */
  private def resolveGraph(label: String, deps: List[(String, String)], base: List[String], repositories: List[String],
      js: Boolean, from: Map[String, String]): Graph =
    val saved = jsPlatform
    jsPlatform = js
    try
      val set = (base ++ deps.map(_._1)).distinct
      // the lockfile wins, as it does for the build's class path
      val (roots, versions, allChildren) =
        lockedGraph(lockKeyFor(set, repositories)).map(fromLock).getOrElse(resolveTree(set, repositories, label))
      // What scalino adds itself (the Scala.js library, compile-time annotations) stays in the
      // resolution but is not shown, like the Scala Native runtime it excludes. On Scala.js its
      // version is the linker's whatever a library asks for.
      val builtIn = base.map(d => coordModule(toCoursierCoord(d))).toSet
      val children = allChildren.view.mapValues(_.filterNot(c => builtIn(c.module))).toMap
      val own = deps.map((d, scope) => coordModule(toCoursierCoord(d)) -> scope).toMap
      val shown = roots.filter(r => own.contains(r.module))
      // what only the hidden roots bring stays out too
      val reachable = scala.collection.mutable.LinkedHashSet.empty[String]
      def visit(m: String): Unit = if reachable.add(m) then children.getOrElse(m, Nil).foreach(c => visit(c.module))
      shown.foreach(r => visit(r.module))
      val origins = from.map((d, m) => coordModule(toCoursierCoord(d)) -> m)
      Graph(label, shown, own, versions.filter((m, _) => reachable(m)), children.filter((m, _) => reachable(m)), origins)
    finally jsPlatform = saved

  type RawTree = (List[Edge], Map[String, String], Map[String, List[Edge]])

  /** A tree as `scalino deps lock` records it: roots as `module:requested`, artifacts as
   *  `module:version` -> their dependencies as `module:requested`. */
  def toLock(t: RawTree): (List[String], List[(String, List[String])]) =
    val (roots, versions, children) = t
    (roots.map(r => s"${r.module}:${r.requested}"),
      versions.toList.sorted.map((m, v) => s"$m:$v" -> children.getOrElse(m, Nil).map(c => s"${c.module}:${c.requested}")))

  private def splitCoord(c: String): Edge =
    val i = c.lastIndexOf(':')
    Edge(c.substring(0, i), c.substring(i + 1))

  def fromLock(g: (List[String], List[(String, List[String])])): RawTree =
    val (roots, artifacts) = g
    val parsed = artifacts.map((a, cs) => (splitCoord(a), cs.map(splitCoord)))
    (roots.map(splitCoord), parsed.map((a, _) => a.module -> a.requested).toMap, parsed.map((a, cs) => a.module -> cs).toMap)

  /** `cs resolve` with stdout and stderr in one: the tree, else why it failed. Coursier's
   *  progress (`Result:`, downloads) stays out of the terminal. */
  private def resolveQuietly(cmd: List[String]): (Int, String) =
    val pb = new ProcessBuilder(cmd*)
    pb.redirectErrorStream(true)
    Option(System.getenv("SCALINO_CACHE")).filter(_.nonEmpty).foreach(c => pb.environment().put("COURSIER_CACHE", c))
    if offlineMode then pb.environment().put("COURSIER_MODE", "offline")
    val proc = pb.start()
    val out = readAll(proc.getInputStream)
    (proc.waitFor(), out)

  private def coordModule(c: String): String = c.split(',').head.split(':').take(2).mkString(":")

  /** Options of `deps tree` and `deps why`, and what is left for the build options. */
  private final case class TreeOpts(depth: Int = Int.MaxValue, test: Boolean = false, json: Boolean = false,
      duplicates: Boolean = false, rest: List[String] = Nil)

  private def treeOpts(cmd: String, args: List[String]): TreeOpts =
    def go(as: List[String], o: TreeOpts): TreeOpts = as match
      case Nil => o.copy(rest = o.rest.reverse)
      case "--depth" :: n :: more if n.forall(_.isDigit) && n.nonEmpty => go(more, o.copy(depth = n.toInt))
      case "--depth" :: _ => die(s"deps $cmd: --depth takes a number of levels, e.g. --depth 1")
      case ("--test" | "-t") :: more => go(more, o.copy(test = true))
      case "--json" :: more => go(more, o.copy(json = true))
      case ("--duplicates" | "-d") :: more if cmd == "tree" => go(more, o.copy(duplicates = true))
      case "--charset" :: ("utf8" | "utf-8") :: more => charset = Utf8; go(more, o)
      case "--charset" :: "ascii" :: more => charset = Ascii; go(more, o)
      case "--charset" :: _ => die(s"deps $cmd: --charset is utf8 or ascii")
      case a :: more => go(more, o.copy(rest = a :: o.rest))
    charset = defaultCharset
    go(args, TreeOpts())

  /** The resolutions a build of the project makes: the main dependencies (`run`), the main and test
   *  ones together (`test`), the compile-only ones. */
  private def graphs(o: RunOpts, withTest: Boolean): (String, List[Graph]) =
    val opts = defaultToCwd(o)
    opts.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val all = expandSources(opts.sources)
    if all.isEmpty then die("no .scala files found")
    val (mainSources, _) = partitionSources(all)
    // the platform, the directives with the `dependsOn` modules' folded in, and which module each of
    // those dependencies comes from
    def directives(srcs: List[Path]): (String, Directives, Map[String, String]) =
      val d0 = parseDirectives(srcs)
      val platform = resolvePlatform(d0, opts)
      val filtered = forPlatform(srcs, platform)
      val own = if filtered.size == srcs.size then d0 else parseDirectives(filtered)
      val modules = Modules.resolve(own, filtered, platform)
      val from = modules.flatMap(m => m.directives.deps.filterNot(own.deps.contains).map(_ -> Modules.lspId(m).stripPrefix("js:"))).toMap
      (platform, Modules.withUpstream(own, modules), from)
    val (platform, dm, from) = directives(if mainSources.nonEmpty then mainSources else all)
    val js = platform == "js"
    val base = if js then jsBaseDeps else Nil
    // as `run` and `scalino deps lock` see them
    val mainRepos = (dm.repositories ++ opts.cliRepositories).distinct
    val main = (dm.deps ++ opts.cliDeps).distinct.map(_ -> "dep")
    val compileOnly = (dm.compileOnlyDeps ++ opts.cliCompileOnlyDeps).distinct.map(_ -> "compileOnly.dep")
    // as `test` sees them: the test sources' directives too
    val withTests =
      if !withTest then None
      else
        val (_, da, _) = directives(all)
        val testMain = (da.deps ++ opts.cliDeps).distinct
        val test = (da.testDeps ++ dm.testDeps).distinct.filterNot(testMain.contains)
        Option.when(test.nonEmpty)((testMain.map(_ -> "dep") ++ test.map(_ -> "test.dep"), (da.repositories ++ opts.cliRepositories).distinct))
    val sets = List(
      withTests.fold(("dependencies", main, base, mainRepos))((deps, repos) => ("dependencies and test dependencies", deps, base, repos)),
      // the build resolves them on their own, without the Scala.js libraries
      ("compile-only dependencies", compileOnly, Nil, mainRepos))
    val resolved = sets.filter(_._2.nonEmpty).map((label, deps, b, repos) => resolveGraph(label, deps, b, repos, js, from))
    (platform, resolved)

  private def platformLabel(p: String): String = if p == "js" then "Scala.js" else "Scala Native"

  private def versionText(e: Edge, g: Graph): String =
    val got = g.versions.getOrElse(e.module, e.requested)
    if got == e.requested then display(e.module, got)
    else display(e.module, e.requested) + Color.yellow(s" -> $got", System.out)

  /** The test dependencies are resolved with the main ones: their roots say which they are. */
  private def scopeTag(g: Graph, module: String): String =
    val scope = if g.scopes.values.toSet.size < 2 then None else g.scopes.get(module).filter(_ != "dep")
    val tags = scope.toList ++ g.origins.get(module).map(m => s"from $m")
    if tags.isEmpty then "" else Color.gray(tags.mkString(" (", ", ", ")"), System.out)

  /** The tree's drawing: Unicode box lines, or cargo's ASCII ones (`--charset ascii`). */
  private final case class Charset(branch: String, last: String, line: String)
  private val Utf8 = Charset("├── ", "└── ", "│   ")
  private val Ascii = Charset("|-- ", "`-- ", "|   ")

  /** ASCII where the terminal likely can't show the box lines: a locale that isn't UTF-8, or the
   *  Windows console outside Windows Terminal. */
  private def defaultCharset: Charset =
    def env(n: String) = Option(System.getenv(n)).filter(_.nonEmpty)
    val locale = env("LC_ALL").orElse(env("LC_CTYPE")).orElse(env("LANG"))
    val utf8Locale = locale.forall(l => l.toLowerCase.replace("-", "").contains("utf8"))
    if isWindows then if env("WT_SESSION").isDefined || env("TERM_PROGRAM").isDefined || locale.exists(_ => utf8Locale) then Utf8 else Ascii
    else if utf8Locale then Utf8
    else Ascii

  private var charset: Charset = Utf8

  /** cargo's layout: `├── `, `│   `, and `(*)` where an artifact's dependencies were shown above. */
  private def printTree(g: Graph, depth: Int): Unit =
    val expanded = scala.collection.mutable.Set.empty[String]
    def node(e: Edge, prefix: String, last: Boolean, level: Int, path: Set[String]): Unit =
      val kids = g.children.getOrElse(e.module, Nil)
      val branch = if level == 0 then "" else prefix + (if last then charset.last else charset.branch)
      val repeat = kids.nonEmpty && (expanded.contains(e.module) || path.contains(e.module))
      val tag = if level == 0 then scopeTag(g, e.module) else ""
      println(branch + versionText(e, g) + tag + (if repeat && level + 1 < depth then Color.gray(" (*)", System.out) else ""))
      if !repeat && level + 1 < depth then
        expanded += e.module
        val inner = if level == 0 then "" else prefix + (if last then "    " else charset.line)
        kids.zipWithIndex.foreach((k, i) => node(k, inner, i == kids.size - 1, level + 1, path + e.module))
    g.roots.foreach(r => node(r, "", true, 0, Set.empty))

  private def edgeJson(e: Edge, g: Graph): String =
    s"""{"module": ${jsonStr(e.module)}, "requested": ${jsonStr(e.requested)}, "version": ${jsonStr(g.versions.getOrElse(e.module, e.requested))}}"""

  private def graphJson(platform: String, gs: List[Graph]): String =
    val sets = gs.map { g =>
      val roots = g.roots.map { r =>
        val from = g.origins.get(r.module).fold("")(m => s""", "from": ${jsonStr(m)}""")
        edgeJson(r, g).stripSuffix("}") + s""", "scope": ${jsonStr(g.scopes.getOrElse(r.module, "dep"))}$from}"""
      }
      val artifacts = g.versions.toList.sorted.map { (m, v) =>
        val deps = g.children.getOrElse(m, Nil).map(edgeJson(_, g))
        s"""        {"module": ${jsonStr(m)}, "version": ${jsonStr(v)}, "dependencies": ${deps.mkString("[", ", ", "]")}}"""
      }
      s"""    {
         |      "label": ${jsonStr(g.label)},
         |      "roots": ${roots.mkString("[", ", ", "]")},
         |      "artifacts": [
         |${artifacts.mkString(",\n")}
         |      ]
         |    }""".stripMargin
    }
    s"""{
       |  "platform": ${jsonStr(if platform == "js" then "scala-js" else "scala-native")},
       |  "sets": [
       |${sets.mkString(",\n")}
       |  ]
       |}""".stripMargin

  /** Libraries the build gets more than once: at two versions in different resolutions, or for
   *  two Scala versions (`_3` and `_2.13`). */
  private def printDuplicates(gs: List[Graph]): Boolean =
    val seen =
      for g <- gs; (m, v) <- g.versions.toList
      yield (m.takeWhile(_ != ':') + ":" + baseName(m.dropWhile(_ != ':').drop(1)), m, v, g.label)
    val dups = seen.groupBy(_._1).toList.sortBy(_._1).filter((_, xs) => xs.map(x => (x._2, x._3)).distinct.size > 1)
    if dups.isEmpty then println("no library comes in twice")
    else
      for (_, xs) <- dups do
        val byArtifact = xs.groupMap(x => (x._2, x._3))(_._4).toList.sortBy(_._1)
        byArtifact.foreach { case ((m, v), labels) => println(s"${display(m, v)}  ${Color.gray(labels.distinct.mkString(", "), System.out)}") }
        println()
    dups.nonEmpty

  val Commands = List("tree", "why", "add", "remove", "outdated", "update", "lock", "audit", "sbom")

  /** `scalino deps <command>`; plain `scalino deps` is `deps tree`. Options may come before the
   *  command (`scalino --offline deps tree`). */
  def handle(args: Array[String]): Unit =
    // flags hoisted from before `deps` (`scalino --offline deps lock`), then the command
    val lead = args.takeWhile(Set("-v", "--verbose", "-q", "--quiet", "--offline", "--no-daemon", "-w", "--watch"))
    val after = args.drop(lead.length)
    val (cmd, rest) = after.headOption match
      case Some(c) if Commands.contains(c) => (c, (lead ++ after.drop(1)).toList)
      case Some(c) if !c.startsWith("-") && !Files.exists(Paths.get(c)) =>
        die(s"deps: unknown command '$c'${Suggest.hint(c, Commands)} -- run 'scalino deps --help'")
      case _ => ("tree", args.toList)
    cmd match
      case "tree" => tree(rest)
      case "why" => why(rest)
      case "add" => add(rest.toArray)
      case "remove" => remove(rest.toArray)
      case "outdated" => outdated(rest.toArray)
      case "update" => update(rest.toArray)
      case "lock" => Audit.lockCommand(rest.toArray)
      case "audit" => Audit.handle(rest.toArray)
      case "sbom" => Audit.handleSbom(rest.toArray)

  def tree(args: List[String]): Unit =
    val t = treeOpts("tree", args)
    val (platform, gs) = graphs(parseRunOpts(t.rest.toArray), t.test || t.duplicates)
    if t.json then println(graphJson(platform, gs))
    else if gs.isEmpty then println("this project has no dependencies")
    else if t.duplicates then { if printDuplicates(gs) then sys.exit(1) }
    else
      for (g, i) <- gs.zipWithIndex do
        if i > 0 then println()
        if gs.size > 1 || i == 0 then println(Color.bold(s"${g.label.capitalize} (${platformLabel(platform)}):", System.out))
        printTree(g, t.depth)

  /** `org:name`, `org::name`, `name`, with `*` globs: does it name `module` (coursier's form)? */
  private def matches(pattern: String, module: String): Boolean =
    def glob(p: String) = ("\\Q" + p.replace("*", "\\E.*\\Q") + "\\E").r
    val (org, name) = (module.takeWhile(_ != ':'), module.dropWhile(_ != ':').drop(1))
    val parts = pattern.split(":+").toList.filter(_.nonEmpty)
    def nameOk(p: String) = glob(p).matches(name) || glob(p).matches(baseName(name))
    parts match
      case List(n) => nameOk(n)
      case o :: n :: _ => glob(o).matches(org) && nameOk(n)
      case Nil => false

  def why(args: List[String]): Unit =
    val t = treeOpts("why", args)
    // `deps why <dependency> [sources] [options]`
    val at = t.rest.indexWhere(!_.startsWith("-"))
    if at < 0 then die("deps why: name a dependency, e.g. `scalino deps why cats-kernel`")
    val pattern = t.rest(at)
    val build = t.rest.patch(at, Nil, 1)
    val (platform, gs) = graphs(parseRunOpts(build.toArray), withTest = true)
    val hits = gs.map(g => g -> g.versions.keys.filter(matches(pattern, _)).toList.sorted).filter(_._2.nonEmpty)
    if hits.isEmpty then
      val names = gs.flatMap(_.versions.keys).distinct.map(m => baseName(m.dropWhile(_ != ':').drop(1)))
      die(s"no dependency of this project matches '$pattern'${Suggest.hint(pattern, names)}")
    if t.json then
      println(graphJson(platform, hits.map(_._1)))
      return
    for ((g, targets), i) <- hits.zipWithIndex do
      if i > 0 then println()
      if hits.size > 1 then println(Color.bold(s"${g.label.capitalize} (${platformLabel(platform)}):", System.out))
      for target <- targets do
        val expanded = scala.collection.mutable.Set.empty[String]
        // the target, then who depends on it, up to the project's own dependencies
        def up(module: String, asked: Option[String], prefix: String, last: Boolean, level: Int, path: Set[String]): Unit =
          val ps = g.parents.getOrElse(module, Nil).sortBy(_.module)
          val branch = if level == 0 then "" else prefix + (if last then charset.last else charset.branch)
          val v = g.versions.getOrElse(module, "")
          val wants = asked.filter(a => a != g.versions.getOrElse(target, a) && level > 0)
            .fold("")(a => Color.yellow(s" (asks for $a)", System.out))
          // one of the project's own: its scope, the module it comes from, the version its directive asks for
          val own = g.scopes.get(module).fold("") { s =>
            val asked = g.roots.find(_.module == module).map(_.requested).filter(_ != v).map(a => s"asks for $a")
            Color.gray((s :: g.origins.get(module).map(m => s"from $m").toList ++ asked).mkString(" (", ", ", ")"), System.out)
          }
          val repeat = ps.nonEmpty && (expanded.contains(module) || path.contains(module))
          println(branch + display(module, v) + wants + own + (if repeat then Color.gray(" (*)", System.out) else ""))
          if !repeat && level + 1 < t.depth then
            expanded += module
            val inner = if level == 0 then "" else prefix + (if last then "    " else charset.line)
            ps.zipWithIndex.foreach((p, j) => up(p.module, Some(p.requested).filter(_ => level == 0), inner, j == ps.size - 1, level + 1, path + module))
        up(target, None, "", true, 0, Set.empty)

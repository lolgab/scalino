// `scalino add`, `remove`, `outdated`, `update`: the `//> using dep` lines of the project in the
// current directory, edited for you. `add com.lihaoyi::upickle` looks the latest stable version up
// and writes `//> using dep com.lihaoyi::upickle::4.4.3`.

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
      System.err.println(Color.gray(s"$LockFileName is now out of date: run `scalino lock`"))

  def add(args: Array[String]): Unit =
    var scope = Scope.Main
    val specs = args.toList.filter {
      case "--test" | "-t" => scope = Scope.Test; false
      case "--compile-only" => scope = Scope.CompileOnly; false
      case o if o.startsWith("-") => die(s"add: unknown option $o${Suggest.hint(o, List("--test", "--compile-only"))}")
      case _ => true
    }
    if specs.isEmpty then die("add: name a dependency, e.g. `scalino add com.lihaoyi::upickle`")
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
    if args.isEmpty then die("remove: name a dependency, e.g. `scalino remove com.lihaoyi::upickle` (or just `upickle`)")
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
      println("`scalino update` moves them to the latest version")

  def update(args: Array[String]): Unit =
    args.find(_.startsWith("-")).foreach(o => die(s"update: unknown option $o"))
    val found = stale(sources(), args.toList)
    if found.isEmpty then println("nothing to update: every dependency is at its latest stable version")
    else
      for (u, v) <- found do
        replaceToken(u, u.coord.withVersion(v).render)
        println(s"${u.coord.module} ${u.coord.version} -> $v in ${shown(u.file)}")
      noteLock()

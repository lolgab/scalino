// `scalino deps audit`: the project's dependencies checked against the OSV vulnerability database
// (https://osv.dev), like `cargo audit` or `npm audit`; and `scalino deps sbom` / `package --sbom`:
// a CycloneDX 1.5 bill of materials of what the build ships.
//
// What goes to osv.dev is the Maven coordinates (group:artifact:version) of the dependencies, and
// nothing else. `--update-db` downloads OSV's whole Maven export instead, and `--offline` / `--db`
// check against that copy without any network.

import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import scala.jdk.CollectionConverters.*
import ScalinoCli.*

object Audit:
  private def env(name: String): Option[String] = Option(System.getenv(name)).filter(_.nonEmpty)

  /** A resolved artifact. `scope` is "dep", "test.dep" or "toolchain" (what scalino itself puts in
   *  every build: the Scala Native runtime, the Scala library). */
  final case class Component(group: String, artifact: String, version: String, scope: String, direct: Boolean,
      sha256: Option[String] = None):
    def ga: String = s"$group:$artifact"
    def gav: String = s"$group:$artifact:$version"
    def purl: String = s"pkg:maven/$group/$artifact@$version"

  // ---- which artifacts --------------------------------------------------------------------------

  private def withPlatform[A](js: Boolean)(a: => A): A =
    val saved = jsPlatform
    jsPlatform = js
    try a finally jsPlatform = saved

  /** One dependency set as the build resolves it: its `//> using dep`s, exactly as the build passes
   *  them to `resolveDeps` (so `key` is its key in scalino.lock.json), and its repositories. */
  private final class DepSet(val deps: List[String], val repositories: List[String], val scope: String, val js: Boolean):
    val key: String = withPlatform(js)(lockKeyFor(deps, repositories))
    /** The graph `scalino deps lock` recorded, else coursier's (POMs only, no jars), as `deps tree` has it. */
    lazy val graph: Deps.RawTree = withPlatform(js)(
      lockedGraph(key).map(Deps.fromLock).getOrElse(Deps.resolveTree(deps, repositories, "dependencies")))
    /** Parent -> children as `g:a:v`, the roots under "". Empty when it can't be had (an old lockfile
     *  and nothing in the cache): only the "via" lines need it. */
    lazy val edges: Map[String, List[String]] =
      try
        val (roots, versions, children) = graph
        def gav(m: String) = s"$m:${versions.getOrElse(m, "?")}"
        Map("" -> roots.map(r => gav(r.module))) ++ children.map((m, cs) => gav(m) -> cs.map(c => gav(c.module)))
      catch case BuildFailed(_) => Map.empty

  /** The sets a build of `o` resolves, as `run` and `test` do: the main dependencies (with the
   *  `dependsOn` modules' and, on Scala.js, the Scala.js library), and with `test` the main and test
   *  ones resolved together. Compile-only dependencies are not shipped and are left out. */
  private def depSets(o: RunOpts, test: Boolean): (List[DepSet], String) =
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val all = expandSources(o.sources)
    if all.isEmpty then fail("no .scala files found")
    val (mainSources, _) = partitionSources(all)
    def directives(srcs: List[Path]): (String, Directives) =
      val d0 = parseDirectives(srcs)
      val platform = resolvePlatform(d0, o)
      val filtered = forPlatform(srcs, platform)
      val own = if filtered.size == srcs.size then d0 else parseDirectives(filtered)
      (platform, Modules.withUpstream(own, Modules.resolve(own, filtered, platform)))
    val (platform, dm) = directives(if mainSources.nonEmpty then mainSources else all)
    val js = platform == "js"
    val base = if js then jsBaseDeps else Nil
    val main = (base ++ dm.deps ++ o.cliDeps).distinct
    val mainSet = Option.when(main.nonEmpty)(DepSet(main, (dm.repositories ++ o.cliRepositories).distinct, "dep", js))
    val testSet =
      if !test then None
      else
        val (_, da) = directives(all)
        val testMain = (da.deps ++ o.cliDeps).distinct
        val testOnly = (da.testDeps ++ dm.testDeps).distinct.filterNot(testMain.contains)
        Option.when(testOnly.nonEmpty)(DepSet((base ++ testMain ++ testOnly).distinct, (da.repositories ++ o.cliRepositories).distinct, "test.dep", js))
    (mainSet.toList ::: testSet.toList, platform)

  /** `g:a:v` of a coursier coordinate. */
  private def parseGav(s: String): Option[(String, String, String)] =
    s.split(',').head.split(":", 3) match
      case Array(g, a, v) if v.nonEmpty => Some((g, a, v.takeWhile(_ != ':')))
      case _ => None

  /** The artifacts of `set`: scalino.lock.json's when it has the set (so a cache filled from the
   *  lockfile is enough), else what coursier resolves. */
  private def artifactsOf(set: DepSet): List[(String, String, String, Option[String])] =
    loadLock().get(set.key) match
      case Some(arts) =>
        arts.flatMap { a =>
          a.url.flatMap(u => gavFromUrl(u, set.repositories)).map((g, n, v) => (g, n, v, a.sha256)).orElse {
            System.err.println(Color.warn(s"scalino: warning: cannot tell the Maven coordinates of ${a.path}; not checked"))
            None
          }
        }
      case None =>
        set.graph._2.toList.sorted.flatMap { (module, version) =>
          module.split(':') match
            case Array(g, a) => Some((g, a, version, None))
            case _ => None
        }

  private val CentralBases = List("https://repo1.maven.org/maven2/", "https://repo.maven.apache.org/maven2/")

  /** `g:a:v` from a jar's URL in a Maven layout (`<base>/<g as path>/<a>/<v>/<a>-<v>[-cls].jar`).
   *  The base is Maven Central or one of `repositories`; for another one, the part after `/maven2/`. */
  def gavFromUrl(url: String, repositories: List[String]): Option[(String, String, String)] =
    val bases = CentralBases ::: repositories.filter(_.contains("://")).map(r => if r.endsWith("/") then r else r + "/")
    val rel = bases.find(url.startsWith).map(b => url.substring(b.length)).orElse {
      val i = url.indexOf("/maven2/")
      Option.when(i >= 0)(url.substring(i + "/maven2/".length))
    }
    rel.flatMap { r =>
      r.split('/').toList.reverse match
        case file :: version :: artifact :: groupRev if groupRev.nonEmpty && file.startsWith(s"$artifact-$version") =>
          Some((groupRev.reverse.mkString("."), artifact, version))
        case _ => None
    }

  /** What scalino itself builds into every program, at the versions it ships. */
  private def toolchain(js: Boolean): List[Component] =
    val sv = BuildInfo.scalaVersion
    if js then
      List(
        Component("org.scala-lang", "scala3-library_sjs1_3", sv, "toolchain", false),
        Component("org.scala-lang", "scala-library", sv, "toolchain", false),
        Component("org.scala-js", "scalajs-library_2.13", BuildInfo.scalaJsVersion, "toolchain", false),
        Component("org.scala-js", "scalajs-javalib", BuildInfo.scalaJsVersion, "toolchain", false))
    else
      val bv = BuildInfo.nativeBinaryVersion
      List("nativelib", "javalib", "auxlib", "posixlib", "clib", "scala3lib", "scalalib")
        .map(l => Component("org.scala-native", s"${l}_native${bv}_3", BuildInfo.nativeVersion, "toolchain", false)) :::
      List(
        Component("org.scala-lang", "scala3-library_3", sv, "toolchain", false),
        Component("org.scala-lang", "scala-library", sv, "toolchain", false))

  /** Every artifact of the build, each once: main before test, the toolchain's last. */
  private def components(o: RunOpts, test: Boolean): (List[Component], List[DepSet], String) =
    val (sets, platform) = depSets(o, test)
    val tcAll = toolchain(platform == "js")
    val tcNames = tcAll.map(_.ga).toSet
    val seen = scala.collection.mutable.LinkedHashMap.empty[String, Component]
    for set <- sets do
      val roots = withPlatform(set.js)(set.deps.map(toCoursierCoord)).flatMap(parseGav).map((g, a, _) => s"$g:$a").toSet
      for (g, a, v, sha) <- artifactsOf(set) do
        // on Scala.js the Scala and Scala.js libraries come in as dependencies: they are scalino's
        val c =
          if tcNames(s"$g:$a") then Component(g, a, v, "toolchain", false, sha)
          else Component(g, a, v, set.scope, roots(s"$g:$a"), sha)
        if !seen.contains(c.gav) then seen(c.gav) = c
    val tc = tcAll.filterNot(c => seen.contains(c.gav))
    (seen.values.toList ::: tc, sets, platform)

  // ---- dependency paths ------------------------------------------------------------------------

  /** The shortest path from a root of `edges` to `gav` (root first), if it is there. */
  private def pathTo(edges: Map[String, List[String]], gav: String): List[String] =
    val prev = scala.collection.mutable.HashMap.empty[String, String]
    val queue = scala.collection.mutable.Queue("")
    var found = false
    while queue.nonEmpty && !found do
      val n = queue.dequeue()
      for c <- edges.getOrElse(n, Nil) if !prev.contains(c) do
        prev(c) = n
        if c == gav then found = true
        queue.enqueue(c)
    if !found then Nil
    else
      var p = List(gav)
      while prev(p.head) != "" do p = prev(p.head) :: p
      p

  // ---- OSV records ------------------------------------------------------------------------------

  final case class Vuln(id: String, aliases: List[String], summary: String, severity: String,
      affected: List[Map[String, Any]], published: String)

  private def obj(a: Any): Map[String, Any] = a match
    case m: Map[?, ?] => m.asInstanceOf[Map[String, Any]]
    case _ => Map.empty
  private def arr(a: Any): List[Any] = a match
    case l: List[?] => l
    case _ => Nil
  private def str(a: Any): String = a match
    case s: String => s
    case _ => ""

  def parseVuln(json: String): Vuln =
    val m = obj(parseJson(json))
    val dbSeverity = str(obj(m.getOrElse("database_specific", null)).getOrElse("severity", null)).toLowerCase
    val cvss = arr(m.getOrElse("severity", null)).map(obj).collectFirst {
      case s if str(s.getOrElse("type", null)) == "CVSS_V3" => str(s.getOrElse("score", null))
    }
    val severity =
      if dbSeverity.nonEmpty then (if dbSeverity == "moderate" then "medium" else dbSeverity)
      else cvss.flatMap(cvss3Score).map(bucket).getOrElse("unknown")
    Vuln(
      str(m.getOrElse("id", null)),
      arr(m.getOrElse("aliases", null)).map(str).filter(_.nonEmpty),
      str(m.getOrElse("summary", null)).trim match
        case "" => str(m.getOrElse("details", null)).linesIterator.find(_.trim.nonEmpty).getOrElse("").trim.take(120)
        case s => s,
      severity,
      arr(m.getOrElse("affected", null)).map(obj),
      str(m.getOrElse("published", null)))

  val SeverityOrder: List[String] = List("unknown", "low", "medium", "high", "critical")
  private def rank(s: String): Int = s match
    case "critical" => 4
    case "high" => 3
    case "medium" => 2
    case "low" => 1
    case _ => 2 // no severity in the advisory: counted as medium

  private def bucket(score: Double): String =
    if score >= 9.0 then "critical" else if score >= 7.0 then "high" else if score >= 4.0 then "medium" else if score > 0 then "low" else "unknown"

  /** CVSS 3.x base score of a vector (`CVSS:3.1/AV:N/AC:L/...`), per the 3.1 specification. */
  def cvss3Score(vector: String): Option[Double] =
    val m = vector.split('/').drop(1).flatMap(p => p.split(':') match
      case Array(k, v) => Some(k -> v)
      case _ => None).toMap
    def get(k: String) = m.get(k)
    for
      av <- get("AV").collect { case "N" => 0.85; case "A" => 0.62; case "L" => 0.55; case "P" => 0.2 }
      ac <- get("AC").collect { case "L" => 0.77; case "H" => 0.44 }
      s <- get("S").filter(x => x == "U" || x == "C")
      pr <- get("PR").collect {
        case "N" => 0.85
        case "L" => if s == "C" then 0.68 else 0.62
        case "H" => if s == "C" then 0.5 else 0.27
      }
      ui <- get("UI").collect { case "N" => 0.85; case "R" => 0.62 }
      cia = List("C", "I", "A").flatMap(k => get(k).collect { case "H" => 0.56; case "L" => 0.22; case "N" => 0.0 })
      if cia.length == 3
    yield
      val iss = 1 - cia.map(1 - _).product
      val impact = if s == "U" then 6.42 * iss else 7.52 * (iss - 0.029) - 3.25 * math.pow(iss - 0.02, 15)
      val exploitability = 8.22 * av * ac * pr * ui
      // Roundup as the specification defines it, in integers to avoid 4.0000001 -> 4.1
      def roundUp(x: Double): Double =
        val i = math.round(x * 100000)
        if i % 10000 == 0 then i / 100000.0 else (math.floor(i / 10000.0) + 1) / 10.0
      if impact <= 0 then 0.0
      else if s == "U" then roundUp(math.min(impact + exploitability, 10))
      else roundUp(math.min(1.08 * (impact + exploitability), 10))

  /** The fixed versions an advisory gives for package `name`. */
  def fixedIn(v: Vuln, name: String): List[String] =
    v.affected.filter(a => str(obj(a.getOrElse("package", null)).getOrElse("name", null)) == name)
      .flatMap(a => arr(a.getOrElse("ranges", null)).map(obj))
      .flatMap(r => arr(r.getOrElse("events", null)).map(obj))
      .map(e => str(e.getOrElse("fixed", null))).filter(_.nonEmpty).distinct.sortWith(compareMaven(_, _) < 0)

  // ---- Maven versions (for the offline database) ------------------------------------------------

  /** Maven's version order, as ComparableVersion has it, for the common shapes: numbers compare as
   *  numbers, `alpha < beta < milestone < rc < snapshot < release < sp < any other word`, and a
   *  missing part counts as 0 or as the release. */
  def compareMaven(a: String, b: String): Int =
    def items(v: String): List[Either[BigInt, String]] =
      val parts = scala.collection.mutable.ListBuffer.empty[Either[BigInt, String]]
      val cur = new StringBuilder
      var digits = false
      def flush(): Unit =
        if cur.nonEmpty then
          parts += (if digits then Left(BigInt(cur.toString)) else Right(cur.toString))
          cur.clear()
      val s = v.toLowerCase
      for (c, i) <- s.zipWithIndex do
        if c == '.' || c == '-' || c == '_' || c == '+' then flush()
        else
          val d = c.isDigit
          if cur.nonEmpty && d != digits then flush()
          digits = d
          cur += c
      flush()
      // `1.0.0-M1`: a single letter before a number is a qualifier's short form
      val canon = parts.toList.zipWithIndex.map {
        case (Right(w), i) =>
          val nextIsNum = parts.lift(i + 1).exists(_.isLeft)
          Right(w match
            case "a" if nextIsNum => "alpha"
            case "b" if nextIsNum => "beta"
            case "m" if nextIsNum => "milestone"
            case "cr" => "rc"
            case "ga" | "final" | "release" => ""
            case other => other)
        case (n, _) => n
      }
      // trailing zeros and empty qualifiers don't count: 1.0 == 1 == 1.0.0-final
      canon.reverse.dropWhile(i => i == Left(BigInt(0)) || i == Right("")).reverse
    def qualifierRank(w: String): (Int, String) = w match
      case "alpha" => (0, "")
      case "beta" => (1, "")
      case "milestone" => (2, "")
      case "rc" => (3, "")
      case "snapshot" => (4, "")
      case "" => (5, "")
      case "sp" => (6, "")
      case other => (7, other)
    def cmp(x: Option[Either[BigInt, String]], y: Option[Either[BigInt, String]]): Int = (x, y) match
      case (Some(Left(p)), Some(Left(q))) => p.compare(q)
      case (Some(Left(_)), Some(Right(_))) => 1
      case (Some(Right(_)), Some(Left(_))) => -1
      case (Some(Right(p)), Some(Right(q))) => Ordering[(Int, String)].compare(qualifierRank(p), qualifierRank(q))
      case (Some(Left(p)), None) => p.compare(BigInt(0))
      case (None, Some(Left(q))) => BigInt(0).compare(q)
      case (Some(Right(p)), None) => Ordering[(Int, String)].compare(qualifierRank(p), (5, ""))
      case (None, Some(Right(q))) => Ordering[(Int, String)].compare((5, ""), qualifierRank(q))
      case (None, None) => 0
    val (xs, ys) = (items(a), items(b))
    (0 until math.max(xs.length, ys.length)).iterator.map(i => cmp(xs.lift(i), ys.lift(i))).find(_ != 0).getOrElse(0)

  /** Whether `v` of package `name` is affected, from the advisory's `versions` and ECOSYSTEM ranges
   *  (OSV's own evaluation: events in version order, introduced opens, fixed or last_affected closes). */
  def affects(vuln: Vuln, name: String, version: String): Boolean =
    vuln.affected.exists { a =>
      val pkg = obj(a.getOrElse("package", null))
      str(pkg.getOrElse("name", null)) == name && str(pkg.getOrElse("ecosystem", null)) == "Maven" && (
        arr(a.getOrElse("versions", null)).map(str).contains(version) ||
          arr(a.getOrElse("ranges", null)).map(obj).filter(r => str(r.getOrElse("type", null)) != "GIT").exists { r =>
            val events = arr(r.getOrElse("events", null)).map(obj).flatMap { e =>
              e.toList.collectFirst {
                case ("introduced", s: String) => ("introduced", s)
                case ("fixed", s: String) => ("fixed", s)
                case ("last_affected", s: String) => ("last_affected", s)
              }
            }
            val sorted = events.sortWith { case ((k1, v1), (k2, v2)) =>
              val c = if v1 == "0" && v2 == "0" then 0 else if v1 == "0" then -1 else if v2 == "0" then 1 else compareMaven(v1, v2)
              if c != 0 then c < 0 else k1 == "introduced" && k2 != "introduced"
            }
            var hit = false
            for (k, ev) <- sorted do
              k match
                case "introduced" => if ev == "0" || compareMaven(version, ev) >= 0 then hit = true
                case "fixed" => if compareMaven(version, ev) >= 0 then hit = false
                case _ => if compareMaven(version, ev) > 0 then hit = false
            hit
          })
    }

  // ---- matching ---------------------------------------------------------------------------------

  private val PlatformSuffix = """^(.+)_(?:native|sjs)\d+(?:\.\d+)*_(3|2\.13|2\.12)$""".r

  /** The package names an advisory may give for `c`: its own, and for a Scala Native or Scala.js
   *  artifact the JVM one, which is what GitHub's advisories name (`http4s-core_3`, not
   *  `http4s-core_native0.5_3`): the code is the same, built for another platform. */
  def namesFor(c: Component): List[String] = c.artifact match
    case PlatformSuffix(base, scala) => List(c.ga, s"${c.group}:${base}_$scala")
    case _ => List(c.ga)

  final case class Finding(component: Component, vuln: Vuln, matchedName: String)

  private val OsvApi = env("SCALINO_OSV_API").getOrElse("https://api.osv.dev")

  private def curl: String = findOnPathOpt("curl").getOrElse(unavailable("needs curl on the PATH to reach osv.dev (or check offline: --update-db once, then --offline)"))

  /** Could not check at all: `deps audit` exits with 2 then, so that CI can tell it from
   *  "vulnerable" (1); after `deps lock` and `package` it is a note. */
  final case class Unavailable(msg: String) extends RuntimeException(msg)
  private def unavailable(msg: String): Nothing = throw Unavailable(msg)

  private def tempDir(): Path = Files.createTempDirectory("scalino-audit")

  private def deleteTree(p: Path): Unit =
    if Files.isDirectory(p) then
      val s = Files.list(p)
      try s.iterator().forEachRemaining(deleteTree(_)) finally s.close()
    Files.deleteIfExists(p)

  /** Asks osv.dev about every name of every component; only `name` + `version` pairs are sent. */
  private def queryOnline(cs: List[Component], maxTime: Int): List[Finding] =
    val queries = cs.flatMap(c => namesFor(c).map(n => (c, n)))
    val tmp = tempDir()
    try
      val ids = scala.collection.mutable.LinkedHashMap.empty[(Component, String), List[String]]
      for (chunk, k) <- queries.grouped(1000).zipWithIndex do
        val body = chunk.map((c, n) =>
          s"""{"package":{"ecosystem":"Maven","name":${jsonString(n)}},"version":${jsonString(c.version)}}""").mkString("""{"queries":[""", ",", "]}")
        val in = tmp.resolve(s"query$k.json")
        Files.write(in, body.getBytes("UTF-8"))
        val (code, out) = runCaptureStdout(List(curl, "-fsS", "--max-time", maxTime.toString, "-A", "scalino",
          "-H", "Content-Type: application/json", "--data-binary", s"@$in", s"$OsvApi/v1/querybatch"))
        if code != 0 then unavailable(s"could not reach $OsvApi (curl exited with $code)")
        val results = arr(obj(parseJson(out)).getOrElse("results", null)).map(obj)
        for ((c, n), r) <- chunk.zip(results) do
          val vs = arr(r.getOrElse("vulns", null)).map(v => str(obj(v).getOrElse("id", null))).filter(_.nonEmpty)
          if vs.nonEmpty then ids((c, n)) = vs
      val unique = ids.values.flatten.toList.distinct
      val details =
        if unique.isEmpty then Map.empty[String, Vuln]
        else
          // one curl for all of them
          val cfg = tmp.resolve("fetch.cfg")
          Files.write(cfg, unique.map(id => s"url = \"$OsvApi/v1/vulns/$id\"\noutput = \"${tmp.resolve(s"$id.json")}\"").mkString("\n").getBytes("UTF-8"))
          val (code, _) = runCaptureStdout(List(curl, "-fsS", "--max-time", maxTime.toString, "-A", "scalino", "--parallel", "-K", cfg.toString))
          if code != 0 then unavailable(s"could not fetch the advisories from $OsvApi (curl exited with $code)")
          unique.map(id => id -> parseVuln(readFile(tmp.resolve(s"$id.json")))).toMap
      ids.toList.flatMap { case ((c, n), vs) => vs.flatMap(details.get).map(v => Finding(c, v, n)) }
    finally deleteTree(tmp)

  // ---- the offline database ---------------------------------------------------------------------

  def dbRoot: Path =
    env("SCALINO_OSV_DB").map(Paths.get(_)).getOrElse(
      if isWindows then
        Paths.get(env("LOCALAPPDATA").getOrElse(Paths.get(System.getProperty("user.home"), "AppData", "Local").toString), "scalino", "osv")
      else
        env("XDG_CACHE_HOME").map(Paths.get(_)).getOrElse(Paths.get(env("HOME").getOrElse("."), ".cache")).resolve("scalino").resolve("osv")
    )

  private val ExportUrl = env("SCALINO_OSV_EXPORT").getOrElse("https://osv-vulnerabilities.storage.googleapis.com/Maven/all.zip")

  /** Downloads OSV's Maven export (~11 MB) into `dbRoot` and indexes it by package name. */
  def updateDb(): Unit =
    val root = dbRoot
    Files.createDirectories(root)
    val zip = root.resolve("all.zip.part")
    Progress.status("Downloading the OSV Maven database")
    val code = try runCaptureAll(List(curl, "-fsSL", "--max-time", "600", "-A", "scalino", "-o", zip.toString, ExportUrl))._1
      finally Progress.clear()
    if code != 0 then unavailable(s"could not download $ExportUrl (curl exited with $code)")
    Progress.status("Indexing the OSV Maven database")
    val index = new StringBuilder
    var count = 0
    try
      val zf = new java.util.zip.ZipFile(zip.toFile)
      try
        val it = zf.entries()
        while it.hasMoreElements do
          val e = it.nextElement()
          if e.getName.endsWith(".json") then
            val json = new String(readAllBytes(zf.getInputStream(e)), "UTF-8")
            val m = obj(parseJson(json))
            count += 1
            arr(m.getOrElse("affected", null)).map(obj).map(a => obj(a.getOrElse("package", null)))
              .filter(p => str(p.getOrElse("ecosystem", null)) == "Maven")
              .map(p => str(p.getOrElse("name", null))).filter(_.nonEmpty).distinct
              .foreach(n => index.append(n).append('\t').append(e.getName).append('\n'))
      finally zf.close()
    catch case scala.util.control.NonFatal(e) => unavailable(s"the downloaded database is not readable: ${e.getMessage}")
    finally Progress.clear()
    Files.write(root.resolve("index.tsv.part"), index.toString.getBytes("UTF-8"))
    Files.move(zip, root.resolve("all.zip"), StandardCopyOption.REPLACE_EXISTING)
    Files.move(root.resolve("index.tsv.part"), root.resolve("index.tsv"), StandardCopyOption.REPLACE_EXISTING)
    println(s"Downloaded $count advisories into $root")

  /** A database directory: OSV's `all.zip` plus `index.tsv` as `--update-db` writes them, or plain
   *  OSV `.json` files (one advisory each). */
  private final class Db(dir: Path):
    private val zipFile = dir.resolve("all.zip")
    private val zip = Option.when(Files.exists(zipFile) && Files.exists(dir.resolve("index.tsv")))(new java.util.zip.ZipFile(zipFile.toFile))
    private val byName: Map[String, List[String]] = zip match
      case Some(_) =>
        readFile(dir.resolve("index.tsv")).linesIterator.flatMap(l => l.split('\t') match
          case Array(n, e) => Some(n -> e)
          case _ => None).toList.groupMap(_._1)(_._2)
      case None =>
        val s = Files.list(dir)
        val files = try s.iterator().asScala.filter(_.getFileName.toString.endsWith(".json")).toList finally s.close()
        if files.isEmpty then unavailable(s"no OSV database in $dir -- run `scalino deps audit --update-db` first")
        files.flatMap { f =>
          val v = parseVuln(readFile(f))
          v.affected.map(a => str(obj(a.getOrElse("package", null)).getOrElse("name", null))).distinct.map(_ -> f.toString)
        }.groupMap(_._1)(_._2)
    private val loaded = scala.collection.mutable.HashMap.empty[String, Vuln]
    private def load(entry: String): Vuln = loaded.getOrElseUpdate(entry, zip match
      case Some(z) => parseVuln(new String(readAllBytes(z.getInputStream(z.getEntry(entry))), "UTF-8"))
      case None => parseVuln(readFile(Paths.get(entry))))
    def find(c: Component): List[Finding] =
      namesFor(c).flatMap(n => byName.getOrElse(n, Nil).map(load).filter(affects(_, n, c.version)).map(Finding(c, _, n)))
    def close(): Unit = zip.foreach(_.close())

  private def dbAge(dir: Path): Option[Long] =
    List(dir.resolve("index.tsv"), dir).find(Files.exists(_)).map(p =>
      (System.currentTimeMillis - Files.getLastModifiedTime(p).toMillis) / 86400000L)

  // ---- the command ------------------------------------------------------------------------------

  private val IgnoreRe = """^\s*//>\s*using\s+audit\.ignore\s+(.*)$""".r
  private val QuotedRe = """"([^"]*)"""".r

  /** `//> using audit.ignore "GHSA-xxxx-xxxx-xxxx: why"`: id -> reason. */
  private def ignoredInSources(o: RunOpts): Map[String, String] =
    expandSources(o.sources).flatMap { f =>
      readFile(f).linesIterator.collect { case IgnoreRe(rest) => rest }.flatMap { rest =>
        val values = QuotedRe.findAllMatchIn(rest).map(_.group(1)).toList match
          case Nil => rest.trim.split("""\s+""").toList.filter(_.nonEmpty)
          case qs => qs
        values.map { v =>
          val i = v.indexWhere(c => c == ':' || c.isWhitespace)
          if i < 0 then v -> "" else v.substring(0, i) -> v.substring(i + 1).trim
        }
      }
    }.toMap

  def jsonString(s: String): String =
    val b = new StringBuilder("\"")
    s.foreach {
      case '"' => b.append("\\\"")
      case '\\' => b.append("\\\\")
      case '\n' => b.append("\\n")
      case '\r' => b.append("\\r")
      case '\t' => b.append("\\t")
      case c if c < ' ' => b.append(f"\\u${c.toInt}%04x")
      case c => b.append(c)
    }
    b.append('"').toString

  private def scalaName(c: Component): String = c.artifact match
    case PlatformSuffix(base, "3") => s"${c.group}::$base::${c.version}"
    case _ => c.gav

  private def severityLabel(s: String): String =
    val t = s.toUpperCase.padTo(8, ' ')
    s match
      case "critical" | "high" => Color.red(t, System.out)
      case "medium" => Color.yellow(t, System.out)
      case _ => t

  /** What one check is asked for. `maxTime`: curl's limit per request, in seconds. */
  private final case class Request(o: RunOpts, test: Boolean, db: Option[Path], offline: Boolean, threshold: String,
      ignore: List[String], maxTime: Int)

  private final case class Report(platform: String, components: List[Component], offline: Boolean, all: List[Finding],
      active: List[Finding], skipped: List[Finding], failing: List[Finding], paths: Map[String, List[String]],
      ignored: Map[String, String], unusedIgnores: List[String])

  /** `started`: told how many dependencies of which platform are about to be checked. */
  private def check(r: Request, noteAge: Boolean, started: (Int, String) => Unit = (_, _) => ()): Report =
    val (cs, sets, platform) = components(r.o, r.test)
    started(cs.size, platform)
    val ignored = ignoredInSources(r.o) ++ r.ignore.map(_ -> "")
    val findings =
      if r.offline then
        val dir = r.db.getOrElse(dbRoot)
        if !Files.isDirectory(dir) then unavailable(s"no OSV database in $dir -- run `scalino deps audit --update-db` first")
        if noteAge then
          dbAge(dir).filter(_ > 7).foreach(d => System.err.println(Color.warn(s"scalino: warning: the OSV database is $d days old -- refresh it with --update-db")))
        val d = new Db(dir)
        try cs.flatMap(d.find) finally d.close()
      else queryOnline(cs, r.maxTime)
    // the same advisory through both names of one artifact is one finding
    val unique = findings.groupBy(f => (f.component.gav, f.vuln.id)).values.map(_.head).toList
      .sortBy(f => (-rank(f.vuln.severity), f.component.gav, f.vuln.id))
    def isIgnored(f: Finding) = (f.vuln.id :: f.vuln.aliases).exists(ignored.contains)
    val (skipped, active) = unique.partition(isIgnored)
    val failing = active.filter(f => rank(f.vuln.severity) >= rank(r.threshold))
    val unusedIgnores = ignored.keys.filterNot(id => unique.exists(f => (f.vuln.id :: f.vuln.aliases).contains(id))).toList.sorted
    // how each transitive finding comes in: the lockfile's graph, else coursier's
    val wanted = active.filterNot(f => f.component.direct || f.component.scope == "toolchain").map(_.component).distinct
    val edges = sets.map(s => s.scope -> s.edges).toMap
    val paths = wanted.map(c => c.gav -> edges.get(c.scope).map(pathTo(_, c.gav)).getOrElse(Nil)).toMap
    Report(platform, cs, r.offline, unique, active, skipped, failing, paths, ignored, unusedIgnores)

  private def platformName(p: String) = if p == "js" then "Scala.js" else "Scala Native"

  private def displayGav(gav: String): String = gav.split(':') match
    case Array(g, a, v) => scalaName(Component(g, a, v, "", false))
    case _ => gav

  private def how(r: Report, c: Component): String =
    if c.scope == "toolchain" then "bundled by scalino"
    else if c.direct then (if c.scope == "test.dep" then "test dependency" else "dependency")
    else r.paths.get(c.gav).filter(_.length > 1).map(p => s"via ${p.dropRight(1).map(displayGav).mkString(" -> ")}").getOrElse("transitive")

  private def fixText(f: Finding): String =
    val fixed = fixedIn(f.vuln, f.matchedName)
    if fixed.isEmpty then "no fixed version yet" else s"fixed in ${fixed.mkString(", ")}"

  private def counts(fs: List[Finding]): String =
    SeverityOrder.reverse.flatMap { s =>
      Option(fs.count(_.vuln.severity == s)).filter(_ > 0).map(n => if s == "unknown" then s"$n with no severity, counted as medium" else s"$n $s")
    }.mkString(", ")

  def handle(args: Array[String]): Unit =
    try audit(args)
    catch
      case Unavailable(msg) => exitUnavailable(msg)
      case BuildFailed(msg) => exitUnavailable(msg)

  private def exitUnavailable(msg: String): Nothing =
    Progress.clear()
    System.err.println(Color.error(s"scalino: $msg"))
    sys.exit(2)

  private def audit(args: Array[String]): Unit =
    var test = false
    var json = false
    var update = false
    var db = Option.empty[Path]
    var threshold = "low"
    var ignore = List.empty[String]
    val rest = scala.collection.mutable.ArrayBuffer.empty[String]
    var i = 0
    while i < args.length do
      args(i) match
        case "--test" | "-t" => test = true
        case "--format" if i + 1 < args.length =>
          args(i + 1) match
            case "json" => json = true
            case "text" => json = false
            case other => die(s"deps audit: unknown format '$other' (text, json)")
          i += 1
        case "--json" => json = true
        case "--update-db" => update = true
        case "--db" if i + 1 < args.length => db = Some(Paths.get(args(i + 1))); i += 1
        case "--severity" if i + 1 < args.length =>
          threshold = args(i + 1).toLowerCase match
            case "moderate" => "medium"
            case s if Set("low", "medium", "high", "critical")(s) => s
            case other => die(s"deps audit: unknown severity '$other' (low, medium, high, critical)")
          i += 1
        case "--ignore" if i + 1 < args.length => ignore = ignore ::: args(i + 1).split(',').map(_.trim).filter(_.nonEmpty).toList; i += 1
        case a => rest += a
      i += 1
    if update then
      updateDb()
      if rest.isEmpty && !test && db.isEmpty && !json && ignore.isEmpty then return
    val o = defaultToCwd(parseRunOpts(rest.toArray))
    val offline = db.nonEmpty || offlineMode
    val source = if offline then s"the offline OSV database in ${db.getOrElse(dbRoot)}" else "osv.dev (only their group:artifact:version is sent)"
    val r = check(Request(o, test, db, offline, threshold, ignore, 60), noteAge = !json, (n, platform) =>
      if !json then System.err.println(Color.gray(s"Checking $n dependencies (${platformName(platform)}) against $source")))
    def isIgnored(f: Finding) = r.skipped.contains(f)
    def reasonOf(f: Finding) = (f.vuln.id :: f.vuln.aliases).flatMap(r.ignored.get).find(_.nonEmpty).getOrElse("")
    if json then
      val vs = r.all.map { f =>
        val c = f.component
        val fields = List(
          "id" -> jsonString(f.vuln.id),
          "aliases" -> f.vuln.aliases.map(jsonString).mkString("[", ", ", "]"),
          "summary" -> jsonString(f.vuln.summary),
          "severity" -> jsonString(f.vuln.severity),
          "counted_as" -> jsonString(if f.vuln.severity == "unknown" then "medium" else f.vuln.severity),
          "dependency" -> jsonString(c.gav),
          "scope" -> jsonString(c.scope),
          "direct" -> c.direct.toString,
          "path" -> r.paths.getOrElse(c.gav, Nil).map(jsonString).mkString("[", ", ", "]"),
          "advisory_package" -> jsonString(f.matchedName),
          "fixed" -> fixedIn(f.vuln, f.matchedName).map(jsonString).mkString("[", ", ", "]"),
          "url" -> jsonString(s"https://osv.dev/vulnerability/${f.vuln.id}"),
          "ignored" -> isIgnored(f).toString,
          "ignore_reason" -> (if isIgnored(f) then jsonString(reasonOf(f)) else "null"))
        fields.map((k, v) => s"      ${jsonString(k)}: $v").mkString("    {\n", ",\n", "\n    }")
      }
      println(
        s"""{
           |  "database": ${jsonString(if r.offline then "offline" else "osv.dev")},
           |  "platform": ${jsonString(if r.platform == "js" then "scala-js" else "scala-native")},
           |  "dependencies": ${r.components.size},
           |  "severity_threshold": ${jsonString(threshold)},
           |  "failing": ${r.failing.size},
           |  "vulnerabilities": [${if vs.isEmpty then "]" else vs.mkString("\n", ",\n", "\n  ]")}
           |}""".stripMargin)
    else
      val gha = env("GITHUB_ACTIONS").contains("true")
      for (c, fs) <- r.active.groupBy(_.component).toList.sortBy((c, fs) => (fs.map(f => -rank(f.vuln.severity)).min, c.gav)) do
        println()
        println(s"${Color.bold(scalaName(c), System.out)}  ${Color.gray(s"(${how(r, c)})", System.out)}")
        for f <- fs.sortBy(f => (-rank(f.vuln.severity), f.vuln.id)) do
          val cve = f.vuln.aliases.filter(_.startsWith("CVE-"))
          println(s"  ${severityLabel(f.vuln.severity)} ${f.vuln.id}${if cve.isEmpty then "" else cve.mkString(" (", ", ", ")")}  ${f.vuln.summary}")
          val unrated = if f.vuln.severity == "unknown" then " (no severity given: counted as medium)" else ""
          println(s"           ${fixText(f)} -- https://osv.dev/vulnerability/${f.vuln.id}$unrated")
          if gha then
            val level = if rank(f.vuln.severity) >= rank(threshold) then "error" else "warning"
            println(s"::$level title=${f.vuln.id} (${f.vuln.severity})::${c.gav}: ${f.vuln.summary.replace("\n", " ")} (${fixText(f)})")
      if r.skipped.nonEmpty then
        println()
        for f <- r.skipped do
          val why = reasonOf(f)
          println(Color.gray(s"ignored ${f.vuln.id} in ${scalaName(f.component)}${if why.isEmpty then "" else s": $why"}", System.out))
      for id <- r.unusedIgnores do
        System.err.println(Color.warn(s"scalino: warning: $id is ignored but no dependency has it any more"))
      println()
      val what = s"${r.components.size} dependencies"
      if r.active.isEmpty then println(s"No known vulnerabilities in $what${if r.skipped.isEmpty then "" else s" (${r.skipped.size} ignored)"}")
      else
        val below = if r.failing.size < r.active.size then s"; ${r.active.size - r.failing.size} below --severity $threshold" else ""
        println(s"${r.active.size} ${if r.active.size == 1 then "vulnerability" else "vulnerabilities"} in ${r.active.map(_.component).distinct.size} of $what (${counts(r.active)})$below")
    if r.failing.nonEmpty then sys.exit(1)

  // ---- the warning after `deps lock` and `package` ----------------------------------------------

  /** Whether `deps lock` and `package` check: not with `--no-audit`, `SCALINO_AUDIT=0` or
   *  `//> using audit.warn false`, and not on CI (`$CI` set: `deps audit` is the check there)
   *  unless `SCALINO_AUDIT=1`. */
  private def warnEnabled(o: RunOpts, flag: Boolean): Boolean =
    if flag then false
    else env("SCALINO_AUDIT") match
      case Some("0") | Some("false") => false
      case setting =>
        val directive = expandSources(defaultToCwd(o).sources.filter(Files.exists(_))).exists(f =>
          readFile(f).linesIterator.exists(l => WarnOffRe.matches(l.trim)))
        !directive && (setting.isDefined || env("CI").isEmpty)

  private val WarnOffRe = """//>\s*using\s+audit\.warn\s+"?false"?""".r

  /** The audit as a warning: never fails, and a check that can't be made is one line. The local
   *  database when there is one, else osv.dev with a short timeout; offline without a database,
   *  nothing is checked. */
  def warnAfter(o: RunOpts, flag: Boolean): Unit =
    try
      if warnEnabled(o, flag) then
        val hasDb = Files.exists(dbRoot.resolve("index.tsv")) || {
          // a directory of OSV .json files (a mirror) counts too
          Files.isDirectory(dbRoot) && { val s = Files.list(dbRoot); try s.iterator.asScala.exists(_.toString.endsWith(".json")) finally s.close() }
        }
        if offlineMode && !hasDb then
          System.err.println(Color.gray("Not checked for known vulnerabilities (offline, and no database: `scalino deps audit --update-db`)"))
        else
          val r = check(Request(defaultToCwd(o), false, None, hasDb, "low", Nil, 5), noteAge = false)
          if r.active.nonEmpty then
            System.err.println(Color.warn(
              s"scalino: warning: ${r.active.size} known ${if r.active.size == 1 then "vulnerability" else "vulnerabilities"} in the dependencies (${counts(r.active)})"))
            for (c, fs) <- r.active.groupBy(_.component).toList.sortBy((c, fs) => (fs.map(f => -rank(f.vuln.severity)).min, c.gav)).take(5) do
              val worst = fs.maxBy(f => rank(f.vuln.severity))
              val fixed = fs.flatMap(f => fixedIn(f.vuln, f.matchedName)).distinct.sortWith(compareMaven(_, _) < 0)
              val sev = if worst.vuln.severity == "unknown" then "no severity" else worst.vuln.severity
              System.err.println(s"  ${scalaName(c)}: ${worst.vuln.id} ($sev)" +
                (if fs.size > 1 then s" and ${fs.size - 1} more" else "") + (if fixed.isEmpty then "" else s", fixed in ${fixed.head}"))
            System.err.println(Color.gray("  `scalino deps audit` for the details, `--no-audit` or `//> using audit.warn false` to not check here"))
    catch
      case Unavailable(msg) => System.err.println(Color.gray(s"Not checked for known vulnerabilities: $msg"))
      case BuildFailed(msg) => System.err.println(Color.gray(s"Not checked for known vulnerabilities: $msg"))
      case scala.util.control.NonFatal(e) => System.err.println(Color.gray(s"Not checked for known vulnerabilities: ${e.getMessage}"))
    finally Progress.clear()

  /** `scalino deps lock [--no-audit] ...`: the lockfile, then the warning. */
  def lockCommand(args: Array[String]): Unit =
    val flag = args.contains("--no-audit")
    val rest = args.filterNot(_ == "--no-audit")
    handleLock(rest)
    warnAfter(parseRunOpts(rest), flag)

  /** `scalino package [--sbom] [--no-audit] ...`: the package, then `<out>.cdx.json` next to it,
   *  then the warning. */
  def packageCommand(args: Array[String]): Unit =
    val withSbom = args.contains("--sbom")
    val flag = args.contains("--no-audit")
    val rest = args.filterNot(a => a == "--sbom" || a == "--no-audit")
    val o = parseRunOpts(rest)
    if withSbom && o.watch then die("package: --sbom does not work with -w")
    handleRunOrCompile("package", rest, () =>
      if withSbom then
        val target = o.out.getOrElse(die("package --sbom needs -o <out>"))
        // -o is a directory with --format or several main classes: the bill of materials goes in it
        val file = if Files.isDirectory(Paths.get(target)) then Paths.get(target, "bom.cdx.json") else Paths.get(s"$target.cdx.json")
        // what the build put in the binary: the main dependencies, not the test ones
        val bom = try sbom(defaultToCwd(o), test = false) catch case BuildFailed(msg) => die(msg)
        Files.write(file, bom.getBytes("UTF-8"))
        println(s"Wrote ${file.toAbsolutePath.normalize}")
      warnAfter(o, flag))

  // ---- SBOM -------------------------------------------------------------------------------------

  /** `scalino deps sbom [-o file] [--test]`. */
  def handleSbom(args: Array[String]): Unit =
    var test = false
    var out = Option.empty[String]
    val rest = scala.collection.mutable.ArrayBuffer.empty[String]
    var i = 0
    while i < args.length do
      args(i) match
        case "--test" | "-t" => test = true
        case "-o" | "--output" if i + 1 < args.length => out = Some(args(i + 1)); i += 1
        case a => rest += a
      i += 1
    val o = defaultToCwd(parseRunOpts(rest.toArray))
    val bom = sbom(o, test)
    out match
      case Some(f) =>
        Files.write(Paths.get(f), bom.getBytes("UTF-8"))
        System.err.println(Color.action(s"Wrote $f"))
      case None => print(bom)

  private def isoNow(): String =
    val ms = System.currentTimeMillis
    val days = math.floorDiv(ms, 86400000L)
    val secs = math.floorMod(ms, 86400000L) / 1000
    // civil-from-days (Howard Hinnant)
    val z = days + 719468
    val era = math.floorDiv(z, 146097L)
    val doe = z - era * 146097
    val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
    val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
    val mp = (5 * doy + 2) / 153
    val d = doy - (153 * mp + 2) / 5 + 1
    val m = if mp < 10 then mp + 3 else mp - 9
    val y = yoe + era * 400 + (if m <= 2 then 1 else 0)
    f"$y%04d-$m%02d-$d%02dT${secs / 3600}%02d:${secs / 60 % 60}%02d:${secs % 60}%02dZ"

  private def uuid(): String =
    try java.util.UUID.randomUUID().toString
    catch case scala.util.control.NonFatal(_) =>
      val r = new java.util.Random()
      val h = (0 until 32).map(_ => Integer.toHexString(r.nextInt(16))).mkString
      s"${h.take(8)}-${h.slice(8, 12)}-4${h.slice(13, 16)}-a${h.slice(17, 20)}-${h.slice(20, 32)}"

  /** The jar of `c` on this machine, if the coursier cache has it. */
  private def cachedJar(c: Component, repositories: List[String]): Option[Path] =
    val rel = s"${c.group.replace('.', '/')}/${c.artifact}/${c.version}/${c.artifact}-${c.version}.jar"
    (CentralBases ::: repositories.filter(_.startsWith("http")).map(r => if r.endsWith("/") then r else r + "/"))
      .map(b => coursierCacheRoot.resolve(b.replaceFirst("://", "/")).resolve(rel)).find(Files.exists(_))

  private def toolchainJar(c: Component): Option[Path] =
    val lib = Paths.get(s"$dist/lib")
    val names = List(s"${c.artifact}.jar", s"${c.artifact}-${c.version}.jar")
    names.map(lib.resolve).find(Files.exists(_))

  def sbom(o: RunOpts, test: Boolean): String =
    val (cs, sets, platform) = components(o, test)
    val repos = sets.flatMap(_.repositories).distinct
    val edges = sets.map(_.edges).foldLeft(Map.empty[String, List[String]]) { (acc, t) =>
      t.foldLeft(acc) { case (m, (k, v)) => m.updated(k, (m.getOrElse(k, Nil) ++ v).distinct) }
    }
    val byGav = cs.map(c => c.gav -> c).toMap
    val name = Paths.get("").toAbsolutePath.getFileName.toString
    def component(c: Component): String =
      val hash = c.sha256.orElse {
        val jar = if c.scope == "toolchain" then toolchainJar(c) else cachedJar(c, repos)
        jar.map(p => sha256Hex(Files.readAllBytes(p)))
      }
      val fields = List(
        Some("type" -> jsonString("library")),
        Some("bom-ref" -> jsonString(c.purl)),
        Some("group" -> jsonString(c.group)),
        Some("name" -> jsonString(c.artifact)),
        Some("version" -> jsonString(c.version)),
        Some("scope" -> jsonString(if c.scope == "test.dep" then "optional" else "required")),
        hash.map(h => "hashes" -> s"""[{"alg": "SHA-256", "content": ${jsonString(h)}}]"""),
        Some("purl" -> jsonString(c.purl)),
        Option.when(c.scope == "toolchain")("description" -> jsonString(s"shipped by scalino ${BuildInfo.scalinoVersion}" +
          (if c.group == "org.scala-native" then ", with scalino's patches" else "")))
      ).flatten
      fields.map((k, v) => s"      ${jsonString(k)}: $v").mkString("    {\n", ",\n", "\n    }")
    val rootRefs = (edges.getOrElse("", Nil).flatMap(byGav.get).map(_.purl) ::: cs.filter(_.scope == "toolchain").map(_.purl)).distinct
    val deps =
      s"""    {"ref": "project", "dependsOn": [${rootRefs.map(jsonString).mkString(", ")}]}""" ::
        cs.map { c =>
          val children = edges.getOrElse(c.gav, Nil).flatMap(byGav.get).map(_.purl).distinct
          s"""    {"ref": ${jsonString(c.purl)}, "dependsOn": [${children.map(jsonString).mkString(", ")}]}"""
        }
    s"""{
       |  "bomFormat": "CycloneDX",
       |  "specVersion": "1.5",
       |  "serialNumber": "urn:uuid:${uuid()}",
       |  "version": 1,
       |  "metadata": {
       |    "timestamp": "${isoNow()}",
       |    "tools": {"components": [{"type": "application", "name": "scalino", "version": ${jsonString(BuildInfo.scalinoVersion)}}]},
       |    "component": {"type": "application", "bom-ref": "project", "name": ${jsonString(name)},
       |      "properties": [{"name": "scalino:platform", "value": ${jsonString(if platform == "js" then "scala-js" else "scala-native")}}]}
       |  },
       |  "components": [
       |${cs.map(component).mkString(",\n")}
       |  ],
       |  "dependencies": [
       |${deps.mkString(",\n")}
       |  ]
       |}
       |""".stripMargin

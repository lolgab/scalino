// `scalino fmt`: scalafmt, with no JVM. scalafmt publishes itself for Scala Native
// (org.scalameta:scalafmt-cli_native0.5_2.13, from 3.8.4 on), so scalino links the version that
// `.scalafmt.conf` names into a binary, once per version, and runs it with the arguments it got.
// A native scalafmt formats only with its own version, hence one binary for each.

import java.lang.{ProcessBuilder => JProcessBuilder}
import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import scala.jdk.CollectionConverters.*
import ScalinoCli.*

object Fmt:
  private val Org = "org.scalameta"
  private val Name = "scalafmt-cli_native0.5_2.13"
  private val MainClass = "org.scalafmt.cli.Cli"

  private def env(name: String): Option[String] = Option(System.getenv(name)).filter(_.nonEmpty)

  /** Where the linked binaries are kept, a directory for each scalafmt version. */
  def cacheRoot: Path =
    env("SCALINO_TOOLS_DIR").map(Paths.get(_)).getOrElse(
      if isWindows then
        Paths.get(env("LOCALAPPDATA").getOrElse(Paths.get(System.getProperty("user.home"), "AppData", "Local").toString), "scalino", "tools")
      else
        env("XDG_CACHE_HOME").map(Paths.get(_)).getOrElse(Paths.get(env("HOME").getOrElse("."), ".cache")).resolve("scalino").resolve("tools")
    )

  private val VersionRe = """(?m)^\s*"?version"?\s*[=:]\s*"?([^"\s,#]+)"?""".r

  // The version names a directory of the cache and a Maven artifact: nothing but a version gets there.
  private val SafeVersionRe = """[0-9][0-9A-Za-z.+_-]*""".r

  /** The `version` setting of a scalafmt configuration. */
  def versionIn(conf: String): Option[String] =
    VersionRe.findFirstMatchIn(conf.replace(',', '\n')).map(_.group(1)).map { v =>
      if !SafeVersionRe.matches(v) || v.contains("..") then die(s"fmt: version = $v in the scalafmt configuration is not a scalafmt version (expected one like 3.11.5)")
      v
    }

  /** `.scalafmt.conf` where scalafmt looks for it: here, else at the root of the git repository. */
  private def findConf(): Option[Path] =
    val here = Paths.get("").toAbsolutePath
    def at(dir: Path) = Some(dir.resolve(".scalafmt.conf")).filter(Files.isRegularFile(_))
    at(here).orElse {
      Iterator.iterate(here)(_.getParent).takeWhile(_ != null).find(d => Files.exists(d.resolve(".git"))).flatMap(at)
    }

  private def binary(version: String): Path =
    cacheRoot.resolve(s"scalafmt-$version").resolve(if isWindows then "scalafmt.exe" else "scalafmt")

  /** The newest scalafmt already linked on this machine. */
  private def newestBuilt(): Option[String] =
    val root = cacheRoot
    if !Files.isDirectory(root) then None
    else
      val stream = Files.list(root)
      val versions =
        try stream.iterator().asScala.map(_.getFileName.toString).filter(_.startsWith("scalafmt-")).map(_.stripPrefix("scalafmt-")).toList
        finally stream.close()
      versions.filter(v => Files.isExecutable(binary(v))).sortWith(Deps.isNewer).headOption

  private def latest(): String =
    Progress.status("Looking up scalafmt")
    val found = try Deps.latest(Deps.Coord(Org, ":", Name, ":", ""), Nil) finally Progress.clear()
    found.getOrElse(die("fmt: could not look up the latest scalafmt -- name one in .scalafmt.conf (version = \"3.11.5\")"))

  /** Links scalafmt `version` from its Scala Native artifacts, as `scalino package` links any program.
   *  In a directory of its own, so that two first uses at the same time each build theirs; the
   *  binary is moved into place when it is whole. */
  private def build(version: String, bin: Path): Unit =
    val root = cacheRoot
    Files.createDirectories(root)
    clearAbandonedBuilds(root)
    val work = Files.createTempDirectory(root, BuildPrefix)
    try
      Files.write(work.resolve("project.scala"), s"//> using dep $Org:$Name:$version\n//> using mainClass $MainClass\n".getBytes("UTF-8"))
      val cmd = List(tool("scalino"), "package", ".", "-o", "scalafmt")
      val label = s"Building scalafmt $version (once, about a minute)"
      Progress.begin(label, label)
      val pb = new JProcessBuilder(cmd.asJava)
      pb.directory(work.toFile)
      pb.redirectErrorStream(true)
      val proc = pb.start()
      val log = readAll(proc.getInputStream)
      val code = proc.waitFor()
      Progress.clear()
      val built = List("scalafmt.exe", "scalafmt").map(work.resolve).find(Files.isRegularFile(_))
      if code != 0 || built.isEmpty then
        // coursier's per-file log is not what went wrong
        System.err.println(log.linesIterator.filterNot(l => l.startsWith("Downloading ") || l.startsWith("Downloaded ") || l.startsWith("Failed to download ")).mkString("\n").trim)
        val hint =
          if log.contains("Resolution error") || log.contains("not found:") then
            s" -- scalafmt has a Scala Native build from 3.8.4 on; $version comes from the `version` in .scalafmt.conf"
          else ""
        // `die` ends the process: the `finally` below is not run
        deleteRecursively(work)
        die(s"fmt: could not build scalafmt $version$hint")
      Files.createDirectories(bin.getParent)
      Files.move(built.get, bin, StandardCopyOption.REPLACE_EXISTING)
    finally deleteRecursively(work)

  private val BuildPrefix = "building-"

  /** What a build that was interrupted left behind (they are hundreds of MB), a day later. */
  private def clearAbandonedBuilds(root: Path): Unit =
    val stream = Files.list(root)
    val old =
      try stream.iterator().asScala.filter { p =>
        p.getFileName.toString.startsWith(BuildPrefix) && Files.isDirectory(p) &&
          System.currentTimeMillis() - Files.getLastModifiedTime(p).toMillis > 24L * 60 * 60 * 1000
      }.toList
      finally stream.close()
    old.foreach(deleteRecursively)

  private def valueOf(args: List[String], names: Set[String]): Option[String] =
    args.sliding(2).collectFirst { case List(n, v) if names(n) => v }
      .orElse(args.collectFirst { case a if names.exists(n => a.startsWith(n + "=")) => a.substring(a.indexOf('=') + 1) })

  def handle(args: Array[String]): Unit =
    val passed = args.toList
    val confStr = valueOf(passed, Set("--config-str"))
    val conf = valueOf(passed, Set("-c", "--config")).map(Paths.get(_)).orElse(if confStr.isEmpty then findConf() else None)
    val asked = confStr.flatMap(versionIn).orElse(conf.filter(Files.isRegularFile(_)).flatMap(p => versionIn(readFile(p))))
    val version = asked.orElse(newestBuilt()).getOrElse(latest())
    val bin = binary(version)
    if !Files.isExecutable(bin) then build(version, bin)
    // No configuration anywhere: scalafmt refuses to format without one. This is Scala 3 with the
    // defaults, kept next to the binary and not in the project.
    val defaults =
      if conf.nonEmpty || confStr.nonEmpty then Nil
      else
        val file = bin.resolveSibling("scalafmt.conf")
        val text = s"version = \"$version\"\nrunner.dialect = scala3\n"
        if !Files.isRegularFile(file) || readFile(file) != text then Files.write(file, text.getBytes("UTF-8"))
        List("--config", file.toString)
    // the generated sources under .scalino-build are not the project's
    sys.exit(runInherited(bin.toString :: defaults ::: List("--exclude", ".scalino-build") ::: passed))

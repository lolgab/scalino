// `scalino doctor`: what scalino is installed, what it needs from the machine and whether it is
// there, and where its downloads are. The first thing to paste into a bug report.

import java.nio.file.{Files, Path, Paths}
import ScalinoCli.*

object Doctor:
  private var problems = 0

  private def ok(what: String, detail: String): Unit = println(s"  ${Color.green("ok", System.out)}  $what: $detail")
  private def note(what: String, detail: String): Unit = println(s"  ${Color.gray("--", System.out)}  $what: $detail")
  private def bad(what: String, detail: String): Unit =
    problems += 1
    println(s"  ${Color.red("!!", System.out)}  $what: $detail")

  private def firstLine(cmd: List[String]): Option[String] =
    try
      val (exit, out) = runCaptureAll(cmd)
      Option.when(exit == 0)(out.linesIterator.map(_.trim).find(_.nonEmpty)).flatten
    catch case _: java.io.IOException => None

  /** Bytes under `p`, not following symlinks. */
  private def size(p: Path): Long =
    import java.nio.file.LinkOption.NOFOLLOW_LINKS
    if !Files.exists(p, NOFOLLOW_LINKS) then 0L
    else if Files.isSymbolicLink(p) then 0L
    else if Files.isDirectory(p, NOFOLLOW_LINKS) then Option(p.toFile.listFiles()).fold(0L)(_.iterator.map(f => size(f.toPath)).sum)
    else try Files.size(p) catch case _: java.io.IOException => 0L

  private def human(bytes: Long): String =
    if bytes >= (1L << 30) then f"${bytes.toDouble / (1L << 30)}%.1f GB"
    else if bytes >= (1L << 20) then s"${bytes >> 20} MB"
    else s"${bytes >> 10} KB"

  private def dirLine(what: String, p: Path): Unit =
    if Files.isDirectory(p) then note(what, s"$p (${human(size(p))})") else note(what, s"$p (not there yet)")

  def handle(args: Array[String]): Unit =
    args.headOption.foreach(a => die(s"doctor: unexpected argument '$a'"))
    println(Color.bold("scalino", System.out))
    ok("version", s"${BuildInfo.scalinoVersion} (Scala ${BuildInfo.scalaVersion}, Scala Native ${BuildInfo.nativeVersion}, Scala.js ${BuildInfo.scalaJsVersion})")
    ok("installed in", dist)
    note("installed by", Upgrade.installedBy)
    Upgrade.latestRelease() match
      case Some(v) if Upgrade.isNewerRelease(v) => note("latest release", s"$v is newer")
      case Some(v) => ok("latest release", v)
      case None => note("latest release", "unknown (no network, or no curl)")

    println()
    println(Color.bold("toolchain", System.out))
    val tools = List("scalino-dotc", "scalino-linkdriver", "scalino-cs", "scalino-jslink", "scalino-lsp")
    val missing = tools.filterNot(t => Files.isExecutable(Paths.get(tool(t))))
    if missing.isEmpty then ok("tools", tools.mkString(", "))
    else bad("tools", s"missing from $dist: ${missing.mkString(", ")} -- reinstall scalino")
    for name <- List("clang", "clang++") do
      findOnPathOpt(name) match
        case Some(p) => ok(name, s"$p (${firstLine(List(p, "--version")).getOrElse("does not run")})")
        case None if isWindows => note(name, "not on the PATH: the first build downloads llvm-mingw's")
        case None => bad(name, "not on the PATH -- every native build links through it (apt install clang, or the Xcode Command Line Tools)")
    List("node", "deno", "bun").flatMap(n => findOnPathOpt(n).map(n -> _)).headOption match
      case Some((n, p)) => ok("JavaScript runtime", s"$p (${firstLine(List(p, "--version")).getOrElse("does not run")})")
      case None => note("JavaScript runtime", "no node, deno or bun on the PATH: only `run --js` and `test --js` need one")
    Debug.findLldb() match
      case Some(p) => ok("lldb", s"$p (${firstLine(List(p, "--version")).getOrElse("does not run")})")
      case None => note("lldb", "not found: only `scalino debug` needs it (SCALINO_LLDB names one)")
    Debug.findLldbDap() match
      case Some(p) => ok("lldb-dap", p)
      case None => note("lldb-dap", "not found: only debugging from an editor (`scalino debug --dap`) needs it (SCALINO_LLDB_DAP names one)")
    if !Files.isRegularFile(Debug.formatterPath) then
      bad("lldb script", s"${Debug.formatterPath} is missing -- reinstall scalino")

    if !isWindows then
      Completions.userShell match
        case Some(shell) =>
          Completions.installed(shell) match
            case Some(file) => ok("completions", s"$file ($shell)")
            case None => note("completions", s"none for $shell: `scalino completions install` adds them")
        case None => note("completions", "there are scripts for bash, zsh and fish; $SHELL is none of them")

    println()
    println(Color.bold("downloads", System.out))
    dirLine("dependencies", coursierCacheRoot)
    val sysroots = Sysroot.cacheRoot
    val installed = Option(sysroots.toFile.listFiles()).fold(0)(_.count(f => f.isDirectory && !f.getName.startsWith(".")))
    if Files.isDirectory(sysroots) then note("sysroots", s"$sysroots ($installed installed, ${human(size(sysroots))})")
    else note("sysroots", s"$sysroots (none: `--native-target-triple` installs them)")
    if Files.isDirectory(Fmt.cacheRoot) then dirLine("scalafmt", Fmt.cacheRoot)

    val build = Paths.get(".scalino-build")
    if Files.isDirectory(build) then
      println()
      println(Color.bold("this directory", System.out))
      note(".scalino-build", s"${human(size(build))} (`scalino clean` deletes it)")

    println()
    if problems == 0 then println("no problems found")
    else
      println(s"$problems problem${if problems == 1 then "" else "s"} found")
      sys.exit(1)

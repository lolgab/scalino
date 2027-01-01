// `scalino upgrade [version]`: replaces an install.sh / install.ps1 installation with the latest
// release (or the one named), by running that release's own install script, which downloads the
// archive and checks its sha256. An installation that a package manager owns is left to it.

import java.nio.file.{Files, Path, Paths}
import ScalinoCli.*

object Upgrade:
  private val Repo = "lolgab/scalino"

  /** Who installed this scalino, from where it lives. */
  private enum Install:
    /** install.sh or install.ps1: `dir` holds one directory per version */
    case Script(dir: Path)
    /** a package manager; `command` upgrades it */
    case Managed(by: String, command: String)
    case Unknown

  private def detect(): Install =
    val d = Paths.get(dist)
    val s = dist.replace('\\', '/')
    val name = d.getFileName.toString
    if s.contains("/Cellar/") || s.contains("/homebrew/") || s.contains("/linuxbrew/") then Install.Managed("Homebrew", "brew upgrade scalino")
    else if s.contains("/scoop/apps/") then Install.Managed("Scoop", "scoop update scalino")
    else if s.contains("/WinGet/Packages/") then Install.Managed("winget", "winget upgrade lolgab.scalino")
    else if s.startsWith("/nix/store/") then Install.Managed("Nix", "nix flake update (or nix profile upgrade)")
    else if s == "/usr/lib/scalino" then
      if Files.exists(Paths.get("/etc/apt/sources.list.d/scalino.sources")) then Install.Managed("apt", "sudo apt update && sudo apt install --only-upgrade scalino")
      else if Files.exists(Paths.get("/etc/yum.repos.d/scalino.repo")) then Install.Managed("dnf", "sudo dnf upgrade scalino")
      else if Files.exists(Paths.get("/etc/zypp/repos.d/scalino.repo")) then Install.Managed("zypper", "sudo zypper update scalino")
      else Install.Managed("the system's package manager", "upgrade the scalino package with it")
    // install.sh: <dir>/v0.0.37; install.ps1: <dir>\scalino-v0.0.37-windows-x86_64. That second name is
    // also the top directory of every release tarball: on Linux and macOS it is one unpacked by hand.
    else if name.matches("v\\d+\\.\\d+\\.\\d+.*") || (isWindows && name.matches("scalino-v\\d+\\.\\d+\\.\\d+-.*")) then Install.Script(d.getParent)
    else Install.Unknown

  /** For `scalino doctor`: who installed this scalino. */
  def installedBy: String = detect() match
    case Install.Script(dir) => s"install script, in $dir (`scalino upgrade` upgrades it)"
    case Install.Managed(by, command) => s"$by ($command)"
    case Install.Unknown => "a build or an archive unpacked by hand"

  /** The latest release, or None without a network. */
  def latestRelease(): Option[String] =
    findOnPathOpt("curl").flatMap { c =>
      val (exit, out) = runCaptureAll(List(c, "-fsSLI", "--max-time", "5", "-o", if isWindows then "NUL" else "/dev/null", "-w", "%{url_effective}", s"https://github.com/$Repo/releases/latest"))
      val tag = out.trim.substring(out.trim.lastIndexOf('/') + 1)
      Option.when(exit == 0 && tag.startsWith("v"))(tag.stripPrefix("v"))
    }

  def isNewerRelease(release: String): Boolean = newer(s"v$release", s"v${BuildInfo.scalinoVersion}")

  /** `a` is a later release than `b` (two builds from source of the same release are not). */
  def isNewerThan(a: String, b: String): Boolean = newer(a, b)

  private def curl: String = findOnPathOpt("curl").getOrElse(die("upgrade needs curl on the PATH"))

  /** The latest release's tag. github.com/<repo>/releases/latest redirects to .../releases/tag/<tag>:
   *  no API call, so no rate limit and no token. */
  private def latestTag(): String =
    val (exit, out) = runCaptureStdout(List(curl, "-fsSLI", "-o", if isWindows then "NUL" else "/dev/null", "-w", "%{url_effective}", s"https://github.com/$Repo/releases/latest"))
    val tag = out.trim.substring(out.trim.lastIndexOf('/') + 1)
    if exit != 0 || !tag.startsWith("v") then die(s"could not find the latest release at https://github.com/$Repo/releases/latest")
    tag

  /** The directory on PATH whose `scalino` is this one (install.sh's symlink), if any. */
  private def binDir(): Option[Path] =
    val self = Paths.get(tool("scalino"))
    Option(System.getenv("PATH")).getOrElse("").split(java.io.File.pathSeparator).iterator.filter(_.nonEmpty).map(Paths.get(_)).find { dir =>
      val candidate = dir.resolve("scalino")
      try Files.isSymbolicLink(candidate) && Files.isSameFile(candidate, self)
      catch case _: Exception => false
    }

  /** `v1.2.3[-suffix]` as its three numbers. */
  private def numbers(tag: String): List[Int] =
    tag.stripPrefix("v").takeWhile(c => c.isDigit || c == '.').split('.').toList.filter(_.nonEmpty).map(_.toInt)

  private def newer(a: String, b: String): Boolean =
    import scala.math.Ordering.Implicits.seqOrdering
    Ordering[Seq[Int]].gt(numbers(a), numbers(b))

  def handle(args: Array[String]): Unit =
    var check = false
    var wanted: Option[String] = None
    for a <- args do a match
      case "--check" => check = true
      case o if o.startsWith("-") => die(s"upgrade: unknown option $o${Suggest.hint(o, List("--check"))}")
      case v if wanted.isEmpty => wanted = Some(if v.startsWith("v") then v else s"v$v")
      case v => die(s"upgrade: unexpected argument '$v'")

    val current = s"v${BuildInfo.scalinoVersion}"
    val target = wanted.getOrElse(latestTag())
    if target == current then
      println(s"scalino ${BuildInfo.scalinoVersion} is ${if wanted.isEmpty then "the latest version" else "already installed"}")
      return
    // a build from source past the latest release (`0.0.37-2-g3bb0e6c`)
    if wanted.isEmpty && !newer(target, current) then
      println(s"scalino ${BuildInfo.scalinoVersion} is not older than the latest release (${target.stripPrefix("v")})")
      return
    if check then
      println(Color.ticks(s"scalino ${target.stripPrefix("v")} is available (this is ${BuildInfo.scalinoVersion}): run `scalino upgrade${wanted.fold("")(_ => " " + target.stripPrefix("v"))}`", System.out))
      return

    detect() match
      case Install.Managed(by, command) =>
        die(s"this scalino was installed by $by, which upgrades it: $command")
      case Install.Unknown =>
        die(s"this scalino ($dist) was not installed by install.sh or install.ps1 -- get ${target.stripPrefix("v")} from https://github.com/$Repo/releases/tag/$target")
      case Install.Script(dir) =>
        System.err.println(Color.action(s"scalino: upgrading ${BuildInfo.scalinoVersion} -> ${target.stripPrefix("v")}"))
        val env = Map("SCALINO_VERSION" -> target, "SCALINO_INSTALL_DIR" -> dir.toString)
        // the directory on the PATH through which this scalino is reached, before anything changes
        val link = binDir()
        val exit =
          if isWindows then
            val ps = findOnPathOpt("powershell").orElse(findOnPathOpt("pwsh")).getOrElse(die("upgrade needs powershell on the PATH"))
            runInherited(List(ps, "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", s"irm https://raw.githubusercontent.com/$Repo/$target/install.ps1 | iex"), extraEnv = env)
          else
            val script = Files.createTempFile("scalino-install", ".sh")
            try
              if runInherited(List(curl, "-fsSL", "-o", script.toString, s"https://raw.githubusercontent.com/$Repo/$target/install.sh")) != 0 then -1
              else
                val bin = if sys.env.contains("SCALINO_BIN_DIR") then Map.empty[String, String] else link.map(b => "SCALINO_BIN_DIR" -> b.toString).toMap
                val bash = findOnPathOpt("bash").getOrElse(die("upgrade needs bash on the PATH"))
                runInherited(List(bash, script.toString), extraEnv = env ++ bin)
            finally Files.deleteIfExists(script)
        if exit == -1 then die(s"could not download install.sh of $target -- is there such a release? https://github.com/$Repo/releases")
        if exit != 0 then die(s"the upgrade to ${target.stripPrefix("v")} failed, scalino ${BuildInfo.scalinoVersion} is still installed")
        // The version this process runs from goes away, or every upgrade leaves a whole toolchain behind.
        // On Windows its files are in use, so it stays.
        // Only when the PATH now leads to the new one: a scalino reached some other way (its directory
        // on the PATH, a copy, an alias) would be gone with nothing in its place.
        val old = Paths.get(dist)
        val installed = dir.resolve(target)
        def reachesNew(l: Path): Boolean =
          try Files.isSameFile(l.resolve("scalino"), installed.resolve("scalino")) catch case _: Exception => false
        if !isWindows && Files.isDirectory(installed) && !Files.isSameFile(installed, old) then
          if link.exists(reachesNew) then
            deleteRecursively(old)
            println(s"removed ${BuildInfo.scalinoVersion} ($old)")
          else
            println(s"kept ${BuildInfo.scalinoVersion} ($old): the PATH does not reach it through install.sh's link, so it may still be the one you run")
        println(s"what changed: https://github.com/$Repo/releases/tag/$target")

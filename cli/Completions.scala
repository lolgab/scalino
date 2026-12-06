// `scalino completions install`, and the note a terminal with no completions gets once.
//
// The packages (deb, rpm, Arch, Homebrew, Nix) put the three scripts where the shells look. An
// install.sh install has no such place: `install` writes the script of the user's shell into their
// home, and the first run on a terminal says so when it finds none.

import java.nio.file.{Files, Path, Paths}
import ScalinoCli.*

object Completions:
  private def env(name: String): Option[String] = Option(System.getenv(name)).filter(_.nonEmpty)
  private def home: Path = Paths.get(env("HOME").getOrElse(System.getProperty("user.home")))
  private def dataHome: Path = env("XDG_DATA_HOME").map(Paths.get(_)).getOrElse(home.resolve(".local").resolve("share"))
  private def configHome: Path = env("XDG_CONFIG_HOME").map(Paths.get(_)).getOrElse(home.resolve(".config"))
  private def cacheHome: Path = env("XDG_CACHE_HOME").map(Paths.get(_)).getOrElse(home.resolve(".cache"))

  val Shells = List("bash", "zsh", "fish")

  /** The user's shell, when it is one there is a script for. */
  def userShell: Option[String] =
    env("SHELL").map(s => Paths.get(s).getFileName.toString).filter(Shells.contains)

  /** Where `install` writes the script: a place in the user's home the shell loads from. */
  def userFile(shell: String): Path = shell match
    case "fish" => configHome.resolve("fish").resolve("completions").resolve("scalino.fish")
    case "zsh" => dataHome.resolve("zsh").resolve("site-functions").resolve("_scalino")
    case _ => dataHome.resolve("bash-completion").resolve("completions").resolve("scalino")

  /** Where a package puts it, and where people put it by hand. */
  private def otherFiles(shell: String): List[Path] =
    val shares =
      (List("/usr/share", "/usr/local/share", "/opt/homebrew/share", "/run/current-system/sw/share").map(Paths.get(_)) ++
        List(home.resolve(".nix-profile").resolve("share")) ++
        env("XDG_DATA_DIRS").toList.flatMap(_.split(':').toList).filter(_.nonEmpty).map(Paths.get(_))).distinct
    shell match
      case "fish" =>
        shares.flatMap(s => List(s.resolve("fish/vendor_completions.d/scalino.fish"), s.resolve("fish/completions/scalino.fish")))
      case "zsh" =>
        shares.map(_.resolve("zsh/site-functions/_scalino")) ++
          List(Paths.get("/usr/share/zsh/vendor-completions/_scalino"), home.resolve(".oh-my-zsh/completions/_scalino"),
            home.resolve(".zsh/completions/_scalino"), home.resolve(".zfunc/_scalino")) ++
          env("FPATH").toList.flatMap(_.split(':').toList).filter(_.nonEmpty).map(d => Paths.get(d).resolve("_scalino"))
      case _ =>
        shares.map(_.resolve("bash-completion/completions/scalino")) ++
          List("/etc/bash_completion.d/scalino", "/usr/local/etc/bash_completion.d/scalino", "/opt/homebrew/etc/bash_completion.d/scalino").map(Paths.get(_))

  /** The completion script of `shell` this machine has, if any. */
  def installed(shell: String): Option[Path] =
    (userFile(shell) :: otherFiles(shell)).find(Files.isRegularFile(_))

  private def stateDir: Path = cacheHome.resolve("scalino")

  /** What `install` wrote, per shell: `<hash of the script> <version that wrote it>`. A script is
   *  rewritten on an upgrade only while it is still that one: not after an edit, not a link into a
   *  dotfiles repository, and not by an older scalino used next to a newer one. */
  private def record(shell: String): Path = stateDir.resolve(s"completions-written-$shell")

  private def write(shell: String): Path =
    val file = userFile(shell)
    val script = completionScript(shell).get
    Files.createDirectories(file.getParent)
    Files.write(file, script.getBytes("UTF-8"))
    try
      Files.createDirectories(stateDir)
      Files.write(record(shell), s"${hashKey(script)} ${BuildInfo.scalinoVersion}".getBytes("UTF-8"))
    catch case _: java.io.IOException => ()
    file

  /** True when the script at `file` is the one an older scalino's `install` wrote, untouched. */
  private def ownAndOlder(shell: String, file: Path): Boolean =
    val rec = record(shell)
    !Files.isSymbolicLink(file) && Files.isRegularFile(rec) && {
      readFile(rec).trim.split(' ') match
        case Array(hash, version) => hash == hashKey(readFile(file)) && Upgrade.isNewerThan(BuildInfo.scalinoVersion, version)
        case _ => false
    }

  private def tilde(p: Path): String =
    val h = home.toString
    if p.toString.startsWith(h + "/") then "~" + p.toString.substring(h.length) else p.toString

  /** `scalino completions install [bash|zsh|fish]` */
  def install(args: List[String]): Unit =
    val shell = args match
      case Nil =>
        userShell.getOrElse(die(s"completions install: $$SHELL is ${env("SHELL").getOrElse("not set")}, not a shell there are completions for -- name one: scalino completions install bash|zsh|fish"))
      case List(s) if Shells.contains(s) => s
      case _ => die("completions install: expected nothing (your shell) or one of bash, zsh, fish")
    val file = write(shell)
    println(s"wrote ${tilde(file)}")
    shell match
      case "fish" => println("fish loads it by itself, in a new terminal")
      case "zsh" =>
        val rc = env("ZDOTDIR").map(Paths.get(_)).getOrElse(home).resolve(".zshrc")
        val dir = file.getParent
        val known = env("FPATH").exists(_.split(':').contains(dir.toString)) ||
          (Files.isRegularFile(rc) && { val text = readFile(rc); text.contains(dir.toString) || text.contains(tilde(dir)) || text.contains("zsh/site-functions") })
        if known then println("zsh loads it in a new terminal")
        else
          println(s"zsh loads it once ${tilde(rc)} has these lines (the first one before any compinit):")
          println(s"  fpath=(${tilde(dir)} $$fpath)")
          println("  autoload -Uz compinit && compinit")
      case _ =>
        println("bash-completion loads it by itself, in a new terminal. Without bash-completion, add to ~/.bashrc:")
        println(s"  source ${tilde(file)}")

  /** Once per scalino version, on a terminal and outside CI: a script `install` wrote for an older
   *  scalino is rewritten, and a shell with no script at all is told about `install` (that only the
   *  first time). */
  def check(command: String): Unit =
    if !isWindows && command != "completions" && env("CI").isEmpty && Color.isTty(2) && System.getenv("TERM") != "dumb" then
      userShell.foreach { shell =>
        try
          val stamp = stateDir.resolve("completions-check")
          val seen = if Files.isRegularFile(stamp) then Some(readFile(stamp).trim) else None
          if !seen.contains(BuildInfo.scalinoVersion) then
            // the stamp first: where it cannot be written, the note would come back at every run
            Files.createDirectories(stamp.getParent)
            Files.write(stamp, BuildInfo.scalinoVersion.getBytes("UTF-8"))
            installed(shell) match
              case None =>
                if seen.isEmpty then
                  System.err.println(Color.gray(s"scalino: no $shell completions on this machine -- `scalino completions install` adds them"))
              case Some(file) =>
                if file == userFile(shell) && ownAndOlder(shell, file) then write(shell)
        catch case _: java.io.IOException => ()
      }

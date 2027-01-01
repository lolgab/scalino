// scalino: a mini scala-cli, itself compiled by dist/scalino-dotc + dist/scalino-linkdriver
// (see build/07-build-scalino.sh) into a standalone Scala Native binary. No JVM involved: it
// drives dist/scalino-dotc and dist/scalino-linkdriver directly and shells out to
// dist/scalino-cs (coursier's `cs` launcher, bundled by build/06-package.sh) for dependency
// resolution. See docs/findings.md "Toward a build-tool experience without a JVM".
//
// "Mini": a `//> using` directive parser (no version constraints/exclusions), an entry-point
// scanner over the compiled classfiles (a real `public static void main(String[])`, not a
// source-text heuristic), and an on-disk cache for dependency resolution and compile/link output.
// Only the one Scala/scala-native version it was built for is supported; a disagreeing
// `//> using scala` just warns.

import java.io.{ByteArrayOutputStream, InputStream}
import java.lang.{ProcessBuilder => JProcessBuilder}
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters.*
import scala.scalanative.{nir => snir}
import scala.scalanative.nir.serialization.deserializeBinary
import scala.scalanative.io.VirtualDirectory

object ScalinoCli:

  // `dist` is the directory the binary lives in, resolved at run time so a relocated dist/ or a
  // release tarball still works (docs/findings.md "Packaging/relocatability"). Not "two levels up,
  // then /dist": the tarball layout has no `dist/` wrapper.
  // selfexe.SelfExe is one of three OS-specific implementations (cli/selfexe/*.scala) picked by
  // build/07-build-scalino.sh.
  val dist: String =
    val exe = selfexe.SelfExe.path()
    Paths.get(exe).toRealPath().getParent.toString

  // Classpath strings use the platform path separator (";" on Windows): a hardcoded ":" splits
  // "C:\..." at the drive letter. dist/*.cp is written with the same separator (build/06-package.sh).
  val CP_SEP: String = java.io.File.pathSeparator

  /** A tool shipped in `dist/`, by its name without extension: Windows has `.exe` on it. */
  def tool(name: String): String = if isWindows then s"$dist/$name.exe" else s"$dist/$name"

  // Color output, cargo/scala-cli-style: on when the stream is a terminal, off when redirected.
  // Overridable by NO_COLOR (https://no-color.org: any non-empty value turns it off),
  // CLICOLOR_FORCE, TERM=dumb, and `--color always|auto|never`, which wins over the env vars.
  // `--color` is pulled out of argv once in `main`, and accepted anywhere on the line like cargo.

  enum ColorMode:
    case Always, Never, Auto

  private var colorMode: ColorMode = ColorMode.Auto

  private def setColorMode(value: String): Unit =
    colorMode = value match
      case "always" => ColorMode.Always
      case "never" => ColorMode.Never
      case "auto" => ColorMode.Auto
      case other => die(s"invalid --color value: '$other' (expected always, auto, or never)")

  /** Strips `--color always|auto|never` (or `--color=<value>`) out of `args`, sets `colorMode`
   *  from it, and returns the remaining args. Mode stays Auto if absent. */
  def extractColorFlag(args: Array[String]): Array[String] =
    val eqIdx = args.indexWhere(_.startsWith("--color="))
    if eqIdx >= 0 then
      setColorMode(args(eqIdx).stripPrefix("--color="))
      args.patch(eqIdx, Nil, 1)
    else
      val idx = args.indexOf("--color")
      if idx < 0 then args
      else
        if idx + 1 >= args.length then die("--color requires a value: always, auto, or never")
        setColorMode(args(idx + 1))
        args.patch(idx, Nil, 2)

  object Color:
    private val RESET = "[0m"
    private val BOLD = "[1m"
    private val BOLD_RED = "[1;31m"
    private val BOLD_GREEN = "[1;32m"
    private val BOLD_YELLOW = "[1;33m"
    private val CYAN = "\u001b[36m"
    private val GRAY = "\u001b[90m"

    /** `isatty(3)` on the given fd (1 = stdout, 2 = stderr), from posixlib (already on
     *  dist/nativelibs.cp). Any failure means no color rather than a crash. */
    def isTty(fd: Int): Boolean =
      try scala.scalanative.posix.unistd.isatty(fd) != 0
      catch case _: Throwable => false

    private def envSet(name: String): Boolean =
      val v = System.getenv(name)
      v != null && v.nonEmpty

    def enabled(stream: java.io.PrintStream): Boolean =
      colorMode match
        case ColorMode.Always => true
        case ColorMode.Never => false
        case ColorMode.Auto =>
          if envSet("NO_COLOR") then false
          else if envSet("CLICOLOR_FORCE") && System.getenv("CLICOLOR_FORCE") != "0" then true
          else if System.getenv("TERM") == "dumb" then false
          else isTty(if stream eq System.err then 2 else 1)

    private def paint(code: String, s: String, stream: java.io.PrintStream): String =
      if enabled(stream) then s"$code$s$RESET" else s

    private val InlineCode = java.util.regex.Pattern.compile("`([^`\\n]+)`")

    /** Inline `code` in a message (a command to run, a directive): cyan without the backticks
     *  when colored, like the help; left as-is otherwise. `restore` resumes the surrounding style. */
    def ticks(s: String, stream: java.io.PrintStream = System.err, restore: String = ""): String =
      if s.indexOf('`') < 0 || !enabled(stream) then s
      else
        val m = InlineCode.matcher(s)
        val sb = new StringBuilder
        var last = 0
        while m.find() do
          sb.append(s.substring(last, m.start)).append(CYAN).append(m.group(1)).append(RESET).append(restore)
          last = m.end
        sb.append(s.substring(last)).toString

    private def message(code: String, s: String, stream: java.io.PrintStream): String =
      paint(code, ticks(s, stream, code), stream)

    /** Fatal errors (`die`, a caught `BuildFailed`) -- cargo's bold red. */
    def error(s: String, stream: java.io.PrintStream = System.err): String = message(BOLD_RED, s, stream)
    /** Recoverable warnings (unsupported directive, scala-version mismatch). */
    def warn(s: String, stream: java.io.PrintStream = System.err): String = message(BOLD_YELLOW, s, stream)
    /** Build/run progress and success ("resolving", "compiling", "wrote <path>", ...): cargo's bold green. */
    def action(s: String, stream: java.io.PrintStream = System.err): String = paint(BOLD_GREEN, s, stream)
    /** scala-cli's dim gray for its own "Compiling project (...)" progress lines. */
    def gray(s: String, stream: java.io.PrintStream = System.err): String = message(GRAY, s, stream)
    /** scala-cli's plain (non-bold) red/yellow for its `[error]`/`[warn]` tags. */
    def red(s: String, stream: java.io.PrintStream = System.err): String = paint("\u001b[31m", s, stream)
    def yellow(s: String, stream: java.io.PrintStream = System.err): String = paint("\u001b[33m", s, stream)
    def green(s: String, stream: java.io.PrintStream = System.err): String = paint("\u001b[32m", s, stream)
    def magenta(s: String, stream: java.io.PrintStream = System.err): String = paint("\u001b[35m", s, stream)
    def cyan(s: String, stream: java.io.PrintStream = System.err): String = paint(CYAN, s, stream)
    /** Plain emphasis, no color -- section headers in `--help` output. */
    def bold(s: String, stream: java.io.PrintStream = System.out): String = paint(BOLD, s, stream)

  def die(msg: String): Nothing =
    Progress.clear()
    System.err.println(Color.error(s"scalino: $msg"))
    sys.exit(1)

  /** A compile/link/resolve failure that the next rebuild may recover from (unlike a bad CLI
   *  invocation, which is a fatal `die`). Watch mode (`-w`) reports it per iteration; otherwise
   *  it is caught at the top and turned into the same `die` exit. */
  case class BuildFailed(msg: String) extends RuntimeException(msg)
  def fail(msg: String): Nothing = throw BuildFailed(msg)

  /** scala-cli prints a bare "Compilation failed" after a failed compile, not a `scalino:`-prefixed
   *  red fatal like other failures. */
  val CompilationFailed = "Compilation failed"

  def reportBuildFailure(msg: String): Unit =
    Progress.clear()
    if msg == CompilationFailed then System.err.println(msg)
    else System.err.println(Color.error(s"scalino: $msg"))

  /** scala-cli's own wording and tag (note the double space). */
  def fileNotFound(p: Path): Nothing =
    System.err.println(s"[${Color.red("error")}]  File not found: ${p.toAbsolutePath.normalize}")
    sys.exit(1)

  def exitBuildFailure(msg: String): Nothing =
    reportBuildFailure(msg)
    sys.exit(1)

  def readFile(p: Path): String =
    new String(Files.readAllBytes(p), "UTF-8")

  def readAll(in: InputStream): String =
    val buf = new ByteArrayOutputStream()
    val tmp = new Array[Byte](4096)
    var n = in.read(tmp)
    while n != -1 do
      buf.write(tmp, 0, n)
      n = in.read(tmp)
    new String(buf.toByteArray, "UTF-8")

  /** Runs a command with inherited stdio and returns the exit code. For steps whose output the
   *  user should see directly: cs downloads, linkdriver's build log, the final program.
   */
  def runInherited(cmd: List[String], cwd: Option[Path] = None, extraEnv: Map[String, String] = Map.empty): Int =
    runInheritedOrSignal(cmd, cwd, extraEnv, exitOnSignal = true)

  /** `runInherited`, but scalino outlives a Ctrl+C until the child is gone (it may still be releasing a port
   *  or flushing a file). With `exitOnSignal`, scalino then exits with the child's code; otherwise the code
   *  is returned and the caller decides (the program run still reports coverage). */
  def runInheritedOrSignal(cmd: List[String], cwd: Option[Path], extraEnv: Map[String, String], exitOnSignal: Boolean,
      filterStderr: Boolean = false): Int =
    val pb = new JProcessBuilder(cmd.asJava)
    pb.inheritIO()
    cwd.foreach(p => pb.directory(p.toFile))
    extraEnv.foreach { case (k, v) => pb.environment().put(k, v) }
    val (proc, pump) = startChild(pb, filterStderr)
    val (code, sig) = Signals.waitThrough(proc)
    pump.foreach(_.join(5000))
    if exitOnSignal && sig != 0 then sys.exit(if code != 0 then code else 128 + (if sig > 0 then sig else 15))
    code

  /** Starts `pb`; with `filterStderr` (a `--sanitize` build) the child's stderr comes through
   *  `Sanitize.pump`, which demangles the Scala Native symbols of the sanitizer's reports. */
  def startChild(pb: JProcessBuilder, filterStderr: Boolean): (Process, Option[Thread]) =
    if filterStderr then pb.redirectError(JProcessBuilder.Redirect.PIPE)
    val proc = pb.start()
    (proc, if filterStderr then Some(Sanitize.startPump(proc.getErrorStream, System.err)) else None)

  /** SIGINT/SIGTERM sent to scalino while it waits for a child. The handler only records the signal (all it
   *  may safely do). Under `run -w` it stays installed and the watch loop notices within 50ms and calls
   *  `shutdownOnSignal`; otherwise `waitThrough` installs it for the time of one child. */
  object Signals:
    @volatile var pending = 0
    @volatile private var installed = false
    private def record(sig: Int): Unit =
      // a second signal while shutting down escalates to a hard stop
      if pending != 0 then pending = -1 else pending = sig

    import scala.scalanative.unsafe.CFuncPtr1
    import scala.scalanative.libc.signal.{SIGINT, SIGTERM}
    private lazy val handler: CFuncPtr1[Int, Unit] = CFuncPtr1.fromScalaFunction(record)

    /** Installs `h` for SIGINT and SIGTERM, returning the previous handlers (null when that failed). */
    private def setHandlers(hInt: CFuncPtr1[Int, Unit], hTerm: CFuncPtr1[Int, Unit]): (CFuncPtr1[Int, Unit], CFuncPtr1[Int, Unit]) =
      try (scala.scalanative.libc.signal.signal(SIGINT, hInt), scala.scalanative.libc.signal.signal(SIGTERM, hTerm))
      catch case _: Throwable => null

    /** Runs `body` with the recording handler in place (unless `run -w` has it already): `body` polls
     *  `pending`. For a wait that is not for a child, such as a question asked on a raw terminal. */
    def recording[A](body: => A): A =
      val temporary = !installed
      val prev = if temporary then setHandlers(handler, handler) else null
      if temporary then pending = 0
      try body
      finally if temporary && prev != null then setHandlers(prev._1, prev._2)

    def install(): Unit =
      if !installed then
        installed = true
        setHandlers(handler, handler)

    /** Waits for `p` to exit, with scalino's own SIGINT/SIGTERM handled the way `system(3)` does: a Ctrl+C
     *  in a terminal already reached `p` (same process group), so it is only forwarded when `p` is still
     *  alive after 2s; any other signal is forwarded at once; a further signal kills `p`. Returns `p`'s exit
     *  code and the signal that arrived meanwhile (0 for none, -1 for more than one). Under `run -w` it
     *  reports none: the signal is left pending for the watch loop. */
    def waitThrough(p: Process): (Int, Int) =
      val temporary = !installed
      val prev = if temporary then setHandlers(handler, handler) else null
      if temporary then pending = 0
      try
        var forwardAt = Long.MaxValue
        var forwarded = false
        var escalated = false
        while !p.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS) do
          val sig = pending
          if sig == -1 && !escalated then
            escalated = true
            p.destroyForcibly()
          else if sig > 0 && !forwarded then
            if forwardAt == Long.MaxValue then
              val fromTerminal = sig == SIGINT && scala.scalanative.posix.unistd.isatty(0) != 0
              forwardAt = if fromTerminal then System.nanoTime() + 2000000000L else System.nanoTime()
            if System.nanoTime() >= forwardAt then
              forwarded = true
              send(p, sig)
        (p.exitValue(), if temporary then pending else 0)
      finally
        if temporary && prev != null then setHandlers(prev._1, prev._2)

    def send(p: Process, sig: Int): Unit =
      // no kill(2) on Windows (a link-time constant, so the call is not even linked there)
      if scala.scalanative.meta.LinktimeInfo.isWindows then p.destroy()
      else
        try scala.scalanative.posix.signal.kill(p.pid().toInt, sig)
        catch case _: Throwable => p.destroy()

  /** `run -w`: the program keeps running while the sources are rebuilt, and is stopped and started again once
   *  a build has succeeded (scala-cli's `--restart`). A failed build leaves the running program alone. */
  private var managedApp: Option[Process] = None
  private var managedWatcher: Option[Thread] = None
  private var managedShutdownHook = false

  private val RestartGraceSeconds = 10L

  /** SIGTERM, then wait for the program to be gone (it may hold a port the next instance needs); a program
   *  still alive after `RestartGraceSeconds` is killed. */
  def stopManagedApp(): Unit =
    managedApp.foreach { p =>
      if p.isAlive then
        p.destroy()
        if !p.waitFor(RestartGraceSeconds, java.util.concurrent.TimeUnit.SECONDS) then
          System.err.println(Color.gray(s"The application ignored SIGTERM for ${RestartGraceSeconds}s, killing it"))
          p.destroyForcibly()
        p.waitFor()
    }
    managedWatcher.foreach(_.join())
    managedWatcher = None
    managedApp = None

  /** Starts `cmd` with inherited IO and returns at once, after stopping the previous run. */
  def runManaged(cmd: List[String], env: Map[String, String] = Map.empty, onExit: Option[Int => Unit] = None,
      filterStderr: Boolean = false): Int =
    if !managedShutdownHook then
      managedShutdownHook = true
      // normal exits of scalino; a signal goes through `shutdownOnSignal` instead
      try Runtime.getRuntime.addShutdownHook(new Thread(() => stopManagedApp()))
      catch case _: Throwable => ()
      // after the hook: the first addShutdownHook installs the runtime's own SIGINT/SIGTERM handlers
      Signals.install()
    if Signals.pending != 0 then return 0 // the watch loop is about to exit, don't start another one
    if managedApp.exists(_.isAlive) then System.err.println(Color.gray("Restarting the application"))
    stopManagedApp()
    val pb = new JProcessBuilder(cmd.asJava)
    pb.inheritIO()
    env.foreach { case (k, v) => pb.environment().put(k, v) }
    val (proc, _) = startChild(pb, filterStderr)
    managedApp = Some(proc)
    // `run -w --coverage`: report when the program ends, however it ends. Whoever stops it waits for
    // the report (`managedWatcher`) before going on.
    managedWatcher = onExit.map { f =>
      val t = new Thread(() => f(proc.waitFor()), "scalino-run-exit")
      t.setDaemon(true)
      t.start()
      t
    }
    0

  /** Called by the watch loop once a SIGINT/SIGTERM arrived: forwards it to the program, waits for it and
   *  exits with its exit code (128 + signal when there was no program running). A terminal's Ctrl+C already
   *  reached the program (same process group), so a SIGINT is only forwarded when it is still alive after
   *  2s; a further signal kills it. */
  def shutdownOnSignal(): Nothing =
    val sig = Signals.pending
    val sigNum = if sig > 0 then sig else 15
    val code = managedApp.filter(_.isAlive) match
      case None => 128 + sigNum
      case Some(p) =>
        val fromTerminal = sigNum == 2 && scala.scalanative.posix.unistd.isatty(0) != 0
        if !fromTerminal || !p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) then Signals.send(p, sigNum)
        while !p.waitFor(100, java.util.concurrent.TimeUnit.MILLISECONDS) do
          if Signals.pending == -1 then p.destroyForcibly()
        p.exitValue()
    managedWatcher.foreach(_.join(30000))
    managedApp = None
    sys.exit(code)

  /** Runs the built program: to completion, or, under `-w`, in the background. */
  def runProgram(cmd: List[String], watch: Boolean, env: Map[String, String] = Map.empty, filterStderr: Boolean = false): Int =
    if watch then runManaged(cmd, env, filterStderr = filterStderr)
    else runInheritedOrSignal(cmd, None, env, exitOnSignal = false, filterStderr = filterStderr)

  /** Copies `src` over `dst` as a copy-on-write clone where the filesystem has them (APFS, btrfs, XFS):
   *  the linked binary is kept twice, as the link output and as the hooked copy, and a clone stores
   *  its blocks once. Falls back to a plain copy. */
  def copyBinary(src: Path, dst: Path): Unit =
    Files.deleteIfExists(dst)
    val os = System.getProperty("os.name", "").toLowerCase
    val cloneCmd =
      if os.contains("mac") then Some(List("cp", "-c", src.toString, dst.toString))
      else if os.contains("linux") then Some(List("cp", "--reflink=auto", src.toString, dst.toString))
      else None
    val cloned = cloneCmd.exists(cmd => try runCaptureAll(cmd)._1 == 0 catch case _: java.io.IOException => false)
    if !cloned then Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

  /** Runs scalino-dotc with stdout+stderr merged and captured, so `Diagnostics` can re-render them. */
  def runCaptureAll(cmd: List[String]): (Int, String) =
    val pb = new JProcessBuilder(cmd.asJava)
    pb.redirectErrorStream(true)
    pb.redirectInput(JProcessBuilder.Redirect.INHERIT)
    val proc = pb.start()
    val out = readAll(proc.getInputStream)
    (proc.waitFor(), out)

  /** Re-renders dotc's `-color:never` diagnostics as scala-cli prints them: a colored `[warn]`/
   *  `[error]` tag, the location as `./path:line:col` (1-based), the message, then the source line
   *  with its caret. The `-- [E006] ...` rule, line-number gutter, explanation footer and
   *  "N errors found" summary are dropped. Other lines pass through. */
  object Diagnostics:
    private final case class Header(isWarning: Boolean, path: String, line: Int, col: Int)

    private def parseHeader(l: String): Option[Header] =
      if !l.startsWith("-- ") then None
      else
        val body = l.drop(3).reverse.dropWhile(_ == '-').reverse.trim
        val sep = body.indexOf(": ")
        if sep < 0 then None
        else
          val title = body.substring(0, sep)
          val loc = body.substring(sep + 2)
          val c2 = loc.lastIndexOf(':')
          val c1 = if c2 > 0 then loc.lastIndexOf(':', c2 - 1) else -1
          if c1 < 0 then None
          else
            (loc.substring(c1 + 1, c2).toIntOption, loc.substring(c2 + 1).toIntOption) match
              case (Some(line), Some(col)) => Some(Header(title.contains("Warning"), loc.substring(0, c1), line, col))
              case _ => None

    /** Index of the gutter bar if `l` is a diagnostic body line (`  |...` or `12 |...`). */
    private def gutter(l: String): Int =
      val bar = l.indexOf('|')
      if bar < 1 then -1
      else if l.substring(0, bar).forall(c => c == ' ' || c.isDigit) then bar
      else -1

    private def isSourceLine(l: String): Boolean =
      val bar = gutter(l)
      bar > 0 && l.substring(0, bar).exists(_.isDigit)

    private def isCaretLine(l: String): Boolean =
      val bar = gutter(l)
      bar > 0 && !isSourceLine(l) && l.substring(bar + 1).trim.nonEmpty && l.substring(bar + 1).forall(c => c == ' ' || c == '^')

    private def isSummary(l: String): Boolean =
      l.nonEmpty && l.head.isDigit && l.endsWith(" found") && (l.contains(" error") || l.contains(" warning"))

    def emit(isWarning: Boolean, lines: List[String]): Unit =
      val tag = if isWarning then Color.yellow("warn") else Color.red("error")
      lines.foreach(l => System.err.println(s"[$tag] $l"))

    def displayPath(path: String): String =
      val cwd = Paths.get("").toAbsolutePath.toString
      if !Paths.get(path).isAbsolute then "./" + (if path.startsWith("./") then path.drop(2) else path)
      else if path.startsWith(cwd + "/") then
        val rest = path.drop(cwd.length + 1)
        "./" + (if rest.startsWith("./") then rest.drop(2) else rest)
      else path

    /** A diagnostic's body: its message and its source snippet, without the gutter. */
    private def parts(body: List[String]): (List[String], List[String]) =
      val (snippet, msg0) =
        val (a, b) = body.span(l => isSourceLine(l) || isCaretLine(l))
        (a.map(l => l.substring(gutter(l) + 1)), b.map(l => l.substring(gutter(l) + 1)))
      val firstIndent = msg0.find(_.trim.nonEmpty).map(_.takeWhile(_ == ' ').length).getOrElse(0)
      val msg = msg0
        .map(l => l.drop(math.min(firstIndent, l.takeWhile(_ == ' ').length)))
        .filterNot(_.trim.startsWith("longer explanation available when compiling with"))
        .reverse.dropWhile(_.trim.isEmpty).reverse
      (msg, snippet)

    private def render(h: Header, body: List[String]): List[String] =
      val tag = if h.isWarning then Color.yellow("warn") else Color.red("error")
      val prefix = s"[$tag] "
      val (msg, snippet) = parts(body)
      (s"${displayPath(h.path)}:${h.line}:${h.col + 1}" :: msg ::: snippet).map(prefix + _)

    /** One diagnostic of a compile's output: where, and its message without the source snippet. */
    final case class Found(isWarning: Boolean, path: String, line: Int, col: Int, message: List[String])

    /** The diagnostics in `raw`, as `render` shows them (`col` counted from 1). */
    def parse(raw: String): List[Found] =
      val out = scala.collection.mutable.ListBuffer.empty[Found]
      var rest = raw.split("\n", -1).toList.map(_.stripSuffix("\r"))
      while rest.nonEmpty do
        parseHeader(rest.head) match
          case Some(h) =>
            val (body, tail) = rest.tail.span(b => gutter(b) >= 0)
            out += Found(h.isWarning, h.path, h.line, h.col + 1, parts(body)._1)
            rest = tail
          case None => rest = rest.tail
      out.toList

    /** `raw` cut into its diagnostics, each with its source path and its own lines; the other lines
     *  (summaries left out) come with no path. */
    def blocks(raw: String): List[(Option[String], List[String])] =
      val out = scala.collection.mutable.ListBuffer.empty[(Option[String], List[String])]
      var rest = raw.split("\n", -1).toList.map(_.stripSuffix("\r"))
      while rest.nonEmpty do
        val l = rest.head
        parseHeader(l) match
          case Some(h) =>
            val (body, tail) = rest.tail.span(b => gutter(b) >= 0)
            out += Some(h.path) -> (l :: body)
            rest = tail
          case None =>
            if l.trim.nonEmpty && !isSummary(l) then out += None -> List(l)
            rest = rest.tail
      out.toList

    def render(raw: String): List[String] =
      val lines = raw.split("\n", -1).toList.map(_.stripSuffix("\r"))
      val out = scala.collection.mutable.ListBuffer.empty[String]
      var rest = lines
      while rest.nonEmpty do
        val l = rest.head
        parseHeader(l) match
          case Some(h) =>
            val (body, tail) = rest.tail.span(b => gutter(b) >= 0)
            out ++= render(h, body)
            rest = tail
          case None =>
            if l.trim.nonEmpty && !isSummary(l) then out += l
            rest = rest.tail
      out.toList

  /** scala-cli's progress-line label (`Scala 3.9.0, JVM (27)` there), for the platform targeted here. */
  def buildLabel: String = s"Scala ${BuildInfo.scalaVersion}, Scala Native ${BuildInfo.nativeVersion}"
  def jsBuildLabel: String = s"Scala ${BuildInfo.scalaVersion}, Scala.js ${BuildInfo.scalaJsVersion}"

  /** Runs a command capturing stdout, with stderr passed through (`cs fetch --classpath` prints
   *  progress on stderr and the classpath on stdout). */
  def runCaptureStdout(cmd: List[String]): (Int, String) =
    val pb = new JProcessBuilder(cmd.asJava)
    pb.redirectError(JProcessBuilder.Redirect.INHERIT)
    // Only `cs` reads these; harmless for any other command routed through here.
    envOpt("SCALINO_CACHE").foreach(c => pb.environment().put("COURSIER_CACHE", c))
    if offlineMode then pb.environment().put("COURSIER_MODE", "offline")
    val proc = pb.start()
    val out = readAll(proc.getInputStream)
    (proc.waitFor(), out.trim)

  /** `runCaptureStdout` for a step worth a status line (`label`). What the tool prints on stderr goes
   *  through the status line too, so that a warning never lands in the middle of it. */
  def runCaptureStdoutWithStatus(cmd: List[String], label: String): (Int, String) =
    if !Progress.live then runCaptureStdout(cmd)
    else
      val pb = new JProcessBuilder(cmd.asJava)
      envOpt("SCALINO_CACHE").foreach(c => pb.environment().put("COURSIER_CACHE", c))
      if offlineMode then pb.environment().put("COURSIER_MODE", "offline")
      val proc = pb.start()
      val relay = new Progress.Relay(label, phases = false)
      val errors = new Thread(() => {
        val err = new java.io.BufferedReader(new java.io.InputStreamReader(proc.getErrorStream, java.nio.charset.StandardCharsets.UTF_8))
        var l = err.readLine()
        while l != null do
          // coursier, away from a terminal, logs each file: here that is the status
          if l.startsWith("Downloading ") then Progress.status(s"Downloading ${l.substring(l.lastIndexOf('/') + 1)}")
          else if !l.startsWith("Downloaded ") && !l.startsWith("Failed to download ") then relay.line(l)
          l = err.readLine()
      }, "scalino-tool-stderr")
      errors.start()
      try
        val out = readAll(proc.getInputStream)
        val code = proc.waitFor()
        errors.join()
        (code, out.trim)
      finally relay.done()

  /** A running `dist/scalino-linkdriver --long-running` process, reused across `-w` rebuilds
   *  (LinkDriver.scala's stdin/stdout protocol, as in scala-js-cli#64) so its in-memory NIR parse
   *  cache (patches/scala-native-0049) survives. One-shot builds use `runInherited` instead. */
  private case class LongRunningLinker(
    argv: List[String],
    proc: Process,
    out: java.io.BufferedReader,
    in: java.io.OutputStream
  )
  private var longRunningLinker: Option[LongRunningLinker] = None

  /** Closes stdin (graceful exit), then force-kills if it doesn't exit in 2s. */
  private def terminateLinker(d: LongRunningLinker): Unit =
    scala.util.Try(d.in.close())
    if !d.proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) then d.proc.destroyForcibly()

  /** Drives `argv` (what `runInherited` would get, minus the `--long-running` added here) through
   *  the persistent linkdriver process, respawning it on the first call, after it died, or when
   *  `argv` changed (classpath, main class, any native flag). Streams its stdout to ours until the
   *  sentinel line LinkDriver.scala prints after each relink; returns 0/1.
   */
  /** The GC settings scalino-linkdriver runs with, unless the user exported their own. Linking fragments the
   *  Immix heap (watch-mode RSS 3.9GB -> 2.6GB with compaction). Evacuation compacts it and gives the GC the
   *  live bytes, so that GC_MAX_FREE_RATIO=0.7 stops growing the heap to collect less often once 70% of it is
   *  free (patch scala-native-0018): a release-fast link of a mid-sized app (http4s, upickle) peaks at 4.0GB
   *  instead of 6.7GB, 12% slower. */
  def linkerGcEnv: Map[String, String] =
    Map("SCALANATIVE_EVAC_ENABLE" -> "1", "GC_MAX_FREE_RATIO" -> "0.7").filter((k, _) => !sys.env.contains(k))

  def linkIncremental(argv: List[String]): Int =
    val (driver, alreadyBuilding) = longRunningLinker match
      case Some(d) if d.argv == argv && d.proc.isAlive => (d, false)
      case existing =>
        existing.foreach(terminateLinker)
        val pb = new JProcessBuilder((argv :+ "--long-running").asJava)
        // stderr is part of the log too (Progress.Relay)
        pb.redirectErrorStream(true)
        // A value the user already exported wins, see linkerGcEnv.
        linkerGcEnv.foreach { case (k, v) => pb.environment().putIfAbsent(k, v) }
        // Reuse lowered method bodies across relinks (patch scala-native-0019, tests/lower-cache):
        // an edit of the http4s example relinks 26% faster (2.61s -> 1.92s save-to-served) for
        // ~0.8GB more linkdriver RSS. SCALINO_LOWER_CACHE=0 turns it off.
        pb.environment().putIfAbsent("SCALINO_LOWER_CACHE", "1")
        val proc = pb.start()
        val d = LongRunningLinker(
          argv,
          proc,
          new java.io.BufferedReader(new java.io.InputStreamReader(proc.getInputStream)),
          proc.getOutputStream
        )
        longRunningLinker = Some(d)
        (d, true)

    // A freshly spawned process links on its own; an existing one waits on stdin for this trigger.
    if !alreadyBuilding then
      driver.in.write('\n'.toInt)
      driver.in.flush()

    val relay = new Progress.Relay("Linking")
    var line = driver.out.readLine()
    try
      while line != null && line != "SCALINO_LINKING_DONE" && line != "SCALINO_LINKING_FAILED" do
        relay.line(line)
        line = driver.out.readLine()
    finally relay.done()

    if line == "SCALINO_LINKING_DONE" then 0
    else if line == "SCALINO_LINKING_FAILED" then
      // A failed link may leave process-global caches (NIR parse cache, previousReach, Interflow
      // state) half-updated: terminate it so the next link spawns a fresh process.
      terminateLinker(driver)
      longRunningLinker = None
      1
    else
      longRunningLinker = None
      1

  /** Never follows symlinks: a link (even a dangling one) is removed, not its
   *  target. Build dirs hold links into shared dirs (`clang-resource/lib` ->
   *  the sysroot's compiler-rt). */
  def deleteRecursively(p: Path): Unit =
    import java.nio.file.LinkOption.NOFOLLOW_LINKS
    if Files.exists(p, NOFOLLOW_LINKS) then
      if Files.isDirectory(p, NOFOLLOW_LINKS) then
        Option(p.toFile.listFiles()).foreach(_.foreach(f => deleteRecursively(f.toPath)))
      Files.delete(p)

  def isWindows: Boolean = sys.props.getOrElse("os.name", "").toLowerCase.startsWith("windows")

  /** The first executable called `name` on PATH (with PATHEXT's extensions on Windows), what
   *  `sh -c 'command -v name'` finds, without a shell: Windows has none. */
  def findOnPathOpt(name: String): Option[String] =
    val exts =
      if isWindows then "" :: Option(System.getenv("PATHEXT")).getOrElse(".COM;.EXE;.BAT;.CMD").split(';').toList.filter(_.nonEmpty)
      else List("")
    val dirs = Option(System.getenv("PATH")).getOrElse("").split(java.io.File.pathSeparator).toList.map(_.stripPrefix("\"").stripSuffix("\"")).filter(_.nonEmpty)
    val candidates = for d <- dirs.iterator; e <- exts.iterator yield
      try Some(Paths.get(d, name + e)) catch case _: java.nio.file.InvalidPathException => None
    candidates.flatten.find(p => Files.isRegularFile(p) && Files.isExecutable(p)).map(_.toString)

  def findOnPath(name: String): String =
    findOnPathOpt(name).getOrElse(fail(s"'$name' not found on PATH"))

  // Directives: `//> using <key> "value"[, "value2"...]`, one per line, anywhere in the file.
  // Single-line form only (no multi-line `//> using` blocks), with plural aliases
  // (`dep`/`deps`, `option`/`options`).

  case class Directives(
    deps: List[String],
    compileOnlyDeps: List[String],
    testDeps: List[String],
    scalaVersion: Option[String],
    mainClass: Option[String],
    options: List[String],
    testFramework: Option[String],
    nativeMode: Option[String],
    nativeGc: Option[String],
    nativeLto: Option[String],
    nativeClang: Option[String],
    nativeClangPP: Option[String],
    nativeLinking: List[String],
    nativeCompile: List[String],
    nativeCCompile: List[String],
    nativeCppCompile: List[String],
    nativePrune: List[String],
    nativeTarget: Option[String],
    nativeEmbedResources: Option[Boolean],
    nativeMultithreading: Option[Boolean],
    nativeGcStwSweep: Option[Boolean],
    nativeHeapHistogram: Option[Boolean],
    nativeDebugInfo: Option[Boolean],
    nativeOptimize: Option[Boolean],
    jars: List[String],
    testOptions: List[String],
    resourceDirs: List[String],
    repositories: List[String],
    pkg: Map[String, List[String]] = Map.empty,
    nativeTargetTriples: List[String] = Nil,
    nativeSysroots: List[String] = Nil,
    nativePkgConfig: List[String] = Nil,
    platform: Option[String] = None,
    jsModuleKind: Option[String] = None,
    jsMode: Option[String] = None,
    jsSourceMaps: Option[Boolean] = None,
    // absolute directories of `//> using jsClient`, see buildJsClient
    jsClients: List[String] = Nil,
    // absolute files/directories of `//> using shared`: sources compiled into this project and its jsClient
    shared: List[String] = Nil,
    jsNoOpt: Option[Boolean] = None,
    jsCheckIr: Option[Boolean] = None,
    jsHeader: Option[String] = None,
    jsEsVersion: Option[String] = None,
    jsAvoidClasses: Option[Boolean] = None,
    jsAvoidLetsAndConsts: Option[Boolean] = None,
    jsAllowBigIntsForLongs: Option[Boolean] = None,
    // absolute output directory of `//> using jsClientOut`: write the client there instead of embedding it
    jsClientOut: Option[String] = None,
    jsModuleSplitStyle: Option[String] = None,
    jsSmallModulePackages: List[String] = Nil,
    // `//> using postLink <cmd>`: one command per directive, see runPostLink
    postLink: List[String] = Nil,
    // `//> using runEnv KEY=VALUE`: extra environment for the program `run`/`test` start
    runEnv: List[String] = Nil,
    // absolute directories of `//> using dependsOn`: upstream modules, see cli/Modules.scala
    dependsOn: List[String] = Nil,
    // `//> using jsEmitWasm true`: link to WebAssembly (scala-cli's name), see resolveJsOpts
    jsEmitWasm: Option[Boolean] = None,
    // `//> using nativeSanitize address`: see cli/Sanitize.scala
    nativeSanitize: Option[String] = None
  )

  /** A path from a `//> using` line: relative to the declaring file, or, when nothing is there, to the
   *  directory scalino runs in (`jsClient client` and `jsClient ./client` both work from either place). */
  def directivePath(declaringFile: Path, value: String): Path =
    val besideFile = declaringFile.toAbsolutePath.getParent.resolve(value).normalize()
    if Files.exists(besideFile) then besideFile
    else
      val fromCwd = Paths.get("").toAbsolutePath.resolve(value).normalize()
      if Files.exists(fromCwd) then fromCwd else besideFile

  private val quotedRe = """"([^"]*)"""".r
  private def usingRe(key: String) = s"""//>\\s*using\\s+${java.util.regex.Pattern.quote(key)}\\b(.*)$$""".r

  /** Every `//> using <key>` understood by parseDirectives below (keep in sync by hand), so
   *  unrecognized keys (e.g. `jvm`, `nativeVersion`) can be flagged. */
  private val recognizedDirectiveKeys = Set(
    "dep", "deps", "dependency", "dependencies", "toolkit", "test.toolkit",
    "compileOnly.dep", "compileOnly.deps", "compileOnly.dependency", "compileOnly.dependencies",
    "test.dep", "test.deps", "test.dependency", "test.dependencies",
    "scala", "mainClass", "options", "option", "scalacOption", "scalacOptions",
    "test.scalacOption", "test.scalacOptions",
    "testFramework", "test.framework", "jar", "jars", "resourceDir", "resourceDirs",
    "repository", "repositories", "file", "files", "exclude",
    "nativeMode", "nativeGc", "nativeLto", "nativeClang", "nativeClangPP", "nativeClangPp",
    "nativeLinking", "nativeCompile", "nativeCCompile", "nativeCppCompile", "nativePrune", "nativeTarget",
    "nativeTargetTriple", "nativeTargetTriples", "nativeSysroot", "nativePkgConfig",
    "platform", "platforms", "target.platform", "jsModuleKind", "jsMode", "jsEmitSourceMaps", "jsClient", "jsClientOut", "shared",
    "jsNoOpt", "jsCheckIr", "jsHeader", "jsEsVersionStr", "jsModuleSplitStyleStr", "jsSmallModuleForPackage", "jsAvoidClasses", "jsAvoidLetsAndConsts", "jsAllowBigIntsForLongs",
    "jsEmitWasm", "postLink", "runEnv", "dependsOn",
    "nativeEmbedResources", "nativeMultithreading", "nativeGcStwSweep", "nativeHeapHistogram", "nativeDebugInfo", "nativeOptimize",
    "nativeSanitize",
    // `scalino package --format ...` metadata -- see cli/Packaging.scala
    "packageName", "packageVersion", "packageDescription", "packageMaintainer", "packageLicense",
    "packageHomepage", "packageDep", "packageDeps", "packageFile", "packageFiles",
    "packageDockerBase", "packageDockerImage", "packageReleaseUrl"
    // Not "nativeVersion": only the one pinned scala-native version is supported (like the "scala"
    // directive), so it falls through to the unsupported-directive warning.
  )
  private val anyDirectiveKeyRe = """//>\s*using\s+(\S+)""".r

  /** All values on a `//> using <key> ...` line, trying each of `keys` (e.g. `dep` and `deps`).
   *  Values are bare (`//> using dep org::name::version`, several separated by whitespace or `, `)
   *  or quoted (`"org::name::version"`). */
  private def directiveValues(line: String, keys: String*): Option[List[String]] =
    keys.iterator.flatMap { k =>
      usingRe(k).findFirstMatchIn(line).map { m =>
        val rest = m.group(1)
        val quoted = quotedRe.findAllMatchIn(rest).map(_.group(1)).toList
        if quoted.nonEmpty then quoted
        else rest.trim match
          case "" => Nil
          case bare => bare.split("""\s*,\s+|\s+""").toList.filter(_.nonEmpty)
      }
    }.nextOption()

  /** The whole value of a `//> using <key> <command...>` line as one command (`postLink snunit bundle`),
   *  or one command per quoted value. */
  private def directiveCommands(line: String, key: String): Option[List[String]] =
    usingRe(key).findFirstMatchIn(line).map { m =>
      val rest = m.group(1)
      val quoted = quotedRe.findAllMatchIn(rest).map(_.group(1)).toList
      if quoted.nonEmpty then quoted else List(rest.trim).filter(_.nonEmpty)
    }

  /** Like `directiveValues`, for boolean directives (`nativeEmbedResources`/`nativeMultithreading`);
   *  a bare directive with no value means `true`. */
  private def directiveBool(line: String, keys: String*): Option[Boolean] =
    directiveValues(line, keys*).map(_.headOption.map(_.trim.toLowerCase)).flatMap {
      case Some("false") => Some(false)
      case Some(_) | None => Some(true)
    }

  /** Versions `//> using toolkit default` / `typelevel:default` stand for. Pinned (like scala-cli's
   *  own defaults) so a build doesn't change under you; `latest` asks Maven Central instead. */
  val ScalaToolkitDefaultVersion = "0.9.2"
  val TypelevelToolkitDefaultVersion = "0.2.0"

  /** `//> using toolkit <spec>`, scala-cli's syntax: `[org:]version`, where `version` is a version,
   *  `default` or `latest`, and `org` is `typelevel` (org.typelevel), any other organization that
   *  publishes a `toolkit`/`toolkit-test` pair, or absent (the Scala Toolkit, org.scala-lang).
   *  Returns the main dependency and the test one (`toolkit-test`, which also brings munit). */
  def toolkitDeps(spec: String): (String, String) =
    val i = spec.lastIndexOf(':')
    val (flavor, rawVersion) = if i < 0 then (None, spec) else (Some(spec.substring(0, i)), spec.substring(i + 1))
    val (org, defaultVersion) = flavor match
      case None | Some("scala") | Some("org.scala-lang") => ("org.scala-lang", ScalaToolkitDefaultVersion)
      case Some("typelevel") | Some("org.typelevel") => ("org.typelevel", TypelevelToolkitDefaultVersion)
      case Some(other) =>
        val org = other.stripSuffix(":")
        if org.isEmpty || org.contains(':') then fail(s"invalid toolkit '$spec': expected [organization:]version, e.g. `default` or `typelevel:default`")
        (org, "latest.release")
    val version = rawVersion match
      case "" | "default" => defaultVersion
      case "latest" => "latest.release"
      case v => v
    (s"$org::toolkit::$version", s"$org::toolkit-test::$version")

  def parseDirectives(sources: List[Path]): Directives =
    var deps = List.empty[String]
    var compileOnlyDeps = List.empty[String]
    var testDeps = List.empty[String]
    var scalaVersion = Option.empty[String]
    var mainClass = Option.empty[String]
    var options = List.empty[String]
    var testFramework = Option.empty[String]
    var nativeMode = Option.empty[String]
    var nativeGc = Option.empty[String]
    var nativeLto = Option.empty[String]
    var nativeClang = Option.empty[String]
    var nativeClangPP = Option.empty[String]
    var nativeLinking = List.empty[String]
    var nativeCompile = List.empty[String]
    var nativeCCompile = List.empty[String]
    var nativeCppCompile = List.empty[String]
    var nativePrune = List.empty[String]
    var nativeTarget = Option.empty[String]
    var nativeTargetTriples = List.empty[String]
    var nativeSysroots = List.empty[String]
    var nativePkgConfig = List.empty[String]
    var nativeEmbedResources = Option.empty[Boolean]
    var nativeMultithreading = Option.empty[Boolean]
    var nativeGcStwSweep = Option.empty[Boolean]
    var nativeHeapHistogram = Option.empty[Boolean]
    var nativeDebugInfo = Option.empty[Boolean]
    var nativeOptimize = Option.empty[Boolean]
    var nativeSanitize = Option.empty[String]
    var jars = List.empty[String]
    var testOptions = List.empty[String]
    var resourceDirs = List.empty[String]
    var repositories = List.empty[String]
    var pkg = Map.empty[String, List[String]]
    var platform = Option.empty[String]
    var jsModuleKind = Option.empty[String]
    var jsMode = Option.empty[String]
    var jsSourceMaps = Option.empty[Boolean]
    var jsClients = List.empty[String]
    var jsClientOut = Option.empty[String]
    var shared = List.empty[String]
    var jsNoOpt = Option.empty[Boolean]
    var jsCheckIr = Option.empty[Boolean]
    var jsHeader = Option.empty[String]
    var jsEsVersion = Option.empty[String]
    var jsModuleSplitStyle = Option.empty[String]
    var jsSmallModulePackages = List.empty[String]
    var jsAvoidClasses = Option.empty[Boolean]
    var jsAvoidLetsAndConsts = Option.empty[Boolean]
    var jsAllowBigIntsForLongs = Option.empty[Boolean]
    var jsEmitWasm = Option.empty[Boolean]
    var postLink = List.empty[String]
    var runEnv = List.empty[String]
    var dependsOn = List.empty[String]
    val warnedKeys = scala.collection.mutable.Set.empty[String]
    // Directive lines must start with `//>` (after whitespace): an unanchored scan also matches
    // `//> using ...` in prose and help-text literals, and this repo's own cli/ScalinoCli.scala
    // is full of them.
    for src <- sources; (rawLine, lineIdx) <- readFile(src).linesIterator.zipWithIndex do
      val line = rawLine.trim
      if line.startsWith("//>") then
        anyDirectiveKeyRe.findFirstMatchIn(line).foreach { m =>
          val key = m.group(1)
          if !recognizedDirectiveKeys(key) && !Publish.isKnownDirective(key) && !Coverage.isKnownDirective(key) && !Lint.isKnownDirective(key) && warnedKeys.add(key) then
            // scala-cli-style diagnostic (it hard-errors on these; we keep going).
            val keyIdx = rawLine.indexOf(key, rawLine.indexOf("using") + 5)
            val values = rawLine.substring(keyIdx + key.length).trim
            Diagnostics.emit(true, List(
              s"${Diagnostics.displayPath(src.toString)}:${lineIdx + 1}:${keyIdx + 1}",
              s"Unsupported directive: $key" + (if values.nonEmpty then s" with values: $values" else "") + " -- ignoring",
              rawLine,
              " " * keyIdx + "^" * key.length
            ))
        }
        directiveValues(line, "dep", "deps", "dependency", "dependencies").foreach(vs => deps = deps ++ vs)
        directiveValues(line, "compileOnly.dep", "compileOnly.deps", "compileOnly.dependency", "compileOnly.dependencies").foreach(vs => compileOnlyDeps = compileOnlyDeps ++ vs)
        directiveValues(line, "test.dep", "test.deps", "test.dependency", "test.dependencies").foreach(vs => testDeps = testDeps ++ vs)
        directiveValues(line, "toolkit").foreach(_.foreach { v =>
          val (main, test) = toolkitDeps(v)
          deps = deps :+ main
          testDeps = testDeps :+ test
        })
        directiveValues(line, "test.toolkit").foreach(_.foreach(v => testDeps = testDeps :+ toolkitDeps(v)._2))
        directiveValues(line, "scala").foreach(_.headOption.foreach(v => scalaVersion = Some(v)))
        // several (`//> using mainClass A B`): `scalino package` links one binary each
        directiveValues(line, "mainClass").foreach(vs => if vs.nonEmpty then mainClass = Some(vs.mkString(",")))
        directiveValues(line, "options", "option", "scalacOption", "scalacOptions").foreach(vs => options = options ++ vs)
        directiveValues(line, "test.scalacOption", "test.scalacOptions").foreach(vs => testOptions = testOptions ++ vs)
        directiveValues(line, "testFramework", "test.framework").foreach(_.headOption.foreach(v => testFramework = Some(v)))
        // Absolute and normalized: Scala Native's resource embedder names each file by its path inside
        // the classpath entry, so `./resources` embedded `web/x` as `/.././resources/web/x`.
        directiveValues(line, "jar", "jars").foreach(vs => jars = jars ++ vs.map(v => directivePath(src, v).toString))
        directiveValues(line, "resourceDir", "resourceDirs").foreach(vs => resourceDirs = resourceDirs ++ vs.map(v => directivePath(src, v).toString))
        directiveValues(line, "repository", "repositories").foreach(vs => repositories = repositories ++ vs)
        directiveValues(line, "nativeMode").foreach(_.headOption.foreach(v => nativeMode = Some(v)))
        directiveValues(line, "nativeGc").foreach(_.headOption.foreach(v => nativeGc = Some(v)))
        directiveValues(line, "nativeLto").foreach(_.headOption.foreach(v => nativeLto = Some(v)))
        directiveValues(line, "nativeClang").foreach(_.headOption.foreach(v => nativeClang = Some(v)))
        directiveValues(line, "nativeClangPP", "nativeClangPp").foreach(_.headOption.foreach(v => nativeClangPP = Some(v)))
        directiveValues(line, "nativeLinking").foreach(vs => nativeLinking = nativeLinking ++ vs)
        directiveValues(line, "nativeCompile").foreach(vs => nativeCompile = nativeCompile ++ vs)
        directiveValues(line, "nativeCCompile").foreach(vs => nativeCCompile = nativeCCompile ++ vs)
        directiveValues(line, "nativeCppCompile").foreach(vs => nativeCppCompile = nativeCppCompile ++ vs)
        directiveValues(line, "nativePrune").foreach(vs => nativePrune = nativePrune ++ vs)
        directiveValues(line, "nativeTarget").foreach(_.headOption.foreach(v => nativeTarget = Some(v)))
        directiveValues(line, "nativeTargetTriple", "nativeTargetTriples").foreach(vs => nativeTargetTriples = nativeTargetTriples ++ vs)
        directiveValues(line, "nativeSysroot").foreach(vs => nativeSysroots = nativeSysroots ++ vs)
        directiveValues(line, "nativePkgConfig").foreach(vs => nativePkgConfig = nativePkgConfig ++ vs)
        directiveValues(line, "platform", "platforms").foreach(_.headOption.foreach(v => platform = Some(v)))
        directiveBool(line, "jsNoOpt").foreach(v => jsNoOpt = Some(v))
        directiveBool(line, "jsCheckIr").foreach(v => jsCheckIr = Some(v))
        directiveValues(line, "jsHeader").foreach(_.headOption.foreach(v => jsHeader = Some(v)))
        directiveValues(line, "jsEsVersionStr").foreach(_.headOption.foreach(v => jsEsVersion = Some(v)))
        directiveValues(line, "jsModuleSplitStyleStr").foreach(_.headOption.foreach(v => jsModuleSplitStyle = Some(v)))
        directiveValues(line, "jsSmallModuleForPackage").foreach(vs => jsSmallModulePackages = jsSmallModulePackages ++ vs)
        directiveBool(line, "jsAvoidClasses").foreach(v => jsAvoidClasses = Some(v))
        directiveBool(line, "jsAvoidLetsAndConsts").foreach(v => jsAvoidLetsAndConsts = Some(v))
        directiveBool(line, "jsAllowBigIntsForLongs").foreach(v => jsAllowBigIntsForLongs = Some(v))
        directiveBool(line, "jsEmitWasm").foreach(v => jsEmitWasm = Some(v))
        directiveValues(line, "jsModuleKind").foreach(_.headOption.foreach(v => jsModuleKind = Some(v)))
        directiveValues(line, "jsMode").foreach(_.headOption.foreach(v => jsMode = Some(v)))
        directiveBool(line, "jsEmitSourceMaps").foreach(v => jsSourceMaps = Some(v))
        directiveValues(line, "jsClient").foreach(vs => jsClients = jsClients ++ vs.map(v => directivePath(src, v).toString))
        directiveValues(line, "jsClientOut").foreach(_.headOption.foreach(v => jsClientOut = Some(src.toAbsolutePath.getParent.resolve(v).normalize().toString)))
        directiveValues(line, "shared").foreach(vs => shared = shared ++ vs.map(v => directivePath(src, v).toString))
        directiveCommands(line, "postLink").foreach(cs => postLink = postLink ++ cs)
        directiveValues(line, "runEnv").foreach(vs => runEnv = runEnv ++ vs)
        directiveValues(line, "dependsOn").foreach(vs => dependsOn = dependsOn ++ vs.map(v => directivePath(src, v).toString))
        directiveBool(line, "nativeEmbedResources").foreach(v => nativeEmbedResources = Some(v))
        directiveBool(line, "nativeMultithreading").foreach(v => nativeMultithreading = Some(v))
        directiveBool(line, "nativeGcStwSweep").foreach(v => nativeGcStwSweep = Some(v))
        directiveBool(line, "nativeHeapHistogram").foreach(v => nativeHeapHistogram = Some(v))
        directiveBool(line, "nativeDebugInfo").foreach(v => nativeDebugInfo = Some(v))
        directiveBool(line, "nativeOptimize").foreach(v => nativeOptimize = Some(v))
        directiveValues(line, "nativeSanitize").foreach(_.headOption.foreach(v => nativeSanitize = Some(Sanitize.checkDirective(v))))
        for (spelling, canonical) <- Packaging.DirectiveAliases do
          directiveValues(line, spelling).foreach(vs => pkg = pkg.updated(canonical, pkg.getOrElse(canonical, Nil) ++ vs))
    Directives(
      deps.distinct, compileOnlyDeps.distinct, testDeps.distinct, scalaVersion, mainClass, options, testFramework,
      nativeMode, nativeGc, nativeLto, nativeClang, nativeClangPP,
      nativeLinking, nativeCompile, nativeCCompile, nativeCppCompile, nativePrune,
      nativeTarget, nativeEmbedResources, nativeMultithreading, nativeGcStwSweep, nativeHeapHistogram, nativeDebugInfo, nativeOptimize,
      jars.distinct, testOptions, resourceDirs.distinct, repositories.distinct, pkg,
      nativeTargetTriples, nativeSysroots, nativePkgConfig,
      platform, jsModuleKind, jsMode, jsSourceMaps, jsClients.distinct, shared.distinct,
      jsNoOpt, jsCheckIr, jsHeader, jsEsVersion, jsAvoidClasses, jsAvoidLetsAndConsts, jsAllowBigIntsForLongs, jsClientOut, jsModuleSplitStyle, jsSmallModulePackages.distinct,
      postLink, runEnv, dependsOn.distinct, jsEmitWasm, nativeSanitize
    )

  /** scala-cli's dependency formats (only `org::name::version` is advertised in
   *  the help: it's the one that picks the Scala Native artifact):
   *   - `org:name:version`   exact artifact (sbt `%`)              -> unchanged
   *   - `org::name:version`  Scala-version cross (sbt `%%`)        -> `org:name_3:version`
   *   - `org:::name:version` full Scala-version cross              -> `org:name_3.9.0:version`
   *   - `org::name::version` platform+Scala cross (sbt `%%%`)      -> `org:name_native<binVer>_3:version`
   *  There is no `org:name::version` form (as in scala-cli); it is passed through unchanged.
   */
  /** Set by `buildAndMaybeRun` before anything resolves a dependency: true for a Scala.js build, whose
   *  `org::name::version` means `name_sjs1_3` instead of `name_native0.5_3`. */
  var jsPlatform = false

  def toCoursierCoord(dep: String): String =
    val full = dep.indexOf(":::")
    if full >= 0 then
      val rest = dep.substring(full + 3)
      val i = rest.indexOf(':')
      if i < 0 then dep
      else s"${dep.substring(0, full)}:${rest.substring(0, i)}_${BuildInfo.scalaVersion}:${rest.substring(i + 1)}"
    else dep.split("::") match
      case Array(_) => dep // no "::" at all: org:name:version, unchanged
      case Array(org, nameAndVersion) =>
        val i = nameAndVersion.indexOf(':')
        if i < 0 then dep
        else s"$org:${nameAndVersion.substring(0, i)}_3:${nameAndVersion.substring(i + 1)}"
      case Array(org, name, version) =>
        if jsPlatform then s"$org:${name}_sjs1_3:$version"
        else s"$org:${name}_native${BuildInfo.nativeBinaryVersion}_3:$version"
      case _ => dep

  /** Filesystem-safe cache key. Short inputs stay readable; long ones are truncated and suffixed
   *  with a digest to stay under the filename limit. */
  def sanitizeKey(s: String): String =
    val sanitized = s.map(c => if c.isLetterOrDigit then c else '_')
    if sanitized.length <= MaxKeyLength then sanitized
    else sanitized.take(MaxKeyLength - 17) + "-" + hashKey(s)

  private val MaxKeyLength = 100

  /** FNV-1a 64-bit, hex-encoded: collapses a resolved classpath into a fixed-size cache key, which
   *  `sanitizeKey`'s 1:1 substitution would leave over the filename limit. */
  def hashKey(s: String): String =
    var hash = 0xcbf29ce484222325L
    val prime = 0x100000001b3L
    for b <- s.getBytes("UTF-8") do
      hash = (hash ^ (b & 0xffL)) * prime
    java.lang.Long.toHexString(hash)

  /** A `::name::version` dependency transitively pulls scala-native runtime jars of whatever
   *  version it was built against, rarely ours; both on the classpath give clang hundreds of
   *  duplicate-symbol errors. We supply them ourselves (dist/nativelibs.cp), so they're excluded. */
  /** Root coordinates added to every `cs fetch`. `cs fetch` excludes Maven `provided`-scope
   *  dependencies with no flag to change that, but a ROOT coordinate resolves at its own default
   *  scope, so requesting it directly pulls it in.
   *
   *  `org.typelevel:scalac-compat-annotation_3` is the case: a `provided` dependency of
   *  `org.typelevel::literally` (pulled in by `http4s-core` and others), needed at macro-expansion
   *  time. Without it, http4s's `uri"..."` macro fails to typecheck with a generic "undefined: ..."
   *  dotc error because its annotation classes are missing from the classpath.
   */
  def alwaysIncludedArtifacts: List[String] =
    List("org.typelevel:scalac-compat-annotation_3:0.1.4")

  def excludedArtifacts: List[String] =
    val v = BuildInfo.nativeBinaryVersion
    // The `_2.13` runtime jars come in through `for3Use2_13` dependencies (e.g.
    // `portable-scala-reflect_native0.5_2.13`); their C/C++ sources clash with ours just the same.
    val runtimeLibs = List("nativelib", "javalib", "auxlib", "posixlib", "clib", "windowslib")
    runtimeLibs.flatMap(lib => List(s"org.scala-native:${lib}_native${v}_3", s"org.scala-native:${lib}_native${v}_2.13")) :::
    List(
      s"org.scala-native:scala3lib_native${v}_3",
      s"org.scala-native:scalalib_native${v}_2.13",
      "org.scala-lang:scala3-library_3",
      "org.scala-lang:scala-library"
    )

  /** Resolves `deps` to a classpath via `cs fetch --classpath`, cached on disk keyed by the sorted
   *  dependency list, which skips invoking `cs` (and its network round-trip) for a known set. */
  /** True if every classpath entry in `cp` still exists on disk: the coursier cache can be cleared
   *  (`cs cache clear`, disk cleanup) behind a cache hit, and dotc would then report every symbol
   *  from those jars as "not found". */
  def cachedClasspathStillValid(cp: String): Boolean =
    cp.split(CP_SEP).filter(_.nonEmpty).forall(e => Files.exists(Paths.get(e)))

  def resolveDeps(deps: List[String], cacheDir: Path, repositories: List[String] = Nil): String =
    if deps.isEmpty then ""
    else
      // scalino.lock.json (see `scalino deps lock`) wins: when it covers this set and its artifacts are
      // on disk, no `cs` process or network is involved.
      lockedClasspath(lockKeyFor(deps, repositories)).getOrElse {
        if !offlineMode && loadLock().nonEmpty then
          System.err.println(Color.warn(
            s"scalino: warning: ${deps.mkString(", ")} not covered by $LockFileName -- run `scalino deps lock` to update it"))
        Files.createDirectories(cacheDir)
        // The exclusion list is part of the key: a classpath cached under an older list is stale.
        val platformKey = if jsPlatform then List("platform=js") else List(s"exclude=${hashKey(excludedArtifacts.mkString(","))}")
        val key = sanitizeKey((platformKey ::: deps.sorted ::: repositories.sorted).mkString(","))
        val cacheFile = cacheDir.resolve(s"deps-$key.cp")
        val cached = Option.when(Files.exists(cacheFile))(readFile(cacheFile)).filter(cachedClasspathStillValid)
        cached.getOrElse {
          if !Progress.live then System.err.println(Color.action(s"scalino: resolving ${deps.mkString(", ")}"))
          val cp = csFetchClasspath(deps, repositories)
          Files.write(cacheFile, cp.getBytes("UTF-8"))
          cp
        }
      }

  /** The `cs fetch --classpath` call behind `resolveDeps` (no caching or lockfile); also what
   *  `scalino deps lock` runs. */
  private def csFetchClasspath(deps: List[String], repositories: List[String]): String =
    val cs = tool("scalino-cs")
    val coords = deps.map(toCoursierCoord) ::: alwaysIncludedArtifacts
    // The native runtime libraries are scalino's own; a Scala.js build takes what its dependencies say.
    val excludeFlags = if jsPlatform then Nil else excludedArtifacts.flatMap(a => List("-E", a))
    val repoFlags = repositories.flatMap(r => List("-r", r))
    val (code, cp) = runCaptureStdoutWithStatus(cs :: "fetch" :: coords ::: excludeFlags ::: repoFlags ::: List("--classpath"), s"Resolving ${deps.mkString(", ")}")
    if code != 0 then
      val hint = if offlineMode then " (offline mode: every artifact must already be in the cache -- see `scalino deps lock`)" else ""
      fail(s"dependency resolution failed for: ${deps.mkString(", ")}$hint")
    cp

  // Offline mode + lockfile, for hermetic builds (Nix, Bazel, air-gapped CI).
  //
  // `scalino deps lock` records, per dependency set, the jars `cs fetch` resolved: cache-relative path,
  // source URL and sha256. With a lockfile `resolveDeps` builds the classpath from it (no POMs
  // needed, transitive versions pinned), and an external tool can fetch every `{url, sha256}`
  // (Nix: `pkgs.fetchurl`) and lay the files out at `path` under $SCALINO_CACHE.
  // `--offline`/SCALINO_OFFLINE=1 forbids any network use (cs runs with COURSIER_MODE=offline).

  val LockFileName = "scalino.lock.json"

  private def envOpt(name: String): Option[String] =
    Option(System.getenv(name)).filter(_.nonEmpty)

  /** Set by `--offline` (parseRunOpts) or SCALINO_OFFLINE=1. */
  var offlineMode: Boolean = envOpt("SCALINO_OFFLINE").exists(_ != "0")

  /** Where coursier keeps downloaded artifacts: SCALINO_CACHE, else
   *  COURSIER_CACHE (used as-is, laid out as `<root>/https/<host>/...`),
   *  else coursier's platform default. */
  def coursierCacheRoot: Path =
    envOpt("SCALINO_CACHE").orElse(envOpt("COURSIER_CACHE")).map(Paths.get(_)).getOrElse {
      val home = System.getProperty("user.home")
      if System.getProperty("os.name", "").contains("Mac") then Paths.get(home, "Library", "Caches", "Coursier", "v1")
      else if isWindows then Paths.get(envOpt("LOCALAPPDATA").getOrElse(s"$home\\AppData\\Local"), "Coursier", "Cache", "v1")
      else Paths.get(envOpt("XDG_CACHE_HOME").getOrElse(s"$home/.cache"), "coursier", "v1")
    }

  /** One locked jar. `path` is relative to the cache root (`https/<host>/...`)
   *  unless `local`, in which case it is an absolute path to an artifact that
   *  came from a `file:` repository (not reproducible; kept so the lock still
   *  yields a complete classpath on the machine that made it). */
  case class LockArtifact(path: String, url: Option[String], sha256: Option[String], local: Boolean)

  def lockKeyFor(deps: List[String], repositories: List[String]): String =
    ((if jsPlatform then List("platform=js") else Nil) ::: deps.sorted ::: repositories.sorted).mkString(",")

  private val Sha256K: Array[Int] = Array(
    0x428a2f98, 0x71374491, 0xb5c0fbcf, 0xe9b5dba5, 0x3956c25b, 0x59f111f1, 0x923f82a4, 0xab1c5ed5,
    0xd807aa98, 0x12835b01, 0x243185be, 0x550c7dc3, 0x72be5d74, 0x80deb1fe, 0x9bdc06a7, 0xc19bf174,
    0xe49b69c1, 0xefbe4786, 0x0fc19dc6, 0x240ca1cc, 0x2de92c6f, 0x4a7484aa, 0x5cb0a9dc, 0x76f988da,
    0x983e5152, 0xa831c66d, 0xb00327c8, 0xbf597fc7, 0xc6e00bf3, 0xd5a79147, 0x06ca6351, 0x14292967,
    0x27b70a85, 0x2e1b2138, 0x4d2c6dfc, 0x53380d13, 0x650a7354, 0x766a0abb, 0x81c2c92e, 0x92722c85,
    0xa2bfe8a1, 0xa81a664b, 0xc24b8b70, 0xc76c51a3, 0xd192e819, 0xd6990624, 0xf40e3585, 0x106aa070,
    0x19a4c116, 0x1e376c08, 0x2748774c, 0x34b0bcb5, 0x391c0cb3, 0x4ed8aa4a, 0x5b9cca4f, 0x682e6ff3,
    0x748f82ee, 0x78a5636f, 0x84c87814, 0x8cc70208, 0x90befffa, 0xa4506ceb, 0xbef9a3f7, 0xc67178f2
  )

  /** Hand-rolled SHA-256 (FIPS 180-4): this toolchain's javalib has no
   *  java.security.MessageDigest, and the digest must match what Nix's
   *  fetchurl computes over the same bytes. */
  def sha256Hex(data: Array[Byte]): String =
    val h = Array(0x6a09e667, 0xbb67ae85, 0x3c6ef372, 0xa54ff53a, 0x510e527f, 0x9b05688c, 0x1f83d9ab, 0x5be0cd19)
    // message || 0x80 || zero pad || 64-bit big-endian bit length, to a multiple of 64 bytes
    val padded = new Array[Byte]((data.length + 9 + 63) / 64 * 64)
    System.arraycopy(data, 0, padded, 0, data.length)
    padded(data.length) = 0x80.toByte
    val bitLen = data.length.toLong * 8
    for k <- 0 until 8 do padded(padded.length - 1 - k) = ((bitLen >>> (8 * k)) & 0xff).toByte
    val w = new Array[Int](64)
    for block <- 0 until padded.length / 64 do
      for t <- 0 until 16 do
        val o = block * 64 + t * 4
        w(t) = ((padded(o) & 0xff) << 24) | ((padded(o + 1) & 0xff) << 16) | ((padded(o + 2) & 0xff) << 8) | (padded(o + 3) & 0xff)
      for t <- 16 until 64 do
        val s0 = Integer.rotateRight(w(t - 15), 7) ^ Integer.rotateRight(w(t - 15), 18) ^ (w(t - 15) >>> 3)
        val s1 = Integer.rotateRight(w(t - 2), 17) ^ Integer.rotateRight(w(t - 2), 19) ^ (w(t - 2) >>> 10)
        w(t) = w(t - 16) + s0 + w(t - 7) + s1
      var a = h(0); var b = h(1); var c = h(2); var d = h(3)
      var e = h(4); var f = h(5); var g = h(6); var hh = h(7)
      for t <- 0 until 64 do
        val bigS1 = Integer.rotateRight(e, 6) ^ Integer.rotateRight(e, 11) ^ Integer.rotateRight(e, 25)
        val ch = (e & f) ^ (~e & g)
        val t1 = hh + bigS1 + ch + Sha256K(t) + w(t)
        val bigS0 = Integer.rotateRight(a, 2) ^ Integer.rotateRight(a, 13) ^ Integer.rotateRight(a, 22)
        val maj = (a & b) ^ (a & c) ^ (b & c)
        val t2 = bigS0 + maj
        hh = g; g = f; f = e; e = d + t1; d = c; c = b; b = a; a = t1 + t2
      h(0) += a; h(1) += b; h(2) += c; h(3) += d; h(4) += e; h(5) += f; h(6) += g; h(7) += hh
    h.map(x => (0 until 8).map(k => Integer.toHexString((x >>> (28 - 4 * k)) & 0xf)).mkString).mkString

  private def sha256Hex(p: Path): String = sha256Hex(Files.readAllBytes(p))

  private def lockArtifactFor(classpathEntry: String): LockArtifact =
    val abs = Paths.get(classpathEntry).toAbsolutePath.normalize
    val root = coursierCacheRoot.toAbsolutePath.normalize
    val rel: Option[String] =
      if abs.startsWith(root) then Some(root.relativize(abs).toString)
      else
        val s = abs.toString
        List("/https/", "/http/").map(s.indexOf(_)).filter(_ >= 0).minOption.map(i => s.substring(i + 1))
    rel.filter(r => r.startsWith("https/") || r.startsWith("http/")) match
      case Some(r) =>
        val slash = r.indexOf('/')
        LockArtifact(r, Some(r.substring(0, slash) + "://" + r.substring(slash + 1)), Some(sha256Hex(abs)), false)
      case None =>
        System.err.println(Color.warn(s"scalino: warning: $abs is not from a remote repository -- lock entry is machine-local"))
        LockArtifact(abs.toString, None, None, true)

  private var lockCache: Option[Map[String, List[LockArtifact]]] = None
  // per set: the roots (`module:requested`) and each artifact (`module:version`) with its dependencies
  private var lockGraphs: Map[String, (List[String], List[(String, List[String])])] = Map.empty

  /** What `scalino.lock.json` has in "version": 1 had no dependency graphs. */
  val LockVersion = 2

  /** The dependency graph `scalino deps lock` recorded for a set, if any. */
  def lockedGraph(key: String): Option[(List[String], List[(String, List[String])])] =
    loadLock()
    lockGraphs.get(key)

  /** Parsed `scalino.lock.json` (dependency-set key -> artifacts in classpath
   *  order); empty if the file doesn't exist. */
  def loadLock(): Map[String, List[LockArtifact]] =
    lockCache.getOrElse {
      val p = Paths.get(LockFileName)
      val parsed =
        if !Files.exists(p) then Map.empty[String, List[LockArtifact]]
        else
          try
            def obj(a: Any): Map[String, Any] = a.asInstanceOf[Map[String, Any]]
            def arr(a: Any): List[Any] = a.asInstanceOf[List[Any]]
            def strs(a: Any): List[String] = arr(a).map(_.asInstanceOf[String])
            val doc = obj(new MiniJsonParser(readFile(p)).parseDocument())
            val version = doc.get("version").collect { case d: Double => d.toInt }.getOrElse(0)
            if version > LockVersion then
              fail(s"$LockFileName is version $version, from a newer scalino: upgrade scalino (`scalino upgrade`)")
            val sets = obj(doc("sets"))
            lockGraphs = sets.toList.flatMap { case (key, set) =>
              obj(set).get("graph").map(obj).map(g => key -> (strs(g("roots")), obj(g("dependencies")).toList.sortBy(_._1).map((a, ds) => a -> strs(ds))))
            }.toMap
            sets.map { case (key, set) =>
              key -> arr(obj(set)("artifacts")).map { a =>
                val m = obj(a)
                LockArtifact(
                  m("path").asInstanceOf[String],
                  m.get("url").map(_.asInstanceOf[String]),
                  m.get("sha256").map(_.asInstanceOf[String]),
                  m.get("local").contains(true)
                )
              }
            }
          catch
            case e: BuildFailed => throw e
            case scala.util.control.NonFatal(e) => fail(s"$LockFileName: malformed (${e.getMessage}) -- regenerate with `scalino deps lock`")
      lockCache = Some(parsed)
      parsed
    }

  private def lockedClasspath(key: String): Option[String] =
    loadLock().get(key).flatMap { arts =>
      val root = coursierCacheRoot
      val paths = arts.map(a => if a.local then Paths.get(a.path) else root.resolve(a.path))
      val missing = paths.filterNot(Files.exists(_))
      if missing.isEmpty then Some(paths.map(_.toString).mkString(CP_SEP))
      else if offlineMode then
        fail(s"offline: ${missing.size} artifact(s) from $LockFileName missing under $root, e.g. ${missing.head} " +
          "-- pre-populate the cache (SCALINO_CACHE) from the lockfile")
      else None // not downloaded yet: fall back to a normal `cs fetch`
    }

  /** The `-sources.jar`s `setup-ide` wants (see `fetchSourcesBestEffort`), recorded in the lock so
   *  an external fetcher can place them next to the classes jars, where scalino-lsp looks. Best-effort. */
  private def csFetchSourceJars(deps: List[String], repositories: List[String]): List[String] =
    val repoFlags = repositories.flatMap(r => List("-r", r))
    val (code, out) = runCaptureStdout(
      tool("scalino-cs") :: "fetch" :: deps.map(toCoursierCoord) ::: repoFlags ::: List("--classifier", "sources"))
    if code != 0 then
      System.err.println(Color.warn(s"scalino: warning: no sources jars recorded for ${deps.mkString(", ")} (not all are published)"))
      Nil
    else out.linesIterator.map(_.trim).filter(_.nonEmpty).toList

  /** `scalino deps lock [sources...]`: resolves every dependency set the other
   *  commands would resolve (main, test.dep, compile-only; with and without
   *  test/ sources' directives) and writes `scalino.lock.json`. */
  def handleLock(args: Array[String]): Unit =
    val o = defaultToCwd(parseRunOpts(args))
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val allExpanded = expandSources(o.sources)
    if allExpanded.isEmpty then die("no .scala files found")
    val (mainSources, _) = partitionSources(allExpanded)

    // key -> (dependencies, repositories, is it a Scala.js set). The sets are the ones the builds resolve: for
    // Scala.js `jsBaseDeps` come with them, test and main dependencies are one set, and a `jsClient` has its own.
    val groups = scala.collection.mutable.LinkedHashMap.empty[String, (List[String], List[String], Boolean)]
    def addSet(ds: List[String], repos: List[String], js: Boolean): Unit =
      val saved = jsPlatform
      jsPlatform = js
      try groups.getOrElseUpdate(lockKeyFor(ds, repos), (ds, repos, js))
      finally jsPlatform = saved
    for srcs <- List(mainSources, allExpanded).filter(_.nonEmpty) do
      val d0 = parseDirectives(srcs)
      val platform = resolvePlatform(d0, o)
      val filtered = forPlatform(srcs, platform)
      val own = if filtered.size == srcs.size then d0 else parseDirectives(filtered)
      // `dependsOn` modules: the root resolves its deps with theirs, each module its closure's (Modules.classpathOf)
      val modules = try Modules.resolve(own, filtered, platform) catch case BuildFailed(msg) => die(msg)
      val d = Modules.withUpstream(own, modules)
      val repos = (d.repositories ++ o.cliRepositories).distinct
      def addModuleSets(ms: List[Modules.Module], js: Boolean): Unit =
        for m <- ms do
          val closure = m.closure.map(_.directives)
          val mRepos = (closure.flatMap(_.repositories) ++ o.cliRepositories).distinct
          val deps = closure.flatMap(_.deps).distinct
          if js then addSet((jsBaseDeps ++ deps).distinct, mRepos, true)
          else if deps.nonEmpty then addSet(deps, mRepos, false)
          if m.directives.compileOnlyDeps.nonEmpty then addSet(m.directives.compileOnlyDeps.distinct, (m.directives.repositories ++ o.cliRepositories).distinct, js)
      addModuleSets(modules, platform == "js")
      if platform == "js" then
        val base = jsBaseDeps ++ d.deps ++ o.cliDeps
        addSet(base.distinct, repos, true)
        if d.testDeps.nonEmpty then addSet((base ++ d.testDeps).distinct, repos, true)
        if d.compileOnlyDeps.nonEmpty || o.cliCompileOnlyDeps.nonEmpty then addSet((d.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, repos, true)
      else
        // `test` resolves the main and test dependencies together
        val main = (d.deps ++ o.cliDeps).distinct
        val test = if d.testDeps.nonEmpty then (main ++ d.testDeps).distinct else Nil
        for ds <- List(main, test, (d.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct) if ds.nonEmpty do
          addSet(ds, repos, false)
        // a jsClient is a Scala.js project of its own
        for dir <- d.jsClients do
          val (clientSources, _) = partitionSources(forPlatform(expandSources(Paths.get(dir) :: d.shared.map(Paths.get(_))), "js"))
          if clientSources.nonEmpty then
            val ownClient = parseDirectives(clientSources)
            val clientModules = try Modules.resolve(ownClient, clientSources, "js") catch case BuildFailed(msg) => die(msg)
            val cd = Modules.withUpstream(ownClient, clientModules)
            addSet((jsBaseDeps ++ cd.deps).distinct, (cd.repositories ++ o.cliRepositories).distinct, true)
            addModuleSets(clientModules, true)

    try
      val resolved = groups.toList.sortBy(_._1).map { case (key, (ds, repos, js)) =>
        System.err.println(Color.action(s"scalino: locking ${ds.mkString(", ")}"))
        jsPlatform = js
        try
          val cp = csFetchClasspath(ds, repos)
          // the POMs are in the cache now: the graph for `deps tree` costs no download
          val graph = Deps.toLock(Deps.resolveTree(ds, repos, s"graph of ${ds.mkString(", ")}"))
          (key, ds, repos, cp.split(CP_SEP).filter(_.nonEmpty).toList.map(lockArtifactFor), csFetchSourceJars(ds, repos).map(lockArtifactFor).filter(!_.local), graph)
        finally jsPlatform = false
      }
      def artifactJson(a: LockArtifact): String =
        val fields =
          List(Some("path" -> jsonStr(a.path)), a.url.map(u => "url" -> jsonStr(u)),
            a.sha256.map(h => "sha256" -> jsonStr(h)), Option.when(a.local)("local" -> "true")).flatten
        fields.map((k, v) => s"${jsonStr(k)}: $v").mkString("{", ", ", "}")
      def artifactsJson(arts: List[LockArtifact]): String =
        if arts.isEmpty then "[]"
        else arts.map(a => "        " + artifactJson(a)).mkString("[\n", ",\n", "\n      ]")
      // one artifact a line, sorted, so a version change is a one-line diff
      def graphJson(g: (List[String], List[(String, List[String])])): String =
        val (roots, deps) = g
        val lines = deps.map((a, ds) => s"          ${jsonStr(a)}: ${jsonArr(ds)}")
        s"""{
           |        "roots": ${jsonArr(roots)},
           |        "dependencies": ${if lines.isEmpty then "{}" else lines.mkString("{\n", ",\n", "\n        }")}
           |      }""".stripMargin
      val setsJson = resolved.map { case (key, ds, repos, arts, srcs, graph) =>
        s"""    ${jsonStr(key)}: {
           |      "deps": ${jsonArr(ds)},
           |      "repositories": ${jsonArr(repos)},
           |      "artifacts": ${artifactsJson(arts)},
           |      "sources": ${artifactsJson(srcs)},
           |      "graph": ${graphJson(graph)}
           |    }""".stripMargin
      }
      val json =
        s"""{
           |  "version": $LockVersion,
           |  "scalino": ${jsonStr(BuildInfo.scalinoVersion)},
           |  "sets": {
           |${setsJson.mkString(",\n")}
           |  }
           |}
           |""".stripMargin
      Files.write(Paths.get(LockFileName), json.getBytes("UTF-8"))
      println(s"Wrote $LockFileName (${resolved.map(_._4.size).sum} artifacts in ${resolved.size} dependency set(s))")
    catch case BuildFailed(msg) => exitBuildFailure(msg)

  /** Just enough JSON to read back `scalino.lock.json`: objects -> Map,
   *  arrays -> List, strings, numbers (Double), booleans, null. */
  /** `MiniJsonParser` on a whole document (also `scalino publish`'s Central Portal responses). */
  def parseJson(s: String): Any = new MiniJsonParser(s).parseDocument()

  private final class MiniJsonParser(s: String):
    private var i = 0

    private def err(msg: String): Nothing = throw new IllegalArgumentException(s"$msg at offset $i")
    private def ws(): Unit = while i < s.length && s(i).isWhitespace do i += 1
    private def peek: Char = if i < s.length then s(i) else err("unexpected end of input")

    def parseDocument(): Any =
      val v = value()
      ws()
      if i != s.length then err("trailing data")
      v

    private def value(): Any =
      ws()
      peek match
        case '{' => obj()
        case '[' => arr()
        case '"' => str()
        case 't' => lit("true", true)
        case 'f' => lit("false", false)
        case 'n' => lit("null", null)
        case _ => num()

    private def lit(word: String, v: Any): Any =
      if !s.startsWith(word, i) then err(s"expected $word")
      i += word.length
      v

    private def num(): Double =
      val start = i
      while i < s.length && "+-0123456789.eE".indexOf(s(i)) >= 0 do i += 1
      if start == i then err("unexpected character")
      s.substring(start, i).toDouble

    private def str(): String =
      i += 1
      val sb = new StringBuilder
      while peek != '"' do
        if s(i) == '\\' then
          i += 1
          peek match
            case 'n' => sb.append('\n')
            case 't' => sb.append('\t')
            case 'r' => sb.append('\r')
            case 'b' => sb.append('\b')
            case 'f' => sb.append('\f')
            case 'u' =>
              sb.append(Integer.parseInt(s.substring(i + 1, i + 5), 16).toChar)
              i += 4
            case c => sb.append(c)
        else sb.append(s(i))
        i += 1
      i += 1
      sb.toString

    private def arr(): List[Any] =
      i += 1
      ws()
      if peek == ']' then { i += 1; Nil }
      else
        val b = List.newBuilder[Any]
        var more = true
        while more do
          b += value()
          ws()
          peek match
            case ',' => i += 1
            case ']' => i += 1; more = false
            case _ => err("expected ',' or ']'")
        b.result()

    private def obj(): Map[String, Any] =
      i += 1
      ws()
      if peek == '}' then { i += 1; Map.empty }
      else
        val b = Map.newBuilder[String, Any]
        var more = true
        while more do
          ws()
          if peek != '"' then err("expected string key")
          val k = str()
          ws()
          if peek != ':' then err("expected ':'")
          i += 1
          b += k -> value()
          ws()
          peek match
            case ',' => i += 1
            case '}' => i += 1; more = false
            case _ => err("expected ',' or '}'")
        b.result()

  /** Best-effort: fetches `-sources.jar` classifiers for `deps` (transitively) into the coursier
   *  cache, as siblings of the classes jars, where go-to-definition into library sources
   *  (patches/scala3-0014) looks. Never fails the caller; a library without sources just doesn't
   *  resolve. Only called from `setup-ide`, once per dependency set (tracked by a marker file, as
   *  it is a separate round-trip from `resolveDeps`). */
  def fetchSourcesBestEffort(deps: List[String], cacheDir: Path, repositories: List[String] = Nil): Unit =
    if deps.nonEmpty then
      try
        Files.createDirectories(cacheDir)
        // The exclusion list is part of the key: a classpath cached under an older list is stale.
        val platformKey = if jsPlatform then List("platform=js") else List(s"exclude=${hashKey(excludedArtifacts.mkString(","))}")
        val key = sanitizeKey((platformKey ::: deps.sorted ::: repositories.sorted).mkString(","))
        val marker = cacheDir.resolve(s"deps-$key.sources-fetched")
        if !offlineMode && !Files.exists(marker) then
          val cs = tool("scalino-cs")
          val coords = deps.map(toCoursierCoord)
          val repoFlags = repositories.flatMap(r => List("-r", r))
          System.err.println(Color.action(s"scalino: fetching sources for ${deps.mkString(", ")} (best-effort, for go-to-definition)"))
          runCaptureStdout(cs :: "fetch" :: coords ::: repoFlags ::: List("--classifier", "sources"))
          Files.write(marker, Array.emptyByteArray)
      catch case scala.util.control.NonFatal(_) => ()

  /** Like `fetchSourcesBestEffort`, for the vendored scala-library/scala3-library jars
   *  (`dist/lib/scala-library-$scalaVersion.jar`, ...), which never go through `resolveDeps`
   *  (see `excludedArtifacts`). patches/scala3-0014 looks for `<jar>-sources.jar` next to the jar on
   *  the classpath, so the sources jar is placed in `dist/lib` under that name. Best-effort, and
   *  marker-gated once per `dist`.
   */
  def fetchStdlibSourcesBestEffort(): Unit =
    try
      val libDir = Paths.get(dist, "lib")
      Files.createDirectories(libDir)
      val marker = libDir.resolve(s".stdlib-sources-fetched-${BuildInfo.scalaVersion}")
      if !offlineMode && !Files.exists(marker) then
        val cs = tool("scalino-cs")
        val artifacts = List(
          ("org.scala-lang", "scala-library"),
          ("org.scala-lang", "scala3-library_3")
        )
        for (group, name) <- artifacts do
          val jarName = s"$name-${BuildInfo.scalaVersion}.jar"
          val destSourcesJar = libDir.resolve(s"$name-${BuildInfo.scalaVersion}-sources.jar")
          if Files.exists(libDir.resolve(jarName)) && !Files.exists(destSourcesJar) then
            val (code, path) = runCaptureStdout(
              List(cs, "fetch", "--classifier", "sources", "--intransitive", s"$group:$name:${BuildInfo.scalaVersion}")
            )
            if code == 0 then
              path.linesIterator.map(_.trim).find(_.nonEmpty).foreach { fetched =>
                Files.copy(Paths.get(fetched), destSourcesJar, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
              }
        Files.write(marker, Array.emptyByteArray)
    catch case scala.util.control.NonFatal(_) => ()

  // Entry-point detection, scala-cli/Mill-style: scan the compiled .class files (scalino-dotc emits
  // them alongside .nir) for a `public static void main(String[])`, parsing the classfile format
  // directly. `@main def`, `extends App` and a hand-written `def main` all lower to this static
  // forwarder shape, and unlike a text scan it can't misfire on braces in strings/comments.

  private val classMagic = 0xCAFEBABEL

  private class ClassReader(bytes: Array[Byte]):
    private var pos = 0
    def u1(): Int = { val v = bytes(pos) & 0xFF; pos += 1; v }
    def u2(): Int = { val hi = u1(); val lo = u1(); (hi << 8) | lo }
    def u4(): Long = { val hi = u2().toLong; val lo = u2().toLong; (hi << 16) | lo }
    def skip(n: Int): Unit = pos += n
    def bytesOf(n: Int): Array[Byte] = { val r = bytes.slice(pos, pos + n); pos += n; r }

  /** Parses just enough of a classfile (constant pool, access flags, method table) to tell
   *  whether it declares a public static `main(String[]): Unit`, and its name. */
  def scanClassFile(bytes: Array[Byte]): Option[String] =
    try
      val r = ClassReader(bytes)
      if r.u4() != classMagic then return None
      r.skip(4) // minor + major version
      val cpCount = r.u2()
      // Constant-pool entries are 1-indexed; Long/Double (tags 5/6) take two indices. Only Utf8 and
      // Class entries are looked up afterwards, so only those are retained.
      val utf8 = new Array[String](cpCount)
      val classNameIdx = new Array[Int](cpCount)
      var i = 1
      while i < cpCount do
        val tag = r.u1()
        tag match
          case 1 => // Utf8
            val len = r.u2()
            utf8(i) = new String(r.bytesOf(len), "UTF-8")
          case 7 => classNameIdx(i) = r.u2() // Class: name_index
          case 8 | 16 | 19 | 20 => r.skip(2) // String/MethodType/Module/Package
          case 15 => r.skip(3) // MethodHandle
          case 3 | 4 => r.skip(4) // Integer/Float
          case 5 | 6 => r.skip(8); i += 1 // Long/Double: wide entry
          case 9 | 10 | 11 | 12 | 17 | 18 => r.skip(4) // Fieldref/Methodref/InterfaceMethodref/NameAndType/Dynamic/InvokeDynamic
          case _ => return None // unrecognized tag -- bail rather than misparse
        i += 1
      r.skip(2) // access_flags
      val thisClassIdx = r.u2()
      r.skip(2) // super_class
      val ifaceCount = r.u2()
      r.skip(2 * ifaceCount)
      val fieldCount = r.u2()
      def skipMember(): Unit =
        r.skip(6) // access_flags, name_index, descriptor_index
        val attrCount = r.u2()
        for _ <- 0 until attrCount do
          r.skip(2) // attribute_name_index
          val len = r.u4()
          r.skip(len.toInt)
      for _ <- 0 until fieldCount do skipMember()
      val methodCount = r.u2()
      var hasMain = false
      for _ <- 0 until methodCount do
        val accessFlags = r.u2()
        val nameIdx = r.u2()
        val descIdx = r.u2()
        val attrCount = r.u2()
        for _ <- 0 until attrCount do
          r.skip(2)
          val len = r.u4()
          r.skip(len.toInt)
        val isPublicStatic = (accessFlags & 0x0001) != 0 && (accessFlags & 0x0008) != 0
        if isPublicStatic && utf8(nameIdx) == "main" && utf8(descIdx) == "([Ljava/lang/String;)V" then
          hasMain = true
      if !hasMain then None
      else Some(utf8(classNameIdx(thisClassIdx)).replace('/', '.'))
    catch case _: Exception => None

  /** The distinct classes, in first-seen order, declaring a public static `main(String[])` among the
   *  `.class` files under `classesDir` (scalino-dotc's `-d` output). */
  def findMainClasses(classesDir: Path): List[String] =
    def walk(dir: Path): List[Path] =
      val entries = Option(dir.toFile.listFiles()).map(_.toList).getOrElse(Nil).sortBy(_.getName)
      entries.flatMap(f => if f.isDirectory then walk(f.toPath) else if f.getName.endsWith(".class") then List(f.toPath) else Nil)
    val found = scala.collection.mutable.LinkedHashSet.empty[String]
    for f <- walk(classesDir) do
      scanClassFile(Files.readAllBytes(f)).foreach(found.+=)
    found.toList

  // NIR fallback for the entry-point/test-discovery scan above: a self-hosted scalino-dotc has no
  // JVM backend and writes no .class files (docs/findings.md, self-hosting), so the classfile
  // scanner finds nothing. NIR is flat and post-erasure, close to a classfile, so the same
  // heuristic is applied to `nir.Defn`/`nir.Sig`. Used only when `classesDir` has no `.class` files.

  private def walkNirFiles(dir: Path): List[Path] =
    val entries = Option(dir.toFile.listFiles()).map(_.toList).getOrElse(Nil).sortBy(_.getName)
    entries.flatMap(f => if f.isDirectory then walkNirFiles(f.toPath) else if f.getName.endsWith(".nir") then List(f.toPath) else Nil)

  /** Deserializes one `.nir` file. A stale/corrupt/unreadable file is skipped (empty result), as
   *  in the classfile reader. */
  private def readNirDefns(f: Path): Seq[snir.Defn] =
    try
      val dir = VirtualDirectory.local(f.getParent)
      deserializeBinary(dir, Paths.get(f.getFileName.toString))
    catch case _: Exception => Nil

  /** Does this `Defn.Define` declare `main(Array[String]): Unit` with no receiver, the shape
   *  nscplugin lowers an object's `@main def`/`extends App`/`def main` to: a synthetic top-level
   *  *class* (not the module) with a plain `(Array[String]) => Unit` signature and no `this`.
   *  The module's own instance `main` (`this` first) is a different definition in another file. */
  private def isNirMainDefine(d: snir.Defn.Define): Boolean =
    (d.ty.args match
      case Seq(snir.Type.Array(snir.Type.Ref(snir.Global.Top("java.lang.String"), _, _), _)) => d.ty.ret == snir.Type.Unit
      case _ => false)
    && (try
      d.name.sig.unmangled match
        case snir.Sig.Method(id, _, _) => id == "main"
        case _                         => false
      catch case _: Exception => false)

  /** NIR equivalent of `findMainClasses`: one top-level *class* (never a module, see
   *  `isNirMainDefine`) per `.nir` file declaring a matching `main`, by its dollar-free name. */
  def findMainClassesNir(classesDir: Path): List[String] =
    val found = scala.collection.mutable.LinkedHashSet.empty[String]
    for f <- walkNirFiles(classesDir) do
      val defns = readNirDefns(f)
      defns.collectFirst { case c: snir.Defn.Class => c }.foreach { c =>
        if defns.exists { case d: snir.Defn.Define => isNirMainDefine(d); case _ => false } then found += c.name.id
      }
    found.toList

  def detectMainClass(classesDir: Path, explicit: Option[String]): String =
    explicit.getOrElse {
      val candidates =
        if walkClassFiles(classesDir).nonEmpty then findMainClasses(classesDir)
        else findMainClassesNir(classesDir)
      candidates match
        case List(one) => one
        case Nil => fail("no entry point found (looked for a compiled `public static void main(String[])`) -- pass --main-class")
        case many => fail(s"multiple possible entry points found (${many.sorted.mkString(", ")}) -- pass --main-class to pick one (`package` takes several: --main-class ${many.sorted.mkString(",")})")
    }

  /** `--main-class Main` for `app.Main`: a name without a package picks the entry point of that
   *  name when there is a single one (editors' run buttons know the name, not the package). */
  def resolveMainClassName(classesDir: Path, name: String): String =
    if name.contains('.') then name
    else
      val candidates =
        if walkClassFiles(classesDir).nonEmpty then findMainClasses(classesDir)
        else findMainClassesNir(classesDir)
      if candidates.contains(name) then name
      else candidates.filter(_.endsWith("." + name)) match
        case List(one) => one
        case _ => name

  /** `explicit` as given to `--main-class`/`//> using mainClass`, possibly a comma-separated list. */
  def splitMainClasses(explicit: Option[String]): List[String] =
    explicit.toList.flatMap(_.split(",")).map(_.trim).filter(_.nonEmpty).distinct

  // `scalino test`: bridges sbt's test-interface (`sbt.testing.Framework`, which munit, utest,
  // scalatest and zio-test's native ports implement) without a JVM, reflection or sbt/ComRunner.
  // sbt-scala-native loads the framework on a JVM classloader for `.fingerprints()` and talks to
  // that process over a socket per test run; neither is available here. Instead:
  //
  //   1. Framework discovery: scan the test classpath's jars (structurally, with the classfile
  //      ancestry walk used for test discovery) for a concrete, public, no-arg-constructible
  //      class implementing `sbt.testing.Framework`.
  //   2. Fingerprint probing: `Framework#fingerprints()` (the marker superclass identifying a test
  //      class, object or plain class) is computed by the framework's own code at run time, and
  //      we can't run it at build time. So compile+link a throwaway "probe" binary through the
  //      normal pipeline that instantiates the frameworks and prints their fingerprints, run it
  //      and parse its output. Cached by framework classes + classpath, so one compile+link per
  //      project.
  //   3. Test discovery: scan the compiled test sources (classesDir) for classes whose ancestry
  //      (superclasses and interfaces, across classesDir and the jars) includes a fingerprint's
  //      marker superclass and matches `isModule`.
  //   4. Driver codegen: generate `ScalinoCliTestMain.scala`, which instantiates the frameworks by
  //      name (`new munit.Framework()`, no reflection) and builds `TaskDef`s from the discovered
  //      classes, compiled in with the user's sources. Instantiating test objects is then the
  //      framework's business (native ports use `@EnableReflectiveInstantiation`; the dummy
  //      `ClassLoader` passed to `Framework#runner` is never invoked).
  //
  // Gaps vs scala-cli: only `SubclassFingerprint` frameworks (munit/utest/scalatest/zio-test-sbt);
  // no `AnnotatedFingerprint` (JUnit4 `@Test` discovery, a compiler-plugin mechanism); only whole
  // classes are selected (`SuiteSelector`). `--` arguments go to the framework's `Runner`
  // untouched (munit/utest accept a `"*NameSubstring*"` filter, as in scala-cli).

  def readAllBytes(in: InputStream): Array[Byte] =
    val buf = new ByteArrayOutputStream()
    val tmp = new Array[Byte](8192)
    var n = in.read(tmp)
    while n != -1 do
      buf.write(tmp, 0, n)
      n = in.read(tmp)
    buf.toByteArray

  /** A superset of `scanClassFile`'s result: also the superclass/interface names (for ancestry
   *  walks) and enough to tell a Scala object from a plain class and detect a public no-arg
   *  constructor. */
  case class ClassInfo(
    thisClass: String,
    superClass: Option[String],
    interfaces: List[String],
    accessFlags: Int,
    isModule: Boolean,
    hasPublicNoArgCtor: Boolean
  )

  def analyzeClassFile(bytes: Array[Byte]): Option[ClassInfo] =
    try
      val r = ClassReader(bytes)
      if r.u4() != classMagic then return None
      r.skip(4)
      val cpCount = r.u2()
      val utf8 = new Array[String](cpCount)
      val classNameIdx = new Array[Int](cpCount)
      var i = 1
      while i < cpCount do
        val tag = r.u1()
        tag match
          case 1 =>
            val len = r.u2()
            utf8(i) = new String(r.bytesOf(len), "UTF-8")
          case 7 => classNameIdx(i) = r.u2()
          case 8 | 16 | 19 | 20 => r.skip(2)
          case 15 => r.skip(3)
          case 3 | 4 => r.skip(4)
          case 5 | 6 => r.skip(8); i += 1
          case 9 | 10 | 11 | 12 | 17 | 18 => r.skip(4)
          case _ => return None
        i += 1
      val accessFlags = r.u2()
      val thisClassIdx = r.u2()
      val superClassIdx = r.u2()
      val ifaceCount = r.u2()
      val ifaceIdxs = (0 until ifaceCount).map(_ => r.u2()).toList
      def className(classCpIdx: Int): String = utf8(classNameIdx(classCpIdx)).replace('/', '.')
      val thisClass = className(thisClassIdx)
      val superClass = if superClassIdx == 0 then None else Some(className(superClassIdx))
      val interfaces = ifaceIdxs.map(className)

      val fieldCount = r.u2()
      var isModule = false
      for _ <- 0 until fieldCount do
        val fAccess = r.u2()
        val fNameIdx = r.u2()
        val fDescIdx = r.u2()
        val attrCount = r.u2()
        for _ <- 0 until attrCount do
          r.skip(2)
          val len = r.u4()
          r.skip(len.toInt)
        val isStatic = (fAccess & 0x0008) != 0
        if isStatic && utf8(fNameIdx) == "MODULE$" then isModule = true

      val methodCount = r.u2()
      var hasPublicNoArgCtor = false
      for _ <- 0 until methodCount do
        val mAccess = r.u2()
        val mNameIdx = r.u2()
        val mDescIdx = r.u2()
        val attrCount = r.u2()
        for _ <- 0 until attrCount do
          r.skip(2)
          val len = r.u4()
          r.skip(len.toInt)
        val isPublic = (mAccess & 0x0001) != 0
        if isPublic && utf8(mNameIdx) == "<init>" && utf8(mDescIdx) == "()V" then hasPublicNoArgCtor = true

      Some(ClassInfo(thisClass, superClass, interfaces, accessFlags, isModule, hasPublicNoArgCtor))
    catch case _: Exception => None

  /** Every `.class` file under `dir`, recursively. Shared by main-class
   *  detection and test discovery. */
  def walkClassFiles(dir: Path): List[Path] =
    val entries = Option(dir.toFile.listFiles()).map(_.toList).getOrElse(Nil).sortBy(_.getName)
    entries.flatMap(f => if f.isDirectory then walkClassFiles(f.toPath) else if f.getName.endsWith(".class") then List(f.toPath) else Nil)

  def readClassFromJar(jarPath: String, internalDottedName: String): Option[Array[Byte]] =
    // Resource directories are on the classpath too. Opening one as a zip fails, and javalib's ZipFile
    // leaks the descriptor it opened: one per class looked up, until spawning clang fails with EBADF
    // (macOS rejects descriptors past OPEN_MAX in posix_spawn_file_actions_adddup2).
    if !new java.io.File(jarPath).isFile then None
    else
      try
        val zf = new java.util.zip.ZipFile(jarPath)
        try
          Option(zf.getEntry(internalDottedName.replace('.', '/') + ".class")).map(e => readAllBytes(zf.getInputStream(e)))
        finally zf.close()
      catch case _: Exception => None

  /** NIR equivalent of `analyzeClassFile`: the same `ClassInfo`, from a `Defn.Class`/`Defn.Module`'s
   *  `parent`/`traits` fields plus a same-file scan for a public no-arg constructor (`isCtor`,
   *  `!isPrivate`, one NIR-level arg: the implicit `this`). `accessFlags` stays `0`: only the
   *  jar-based `findFrameworkClasses` reads it, and jars always have `.class` files. */
  private def hasPublicNoArgCtorNir(selfTop: snir.Global.Top, defns: Seq[snir.Defn]): Boolean =
    defns.exists {
      case d: snir.Defn.Define =>
        d.name match
          case snir.Global.Member(owner, sig) if owner == selfTop =>
            (try sig.isCtor && !sig.isPrivate catch case _: Exception => false) && d.ty.args.size == 1
          case _ => false
      case _ => false
    }

  private def nirClassInfoOf(defns: Seq[snir.Defn]): Option[ClassInfo] =
    defns.collectFirst {
      case c: snir.Defn.Class =>
        ClassInfo(c.name.id, c.parent.map(_.id), c.traits.map(_.id).toList, accessFlags = 0, isModule = false, hasPublicNoArgCtorNir(c.name, defns))
      case m: snir.Defn.Module =>
        ClassInfo(m.name.id, m.parent.map(_.id), m.traits.map(_.id).toList, accessFlags = 0, isModule = true, hasPublicNoArgCtorNir(m.name, defns))
    }

  /** Resolves a dotted class name to its `ClassInfo`: the local output directory first (`.class`,
   *  else `.nir`), then each classpath jar in order. `isAssignable`'s ancestry walk starts in user
   *  code and typically ends in a dependency jar (`MySuite extends munit.FunSuite extends
   *  munit.Suite`). */
  def findClassInfo(name: String, classesDir: Path, jars: List[String]): Option[ClassInfo] =
    def inDir(dir: Path): Option[ClassInfo] =
      val localClass = dir.resolve(name.replace('.', java.io.File.separatorChar) + ".class")
      if Files.exists(localClass) then analyzeClassFile(Files.readAllBytes(localClass))
      else
        val localNir = dir.resolve(name.replace('.', java.io.File.separatorChar) + ".nir")
        if Files.exists(localNir) then nirClassInfoOf(readNirDefns(localNir)) else None
    // A classpath directory is an upstream module's output (cli/Modules.scala) or a resource directory.
    inDir(classesDir).orElse(jars.iterator.flatMap { j =>
      if Files.isDirectory(Paths.get(j)) then inDir(Paths.get(j)).iterator
      else readClassFromJar(j, name).iterator.flatMap(analyzeClassFile)
    }.nextOption())

  /** Does `startClass`'s ancestry (superclasses and, at every step, interfaces: Scala traits
   *  compile to interfaces and markers are often traits like `munit.Suite`) include `target`?
   *  Classfile-level substitute for `Class#isAssignableFrom`. */
  def isAssignable(startClass: String, target: String, classesDir: Path, jars: List[String]): Boolean =
    isAssignableVia(startClass, target, findClassInfo(_, classesDir, jars))

  def isAssignableVia(startClass: String, target: String, lookup: String => Option[ClassInfo]): Boolean =
    val visited = scala.collection.mutable.Set.empty[String]
    def go(name: String): Boolean =
      if name == target then true
      else if name == "java.lang.Object" || !visited.add(name) then false
      else
        lookup(name) match
          case None => false
          case Some(info) => info.superClass.exists(go) || info.interfaces.exists(go)
    go(startClass)

  private val sbtTestingFramework = "sbt.testing.Framework"

  /** Scans every class in `jars` for a concrete (public, non-abstract), no-arg-constructible
   *  implementor of `sbt.testing.Framework`, with no per-framework list. Synthetic classes
   *  (lambdas, anonymous, nested `$`-named) are skipped: entry points are plain top-level classes. */
  def findFrameworkClasses(jars: List[String]): List[String] =
    val found = scala.collection.mutable.LinkedHashSet.empty[String]
    for jar <- jars do
      try
        val zf = new java.util.zip.ZipFile(jar)
        try
          val entries = zf.entries()
          while entries.hasMoreElements do
            val e = entries.nextElement()
            if e.getName.endsWith(".class") && !e.getName.contains("$") then
              analyzeClassFile(readAllBytes(zf.getInputStream(e))).foreach { info =>
                val isPublic = (info.accessFlags & 0x0001) != 0
                val isAbstract = (info.accessFlags & 0x0400) != 0
                val isInterface = (info.accessFlags & 0x0200) != 0
                if isPublic && !isAbstract && !isInterface && info.hasPublicNoArgCtor
                   && info.thisClass != sbtTestingFramework
                   && isAssignable(info.thisClass, sbtTestingFramework, Paths.get("."), jars)
                then found += info.thisClass
              }
        finally zf.close()
      catch case _: Exception => ()
    found.toList

  /** A `SubclassFingerprint` a framework reported, as probed from a real instance (see above). */
  case class SubclassSpec(frameworkFqcn: String, superclassName: String, isModule: Boolean, requireNoArgConstructor: Boolean)

  def probeSourceFor(frameworkFqcns: List[String]): String =
    val entries = frameworkFqcns.map(fqcn => s"""    "$fqcn" -> new $fqcn()""").mkString(",\n")
    s"""object ScalinoCliProbeMain:
       |  def main(args: Array[String]): Unit =
       |    val fws: List[(String, sbt.testing.Framework)] = List(
       |$entries
       |    )
       |    for (name, fw) <- fws; fp <- fw.fingerprints() do
       |      fp match
       |        case s: sbt.testing.SubclassFingerprint =>
       |          println("SUB\\t" + name + "\\t" + s.superclassName() + "\\t" + s.isModule() + "\\t" + s.requireNoArgConstructor())
       |        case a: sbt.testing.AnnotatedFingerprint =>
       |          println("ANN\\t" + name + "\\t" + a.annotationName() + "\\t" + a.isModule())
       |        case _ => ()
       |""".stripMargin

  def parseProbeOutput(output: String): List[SubclassSpec] =
    output.linesIterator.flatMap { line =>
      line.split("\t") match
        case Array("SUB", fqcn, superclassName, isModule, requireNoArgCtor) =>
          List(SubclassSpec(fqcn, superclassName, isModule.toBoolean, requireNoArgCtor.toBoolean))
        case _ => Nil // ANN (AnnotatedFingerprint) or an unrecognized line -- not supported, see note above
    }.toList

  /** Compiles, links and runs the probe binary described above and parses its output into
   *  fingerprint specs, cached on disk by framework classes + resolved test classpath.
   *  `userClassesDir` (pass 1's output) is also on the probe's classpath so a project-local
   *  `sbt.testing.Framework` (picked with `--test-framework`; auto-detection only scans jars) resolves.
   *  That also links the project's reflectively instantiable classes (every munit suite), and with
   *  them whatever C library they call: the probe gets the test binary's C and linker flags
   *  (`nativeOpts`: `nativeLinking`, `nativePkgConfig`, ...) and clang, not its mode or GC. */
  def probeFingerprints(frameworkFqcns: List[String], testClasspath: String, cc: CompileClasspath, userClassesDir: Path, cacheDir: Path, logLevel: String, nativeOpts: => NativeOpts): List[SubclassSpec] =
    Files.createDirectories(cacheDir)
    val key = sanitizeKey(frameworkFqcns.sorted.mkString(",")) + "-" + hashKey(testClasspath)
    val cacheFile = cacheDir.resolve(s"probe-$key.tsv")
    if Files.exists(cacheFile) then parseProbeOutput(readFile(cacheFile))
    else
      val scratch = Paths.get(".scalino-build", "_scratch", "probe")
      Files.createDirectories(scratch)
      val probeSrc = scratch.resolve("ScalinoCliProbeMain.scala")
      Files.write(probeSrc, probeSourceFor(frameworkFqcns).getBytes("UTF-8"))
      val probeClasses = scratch.resolve("classes")
      val ccWithUserClasses = cc.copy(compileCp = s"$userClassesDir$CP_SEP${cc.compileCp}")
      compileToClasses(List(probeSrc), probeClasses, ccWithUserClasses, daemon = false)
      val linkDir = scratch.resolve("link")
      val linkCp = s"$probeClasses$CP_SEP$userClassesDir$CP_SEP${cc.nativelibsCp}$CP_SEP$testClasspath"
      val n = nativeOpts
      val probeOpts = NativeOpts(clang = n.clang, clangpp = n.clangpp)
      val perTargetClangs = if n.targetTriples.size == 1 then targetClangs(n) else Map.empty
      val (clang, clangpp) = hostClangs(n, perTargetClangs)
      // `test --native-target-triple`: the probe is linked like the tests, against the triple's sysroot and
      // static C libraries. It has the project's classes on its class path, so it links what they link, and
      // the machine may have none of it (a clean Ubuntu has no libcrypto to link, the sysroot does).
      val (probeTriple, hostFlags) = n.targetTriples match
        case List(t) =>
          (Some(t),
            List("--target-triple", t) ++ targetClangFlags(perTargetClangs) ++
              n.sysroots.flatMap(v => List("--sysroot", v)) ++
              n.libAddons.flatMap(v => List("--lib-addon", v)) ++
              n.ldPath.toList.flatMap(v => List("--ld-path", v)))
        case _ => windowsHostLink(probeOpts, linkCp)
      val probeFlags = hostFlags ++
        n.linking.flatMap(v => List("--linking", v)) ++
        n.compile.flatMap(v => List("--compile", v)) ++
        n.cCompile.flatMap(v => List("--c-compile", v)) ++
        n.cppCompile.flatMap(v => List("--cpp-compile", v))
      val linkExit = Progress.runTool(List(tool("scalino-linkdriver"), linkCp, linkDir.toString, "ScalinoCliProbeMain", clang, clangpp, logLevel) ++ probeFlags, "Looking for tests", phases = false)
      if linkExit != 0 then fail("linking the test-framework probe failed")
      val producedDir = probeTriple.fold(linkDir)(linkDir.resolve(_))
      val produced = List("ScalinoCliProbeMain.exe", "ScalinoCliProbeMain").map(producedDir.resolve).find(Files.exists(_)).getOrElse(producedDir.resolve("ScalinoCliProbeMain"))
      val actual = if Files.exists(produced) then produced else producedDir.resolve("sncliprobemain")
      if !Files.exists(actual) then fail(s"expected probe binary at $actual, not found")
      val (exit, out) = runCaptureStdout(if probeTriple.exists(Sysroot.isCosmo) then apeCommand(actual) else List(actual.toString))
      if exit != 0 then fail("test-framework probe binary failed to run")
      Files.write(cacheFile, out.getBytes("UTF-8"))
      parseProbeOutput(out)

  case class TestMatch(className: String, isModule: Boolean, frameworkFqcn: String, superclassName: String)

  /** Matches every compiled class under `classesDir` against `specs`, the frameworks' fingerprints.
   *  A module's reported name drops the trailing `$` (the module class carries the ancestry/`MODULE$`;
   *  sbt-testing's module fullyQualifiedName excludes it). */
  def discoverTestClasses(classesDir: Path, specs: List[SubclassSpec], jars: List[String]): List[TestMatch] =
    // Same NIR fallback as `detectMainClass`, when `classesDir` has no `.class` files: scan each
    // `.nir` file's top-level `Defn.Class`/`Defn.Module` (see `nirClassInfoOf`).
    val localInfos: List[ClassInfo] =
      if walkClassFiles(classesDir).nonEmpty then
        walkClassFiles(classesDir).flatMap(f => analyzeClassFile(Files.readAllBytes(f)))
      else
        walkNirFiles(classesDir).flatMap(f => nirClassInfoOf(readNirDefns(f)))
    matchTestClasses(localInfos, specs, findClassInfo(_, classesDir, jars))

  /** The matching half of `discoverTestClasses`: `localInfos` are the project's own classes, `lookup`
   *  resolves any class (project or dependency) for the ancestry walk. */
  def matchTestClasses(localInfos: List[ClassInfo], specs: List[SubclassSpec], lookup: String => Option[ClassInfo]): List[TestMatch] =
    val found = scala.collection.mutable.LinkedHashMap.empty[String, TestMatch]
    for info <- localInfos do
      val isModuleClass = info.thisClass.endsWith("$") && info.isModule
      val reportedName = if isModuleClass then info.thisClass.stripSuffix("$") else info.thisClass
      if !found.contains(reportedName) then
        specs
          .find(s => s.isModule == isModuleClass
                     && (s.isModule || !s.requireNoArgConstructor || info.hasPublicNoArgCtor)
                     && isAssignableVia(info.thisClass, s.superclassName, lookup))
          .foreach(s => found(reportedName) = TestMatch(reportedName, isModuleClass, s.frameworkFqcn, s.superclassName))
    found.values.toList

  /** Compiles the generated test driver against the tests (`testClasses`, pass 1's output) into a
   *  directory of its own, and returns it. Not into the tests' directory: pass 1 compiles that one
   *  without the driver, which removed the driver's classes at every run, so the build after it
   *  compiled the driver again and an unchanged `scalino test` linked again. On its own the driver
   *  is compiled when its text or a test class it names changes. */
  def compileTestDriver(driverSrc: Path, dirName: String, testClasses: Path, cc: CompileClasspath, options: List[String], incremental: Boolean, js: Boolean): Path =
    val driverClasses = Paths.get(".scalino-build", "_scratch", dirName)
    compileToClasses(List(driverSrc), driverClasses, cc.copy(compileCp = s"$testClasses$CP_SEP${cc.compileCp}"), options, incremental, js = js)
    driverClasses

  /** Generates `ScalinoCliTestMain.scala`: a statically instantiated `Framework` per distinct
   *  `frameworkFqcn` among `matches`, a `TaskDef` per test class (its `Fingerprint` looked up at run
   *  time from the framework's `fingerprints()` by the (superclassName, isModule) pair used to
   *  discover it), and a synchronous `Task.execute` drain loop tallying pass/fail/error/skipped. */
  def generateTestMain(matches: List[TestMatch]): String =
    val byFramework = matches.groupBy(_.frameworkFqcn).toList
    val groups = byFramework.zipWithIndex.map { case ((fqcn, ms), idx) =>
      val taskDefs = ms.map { m =>
        s"""      new sbt.testing.TaskDef(${'"'}${m.className}${'"'}, pick$idx(${'"'}${m.superclassName}${'"'}, ${m.isModule}), false, Array(new sbt.testing.SuiteSelector))"""
      }.mkString(",\n")
      s"""    val fw$idx: sbt.testing.Framework = new $fqcn()
         |    val fps$idx = fw$idx.fingerprints()
         |    def pick$idx(superclassName: String, isModule: Boolean): sbt.testing.Fingerprint =
         |      fps$idx.collectFirst { case s: sbt.testing.SubclassFingerprint if s.superclassName() == superclassName && s.isModule() == isModule => s }.get
         |    val taskDefs$idx: Array[sbt.testing.TaskDef] = Array(
         |$taskDefs
         |    )
         |    val runner$idx = fw$idx.runner(args, Array.empty[String], getClass.getClassLoader)
         |    var tasks$idx = runner$idx.tasks(taskDefs$idx)
         |    while tasks$idx.nonEmpty do
         |      tasks$idx = tasks$idx.flatMap(t => t.execute(handler, loggers))
         |    val summary$idx = runner$idx.done()
         |    if summary$idx != null && summary$idx.nonEmpty then println(summary$idx)""".stripMargin
    }.mkString("\n\n")

    s"""object ScalinoCliTestMain:
       |  def main(args: Array[String]): Unit =
       |    // Same NO_COLOR/CLICOLOR_FORCE/TERM=dumb/isatty convention as
       |    // scalino itself (cli/ScalinoCli.scala's own Color object) --
       |    // duplicated here, not shared, since this file is compiled as
       |    // a wholly separate program from the `scalino` binary itself.
       |    val colorOn =
       |      System.getenv("NO_COLOR") == null &&
       |      ((System.getenv("CLICOLOR_FORCE") != null && System.getenv("CLICOLOR_FORCE") != "0") ||
       |       (System.getenv("TERM") != "dumb" && scala.scalanative.posix.unistd.isatty(1) != 0))
       |    def paint(code: String, s: String): String = if colorOn then code + s + "\\u001b[0m" else s
       |    def red(s: String): String = paint("\\u001b[1;31m", s)
       |    def green(s: String): String = paint("\\u001b[1;32m", s)
       |
       |    val logger = new sbt.testing.Logger:
       |      def ansiCodesSupported(): Boolean = false
       |      def error(msg: String): Unit = System.err.println(msg)
       |      def warn(msg: String): Unit = System.err.println(msg)
       |      def info(msg: String): Unit = println(msg)
       |      def debug(msg: String): Unit = ()
       |      def trace(t: Throwable): Unit = t.printStackTrace()
       |    val loggers = Array[sbt.testing.Logger](logger)
       |
       |    var passed = 0
       |    var failed = 0
       |    var errored = 0
       |    var skipped = 0
       |    val handler = new sbt.testing.EventHandler:
       |      def handle(e: sbt.testing.Event): Unit =
       |        e.status() match
       |          case sbt.testing.Status.Success => passed += 1
       |          case sbt.testing.Status.Failure =>
       |            failed += 1
       |            println(red("FAILED: " + e.fullyQualifiedName()))
       |            if e.throwable().isDefined() then e.throwable().get().printStackTrace()
       |          case sbt.testing.Status.Error =>
       |            errored += 1
       |            println(red("ERROR: " + e.fullyQualifiedName()))
       |            if e.throwable().isDefined() then e.throwable().get().printStackTrace()
       |          case sbt.testing.Status.Skipped | sbt.testing.Status.Ignored | sbt.testing.Status.Pending | sbt.testing.Status.Canceled =>
       |            skipped += 1
       |
       |$groups
       |
       |    val summaryLine = "scalino: " + passed + " passed, " + failed + " failed, " + errored + " errored, " + skipped + " skipped"
       |    println(if failed > 0 || errored > 0 then red(summaryLine) else green(summaryLine))
       |    if failed > 0 || errored > 0 then sys.exit(1)
       |""".stripMargin

  // Source expansion: a directory argument (`scalino run .`) means every .scala file under it,
  // scala-cli-style, skipping hidden dirs and this tool's build-output dirs.

  // "vendor" is excluded: vendor/scala3 is a gitignored dotty checkout (~18k .scala files) that made
  // directory-arg commands hang for minutes.
  private val skipDirNames = Set(".scalino-build", "target", "out", "vendor")

  /** `fuzz/corpus` and `fuzz/artifacts`: `scalino fuzz`'s inputs, whatever their names. */
  private def isFuzzInputsDir(dir: Path): Boolean =
    val name = dir.getFileName.toString
    (name == "corpus" || name == "artifacts") && Option(dir.getParent).exists(p => Option(p.getFileName).exists(_.toString == "fuzz"))

  def collectScalaFiles(dir: Path): List[Path] =
    val entries = Option(dir.toFile.listFiles()).map(_.toList).getOrElse(Nil).sortBy(_.getName)
    entries.flatMap { f =>
      val name = f.getName
      if f.isDirectory then
        if name.startsWith(".") || skipDirNames(name) || isFuzzInputsDir(f.toPath) then Nil
        else collectScalaFiles(f.toPath)
      else if name.endsWith(".scala") then List(f.toPath)
      else Nil
    }

  /** Translates a scala-cli-style glob (`*` within a path segment, `**` across segments, `?` one
   *  char) to an anchored regex; `getPathMatcher("glob:...")` is unverified in this javalib port. */
  /** `--test-only`: a glob over the fully-qualified name; one without a dot also matches the bare
   *  class name (`CalcSuite` selects `app.CalcSuite`). */
  def testOnlyMatches(glob: String, className: String): Boolean =
    val re = globToRegex(glob)
    re.matches(className) || (!glob.contains('.') && re.matches(className.substring(className.lastIndexOf('.') + 1)))

  def globToRegex(glob: String): scala.util.matching.Regex =
    val sb = new StringBuilder("^")
    var i = 0
    while i < glob.length do
      glob(i) match
        case '*' =>
          if i + 1 < glob.length && glob(i + 1) == '*' then { sb.append(".*"); i += 1 }
          else sb.append("[^/]*")
        case '?' => sb.append("[^/]")
        case c if "\\.^$+{}()|[]".indexOf(c) >= 0 => sb.append('\\').append(c)
        case c => sb.append(c)
      i += 1
    sb.append("$")
    sb.toString.r

  /** `//> using exclude <pattern>`: does `pattern`, written in a source in directory `root`, drop
   *  `file`? Relative to `root` (scala-cli's project root, where its `project.scala` holds the
   *  directive), or absolute. A plain path names a file or a whole directory (`data`, `gen/old`); a
   *  glob (`*`, `**`, `?`) matches the file's path or any directory it is in (`gen*`, `**\/fixtures`). */
  def excludes(root: Path, pattern: String, file: Path): Boolean =
    val abs = file.toAbsolutePath.normalize()
    val isGlob = pattern.exists(c => c == '*' || c == '?')
    if !isGlob then
      val target = root.resolve(pattern).normalize()
      abs.startsWith(target)
    else
      val absolutePattern = pattern.startsWith("/") || (pattern.length > 2 && pattern(1) == ':')
      val re = globToRegex(pattern.replace('\\', '/'))
      def shown(p: Path): Option[String] =
        val s = if absolutePattern then Some(p.toString)
          else try Some(root.relativize(p).toString) catch case _: IllegalArgumentException => None // another drive
        s.map(_.replace(java.io.File.separatorChar, '/'))
      // the file itself, then each directory it is in
      // (for a relative pattern, only below `root`: it would show as "" and its parents as "..")
      Iterator.iterate(abs)(_.getParent)
        .takeWhile(p => p != null && (absolutePattern || (p.startsWith(root) && p != root)))
        .flatMap(shown).exists(re.matches)

  /** Applies `//> using file`/`files` (extra sources, relative to the declaring source's directory)
   *  and `//> using exclude` (see `excludes`) over the directory-expanded set. Only directives of
   *  sources already in `base` count; as in scala-cli, a `file`-referenced source's own directives
   *  are not expanded again. A file named in `roots` (the command line) is never excluded. */
  private def applyFileAndExcludeDirectives(base: List[Path], roots: List[Path] = Nil): List[Path] =
    val extraFiles = base.flatMap { src =>
      directiveValuesOf(src, "file", "files").map(f => src.toAbsolutePath.getParent.resolve(f).normalize())
    }
    val excludePatterns = base.flatMap(src => directiveValuesOf(src, "exclude").map(v => (src.toAbsolutePath.normalize().getParent, v)))
    // A `jsClient` directory is a project of its own (Scala.js), not part of the project declaring it.
    val clientDirs = base.flatMap(src => directiveValuesOf(src, "jsClient").map(directivePath(src, _)))
    // `shared`: sources the project and its jsClient have in common, files or directories
    val sharedFiles = base.flatMap(src => directiveValuesOf(src, "shared").map(directivePath(src, _))).flatMap(p =>
      if Files.isDirectory(p) then collectScalaFiles(p) else List(p))
    // A `dependsOn` directory (and whatever it depends on in turn) is a module of its own too. One the
    // command line names, or one holding it, stays: that is the module being built (or a cycle, which
    // Modules.resolve reports).
    val rootDirs = roots.map(_.toAbsolutePath.normalize)
    val moduleDirs = moduleDirsReachableFrom(base).filterNot(d => rootDirs.exists(_.startsWith(d)))
    // `./shared/A.scala` (from a directory scan) and the absolute path a directive gives are the same file
    val combined = (base ++ extraFiles ++ sharedFiles).distinctBy(_.toAbsolutePath.normalize)
      .filterNot(p => (clientDirs ++ moduleDirs).exists(d => p.toAbsolutePath.normalize.startsWith(d)))
    if excludePatterns.isEmpty then combined
    else
      val named = roots.filterNot(Files.isDirectory(_)).map(_.toAbsolutePath.normalize()).toSet
      combined.filterNot { p =>
        !named(p.toAbsolutePath.normalize()) && excludePatterns.exists((root, pattern) => excludes(root, pattern, p))
      }

  // `.sc` scripts (given as a file argument, not picked up from directories: a stray `build.sc` is
  // usually some other tool's): top-level statements, run in order, with the program arguments as
  // `args`. Compiled as a generated wrapper, `object <name>_sc { def main(args: Array[String]): Unit = {`
  // + the script + `}}`, the header on the script's first line so every line keeps its number; the
  // wrapper's path is mapped back to the script's in diagnostics.

  private val scriptOrigins = scala.collection.mutable.Map.empty[String, String]

  /** The object a script compiles to, whose `main` runs it: `hello.sc` -> `hello_sc`. */
  def scriptObjectName(script: Path): String =
    val base = script.getFileName.toString.stripSuffix(".sc")
    val id = base.map(c => if Character.isLetterOrDigit(c) || c == '_' then c else '_')
    (if id.isEmpty || id.head.isDigit then "_" + id else id) + "_sc"

  /** `paths` with every `.sc` script replaced by its (re)generated wrapper. */
  def wrapScripts(paths: List[Path]): List[Path] =
    paths.map { p =>
      if !p.getFileName.toString.endsWith(".sc") then p
      else
        val dir = Paths.get(".scalino-build", "scripts")
        Files.createDirectories(dir)
        val name = scriptObjectName(p)
        val wrapped = dir.resolve(s"$name.scala")
        val text = s"object $name { def main(args: Array[String]): Unit = { " + readFile(p) + "\n}}\n"
        // unchanged text keeps its mtime, so the incremental compile skips it
        if !Files.exists(wrapped) || readFile(wrapped) != text then Files.write(wrapped, text.getBytes("UTF-8"))
        scriptOrigins(wrapped.toString) = p.toString
        wrapped
    }

  /** Compiler output with the scripts' wrapper paths replaced by the scripts'. */
  def unwrapScriptPaths(out: String): String =
    scriptOrigins.foldLeft(out) { case (acc, (wrapped, orig)) => acc.replace(wrapped, orig) }

  private def directiveValuesOf(src: Path, keys: String*): List[String] =
    if !Files.exists(src) then Nil
    else readFile(src).linesIterator.filter(_.trim.startsWith("//>")).flatMap { rawLine =>
      directiveValues(rawLine.trim, keys*).getOrElse(Nil)
    }.toList

  /** Every directory reached from `sources` through `//> using dependsOn`, transitively (a module's
   *  own sources are scanned whole for theirs: over-approximating is harmless, each of those
   *  directories is a module of the build either way). */
  def moduleDirsReachableFrom(sources: List[Path]): List[Path] =
    val seen = scala.collection.mutable.LinkedHashSet.empty[Path]
    def visit(src: Path): Unit =
      for v <- directiveValuesOf(src, "dependsOn") do
        val dir = directivePath(src, v)
        if seen.add(dir) && Files.isDirectory(dir) then collectScalaFiles(dir).foreach(visit)
    sources.foreach(visit)
    seen.toList

  def expandSources(paths: List[Path]): List[Path] =
    paths.filter(Files.isDirectory(_)).foreach(noteScopeRoot)
    val base = paths.flatMap(p => if Files.isDirectory(p) then collectScalaFiles(p) else List(p)).distinct
    applyFileAndExcludeDirectives(base, paths)

  /** `--watching`/`--watching-path`: extra paths polled for mtime changes, walked like
   *  `collectScalaFiles` but keeping every file (they are arbitrary resources). */
  def expandWatchPaths(paths: List[Path]): List[Path] =
    def collectAll(dir: Path): List[Path] =
      val entries = Option(dir.toFile.listFiles()).map(_.toList).getOrElse(Nil).sortBy(_.getName)
      entries.flatMap { f =>
        val name = f.getName
        if f.isDirectory then
          if name.startsWith(".") || skipDirNames(name) then Nil else collectAll(f.toPath)
        else List(f.toPath)
      }
    paths.flatMap(p => if Files.isDirectory(p) then collectAll(p) else List(p))

  // Compilation scopes, scala-cli-style: a source is "main" unless it has a path segment named
  // "test" (a top-level `test/` folder or sbt-style `src/test/scala/...`) or is called
  // `<name>.test.scala`, wherever it is. `run`/`compile` build
  // only main: test sources use frameworks declared via `//> using test.dep`, which aren't on its
  // classpath. `scalino test` (handleTest) compiles both scopes together.

  // Anything under `src/main/` is main scope even if a package directory is called `test`
  // (`src/main/scala/app/test/Foo.scala` is `package app.test`).
  /** Directories named on the command line (or as modules) outside the working directory. */
  private val outsideScopeRoots = scala.collection.mutable.LinkedHashSet.empty[Path]

  private def noteScopeRoot(dir: Path): Unit =
    val abs = dir.toAbsolutePath.normalize
    if !abs.startsWith(Paths.get("").toAbsolutePath.normalize) then outsideScopeRoots += abs

  /** The path segments the scopes look at: the path from the working directory, or for a source
   *  outside it, from the parent of the directory it was found in (a file named on its own: its name).
   *  Never the absolute path: a project checked out under a directory called `test`, `bench` or
   *  `fuzz` is not all tests. (Sources found by walking a directory are absolute here: Scala Native's
   *  Path.toFile makes them so.) */
  private def scopeSegments(p: Path): List[String] =
    val abs = p.toAbsolutePath.normalize
    val cwd = Paths.get("").toAbsolutePath.normalize
    val rel =
      if abs.startsWith(cwd) then cwd.relativize(abs)
      else outsideScopeRoots.filter(abs.startsWith(_)).maxByOption(_.getNameCount) match
        case Some(root) => Option(root.getParent).fold(abs)(_.relativize(abs))
        case None => abs.getFileName
    rel.iterator().asScala.map(_.toString).toList

  def isTestSource(p: Path): Boolean =
    val segments = scopeSegments(p)
    val underSrcMain = segments.zip(segments.drop(1)).contains(("src", "main"))
    p.getFileName.toString.endsWith(".test.scala") || (!underSrcMain && segments.contains("test"))

  /** Benchmark scope, only `scalino bench` builds it: `<name>.bench.scala`, or a path segment named `bench`
   *  or `benches` (outside `src/main/`, as for tests). A benchmark under `test/` is a benchmark. */
  def isBenchSource(p: Path): Boolean =
    val segments = scopeSegments(p)
    val underSrcMain = segments.zip(segments.drop(1)).contains(("src", "main"))
    p.getFileName.toString.endsWith(".bench.scala") || (!underSrcMain && segments.exists(s => s == "bench" || s == "benches"))

  /** Fuzz scope, only `scalino fuzz` builds it: `<name>.fuzz.scala`, or a path segment named `fuzz` (outside
   *  `src/main/`, as for tests). The corpus and artifacts directories under `fuzz/` hold inputs, not sources. */
  def isFuzzSource(p: Path): Boolean =
    val segments = scopeSegments(p)
    val underSrcMain = segments.zip(segments.drop(1)).contains(("src", "main"))
    p.getFileName.toString.endsWith(".fuzz.scala") || (!underSrcMain && segments.contains("fuzz"))

  /** A source of a scope only its own command builds: a benchmark or a fuzz target. */
  def isOwnScopeSource(p: Path): Boolean = isBenchSource(p) || isFuzzSource(p)

  /** (main, test): benchmarks and fuzz targets are in neither. */
  def partitionSources(sources: List[Path]): (List[Path], List[Path]) =
    sources.filterNot(isOwnScopeSource).partition(s => !isTestSource(s))

  // Compile + link, mirroring bin/scalino-bootstrap with directive-resolved deps on the classpath.

  def readListFile(name: String): String = readFile(Paths.get(s"$dist/$name")).trim

  // compiler.cp/nativelibs.cp/nscplugin.jar.txt store dist-relative paths
  // (e.g. "lib/foo.jar") so dist/ stays relocatable -- resolve to absolute.
  def resolveCp(raw: String): String = raw.split(CP_SEP).map(e => s"$dist/$e").mkString(CP_SEP)

  /** javaBase/pluginJar/compileCp for a scalino-dotc invocation, shared by `buildBinary` and
   *  `handleSetupIde` so the IDE type-checks against the same classpath/flags as a build.
   *  `nativelibsCp` is returned undropped since `buildBinary` needs it unmodified for linking. */
  case class CompileClasspath(javaBase: String, pluginJar: String, compileCp: String, nativelibsCp: String)

  /** `-Xmacro-settings:javalibTasty=dist/lib/javalib-tasty.jar` (build/01b-build-patched-javalib.sh):
   *  the `.tasty` of scala-native's javalib, which its published jar omits.
   *  The macro interpreter reads JDK method bodies (`java.util.StringJoiner`,
   *  `java.net.URI`, ...) from it (`JavalibOverlay`). A setting, not a
   *  classpath entry: on the classpath, dotc would load javalib's classes
   *  in place of the JDK ones (`java.lang.Throwable`, ...). */
  def javalibTastyOptions: List[String] =
    val jar = s"$dist/lib/javalib-tasty.jar"
    if new java.io.File(jar).isFile then List(s"-Xmacro-settings:javalibTasty=$jar") else Nil

  def computeCompileClasspath(extraClasspath: String, extraCompileOnlyClasspath: String = ""): CompileClasspath =
    val javaBase = s"$dist/java.base.jar"
    val compilerCp = resolveCp(readListFile("compiler.cp"))
    val nativelibsCp = resolveCp(readListFile("nativelibs.cp"))
    val pluginJar = s"$dist/" + readListFile("nscplugin.jar.txt")
    // dist/lib/scalalib-retained.jar (build/03b-build-scalalib-retained.sh): scala-library recompiled
    // with dotc, so it has real TASTy and the macro interpreter can run List/Option/Seq bodies
    // (Interpreter.scala's resolveExternalDefTree) without an intrinsic per stdlib method.
    // Compile-only: ahead of the plain jar on this classpath, never on linkCp.
    val scalalibRetained = s"$dist/lib/scalalib-retained.jar"

    // `compilerCp`/`nativelibsCp` each carry a plain scalac-compiled scala-library jar. With
    // scalalibRetained's too, which one dotc resolves scala.Option etc. to (and so whether
    // resolveExternalDefTree finds a body) varied between identical runs, so drop the plain jar from
    // the compile classpath, UNLESS it is the pinned version's own `scala-library-<SCALA_VERSION>.jar`:
    // since Scala 3.8 that is the only place scala.caps/scala.compiletime/etc live
    // (`scala3-library_3` is a near-empty compat shim).
    def dropPlainScalaLibrary(cp: String): String =
      cp.split(CP_SEP).filterNot(j => j.matches(""".*/scala-library-[0-9.]+\.jar""") && !j.endsWith(s"/scala-library-${BuildInfo.scalaVersion}.jar")).mkString(CP_SEP)

    val compileCp =
      List(if new java.io.File(scalalibRetained).isFile then scalalibRetained else "", dropPlainScalaLibrary(compilerCp), dropPlainScalaLibrary(nativelibsCp), extraClasspath, extraCompileOnlyClasspath)
        .filter(_.nonEmpty).mkString(CP_SEP)

    CompileClasspath(javaBase, pluginJar, compileCp, nativelibsCp)

  /** What a Scala.js build always has on its class path: the Scala 3 library for Scala.js (its
   *  `scala-library`/`scalajs-scalalib` dependencies bring the TASTy and the `.sjsir`), the Scala.js
   *  library and the JDK port. Pinned to the linker's version: scalajs-javalib wouldn't link otherwise. */
  def jsBaseDeps: List[String] = List(
    s"org.scala-lang:scala3-library_sjs1_3:${BuildInfo.scalaVersion}",
    s"org.scala-js:scalajs-library_2.13:${BuildInfo.scalaJsVersion}",
    s"org.scala-js:scalajs-javalib:${BuildInfo.scalaJsVersion}"
  )

  /** `resolveDeps` for a Scala.js build. When the build needs nothing beyond `jsBaseDeps` and the toolchain ships
   *  them (`dist/jslibs.cp`, vendored by build/06-package.sh), the class path is simply that: no coursier, no
   *  network, so a hello world builds offline. A lockfile still wins, like everywhere else. */
  def resolveJsDeps(deps: List[String], cacheDir: Path, repositories: List[String] = Nil): String =
    val vendored = Paths.get(s"$dist/jslibs.cp")
    if deps.sorted == jsBaseDeps.sorted && Files.exists(vendored) && lockedClasspath(lockKeyFor(deps, repositories)).isEmpty then
      resolveCp(readListFile("jslibs.cp"))
    else resolveDeps(deps, cacheDir, repositories)

  /** `-scalajs` compiles against the dependencies alone: no native runtime libraries and no nscplugin.
   *  The JDK API still comes from `java.base.jar`. */
  def computeJsCompileClasspath(extraClasspath: String, extraCompileOnlyClasspath: String = ""): CompileClasspath =
    CompileClasspath(
      s"$dist/java.base.jar", "",
      List(extraClasspath, extraCompileOnlyClasspath).filter(_.nonEmpty).mkString(CP_SEP), "")

  // Incremental compilation: own implementation, not Zinc (design in docs/findings.md, remaining-work
  // item 7). Zinc takes its invalidation graph from a compiler bridge into dotc's symbol table,
  // which this project's vendor+patch approach avoids. Instead an approximate dependency graph is
  // built from source text: the top-level names each file declares, and which files mention them.
  //
  // On a rebuild: hash each source, diff against the last successful build's manifest, and compile
  // the changed files; the rest resolves from the .class/.tasty already in classesDir (on the compile
  // classpath). Like zinc, in rounds: scalino-dotc reports each compiled file's API hash
  // (`-Yscalino-api-hashes`, patch scala3-0083), and the files depending on one whose API changed
  // compile in the next round. A body edit compiles one file. The graph is the union of the
  // compiler's (the project classes a file's code uses, types included) and the source text's
  // (files mentioning a name a file declares). Files expanding macros, which can read any tree,
  // follow every change of what they depend on; files defining them make every change an API change.
  // After 4 rounds the rest of the transitive closure compiles at once.
  //
  // A whole-project fingerprint (compile classpath, scalac options, scalino-dotc's mtime) forces a
  // full rebuild when any of those change.

  /** `declaredNames`: top-level types, what the file's outputs are named after (purged by name).
   *  `terms`: its top-level `def`/`val`/`var`/`type`/`given` names, which only widen invalidation.
   *  From the compiler (`-Yscalino-api-hashes`, patch scala3-0083): `api`, the hash of what other files
   *  can see of this one ("" when unknown: any recompile counts as an API change); `flags`, `M` for a
   *  file defining macros, `U` for one expanding them; `classes`, its top-level classes; `deps`, the
   *  project classes its code uses, types included (a file calling `a.f.m` uses the class of `a.f`). */
  case class FileRecord(hash: String, pkg: String, declaredNames: List[String], terms: List[String] = Nil,
                        api: String = "", flags: String = "", classes: List[String] = Nil, deps: List[String] = Nil):
    def mentionable: List[String] = declaredNames ++ terms
    def definesMacros: Boolean = flags.contains('M')
    def expandsMacros: Boolean = flags.contains('U')

  private def splitList(s: String): List[String] = if s.isEmpty then Nil else s.split(",").toList

  /** A record's tab-separated fields after the source path, as `parseRecord` reads them. */
  private def recordFields(r: FileRecord): String =
    List(r.hash, r.pkg, r.declaredNames.mkString(","), r.terms.mkString(","), r.api, r.flags,
      r.classes.mkString(","), r.deps.mkString(",")).mkString("\t")

  private def parseRecord(parts: Array[String], at: Int): FileRecord =
    def field(i: Int) = parts.lift(at + i).getOrElse("")
    FileRecord(parts(at), parts(at + 1), splitList(parts(at + 2)), splitList(field(3)), field(4), field(5),
      splitList(field(6)), splitList(field(7)))
  case class IncrManifest(fingerprint: String, files: Map[String, FileRecord])

  // Top-level by convention, not indentation tracking. Missing a nested name only drops its edges
  // from the graph: the declaring file is still recompiled on its own changes, it just can't
  // ripple to files mentioning only that nested name.
  private val topLevelDeclRe =
    """(?m)^\s*(?:@\w+(?:\([^)]*\))?\s+)*(?:(?:final|sealed|abstract|open|case|private|protected|implicit|inline|transparent|opaque|infix)(?:\[\w+\])?\s+)*(?:class|trait|object|enum|given)\s+([A-Za-z_][A-Za-z0-9_]*)""".r
  // `@main def foo` makes dotc emit a synthetic top-level class `foo`
  // (foo.nir/foo.tasty) that no class/object declaration in the text names.
  private val mainMethodRe =
    """(?m)^\s*@main(?:\([^)]*\))?\s+(?:(?:private|protected|inline)\s+)*def\s+([A-Za-z_][A-Za-z0-9_]*)""".r
  private val packageRe ="""(?m)^\s*package\s+([A-Za-z0-9_.]+)""".r

  def extractPackage(text: String): String =
    packageRe.findFirstMatchIn(text).map(_.group(1)).getOrElse("")

  // Top-level terms, by the stricter convention that they start at column 0 (members are indented,
  // whether or not a file uses braces; so are the methods of a multi-line `extension` block, which
  // are missed). Compiled into `<File>$package`, which no source mentions, so
  // without these a file calling a top-level def would not be recompiled when that def changes.
  private val topLevelTermRe =
    """(?m)^(?:@\w+(?:\([^)]*\))?\s+)*(?:extension\s*(?:\[[^\]]*\]\s*)?\([^)]*\)\s*)?(?:(?:private|protected|inline|transparent|implicit|final|lazy|opaque|infix)(?:\[\w+\])?\s+)*(?:def|val|var|type|given)\s+([A-Za-z_][A-Za-z0-9_]*)""".r

  def extractTopLevelTerms(text: String): List[String] =
    topLevelTermRe.findAllMatchIn(text).map(_.group(1)).toList.distinct

  def extractDeclaredNames(text: String): List[String] =
    (topLevelDeclRe.findAllMatchIn(text).map(_.group(1)) ++
      mainMethodRe.findAllMatchIn(text).map(_.group(1))).toList.distinct

  /** Whole-project fingerprint of what isn't tracked per file (dependency classpath, scalac flags,
   *  the compiler binary): a change forces a full rebuild. */
  def computeFingerprint(cc: CompileClasspath, extraOptions: List[String]): String =
    val dotcMtime = Files.getLastModifiedTime(Paths.get(tool("scalino-dotc"))).toMillis
    hashKey(List(cc.compileCp, cc.javaBase, cc.pluginJar, extraOptions.mkString(" "), dotcMtime.toString).mkString(" "))

  /** Parses the manifest written by `saveManifest` (tab/newline-delimited, like the other on-disk
   *  caches). Any parse trouble (missing file, corrupt line, old format) is a cache miss: a full
   *  rebuild is always safe. */
  def loadManifest(path: Path): Option[IncrManifest] =
    try
      if !Files.exists(path) then None
      else
        readFile(path).linesIterator.toList match
          case fingerprint :: rest =>
            val files = rest.filter(_.nonEmpty).map { line =>
              val parts = line.split("\t", -1)
              parts(0) -> parseRecord(parts, 1)
            }.toMap
            Some(IncrManifest(fingerprint, files))
          case Nil => None
    catch case _: Exception => None

  def saveManifest(path: Path, m: IncrManifest): Unit =
    Files.createDirectories(Option(path.getParent).getOrElse(Paths.get(".")))
    val lines = m.fingerprint :: m.files.toList.map { case (p, r) => s"$p\t${recordFields(r)}" }
    Files.write(path, lines.mkString("\n").getBytes("UTF-8"))

  private def manifestPathFor(classesDir: Path): Path =
    classesDir.resolveSibling(classesDir.getFileName.toString + ".incr-manifest")

  // Upstream modules (cli/Modules.scala) are compiled by compileToClasses too, so a compile classpath
  // directory with a manifest beside it is one. What their manifests said at this directory's last
  // successful compile is kept in `<classesDir>.upstream`, one `<upstream dir>\t<manifest line>` per
  // file: the names declared in the upstream files that changed since then are this compile's
  // changed names from outside (see compileToClasses).

  private def upstreamSnapshotPathFor(classesDir: Path): Path =
    classesDir.resolveSibling(classesDir.getFileName.toString + ".upstream")

  /** Upstream file records by `<upstream dir>\t<source path>`. */
  private def upstreamRecords(compileCp: String, classesDir: Path): Map[String, FileRecord] =
    val self = classesDir.toAbsolutePath.normalize
    compileCp.split(CP_SEP).toList.filter(_.nonEmpty).map(Paths.get(_)).filter { d =>
      d.toAbsolutePath.normalize != self && Files.isDirectory(d) && Files.exists(manifestPathFor(d))
    }.flatMap { d =>
      loadManifest(manifestPathFor(d)).toList.flatMap(_.files.map { case (src, r) => s"$d\t$src" -> r })
    }.toMap

  private def loadUpstreamSnapshot(classesDir: Path): Option[Map[String, FileRecord]] =
    val path = upstreamSnapshotPathFor(classesDir)
    try
      if !Files.exists(path) then None
      else Some(readFile(path).linesIterator.filter(_.nonEmpty).map { line =>
        val parts = line.split("\t", -1)
        s"${parts(0)}\t${parts(1)}" -> parseRecord(parts, 2)
      }.toMap)
    catch case _: Exception => None

  private def saveUpstreamSnapshot(classesDir: Path, records: Map[String, FileRecord]): Unit =
    val path = upstreamSnapshotPathFor(classesDir)
    if records.isEmpty then Files.deleteIfExists(path)
    else
      val lines = records.toList.map { case (k, r) => s"$k\t${recordFields(r)}" }
      Files.write(path, lines.mkString("\n").getBytes("UTF-8"))

  /** Deletes what `classesDir` holds for the given (package, declared top-level names) pairs:
   *  `Name.class`/`Name.tasty`/`Name.nir` plus nested outputs (`Name$.class`, `Name$Inner.class`),
   *  matched by filename prefix. Called before recompiling the changed files (a renamed or removed
   *  class would otherwise stay on the link classpath) and for files dropped from the source set.
   *  Each package directory is listed once, whatever the number of names: listing it once per name
   *  made purging 40 files of a 6000-output package take longer than compiling them. */
  def purgeArtifacts(classesDir: Path, records: Iterable[(String, List[String])]): Unit =
    records.groupMap(_._1)(_._2).foreach { (pkg, nameLists) =>
      val dir = if pkg.isEmpty then classesDir else pkg.split("\\.").foldLeft(classesDir)(_.resolve(_))
      val names = nameLists.flatten.toSet
      // Outputs by the part of their name before the first `$` or `.`: a name's outputs all share
      // the first part of the name (`Fib$package` -> `Fib`), so only that bucket is checked.
      def stem(n: String): String =
        val i = n.indexWhere(c => c == '$' || c == '.')
        if i < 0 then n else n.substring(0, i)
      val byStem = names.groupBy(stem)
      if names.nonEmpty && Files.isDirectory(dir) then
        Option(dir.toFile.list()).foreach(_.foreach { file =>
          byStem.get(stem(file)).foreach { candidates =>
            if candidates.exists(n => file == s"$n.class" || file == s"$n.tasty" || file == s"$n.nir" || file == s"$n.sjsir" || file.startsWith(s"$n$$")) then
              Files.deleteIfExists(dir.resolve(file))
          }
        })
    }

  /** The scalino-dotc compile step, shared by `buildBinary` and `scalino test` (which compiles once
   *  to scan classfiles for test discovery before a mainClass exists). Incremental by default;
   *  `incremental = false` always recompiles fully (`--no-incremental`). `daemon`: compile through the
   *  warm `scalino-dotc --daemon` (cli/DotcDaemon.scala) unless it's turned off; false for one-off
   *  probe compiles, which would only start a daemon nobody reuses. */
  /** What a `compileToClasses` did: the compiler's output (script paths unwrapped) and the sources it
   *  compiled, a subset of those it was given (all of them on a full build). */
  final case class Compiled(output: String, compiled: List[Path])

  def compileToClasses(
    sources: List[Path],
    classesDir: Path,
    cc: CompileClasspath,
    extraOptions: List[String] = Nil,
    incremental: Boolean = true,
    js: Boolean = false,
    daemon: Boolean = true,
    // what the progress lines call it: "module core" for an upstream module (cli/Modules.scala)
    what: String = "project",
    // `scalino lint` prints the diagnostics itself: those of a failed compile unless `showErrors` is false too
    showDiagnostics: Boolean = true,
    showErrors: Boolean = true
  ): Compiled =
    val manifestPath = manifestPathFor(classesDir)
    val fingerprint = computeFingerprint(cc, extraOptions)
    val prev = if incremental then loadManifest(manifestPath) else None
    // Keyed by path.toString (not Path): the manifest is string-keyed (FileRecord/IncrManifest).
    val texts = sources.map(p => p.toString -> readFile(p)).toMap
    val curHash = texts.view.mapValues(hashKey).toMap
    // `<File>$package` is where dotc puts top-level defs/vals/types, so it
    // belongs to the file even though no declaration in the text names it.
    val curDeclared = texts.map { case (p, t) =>
      val base = Paths.get(p).getFileName.toString.stripSuffix(".scala").stripSuffix(".sc")
      p -> (extractDeclaredNames(t) :+ s"$base$$package").distinct
    }
    val curPkg = texts.view.mapValues(extractPackage).toMap
    val curTerms = texts.view.mapValues(extractTopLevelTerms).toMap
    val curMentionable = curDeclared.map { case (p, names) => p -> (names ++ curTerms(p)).distinct }

    val upstreamNow = upstreamRecords(cc.compileCp, classesDir)
    val upstreamPrev = if incremental && upstreamNow.nonEmpty then loadUpstreamSnapshot(classesDir) else None
    // Upstream files that were added, edited or removed since the last compile, as (before, now).
    val upstreamChanged: List[(Option[FileRecord], Option[FileRecord])] = upstreamPrev.toList.flatMap { before =>
      (before.keySet ++ upstreamNow.keySet).toList.filter(k => before.get(k).map(_.hash) != upstreamNow.get(k).map(_.hash))
        .map(k => (before.get(k), upstreamNow.get(k)))
    }

    val fullRebuild = !incremental || prev.isEmpty || prev.exists(_.fingerprint != fingerprint) || !Files.isDirectory(classesDir) ||
      (upstreamNow.nonEmpty && upstreamPrev.isEmpty)

    val curPaths = sources.map(_.toString).toSet
    val removedRecords: List[(String, FileRecord)] =
      if fullRebuild then Nil else prev.get.files.toList.filter { case (p, _) => !curPaths(p) }
    // What is known of each current source: the last build's record, replaced by this build's as
    // each round compiles it.
    val records = scala.collection.mutable.HashMap.empty[String, FileRecord]
    if !fullRebuild then records ++= prev.get.files.filter { case (p, _) => curPaths(p) }
    def textChanged(p: String): Boolean = prev.forall(_.files.get(p).forall(_.hash != curHash(p)))

    // The dependency graph, two ways, unioned. The compiler's (`FileRecord.deps`): which files use a
    // file's classes, also through types they never name. The source text's: which files mention a
    // name a file declares (or declared), which also catches a new name shadowing an imported one.
    val identifierRe = "[A-Za-z_][A-Za-z0-9_]*".r
    lazy val usersOf: Map[String, List[String]] =
      val known = curMentionable.values.flatten.toSet ++ prev.toList.flatMap(_.files.values.flatMap(_.mentionable)) ++
        upstreamChanged.flatMap { (b, n) => b.toList.flatMap(_.mentionable) ++ n.toList.flatMap(_.mentionable) }
      texts.toList.flatMap { case (p, t) =>
        identifierRe.findAllMatchIn(t).map(_.matched).toSet.intersect(known).toList.map(_ -> p)
      }.groupMap(_._1)(_._2)
    /** The current sources depending on files that had these names and classes. */
    def dependents(names: Iterable[String], classes: Iterable[String]): Set[String] =
      val cs = classes.toSet
      names.iterator.flatMap(n => usersOf.getOrElse(n, Nil)).toSet ++
        (if cs.isEmpty then Set.empty else records.iterator.collect { case (p, r) if r.deps.exists(cs) => p }.toSet)
    def dependentsOfRecords(rs: Iterable[FileRecord]): Set[String] =
      dependents(rs.flatMap(_.mentionable), rs.flatMap(_.classes))
    def namesOf(p: String): List[String] = curMentionable.getOrElse(p, Nil) ++ records.get(p).toList.flatMap(_.mentionable)
    def classesOf(p: String): List[String] = records.get(p).toList.flatMap(_.classes)

    // Files of one package whose outputs share names (`<File>$package` of `Fib.scala` and
    // `test/Fib.scala`; `object Fib`, whose purge takes every `Fib$*`, and `Fib$package`) lose
    // each other's outputs when one is purged: they recompile together.
    def overlap(a: String, b: String) = a == b || a.startsWith(b + "$") || b.startsWith(a + "$")
    // Overlapping names share the part before their first `$`: only files declaring a name with
    // that stem in the same package are compared (comparing against every file was quadratic).
    def stem(n: String): String = n.indexOf('$') match { case -1 => n; case i => n.substring(0, i) }
    lazy val declarersByStem: Map[(String, String), List[String]] =
      curDeclared.toList.flatMap { case (q, ns) => ns.map(n => (curPkg(q), stem(n)) -> q) }.groupMap(_._1)(_._2)
    def sameOutputs(p: String): Iterable[String] =
      val names = (curDeclared.getOrElse(p, Nil) ++ records.get(p).toList.flatMap(_.declaredNames)).distinct
      val pkg = curPkg(p)
      names.flatMap(n => declarersByStem.getOrElse((pkg, stem(n)), Nil)).distinct.filter { q =>
        q != p && curDeclared(q).exists(n => names.exists(overlap(n, _)))
      }
    def withSameOutputs(ps: Set[String]): Set[String] =
      val out = scala.collection.mutable.LinkedHashSet.empty[String] ++ ps
      val queue = scala.collection.mutable.Queue.from(ps)
      while queue.nonEmpty do sameOutputs(queue.dequeue()).foreach(q => if out.add(q) then queue.enqueue(q))
      out.toSet
    /** `ps` and every file depending on them, transitively, whatever changed: the closure the
     *  rounds below fall back to. */
    def transitively(ps: Set[String]): Set[String] =
      val out = scala.collection.mutable.LinkedHashSet.empty[String] ++ ps
      val queue = scala.collection.mutable.Queue.from(ps)
      while queue.nonEmpty do
        val p = queue.dequeue()
        (dependents(namesOf(p), classesOf(p)) ++ sameOutputs(p)).foreach(q => if out.add(q) then queue.enqueue(q))
      out.toSet

    // Round 1: the edited and new files, and the users of removed files and of upstream files whose API
    // changed (or that expand macros, which can read any tree, and so depend on any edit).
    val firstRound: Set[String] =
      if fullRebuild then curPaths
      else
        val upstreamApiChanged = upstreamChanged.filter { (b, n) =>
          b.isEmpty || n.isEmpty || b.exists(r => r.api.isEmpty || r.definesMacros) || n.exists(r => r.api.isEmpty || r.definesMacros) ||
            b.map(_.api) != n.map(_.api)
        }
        val upstreamAll = upstreamChanged.flatMap((b, n) => b.toList ++ n.toList)
        withSameOutputs(
          sources.map(_.toString).filter(textChanged).toSet ++
            dependentsOfRecords(removedRecords.map(_._2)) ++
            dependentsOfRecords(upstreamApiChanged.flatMap((b, n) => b.toList ++ n.toList)) ++
            dependentsOfRecords(upstreamAll).filter(q => records.get(q).exists(_.expandsMacros)))

    if fullRebuild then
      deleteRecursively(classesDir)
      Files.createDirectories(classesDir)
    else
      Files.createDirectories(classesDir)
      purgeArtifacts(classesDir, removedRecords.map((_, r) => r.pkg -> r.declaredNames))
      // Removed files are stale in the daemon's warm state: told with the first round's compile, or,
      // with nothing to compile, by starting the next one cold.
      if removedRecords.nonEmpty && firstRound.isEmpty then DotcDaemon.forgetGeneration(classesDir)

    val apiHashesPath = classesDir.resolveSibling(classesDir.getFileName.toString + ".api-hashes")
    def readApiHashes(): Map[String, Array[String]] =
      try
        if !Files.exists(apiHashesPath) then Map.empty
        else readFile(apiHashesPath).linesIterator.filter(_.nonEmpty).map(_.split("\t", -1))
          .filter(_.length >= 5).map(a => Paths.get(a(0)).toAbsolutePath.normalize.toString -> a).toMap
      catch case _: Exception => Map.empty

    // classesDir on the compile classpath (harmless on a full rebuild, it's emptied above) lets
    // scalino-dotc resolve symbols of files not recompiled this round from their .tasty/.class.
    val compileCp = s"$classesDir$CP_SEP${cc.compileCp}"
    val compileOptions = List(
      "-javabootclasspath", cc.javaBase,
      "-classpath", compileCp,
    ) ++ (
      if js then List("-scalajs")
      else List("-Xplugin:" + cc.pluginJar, "-Xplugin-require:scalanative")
    ) ++ List(
      "-Yretain-trees",
    ) ++ javalibTastyOptions ++ List(
      // The reduced dotc has no JVM backend, so this early (pipelined)
      // output is the only way a .tasty gets written next to the .nir.
      "-Xearly-tasty-output", classesDir.toString
    ) ++ (
      if incremental then List("-Yscalino-api-hashes", apiHashesPath.toString) else Nil
    ) ++ extraOptions ++ List(
      "-color:never", "-d", classesDir.toString
    )
    // The daemon's warm symbols for an upstream module's classes are those before its change: start cold.
    if upstreamChanged.nonEmpty then DotcDaemon.forgetGeneration(classesDir)

    // Compiles in rounds: a file's users recompile in the next round only when its API changed (or
    // they expand macros). A file compiled again in a later round counts in that round's output only.
    val rounds = scala.collection.mutable.ListBuffer.empty[(List[String], String)]
    def combinedOutput: String =
      if rounds.size <= 1 then rounds.headOption.fold("")(_._2)
      else
        def norm(p: String) = Paths.get(p).toAbsolutePath.normalize.toString
        rounds.toList.zipWithIndex.flatMap { case ((_, out), i) =>
          val later = rounds.drop(i + 1).flatMap(_._1).map(f => norm(unwrapScriptPaths(f))).toSet
          Diagnostics.blocks(out).filter { case (path, _) => path.forall(pa => !later(norm(pa))) }.flatMap(_._2)
        }.mkString("\n")
    val compiledAll = scala.collection.mutable.LinkedHashSet.empty[String]
    val maxRounds = 4
    var round = firstRound
    var roundNo = 0
    var last = false
    while round.nonEmpty do
      roundNo += 1
      val files = sources.map(_.toString).filter(round)
      if !fullRebuild then
        purgeArtifacts(classesDir, files.flatMap(p => records.get(p).map(r => r.pkg -> (r.declaredNames ++ curDeclared(p)).distinct)))
      // scalino-dotc is silent on success, so print a line like scala-cli/sbt or a long compile looks hung.
      if roundNo == 1 then Progress.begin(s"Compiling $what", s"Compiling $what (${if js then jsBuildLabel else buildLabel})")
      Files.deleteIfExists(apiHashesPath)
      // Sources whose outputs were purged above: the daemon drops their symbols from its warm state.
      val staleSources = if fullRebuild then Nil else files ++ (if roundNo == 1 then removedRecords.map(_._1) else Nil)
      val viaDaemon =
        if !daemon || DotcDaemon.mode == DotcDaemon.Mode.Off then None
        else
          val snapshot = Option.when(DotcDaemon.mode == DotcDaemon.Mode.Verify)(snapshotDir(classesDir))
          DotcDaemon.compile(classesDir, compileOptions, files, staleSources, fullRebuild && roundNo == 1).map { result =>
            snapshot.foreach(snap => verifyDaemonCompile(snap, classesDir, compileOptions, files, result._1))
            result
          }
      val (compileExit, compileOut) = viaDaemon.getOrElse {
        DotcDaemon.forgetGeneration(classesDir)
        runCaptureAll(tool("scalino-dotc") :: compileOptions ++ files)
      }
      rounds += files -> unwrapScriptPaths(compileOut)
      if compileExit != 0 then
        Progress.clear()
        val output = combinedOutput
        if showDiagnostics || showErrors then Diagnostics.render(output).foreach(System.err.println)
        Progress.end(s"Error compiling $what (${if js then jsBuildLabel else buildLabel})")
        // The manifest keeps the last good state, except that the outputs of what this build compiled
        // are gone or new: their records lose their hash, so the next attempt recompiles them even if
        // their text is then back to what the manifest had (an upstream module's edit reverted, or a
        // reverted file whose dependents failed).
        if incremental && !fullRebuild then
          val m = prev.get
          val batch = compiledAll.toSet ++ files
          saveManifest(manifestPath, m.copy(files = m.files.map { case (p, r) => p -> (if batch(p) then r.copy(hash = "") else r) }))
        fail(CompilationFailed)
      compiledAll ++= files
      if incremental then
        val hashes = readApiHashes()
        val projectClasses = records.valuesIterator.flatMap(_.classes).toSet ++
          hashes.valuesIterator.flatMap(a => splitList(a(3))) ++ upstreamNow.valuesIterator.flatMap(_.classes)
        val before = files.map(p => p -> records.get(p)).toMap
        files.foreach { p =>
          val a = hashes.get(Paths.get(p).toAbsolutePath.normalize.toString)
          records(p) = FileRecord(curHash(p), curPkg(p), curDeclared(p), curTerms(p),
            api = a.fold("")(_(1)), flags = a.fold("")(_(2)), classes = a.fold(Nil)(x => splitList(x(3))),
            deps = a.fold(Nil)(x => splitList(x(4)).filter(projectClasses)))
        }
        if !fullRebuild && !last then
          val apiChanged = files.filter { p =>
            val after = records(p)
            before(p).forall(b => b.api.isEmpty || b.api != after.api || b.definesMacros) || after.api.isEmpty || after.definesMacros
          }
          val compiledNow = files.toSet
          val users =
            dependents(apiChanged.flatMap(p => namesOf(p) ++ before(p).toList.flatMap(_.mentionable)),
              apiChanged.flatMap(p => classesOf(p) ++ before(p).toList.flatMap(_.classes))) ++
            dependents(files.flatMap(namesOf), files.flatMap(classesOf)).filter(q => records.get(q).exists(_.expandsMacros))
          val next = users -- compiledNow
          round =
            if next.isEmpty then Set.empty
            else if roundNo >= maxRounds then
              last = true
              withSameOutputs(transitively(next))
            else withSameOutputs(next)
        else round = Set.empty
      else round = Set.empty
    Files.deleteIfExists(apiHashesPath)

    val output = combinedOutput
    if rounds.nonEmpty then
      Progress.clear()
      if showDiagnostics then Diagnostics.render(output).foreach(System.err.println)
      Progress.end(s"Compiled $what (${if js then jsBuildLabel else buildLabel})")

    if incremental then
      saveManifest(manifestPath, IncrManifest(fingerprint, sources.map(p => p.toString -> records(p.toString)).toMap))
      saveUpstreamSnapshot(classesDir, upstreamNow)
    else
      Files.deleteIfExists(manifestPath)
      Files.deleteIfExists(upstreamSnapshotPathFor(classesDir))
    Compiled(output, sources.filter(p => compiledAll(p.toString)))

  /** A copy of `dir` in a temp directory, for SCALINO_DOTC_DAEMON=verify. */
  private def snapshotDir(dir: Path): Path =
    val snap = Files.createTempDirectory("scalino-daemon-verify")
    if Files.isDirectory(dir) then
      val s = Files.walk(dir)
      try
        s.iterator.asScala.foreach { p =>
          val target = snap.resolve(dir.relativize(p).toString)
          if Files.isDirectory(p) then Files.createDirectories(target)
          else Files.copy(p, target)
        }
      finally s.close()
    snap

  /** Same definitions and instructions, possibly different source positions (`show` omits them). */
  private def sameNirIgnoringPositions(a: Path, b: Path): Boolean =
    val (da, db) = (readNirDefns(a), readNirDefns(b))
    da.nonEmpty && da.map(_.show) == db.map(_.show)

  /** SCALINO_DOTC_DAEMON=verify: compiles `files` again with a cold scalino-dotc, into the snapshot
   *  of `classesDir` taken before the daemon compile, and fails naming the outputs that differ
   *  (scalino-dotc's output is deterministic). `.tasty` files only have to exist on both sides: the
   *  pickler shares a type it meets twice by object identity, and a warm compiler can hold two equal
   *  instances of a type (one from an earlier run) where a cold one has one, so the same trees may be
   *  laid out with a different set of shared references. */
  private def verifyDaemonCompile(snapshot: Path, classesDir: Path, options: List[String], files: List[String], daemonExit: Int): Unit =
    // The cold compile's API hashes go elsewhere: the daemon's are the ones read after this.
    val apiHashes = classesDir.resolveSibling(classesDir.getFileName.toString + ".api-hashes").toString
    val coldApiHashes = Files.createTempFile("scalino-daemon-verify", ".api-hashes")
    val coldOptions = options.map(o => if o == classesDir.toString then snapshot.toString else o)
      .map(o => if o.startsWith(s"$classesDir$CP_SEP") then snapshot.toString + o.stripPrefix(classesDir.toString) else o)
      .map(o => if o == apiHashes then coldApiHashes.toString else o)
    val (coldExit, coldOut) = runCaptureAll(tool("scalino-dotc") :: coldOptions ++ files)
    Files.deleteIfExists(coldApiHashes)
    val positionOnly = scala.collection.mutable.ListBuffer.empty[String]
    def listFiles(root: Path): Set[String] =
      val s = Files.walk(root)
      try s.iterator.asScala.filter(Files.isRegularFile(_)).map(p => root.relativize(p).toString).toSet
      finally s.close()
    val problems =
      if (coldExit == 0) != (daemonExit == 0) then List(s"exit code: daemon $daemonExit, cold $coldExit\n$coldOut")
      else if daemonExit != 0 then Nil
      else
        val cold = listFiles(snapshot)
        val warm = listFiles(classesDir)
        (cold ++ warm).toList.sorted.flatMap { f =>
          if !warm(f) then List(s"missing: $f")
          else if !cold(f) then List(s"extra: $f")
          else if f.endsWith(".tasty") then Nil
          else if java.util.Arrays.equals(Files.readAllBytes(snapshot.resolve(f)), Files.readAllBytes(classesDir.resolve(f))) then Nil
          else if f.endsWith(".nir") && sameNirIgnoringPositions(snapshot.resolve(f), classesDir.resolve(f)) then
            positionOnly += f
            Nil
          else List(s"differs: $f")
        }
    if problems.nonEmpty then
      System.err.println(Color.error(s"scalino: SCALINO_DOTC_DAEMON=verify: the daemon's compile differs from a cold one (kept in $snapshot):"))
      problems.take(20).foreach(p => System.err.println(s"  $p"))
      fail("dotc daemon verification failed")
    deleteRecursively(snapshot)
    // A known difference (docs/findings.md "dotc daemon"): source positions inside library macro
    // expansions can keep the column of an earlier run's expansion, since dotc positions span-less
    // trees in place and the daemon reuses those trees across runs.
    val note = if positionOnly.isEmpty then "" else s", ${positionOnly.size} differing only in source positions: ${positionOnly.take(3).mkString(", ")}"
    System.err.println(Color.gray(s"Verified the dotc daemon's compile against a cold one (${files.size} files$note)"))

  /** Scala Native build settings from `//> using native*` directives and/or `--native-*` flags,
   *  forwarded to dist/scalino-linkdriver as flag-style argv (LinkDriver.scala's parser). There is
   *  no `nativeVersion`: only the one pinned scala-native version is supported. */
  case class NativeOpts(
    mode: Option[String] = None,
    gc: Option[String] = None,
    lto: Option[String] = None,
    clang: Option[String] = None,
    clangpp: Option[String] = None,
    target: Option[String] = None,
    // Cross targets, e.g. aarch64-unknown-linux-musl; empty: the host.
    targetTriples: List[String] = Nil,
    // `<triple>=<dir>` per cross target
    sysroots: List[String] = Nil,
    // `<triple>=<dir>` per static library a cross target links (Sysroot.Addons)
    libAddons: List[String] = Nil,
    ldPath: Option[String] = None,
    embedResources: Boolean = false,
    multithreading: Boolean = true,
    gcStwSweep: Boolean = false,
    heapHistogram: Boolean = false,
    debugInfo: Boolean = false,
    optimize: Boolean = true,
    // address, thread or undefined: see cli/Sanitize.scala
    sanitize: Option[String] = None,
    linking: List[String] = Nil,
    compile: List[String] = Nil,
    cCompile: List[String] = Nil,
    cppCompile: List[String] = Nil,
    prune: List[String] = Nil,
    // commands run on the linked binary, in order (see runPostLink)
    postLink: List[String] = Nil
  )

  /** Directives win over the equivalent `--native-*` flag for single-valued settings (like
   *  `explicitMainClass`); list-valued and boolean settings combine both (like `options`/`deps`). */
  def targetTriplesOf(directives: Directives, o: RunOpts): List[String] =
    (directives.nativeTargetTriples ++ o.cliNativeTargetTriples).flatMap(_.split(',').toList).map(_.trim).filter(_.nonEmpty).distinct

  /** `pkg-config <flag> <modules...>` split into clang arguments. Run at build
   *  time so Nix (or any env with PKG_CONFIG_PATH) needs no hand-computed
   *  -I/-L lists: whatever pkg-config sees is what clang gets. */
  def pkgConfig(flag: String, modules: List[String]): List[String] =
    if modules.isEmpty then Nil
    else
      val (code, out) =
        try runCaptureStdout(List("pkg-config", flag) ++ modules)
        catch case _: java.io.IOException => fail("--native-pkg-config / nativePkgConfig needs `pkg-config` on PATH")
      if code != 0 then fail(s"pkg-config $flag ${modules.mkString(" ")} failed (exit $code) -- is each module's .pc file on PKG_CONFIG_PATH?")
      out.trim.split("\\s+").toList.filter(_.nonEmpty)

  def resolveNativeOpts(directives: Directives, o: RunOpts): NativeOpts =
    val triples = targetTriplesOf(directives, o)
    val sanitizer = Sanitize.chosen(o.cliSanitize.orElse(directives.nativeSanitize))
    sanitizer.foreach { s =>
      // the sanitizer runtimes come with the host's clang, the cross sysroots have none
      if triples.nonEmpty then fail(s"--sanitize $s builds for this machine, not for ${triples.mkString(", ")}")
      if isWindows then fail("--sanitize isn't supported on Windows")
    }
    // An explicit `--native-*` flag wins over the same setting's `//> using` directive (scala-cli's precedence).
    val pkgModules = (directives.nativePkgConfig ++ o.cliNativePkgConfig).distinct
    NativeOpts(
      // --profile: an unoptimized program's profile says little about the optimized one
      mode = o.cliNativeMode.orElse(directives.nativeMode).orElse(Option.when(o.profile.enabled)("release-fast")),
      gc = o.cliNativeGc.orElse(directives.nativeGc),
      lto = o.cliNativeLto.orElse(directives.nativeLto),
      clang = o.cliNativeClang.orElse(directives.nativeClang),
      clangpp = o.cliNativeClangpp.orElse(directives.nativeClangPP),
      target = o.cliNativeTarget.orElse(directives.nativeTarget),
      targetTriples = triples,
      sysroots = directives.nativeSysroots ++ o.cliNativeSysroots,
      embedResources = directives.nativeEmbedResources.getOrElse(false) || o.cliEmbedResources,
      // Default-on: `--native-multithreading=false` or the directive opts out.
      multithreading = o.cliNativeMultithreading.orElse(directives.nativeMultithreading).getOrElse(true),
      // Opt-in, commix GC only: see NativeConfig.gcStwSweep.
      gcStwSweep = directives.nativeGcStwSweep.getOrElse(false) || o.cliNativeGcStwSweep,
      // Opt-in: gates SCALINO_HEAP_HISTOGRAM at C compile time (LinkDriver.scala's withCOptions);
      // its static table would add ~7.5MB to every binary.
      heapHistogram = directives.nativeHeapHistogram.getOrElse(false) || o.cliNativeHeapHistogram,
      // Opt-in: source-level debug info (DWARF line/variable info) makes every
      // binary noticeably bigger and slower to link, so it is only emitted on request,
      // or with --sanitize, whose reports then point at file:line.
      debugInfo = o.cliNativeDebugInfo.orElse(directives.nativeDebugInfo)
        .getOrElse(sanitizer.isDefined),
      // Default-on, same opt-out shape as multithreading above.
      optimize = o.cliNativeOptimize.orElse(directives.nativeOptimize).getOrElse(true),
      sanitize = sanitizer,
      linking = directives.nativeLinking ++ o.cliNativeLinking ++ pkgConfig("--libs", pkgModules),
      compile = directives.nativeCompile ++ o.cliNativeCompile ++ pkgConfig("--cflags", pkgModules),
      cCompile = directives.nativeCCompile ++ o.cliNativeCCompile,
      cppCompile = directives.nativeCppCompile ++ o.cliNativeCppCompile,
      prune = directives.nativePrune ++ o.cliNativePrune,
      postLink = directives.postLink ++ o.cliPostLink
    )

  /** The compile-only half of a build: runs sources through scalino-dotc and returns classesDir,
   *  with no entry-point detection or link. Shared by `scalino compile` and `buildBinary`. */
  def compileOnly(
    sources: List[Path],
    extraClasspath: String,
    extraOptions: List[String] = Nil,
    extraCompileOnlyClasspath: String = "",
    incremental: Boolean = true,
    js: Boolean = false,
    // `scalino test` compiles into its own directory: the main scope's classes stay what `run` built
    into: Option[Path] = None
  ): Path =
    val classesDir = into.getOrElse(Paths.get(".scalino-build", "_scratch", Coverage.classesDirName(if js then "classes-js" else "classes")))
    val cc = if js then computeJsCompileClasspath(extraClasspath, extraCompileOnlyClasspath) else computeCompileClasspath(extraClasspath, extraCompileOnlyClasspath)
    compileToClasses(sources, classesDir, cc, extraOptions, incremental, js)
    classesDir

  /** Mirrors `src` into `dst` (hard links, copy fallback) minus every class
   *  file belonging to one of `excluded` (fully-qualified names): `Foo.class`/
   *  `Foo.nir`/`Foo.tasty` plus anything nested or companion (`Foo$...`).
   *  Used to link a test binary without the unselected suites -- see
   *  `testNote` for why leaving them out of the driver isn't enough. */
  def filteredLinkClasses(src: Path, dst: Path, excluded: Set[String]): Path =
    deleteRecursively(dst)
    Files.createDirectories(dst)
    val excludedPaths = excluded.map(_.replace('.', '/'))
    def isExcluded(rel: String): Boolean =
      val base = rel.lastIndexOf('.') match
        case -1 => rel
        case i => rel.substring(0, i)
      excludedPaths.exists(e => base == e || base.startsWith(e + "$"))
    // Relative paths built by hand (not `Path#relativize`): `File#listFiles`
    // on this toolchain's javalib can hand back an absolute path for a
    // relative parent, and relativize then rejects the mixed pair.
    def walk(rel: String): Unit =
      for f <- Option(src.resolve(rel).toFile.listFiles()).map(_.toList).getOrElse(Nil) do
        val childRel = if rel.isEmpty then f.getName else rel + "/" + f.getName
        if f.isDirectory then
          Files.createDirectories(dst.resolve(childRel))
          walk(childRel)
        else if !isExcluded(childRel) then
          val target = dst.resolve(childRel)
          try Files.createLink(target, src.resolve(childRel))
          catch case _: Exception => Files.copy(src.resolve(childRel), target, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES)
    walk("")
    dst

  /** Splits a command line on whitespace; single and double quotes group words, a backslash escapes the next
   *  character outside single quotes. No expansion of any kind: `--post-link "snunit bundle"`. */
  def splitCommand(cmd: String): List[String] =
    val words = scala.collection.mutable.ListBuffer.empty[String]
    val cur = new StringBuilder
    var inWord = false
    var quote = ' '
    var i = 0
    while i < cmd.length do
      val c = cmd.charAt(i)
      if quote != ' ' then
        if c == quote then quote = ' '
        else if c == '\\' && quote == '"' && i + 1 < cmd.length then { i += 1; cur.append(cmd.charAt(i)) }
        else cur.append(c)
      else if c == '"' || c == '\'' then { quote = c; inWord = true }
      else if c == '\\' && i + 1 < cmd.length then { i += 1; cur.append(cmd.charAt(i)); inWord = true }
      else if c.isWhitespace then
        if inWord then { words += cur.toString; cur.clear(); inWord = false }
      else { cur.append(c); inWord = true }
      i += 1
    if quote != ' ' then fail(s"unterminated quote in command: $cmd")
    if inWord then words += cur.toString
    words.toList

  /** Runs each `--post-link`/`postLink` command, in order, on the freshly written binary `bin` and waits for it:
   *  `SCALINO_OUTPUT` is its absolute path, which is also the last argument. A command that can't start or
   *  exits non-zero fails the build. */
  def runPostLink(commands: List[String], bin: Path): Unit =
    for command <- commands do
      val words = splitCommand(command)
      if words.isEmpty then fail("post-link: empty command")
      val exit =
        try runInherited(words :+ bin.toString, extraEnv = Map("SCALINO_OUTPUT" -> bin.toString))
        catch case e: java.io.IOException => fail(s"post-link command `$command` could not be started: ${e.getMessage}")
      if exit != 0 then fail(s"post-link command `$command` failed with exit code $exit")

  /** `KEY=VALUE` entries of `//> using runEnv` and `--run-env`; a later entry for a key wins (CLI over directives). */
  def runEnvOf(directives: Directives, o: RunOpts): Map[String, String] =
    (directives.runEnv ++ o.cliRunEnv).flatMap { kv =>
      val eq = kv.indexOf('=')
      if eq < 1 then fail(s"run-env '$kv': expected KEY=VALUE") else Some(kv.substring(0, eq) -> kv.substring(eq + 1))
    }.toMap

  /** `--native-target dynamic`/`static` (`//> using nativeTarget library-dynamic`, `library-static`): what is
   *  linked is a library, "dynamic" or "static", not a program. */
  def libraryKind(n: NativeOpts): Option[String] = n.target.map(_.toLowerCase) match
    case None | Some("app" | "application") => None
    case Some("dynamic" | "library-dynamic") => Some("dynamic")
    case Some("static" | "library-static") => Some("static")
    case Some(other) => fail(s"unknown native target '$other' (expected application, library-dynamic or library-static)")

  /** For the commands that link a program to run (`test`, `bench`, `fuzz`): a library target is what `package` makes. */
  def asProgram(n: NativeOpts): NativeOpts = n.copy(target = None)

  /** The file Scala Native links library `name` to for `triple` (`None`: this machine): `libNAME.so`, `libNAME.dylib`
   *  or `NAME.dll`, and `libNAME.a` (`NAME.lib` on Windows) for a static one. */
  def libraryFileName(name: String, kind: String, triple: Option[String]): String =
    val os = triple.map(Packaging.hostFromTriple(_).os).getOrElse(Packaging.detectHost().os)
    val apple = Set("macos", "ios", "tvos", "watchos")(os)
    (kind, os) match
      case ("dynamic", "windows") => s"$name.dll"
      case ("dynamic", _) => if apple then s"lib$name.dylib" else s"lib$name.so"
      case (_, "windows") => s"$name.lib"
      case _ => s"lib$name.a"

  val libraryExtensions = List(".dylib", ".so", ".dll", ".a", ".lib")

  /** The name a library is linked under (its soname, install name, and `.scalino-build/<name>`): from `-o`
   *  (`libfoo.so`, `foo.dll`: foo), else `//> using packageName`, else the project directory's name. */
  def libraryName(out: Option[String], packageName: Option[String], sources: List[Path]): String =
    def stem(file: String): String =
      val noExt = libraryExtensions.find(file.toLowerCase.endsWith).fold(file)(e => file.dropRight(e.length))
      if noExt.startsWith("lib") && noExt.length > 3 then noExt.drop(3) else noExt
    val project = sources.headOption.map(_.toAbsolutePath.normalize).map(p => if Files.isDirectory(p) then p else p.getParent)
    val raw = out.map(o => stem(Paths.get(o).getFileName.toString))
      .orElse(packageName)
      .orElse(project.flatMap(p => Option(p.getFileName)).map(_.toString))
      .getOrElse("library")
    val cleaned = raw.map(c => if c.isLetterOrDigit || c == '_' || c == '-' || c == '.' then c else '_')
    if cleaned.isEmpty then "library" else cleaned

  /** A binary can't be written over an existing directory. */
  def checkBinaryOutPath(out: Path): Unit =
    if Files.isDirectory(out) then fail(s"output path '$out' is a directory")

  /** Name of a linked program next to its build files (`run`, `test`): Windows only runs a file with the .exe. */
  def hostBinName: String = if isWindows then "bin.exe" else "bin"

  /** `run`/`test --native-target-triple` a target that isn't the host's own triple but runs here: a Cosmopolitan one
   *  (`cosmoRunsHere`), or universal2-apple-darwin on any Mac. */
  def runsHereToo(t: String): Boolean =
    cosmoRunsHere(t) || t == "universal2-apple-darwin" && Packaging.detectHost().os == "macos"

  /** A Cosmopolitan target this machine runs: the fat `cosmo` runs on every machine, an
   *  architecture's own on that architecture (Windows on ARM runs x86_64 programs emulated). */
  def cosmoRunsHere(t: String): Boolean =
    Sysroot.isCosmo(t) && (t == "cosmo" || {
      val host = Packaging.detectHost()
      val arch = Packaging.hostFromTriple(t).arch
      arch == host.arch || (host.os == "windows" && arch == "x86_64")
    })

  /** The command starting an Actually Portable Executable. Windows runs a PE by its extension (a `.com` copy when
   *  it has none); elsewhere it starts as a shell script with no `#!`, so through `sh`: exec gives ENOEXEC (and
   *  binfmt_misc may hand it to Wine). Absolute: the script finds its own file with `command -v "$0"`. */
  def apeCommand(bin: Path): List[String] =
    val abs = bin.toAbsolutePath.normalize
    val name = abs.getFileName.toString.toLowerCase
    if !isWindows then List("sh", abs.toString)
    else if name.endsWith(".com") || name.endsWith(".exe") then List(abs.toString)
    else
      val com = abs.resolveSibling(abs.getFileName.toString + ".com")
      Files.copy(abs, com, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      List(com.toString)

  /** clang and clang++ for a build. On Windows nothing is assumed installed (the C toolchain there is MSVC's, or
   *  older than the mingw libc++ needs), so unless the build names its own, llvm-mingw's is fetched on first
   *  use (`LlvmMingw.windowsHostToolchain`). Elsewhere it is the one on PATH; with none there, a build whose
   *  targets all compile with llvm-mingw's (`targetClangs`) uses that. */
  def hostClangs(n: NativeOpts, perTarget: Map[String, (String, String)] = Map.empty): (String, String) =
    if isWindows && n.clang.isEmpty && n.clangpp.isEmpty then
      val tc = LlvmMingw.windowsHostToolchain(Packaging.detectHost())
      (tc.clang.toString, tc.clangpp.toString)
    else
      val fallback = perTarget.values.headOption.filter(_ => n.targetTriples.flatMap(Sysroot.parts).forall(perTarget.contains))
      (n.clang.orElse(findOnPathOpt("clang")).orElse(fallback.map(_._1)).getOrElse(fail("'clang' not found on PATH")),
        n.clangpp.orElse(findOnPathOpt("clang++")).orElse(fallback.map(_._2)).getOrElse(fail("'clang++' not found on PATH")))

  /** The clang and clang++ of the Windows targets that don't compile with the PATH's (`LlvmMingw.windowsClangs`), when
   *  the build names no clang of its own (`--native-clang`, `--native-clangpp` or their directives). */
  def targetClangs(n: NativeOpts): Map[String, (String, String)] =
    if n.clang.nonEmpty || n.clangpp.nonEmpty || isWindows then Map.empty
    else LlvmMingw.windowsClangs(n.sysroots, findOnPathOpt("clang"))

  /** scalino-linkdriver's flags for `targetClangs`. */
  def targetClangFlags(perTarget: Map[String, (String, String)]): List[String] =
    perTarget.toList.sortBy(_._1).flatMap { case (t, (c, cpp)) => List("--target-clang", s"$t=$c", "--target-clangpp", s"$t=$cpp") }

  /** A build on a Windows host with no `--native-target-triple` is a cross build to the host's own
   *  `<arch>-pc-windows-gnu`, so it uses the same sysroot, lld and flags as one from another OS, and the
   *  result is the same everywhere. The triple and the extra linkdriver flags; none elsewhere, or when the
   *  build brings its own clang. */
  def windowsHostLink(n: NativeOpts, classpath: String): (Option[String], List[String]) =
    if !isWindows || n.targetTriples.nonEmpty || n.clang.nonEmpty then (None, Nil)
    else
      val t = Packaging.detectHost().triple
      val ld = n.ldPath.orElse(Sysroot.ensureLld(List(t)))
      (Some(t),
        List("--target-triple", t) ++
        Sysroot.resolve(List(t), n.sysroots).flatMap(v => List("--sysroot", v)) ++
        Sysroot.resolveAddons(List(t), classpath).flatMap(v => List("--lib-addon", v)) ++
        ld.toList.flatMap(v => List("--ld-path", v)))

  /** Compiles `sources`, detects the entry point from the compiled classfiles (or takes
   *  `explicitMainClass`, see `detectMainClass`), links, and copies the binary to
   *  `outFor(mainClass)`. Compilation targets one persistent mainClass-independent dir (the entry
   *  point isn't known until compiled; `compileToClasses` is incremental); only linking, whose
   *  C-object cache wants a stable path, is keyed by mainClass. Returns the resolved mainClass. */
  def buildBinary(
    sources: List[Path],
    explicitMainClass: Option[String],
    extraClasspath: String,
    outFor: String => Path,
    extraOptions: List[String] = Nil,
    extraCompileOnlyClasspath: String = "",
    logLevel: String = "info",
    incremental: Boolean = true,
    nativeOpts: NativeOpts = NativeOpts(),
    longRunning: Boolean = false,
    excludeFromLink: Set[String] = Set.empty,
    outForTriple: (String, String) => Path = (_, t) => fail(s"internal error: no output path for target $t"),
    classesDir: Option[Path] = None,
    linkOnlyClasspath: List[String] = Nil
  ): String =
    if splitMainClasses(explicitMainClass).size > 1 then
      fail(s"several main classes given (${explicitMainClass.get}): only `scalino package` builds more than one binary")
    buildBinaries(sources, explicitMainClass, extraClasspath, outFor, extraOptions, extraCompileOnlyClasspath, logLevel,
      incremental, nativeOpts, longRunning, excludeFromLink, outForTriple, classesDir, linkOnlyClasspath).head

  /** `buildBinary` for one or more main classes (`explicitMainClass` may be a comma-separated list):
   *  one compile, then one scalino-linkdriver process links them all, each in its own
   *  `.scalino-build/<mainClass>/link`, so switching between them or adding one keeps every
   *  main class's incremental state. Returns the resolved main classes. */
  def buildBinaries(
    sources: List[Path],
    explicitMainClass: Option[String],
    extraClasspath: String,
    outFor: String => Path,
    extraOptions: List[String] = Nil,
    extraCompileOnlyClasspath: String = "",
    logLevel: String = "info",
    incremental: Boolean = true,
    nativeOpts: NativeOpts = NativeOpts(),
    longRunning: Boolean = false,
    excludeFromLink: Set[String] = Set.empty,
    // Where each cross target's binary goes; required when
    // `nativeOpts.targetTriples` is non-empty (`outFor` serves the host build).
    outForTriple: (String, String) => Path = (_, t) => fail(s"internal error: no output path for target $t"),
    // where to compile `sources` (see compileOnly's `into`)
    classesDir: Option[Path] = None,
    // linked with the rest, not on the class path `sources` compile against (the test driver's classes)
    linkOnlyClasspath: List[String] = Nil,
    // a library target's name (`libraryName`); the project directory's when not given
    library: Option[String] = None
  ): List[String] =
    val compiledDir = compileOnly(sources, extraClasspath, extraOptions, extraCompileOnlyClasspath, incremental, into = classesDir)
    val cc = computeCompileClasspath(extraClasspath, extraCompileOnlyClasspath)

    // A library has no entry point: its @exported functions are what it offers. It is linked under its name, in
    // the place of the main class.
    val kind = libraryKind(nativeOpts)
    val mainClasses = kind match
      case Some(_) => List(library.getOrElse(libraryName(None, None, sources)))
      case None =>
        splitMainClasses(explicitMainClass) match
          case Nil => List(detectMainClass(compiledDir, None))
          case some => some.map(resolveMainClassName(compiledDir, _))
    // Same check as handleRunOrCompile's, for the default name (no -o) that
    // is only known now -- still before the (slow) link step.
    for mainClass <- mainClasses do
      if nativeOpts.targetTriples.isEmpty then checkBinaryOutPath(outFor(mainClass))
      else nativeOpts.targetTriples.foreach(t => checkBinaryOutPath(outForTriple(mainClass, t)))
    def linkDirFor(mainClass: String): Path = Paths.get(".scalino-build").resolve(mainClass).resolve("link")
    // `{main}`: scalino-linkdriver's placeholder for each main class's own work dir
    val linkDirArg = if mainClasses.size == 1 then linkDirFor(mainClasses.head).toString else linkDirFor("{main}").toString
    val linkClasses =
      if excludeFromLink.isEmpty then compiledDir
      else filteredLinkClasses(compiledDir, Paths.get(".scalino-build").resolve(mainClasses.head).resolve("link-classes"), excludeFromLink)

    val linkCp = (linkClasses.toString :: linkOnlyClasspath ::: List(cc.nativelibsCp, extraClasspath)).filter(_.nonEmpty).mkString(CP_SEP)
    val perTargetClangs = targetClangs(nativeOpts)
    val (clang, clangpp) = hostClangs(nativeOpts, perTargetClangs)
    val (hostTriple, hostFlags) = windowsHostLink(nativeOpts, linkCp)

    val nativeFlags = hostFlags ++ targetClangFlags(perTargetClangs) ++
      nativeOpts.mode.toList.flatMap(v => List("--mode", v)) ++
      nativeOpts.gc.toList.flatMap(v => List("--gc", v)) ++
      nativeOpts.lto.toList.flatMap(v => List("--lto", v)) ++
      nativeOpts.target.toList.flatMap(v => List("--target", v)) ++
      nativeOpts.targetTriples.flatMap(v => List("--target-triple", v)) ++
      nativeOpts.sysroots.flatMap(v => List("--sysroot", v)) ++
      nativeOpts.libAddons.flatMap(v => List("--lib-addon", v)) ++
      nativeOpts.ldPath.toList.flatMap(v => List("--ld-path", v)) ++
      (if nativeOpts.embedResources then List("--embed-resources") else Nil) ++
      (if nativeOpts.multithreading then List("--multithreading") else List("--no-multithreading")) ++
      (if incremental then List("--incremental-compilation") else List("--no-incremental-compilation")) ++
      (if nativeOpts.gcStwSweep then List("--gc-stw-sweep") else Nil) ++
      (if nativeOpts.heapHistogram then List("--heap-histogram") else Nil) ++
      (if nativeOpts.debugInfo then List("--debug-info") else Nil) ++
      (if !nativeOpts.optimize then List("--no-opt") else Nil) ++
      nativeOpts.sanitize.toList.flatMap(v => List("--sanitize", v)) ++
      nativeOpts.linking.flatMap(v => List("--linking", v)) ++
      nativeOpts.compile.flatMap(v => List("--compile", v)) ++
      nativeOpts.cCompile.flatMap(v => List("--c-compile", v)) ++
      nativeOpts.cppCompile.flatMap(v => List("--cpp-compile", v)) ++
      nativeOpts.prune.flatMap(v => List("--prune", v))

    val linkCmd = List(tool("scalino-linkdriver"), linkCp, linkDirArg, mainClasses.mkString(","), clang, clangpp, logLevel) ++ nativeFlags
    val linkExit = if longRunning then linkIncremental(linkCmd) else Progress.runTool(linkCmd, "Linking", extraEnv = linkerGcEnv)
    if linkExit != 0 then
      // the usual cause: a distribution's clang without its sanitizer runtimes
      if linkExit < 128 then
        nativeOpts.sanitize.foreach(s => fail(s"${linkFailure(linkExit)} (if clang could not find libclang_rt.${Sanitize.runtimeName(s)}: --sanitize needs clang's sanitizer runtimes, ${Sanitize.runtimeHint})"))
      fail(linkFailure(linkExit))

    def collect(mainClass: String, dir: Path, out: Path, triple: Option[String]): Unit =
      val candidates = kind match
        case Some(k) => List(dir.resolve(libraryFileName(mainClass, k, triple)))
        case None => List(mainClass, mainClass.toLowerCase).flatMap(n => List(n, n + ".exe")).map(dir.resolve)
      val actual = candidates.find(Files.exists(_)).getOrElse(fail(s"expected linked binary at ${candidates.head}, not found"))
      Files.createDirectories(Option(out.getParent).getOrElse(Paths.get(".")))
      // Write a new file and rename it over `out` instead of overwriting in
      // place: a running instance keeps its old inode, and on macOS a rewritten
      // vnode keeps its cached code signature, so later launches get SIGKILLed.
      val tmp = out.resolveSibling(out.getFileName.toString + ".tmp")
      try
        copyBinary(actual, tmp)
        tmp.toFile.setExecutable(true)
        Files.move(tmp, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
      finally Files.deleteIfExists(tmp)
      Debug.copySymbols(actual, out)
      // `actual` stays the untouched link output (the copy above is what the hooks modify), so the next
      // build starts from an unhooked binary whether or not it relinked. A failed hook leaves no binary.
      try runPostLink(nativeOpts.postLink, out.toAbsolutePath.normalize)
      catch case e: BuildFailed =>
        Files.deleteIfExists(out)
        throw e
    for mainClass <- mainClasses do
      val linkDir = linkDirFor(mainClass)
      if nativeOpts.targetTriples.isEmpty then collect(mainClass, hostTriple.fold(linkDir)(linkDir.resolve(_)), outFor(mainClass), None)
      else nativeOpts.targetTriples.foreach(t => collect(mainClass, linkDir.resolve(t), outForTriple(mainClass, t), Some(t)))
    mainClasses

  // Scala.js: `//> using platform js` / `--js`. Same front half as a native build (directives,
  // dependency resolution with `_sjs1_3` artifacts, incremental compile), but dotc runs with
  // `-scalajs` (patches/scala3-0039) and emits `.sjsir`; dist/scalino-jslink (the Scala.js linker,
  // itself a Scala Native binary) turns those into JavaScript; node runs it. No JVM anywhere.

  /** `moduleKind`: commonjs | esmodule | none | wasm (a standalone Wasm module, no JavaScript: the only kind where
   *  `@WasmImport`/`@WasmExport` link). `mode`: fast (no optimizer) | full (optimizer + minifier). `wasm`: link
   *  to WebAssembly, loaded by an ES module (always true for the `wasm` kind). */
  case class JsOpts(
    moduleKind: String = "none", mode: String = "fast", sourceMaps: Boolean = false, checkIr: Boolean = false,
    header: Option[String] = None, esVersion: Option[String] = None, avoidClasses: Boolean = false,
    avoidLetsAndConsts: Boolean = false, bigIntsForLongs: Boolean = false,
    splitStyle: String = "fewest", smallModulePackages: List[String] = Nil, wasm: Boolean = false):
    def wasmModule: Boolean = moduleKind == "wasm"

  def platformName(v: String): String = v.toLowerCase match
    case "native" | "scala-native" | "scalanative" => "native"
    case "js" | "scala-js" | "scalajs" => "js"
    case "jvm" => fail("the jvm platform is not supported: there is no JVM in this toolchain (use scala-native or scala-js)")
    case other => fail(s"unsupported platform '$other' (expected scala-native or scala-js)")

  def resolvePlatform(d: Directives, o: RunOpts): String =
    o.cliPlatform.orElse(d.platform).map(platformName).getOrElse("native")

  /** `//> using target.platform scala-js`: the file only belongs to builds for those platforms. */
  def forPlatform(sources: List[Path], platform: String): List[Path] =
    sources.filter { src =>
      val targets = readFile(src).linesIterator.filter(_.trim.startsWith("//>")).flatMap { l =>
        directiveValues(l.trim, "target.platform").getOrElse(Nil)
      }.toList
      targets.isEmpty || targets.exists(platformName(_) == platform)
    }

  def resolveJsOpts(d: Directives, o: RunOpts, defaultMode: String = "dev"): JsOpts =
    // scala-cli's defaults: a plain script (no module system), no source maps
    val emitWasm = o.cliJsEmitWasm || d.jsEmitWasm.contains(true)
    val kind = o.cliJsModuleKind.orElse(d.jsModuleKind).map(_.toLowerCase) match
      // Scala.js's WebAssembly is loaded by an ES module: the one kind it has besides the standalone one
      case None => if emitWasm then "esmodule" else "none"
      case Some("commonjs" | "common") => "commonjs"
      case Some("esmodule" | "es" | "mjs") => "esmodule"
      case Some("nomodule" | "none") => "none"
      case Some("wasm" | "wasmmodule") => "wasm"
      case Some(other) => fail(s"unknown js module kind '$other' (expected commonjs, esmodule, nomodule or wasm)")
    if emitWasm && kind != "esmodule" && kind != "wasm" then
      fail(s"--js-emit-wasm needs --js-module-kind esmodule (or wasm), not $kind")
    val wasm = emitWasm || kind == "wasm"
    val mode = o.cliJsMode.orElse(d.jsMode).map(_.toLowerCase) match
      case None => if defaultMode == "release" then "full" else "fast"
      case Some("dev" | "fast" | "fastlinkjs" | "fastopt") => "fast"
      case Some("release" | "full" | "fulllinkjs" | "fullopt") => "full"
      case Some(other) => fail(s"unknown js mode '$other' (expected dev/fastLinkJS or release/fullLinkJS)")
    val packages = (o.cliJsSmallModulePackages ++ d.jsSmallModulePackages).distinct
    // scala-cli: the style names are fewestmodules, smallestmodules, smallmodulesfor; packages alone imply the last
    val split = o.cliJsModuleSplitStyle.orElse(d.jsModuleSplitStyle).map(_.toLowerCase) match
      case None => if packages.nonEmpty then "smallfor" else "fewest"
      case Some("fewestmodules" | "fewest") => "fewest"
      case Some("smallestmodules" | "smallest") => "smallest"
      case Some("smallmodulesfor" | "smallfor") => "smallfor"
      case Some(other) => fail(s"unknown js module split style '$other' (expected fewestmodules, smallestmodules or smallmodulesfor)")
    if split == "smallfor" && packages.isEmpty then fail("--js-module-split-style smallmodulesfor needs --js-small-module-for-package")
    if split != "fewest" && kind != "esmodule" then fail("a js module split style needs --js-module-kind esmodule")
    if split != "fewest" && wasm then fail("a WebAssembly link is one module: a js module split style is not supported with it")
    jsWasm = wasm
    JsOpts(
      kind,
      if o.cliJsNoOpt || d.jsNoOpt.contains(true) then "fast" else mode,
      o.cliJsSourceMaps.orElse(d.jsSourceMaps).getOrElse(false),
      o.cliJsCheckIr || d.jsCheckIr.contains(true),
      o.cliJsHeader.orElse(d.jsHeader),
      o.cliJsEsVersion.orElse(d.jsEsVersion).map(_.toLowerCase),
      o.cliJsAvoidClasses || d.jsAvoidClasses.contains(true),
      o.cliJsAvoidLetsAndConsts || d.jsAvoidLetsAndConsts.contains(true),
      o.cliJsAllowBigInts || d.jsAllowBigIntsForLongs.contains(true),
      split, packages, wasm)

  /** Compiles with `-scalajs`, finds the entry point, links with scalino-jslink. Returns the main class
   *  and the linked JavaScript file. */
  def buildJs(
    sources: List[Path],
    progArgs: List[String],
    explicitMainClass: Option[String],
    extraClasspath: String,
    extraOptions: List[String],
    extraCompileOnlyClasspath: String,
    logLevel: String,
    incremental: Boolean,
    js: JsOpts,
    watch: Boolean = false,
    outDirOverride: Option[Path] = None,
    classesDir: Option[Path] = None,
    // as buildBinaries'
    linkOnlyClasspath: List[String] = Nil
  ): (String, Path) =
    val compiledDir = compileOnly(sources, extraClasspath, extraOptions, extraCompileOnlyClasspath, incremental, js = true, into = classesDir)
    val jslink = tool("scalino-jslink")
    val mainClass = explicitMainClass.getOrElse {
      val (code, out) = runCaptureStdout(List(jslink, "--find-mains", compiledDir.toString))
      if code != 0 then fail("could not scan the compiled classes for an entry point")
      out.linesIterator.map(_.trim).filter(_.nonEmpty).toList match
        case List(one) => one
        case Nil => fail("no entry point found (looked for a static `main(Array[String])`) -- pass --main-class")
        case many => fail(s"multiple possible entry points found (${many.sorted.mkString(", ")}) -- pass --main-class to pick one")
    }
    val outDir = outDirOverride.getOrElse(Paths.get(".scalino-build").resolve(mainClass).resolve("js"))
    if !Progress.live then
      System.err.println(Color.gray(s"Linking project (Scala.js ${BuildInfo.scalaJsVersion}, ${if js.mode == "full" then "release" else "dev"}${if js.wasm then ", WebAssembly" else ""})"))
    // a directory the user named may hold other files: never wipe it
    (mainClass, linkJs(mainClass, outDir, compiledDir.toString :: linkOnlyClasspath ::: extraClasspath.split(CP_SEP).filter(_.nonEmpty).toList, progArgs, logLevel, js, watch, wipe = outDirOverride.isEmpty))

  /** The `-w` counterpart of `runCaptureStdout(jslink ...)`: one `scalino-jslink --long-running` process
   *  reused across rebuilds (its analysis, optimizer and IR caches stay warm), respawned when its argv
   *  changes. Same stdin/stdout protocol as `linkIncremental`; returns (exit code, the `module:` lines). */
  private var jsLongRunningLinker: Option[LongRunningLinker] = None

  private def linkJsIncremental(argv: List[String]): (Int, String) =
    val (driver, alreadyBuilding) = jsLongRunningLinker match
      case Some(d) if d.argv == argv && d.proc.isAlive => (d, false)
      case existing =>
        existing.foreach(terminateLinker)
        val pb = new JProcessBuilder((argv :+ "--long-running").asJava)
        pb.redirectError(JProcessBuilder.Redirect.INHERIT)
        val proc = pb.start()
        val d = LongRunningLinker(argv, proc, new java.io.BufferedReader(new java.io.InputStreamReader(proc.getInputStream)), proc.getOutputStream)
        jsLongRunningLinker = Some(d)
        (d, true)
    // A fresh process links by itself; a live one waits for a line on stdin.
    if !alreadyBuilding then
      driver.in.write('\n'.toInt)
      driver.in.flush()
    val modules = new StringBuilder
    var line = driver.out.readLine()
    while line != null && line != "SCALINO_LINKING_DONE" && line != "SCALINO_LINKING_FAILED" do
      modules.append(line).append('\n')
      line = driver.out.readLine()
    if line == "SCALINO_LINKING_DONE" then (0, modules.toString)
    else
      terminateLinker(driver)
      jsLongRunningLinker = None
      (1, "")

  /** The files (entry, split modules, source maps) the last `linkJs` wrote. */
  private var lastLinkedJsFiles: List[String] = Nil

  /** Runs scalino-jslink over `classpath` (entry point `mainClass`) into a fresh `outDir`; returns the JavaScript file. */
  /** What a Scala.js link is a function of: the linker's arguments, the toolchain, and the class path --
   *  a directory by the content of its `.sjsir` files (a rebuilt one can keep its size and, on a file
   *  system that counts in seconds, its time), a jar by its size and time. Nothing else in a
   *  directory is read by the linker, so nothing else is read here (a resource directory can hold
   *  large files, or a link to nothing). */
  private def jsLinkStamp(cmd: List[String], classpath: List[String]): String =
    val sb = new StringBuilder
    cmd.foreach(a => sb.append(a).append('\n'))
    sb.append(toolchainStamp).append('\n')
    def fnv(bytes: Array[Byte]): Long =
      var hash = 0xcbf29ce484222325L
      var i = 0
      while i < bytes.length do
        hash = (hash ^ (bytes(i) & 0xffL)) * 0x100000001b3L
        i += 1
      hash
    def walk(dir: java.io.File, prefix: String): Unit =
      Option(dir.listFiles()).toList.flatMap(_.toList).sortBy(_.getName).foreach { f =>
        if f.isDirectory then walk(f, prefix + f.getName + "/")
        else if f.getName.endsWith(".sjsir") && f.isFile then
          sb.append(prefix).append(f.getName).append(' ').append(java.lang.Long.toHexString(fnv(Files.readAllBytes(f.toPath)))).append('\n')
      }
    for e <- classpath do
      val f = new java.io.File(e)
      sb.append(e).append('\n')
      if f.isDirectory then walk(f, "  ")
      else if f.isFile then sb.append("  ").append(f.length()).append(' ').append(f.lastModified()).append('\n')
    hashKey(sb.toString)

  def linkJs(mainClass: String, outDir: Path, classpath: List[String], progArgs: List[String], logLevel: String, js: JsOpts, watch: Boolean = false, wipe: Boolean = true): Path =
    val cmd =
      List(tool("scalino-jslink"), "--out", outDir.toString, "--main", mainClass, "--module-kind", js.moduleKind, "--mode", js.mode, "--log", logLevel) ++
      progArgs.flatMap(a => List("--main-arg", a)) ++
      (if js.sourceMaps then Nil else List("--no-source-maps")) ++
      (if js.checkIr then List("--check-ir") else Nil) ++
      js.header.toList.flatMap(h => List("--header", h)) ++
      (if js.splitStyle == "fewest" then Nil else List("--module-split-style", js.splitStyle)) ++
      js.smallModulePackages.flatMap(p => List("--small-module-for-package", p)) ++
      js.esVersion.toList.flatMap(v => List("--es-version", v)) ++
      (if js.avoidClasses then List("--avoid-classes") else Nil) ++
      (if js.avoidLetsAndConsts then List("--avoid-lets-and-consts") else Nil) ++
      (if js.bigIntsForLongs then List("--bigints-for-longs") else Nil) ++
      (if js.wasm && !js.wasmModule then List("--wasm") else Nil) ++
      classpath
    // Nothing changed since the last link into `outDir`, and the files in it are the ones that link
    // wrote (same size and time: not another project's with the same output directory, not restored
    // or rewritten since): they are the result, what "Build skipped" is for a native link. Not under
    // -w, where the linker stays warm; a -w link also forgets the stamp, as it writes into `outDir`.
    val stampFile = Paths.get(".scalino-build", "js-link-stamps", hashKey(outDir.toAbsolutePath.normalize.toString))
    val stamp = if watch then "" else jsLinkStamp(cmd, classpath)
    def names(out: String, kind: String): List[String] =
      out.linesIterator.map(_.trim).filter(_.startsWith(kind)).map(_.stripPrefix(kind)).toList
    def outputs(out: String): String =
      hashKey((names(out, "module: ") ++ names(out, "file: ")).distinct.sorted.map { n =>
        val f = outDir.resolve(n).toFile
        if f.isFile then s"$n ${f.length()} ${f.lastModified()}" else s"$n missing"
      }.mkString("\n"))
    val reused: Option[String] =
      if watch || !Files.isRegularFile(stampFile) then None
      else
        readFile(stampFile).split("\n", 3) match
          case Array(`stamp`, written, out) if names(out, "module: ").nonEmpty && written == outputs(out) &&
              names(out, "module: ").forall(n => Files.isRegularFile(outDir.resolve(n))) => Some(out)
          case _ => None
    val linkOut = reused.getOrElse {
      Files.deleteIfExists(stampFile)
      if wipe then deleteRecursively(outDir)
      Files.createDirectories(outDir)
      val (linkExit, out) = if watch then linkJsIncremental(cmd) else runCaptureStdoutWithStatus(cmd, "Linking")
      if linkExit != 0 then fail("linking failed")
      if !watch then
        Files.createDirectories(stampFile.getParent)
        Files.write(stampFile, s"$stamp\n${outputs(out)}\n$out".getBytes("UTF-8"))
      out
    }
    val modules = linkOut.linesIterator.map(_.trim).filter(_.startsWith("module: ")).map(_.stripPrefix("module: ")).toList
    lastLinkedJsFiles = linkOut.linesIterator.map(_.trim).filter(_.startsWith("file: ")).map(_.stripPrefix("file: ")).toList
    modules match
      case List(m) => outDir.resolve(m)
      case _ => fail(s"expected one linked JavaScript module, scalino-jslink reported ${modules.size}")

  /** `--js-runtime node|deno|bun`, set from the command line by the build entry points. */
  var jsRuntime = "node"
  /** Whether the program is linked to WebAssembly (set by `resolveJsOpts`): node then has to be 24 or later. */
  private var jsWasm = false
  private var nodeChecked = false

  /** The command that runs a linked JavaScript file (append the file). `$SCALINO_NODE` names the node executable. */
  def jsRuntimeCommand(): List[String] =
    val name = jsRuntime
    if name != "node" && name != "deno" && name != "bun" then fail(s"unknown js runtime '$name' (expected node, deno or bun)")
    val exe = (if name == "node" then envOpt("SCALINO_NODE") else None).getOrElse {
      findOnPathOpt(name).getOrElse(fail(s"'$name' not found on PATH -- a Scala.js program runs on $name (--js-runtime picks another, $$SCALINO_NODE names node)"))
    }
    if !Files.isExecutable(Paths.get(exe)) then fail(s"cannot run '$exe' -- is it an executable file?")
    // Scala.js's WebAssembly uses exception references and the JS string builtins: node 20-23 fail to
    // compile the module with an error that says neither
    if name == "node" && jsWasm && !nodeChecked then
      val (exit, out) = runCaptureStdout(List(exe, "--version"))
      val major = out.stripPrefix("v").takeWhile(_.isDigit).toIntOption
      if exit == 0 && major.exists(_ < 24) then
        fail(s"a Scala.js WebAssembly program needs Node.js 24 or later, and '$exe' is $out ($$SCALINO_NODE names another node)")
      nodeChecked = true
    if name == "deno" then List(exe, "run", "--allow-all") else List(exe)

  /** What runs a standalone Wasm module (`--js-module-kind wasm`) on node: scalajs-env-nodejs 1.7.0's
   *  `importWasmModule`, the host vanilla Scala.js runs and tests such a module on. The module's imports
   *  are resolved like JavaScript imports; a relative module name from the directory given as the second
   *  argument (scalino passes the one it runs in: the link's own directory is rebuilt on every link), else
   *  from the `.wasm` file's. Its `main` runs when it is instantiated. The bytes are that project's `WasmGCArrayStringConversionModule`
   *  (Apache-2.0, Copyright EPFL), the `stringToArray`/`arrayToString` helpers its `scalajs:com` uses. */
  private val wasmModuleRunner: String =
    s"""|// Generated by scalino: runs a Scala.js standalone Wasm module (ModuleKind.WasmModule).
       |// Adapted from scalajs-env-nodejs 1.7.0 (https://github.com/scala-js/scala-js-js-envs), Apache-2.0, Copyright EPFL.
       |const helperModuleBytes = new Uint8Array([
       |  0,97,115,109,1,0,0,0,1,166,128,128,0,6,94,119,1,96,1,111,1,127,96,3,111,99,0,127,1,127,96,3,
       |  99,0,127,127,1,100,111,96,1,111,1,100,0,96,1,100,0,1,111,2,223,128,128,0,3,14,119,97,115,109,58,106,
       |  115,45,115,116,114,105,110,103,6,108,101,110,103,116,104,0,1,14,119,97,115,109,58,106,115,45,115,116,114,105,110,103,
       |  17,105,110,116,111,67,104,97,114,67,111,100,101,65,114,114,97,121,0,2,14,119,97,115,109,58,106,115,45,115,116,114,
       |  105,110,103,17,102,114,111,109,67,104,97,114,67,111,100,101,65,114,114,97,121,0,3,3,131,128,128,0,2,4,5,7,
       |  161,128,128,0,2,13,115,116,114,105,110,103,84,111,65,114,114,97,121,0,3,13,97,114,114,97,121,84,111,83,116,114,
       |  105,110,103,0,4,10,172,128,128,0,2,151,128,128,0,1,1,100,0,32,0,32,0,16,0,251,7,0,34,1,65,0,
       |  16,1,26,32,1,11,140,128,128,0,0,32,0,65,0,32,0,251,15,16,2,11
       |]);
       |const { stringToArray, arrayToString } =
       |  (await WebAssembly.instantiate(helperModuleBytes, {}, { builtins: ['js-string'] })).instance.exports;
       |const { readFile } = await import('node:fs/promises');
       |const { dirname, resolve } = await import('node:path');
       |const { pathToFileURL } = await import('node:url');
       |const path = resolve(process.argv[2]);
       |// a null prototype is required to isolate Wasm even from what's in Object.prototype
       |const importsObj = Object.create(null);
       |if (typeof scalajsCom !== 'undefined') {
       |  const comImport = Object.create(null);
       |  comImport.send = (msg) => scalajsCom.send(arrayToString(msg));
       |  importsObj["scalajs:com"] = comImport;
       |}
       |const module = await WebAssembly.compile(await readFile(path));
       |const dir = process.argv[3] !== undefined ? resolve(process.argv[3]) : dirname(path);
       |for (const importDecl of WebAssembly.Module.imports(module)) {
       |  const moduleName = importDecl.module;
       |  if (!Object.hasOwn(importsObj, moduleName)) {
       |    const resolved = (moduleName.startsWith("./") || moduleName.startsWith("../")) ? pathToFileURL(resolve(dir, moduleName)).href : moduleName;
       |    importsObj[moduleName] = await import(resolved);
       |  }
       |}
       |const instance = await WebAssembly.instantiate(module, importsObj);
       |if (typeof scalajsCom !== 'undefined') {
       |  const newReceive = instance.exports["scalajs:com/receive"];
       |  if (newReceive !== undefined) scalajsCom.init((msg) => newReceive(stringToArray(msg)));
       |}
       |""".stripMargin

  /** The command that runs a linked program: its JavaScript file, or a standalone Wasm module through
   *  `wasmModuleRunner` (written under `.scalino-build`). */
  def jsRunCommand(linked: Path): List[String] =
    if !linked.getFileName.toString.endsWith(".wasm") then jsRuntimeCommand() :+ linked.toString
    else
      val runner = Paths.get(".scalino-build", "_scratch", "run-wasm-module.mjs").toAbsolutePath
      Files.createDirectories(runner.getParent)
      if !Files.isRegularFile(runner) || readFile(runner) != wasmModuleRunner then Files.write(runner, wasmModuleRunner.getBytes("UTF-8"))
      jsRuntimeCommand() ++ List(runner.toString, linked.toAbsolutePath.toString, Paths.get("").toAbsolutePath.toString)

  /** A Wasm module's `sourceMappingURL` custom section set to `url`, the other sections unchanged (`None` if
   *  it has none). The section can sit anywhere after the header; each is id, LEB128 size, content. */
  def withWasmSourceMapUrl(wasm: Array[Byte], url: String): Option[Array[Byte]] =
    def readLeb(at: Int): (Int, Int) =
      var result = 0
      var shift = 0
      var i = at
      var more = true
      while more do
        val b = wasm(i) & 0xff
        result |= (b & 0x7f) << shift
        shift += 7
        i += 1
        more = (b & 0x80) != 0
      (result, i)
    def leb(n: Int): Array[Byte] =
      val out = new java.io.ByteArrayOutputStream
      var v = n
      while
        val b = v & 0x7f
        v >>>= 7
        out.write(if v != 0 then b | 0x80 else b)
        v != 0
      do ()
      out.toByteArray
    def str(s: String): Array[Byte] =
      val b = s.getBytes("UTF-8")
      leb(b.length) ++ b
    var pos = 8
    var found: Option[Array[Byte]] = None
    while found.isEmpty && pos < wasm.length do
      val id = wasm(pos)
      val (size, contentStart) = readLeb(pos + 1)
      val end = contentStart + size
      if id == 0 then
        val (nameLen, nameStart) = readLeb(contentStart)
        if new String(wasm, nameStart, nameLen, "UTF-8") == "sourceMappingURL" then
          val content = str("sourceMappingURL") ++ str(url)
          found = Some(wasm.take(pos) ++ (Array[Byte](0) ++ leb(content.length) ++ content) ++ wasm.drop(end))
      pos = end
    found

  /** `package` of a WebAssembly link. A standalone module (`--js-module-kind wasm`) is the `.wasm` file
   *  alone; otherwise the ES module entry point, the loader it imports and the `.wasm` file it loads, renamed
   *  after `out` (`hello.mjs`, `hello.loader.mjs`, `hello.wasm`). Source maps (the `.wasm`'s) follow. */
  def copyWasmLink(linked: Path, out: Path): Unit =
    val dir = linked.getParent
    val outDir = Option(out.toAbsolutePath.getParent).getOrElse(Paths.get("").toAbsolutePath)
    Files.createDirectories(outDir)
    val base = out.getFileName.toString.replaceAll("\\.(mjs|js|wasm)$", "")
    def copyWasm(from: Path, to: Path): Unit =
      val bytes = Files.readAllBytes(from)
      val map = from.resolveSibling(from.getFileName.toString + ".map")
      val mapName = to.getFileName.toString + ".map"
      if Files.exists(map) then
        Files.write(to, withWasmSourceMapUrl(bytes, "./" + mapName).getOrElse(bytes))
        Files.copy(map, to.resolveSibling(mapName), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      else Files.write(to, bytes)
    if linked.getFileName.toString.endsWith(".wasm") then copyWasm(linked, out)
    else
      if out.getFileName.toString.endsWith(".wasm") then
        fail(s"output path '$out': the package of --js-emit-wasm is its ES module (name it .mjs); $base.wasm is written next to it")
      val entry = readFile(linked)
      def rewire(text: String, from: String, to: String): String =
        if text.split(java.util.regex.Pattern.quote(from), -1).length != 2 then
          fail(s"cannot package the WebAssembly link: ${linked.getFileName} does not refer to $from exactly once")
        text.replace(from, to)
      val wasmName = "main.wasm"
      val rewired = rewire(rewire(entry, "\"./__loader.mjs\"", s"\"./$base.loader.mjs\""), s"\"./$wasmName\"", s"\"./$base.wasm\"")
      Files.write(out, rewired.getBytes("UTF-8"))
      Files.copy(dir.resolve("__loader.mjs"), outDir.resolve(s"$base.loader.mjs"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
      copyWasm(dir.resolve(wasmName), outDir.resolve(s"$base.wasm"))

  /** Copies the linked file to `out` (and its source map next to it, with the map reference renamed). */
  def copyJs(jsFile: Path, out: Path): Unit =
    Option(out.getParent).foreach(Files.createDirectories(_))
    val mapName = out.getFileName.toString + ".map"
    val map = jsFile.resolveSibling(jsFile.getFileName.toString + ".map")
    val lines = readFile(jsFile).split("\n", -1).toList
    val text = lines.map(l => if l.startsWith("//# sourceMappingURL=") then s"//# sourceMappingURL=$mapName" else l).mkString("\n")
    Files.write(out, text.getBytes("UTF-8"))
    if Files.exists(map) then Files.copy(map, out.resolveSibling(mapName), java.nio.file.StandardCopyOption.REPLACE_EXISTING)

  /** `jsClientOut`: the linker wrote the client straight into `outDir` (each file through a temp name and a
   *  rename, so a server hosting the directory never sees a half-written one). This records what it wrote in
   *  `manifest.json` and removes files the previous manifest listed that this build no longer produces.
   *  Anything else in the directory is left alone. */
  def writeJsClientManifest(jsFile: Path, outDir: Path): Unit =
    val manifestFile = outDir.resolve("manifest.json")
    val entry = jsFile.getFileName.toString
    val written = (entry :: lastLinkedJsFiles).distinct.filter(n => Files.exists(outDir.resolve(n))).sorted
    if Files.exists(manifestFile) then
      """"path"\s*:\s*"([^"]+)"""".r.findAllMatchIn(readFile(manifestFile)).map(_.group(1)).filterNot(written.contains).foreach { old =>
        val f = outDir.resolve(old).normalize
        if f.startsWith(outDir.normalize) then Files.deleteIfExists(f)
      }
    val entries = written.map(n => s"""    {"path": "$n", "size": ${Files.size(outDir.resolve(n))}}""")
    val manifest = s"""{\n  "entry": "$entry",\n  "files": [\n${entries.mkString(",\n")}\n  ]\n}\n"""
    val tmp = outDir.resolve("manifest.json.tmp")
    Files.write(tmp, manifest.getBytes("UTF-8"))
    Files.move(tmp, manifestFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    System.err.println(Color.gray(s"Wrote JS client to $outDir"))

  /** `//> using jsClient ../client`: the directory is a Scala.js project (its own `//> using` lines, its
   *  own entry point, plus the `//> using shared` sources of the project declaring it) built into a browser script and embedded in the server binary as the resource
   *  `/client/main.js` (+ `/client/main.js.map`). Linked as a classic script (`nomodule`) unless the client
   *  says otherwise, and optimized (fullLinkJS) when the server is built in a `release-*` native mode, like Scala Native itself (`package` alone does not change it). Returns the resource directory to put
   *  on the server's class path. */
  def buildJsClient(dir: String, shared: List[String], o: RunOpts, out: Option[String] = None, serverNativeMode: Option[String] = None): Option[Path] =
    val clientDir = Paths.get(dir)
    if !Files.isDirectory(clientDir) then fail(s"jsClient: '$dir' is not a directory")
    val (sources, _) = partitionSources(forPlatform(expandSources(clientDir :: shared.map(Paths.get(_))), "js"))
    if sources.isEmpty then fail(s"jsClient: no .scala files in '$dir'")
    val saved = jsPlatform
    jsPlatform = true
    try
      System.err.println(Color.gray(s"Building JS client ${Paths.get("").toAbsolutePath.normalize.relativize(clientDir)}"))
      // a client's `dependsOn` modules are built for Scala.js, whatever the server's platform
      val (d, moduleCp) = Modules.prepare(parseDirectives(sources), sources, "js", o)
      val repos = (d.repositories ++ o.cliRepositories).distinct
      val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
      val classpath = (moduleCp ++ List(resolveJsDeps((jsBaseDeps ++ d.deps).distinct, depsCache, repos)) ++ d.jars ++ d.resourceDirs).filter(_.nonEmpty).mkString(CP_SEP)
      val compileOnly = resolveDeps(d.compileOnlyDeps.distinct, depsCache, repos)
      val jsOpts = resolveJsOpts(d, o, defaultMode = if serverNativeMode.exists(_.startsWith("release")) then "release" else "dev")
      val outDir = out.map(Paths.get(_))
      val (_, jsFile) = buildJs(sources, Nil, d.mainClass, classpath, d.options ++ o.cliOptions, compileOnly, o.logLevel, !o.noIncremental, jsOpts, o.watch, outDirOverride = outDir)
      outDir match
        case Some(dir) =>
          writeJsClientManifest(jsFile, dir)
          None
        case None =>
          if jsOpts.splitStyle != "fewest" then fail("a jsClient with a module split style is many files: set --js-client-out (or //> using jsClientOut) to write them to a directory")
          if jsOpts.wasm then fail("a jsClient linked to WebAssembly is several files: set --js-client-out (or //> using jsClientOut) to write them to a directory")
          val resources = Paths.get(".scalino-build", "_client", "resources")
          deleteRecursively(resources)
          copyJs(jsFile, resources.resolve("client").resolve("main.js"))
          Some(resources.toAbsolutePath)
    finally jsPlatform = saved

  def buildJsAndMaybeRun(mode: String, expanded: List[Path], o: RunOpts, directives: Directives, moduleCp: List[String] = Nil, coverage: Option[Coverage.Config] = None): Int =
    if o.formats.nonEmpty then fail("--format is not supported for Scala.js")
    val allDeps = (jsBaseDeps ++ directives.deps ++ o.cliDeps).distinct
    val repos = (directives.repositories ++ o.cliRepositories).distinct
    val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
    val extraClasspath = (moduleCp ++ List(resolveJsDeps(allDeps, depsCache, repos)) ++ directives.jars ++ directives.resourceDirs).filter(_.nonEmpty).mkString(CP_SEP)
    val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
    val explicitMainClass = o.mainClassOpt.orElse(directives.mainClass)
    if splitMainClasses(explicitMainClass).size > 1 then fail(s"several main classes given (${explicitMainClass.get}): not supported for Scala.js")
    val options = directives.options ++ o.cliOptions
    val jsOpts = resolveJsOpts(directives, o)
    def link(progArgs: List[String]) = buildJs(expanded, progArgs, explicitMainClass, extraClasspath, options, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, jsOpts, o.watch)
    mode match
      case "run" =>
        if coverage.nonEmpty && jsOpts.wasmModule then fail("--coverage is not supported with --js-module-kind wasm: the coverage runtime writes its data through JavaScript")
        // Scala.js has no process arguments: they are linked into the program, so a `run` is a fresh link.
        val (_, jsFile) =
          if coverage.isEmpty then link(o.progArgs)
          else
            // the coverage runtime for JavaScript (cli/Coverage.scala) is compiled with the program
            val invoker = Coverage.jsRuntimeSource()
            val covOptions = Coverage.optionsFor(expanded, expanded.filter(isCoverageTestSource) :+ invoker)
            buildJs(expanded :+ invoker, o.progArgs, explicitMainClass, extraClasspath, options ++ covOptions, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, jsOpts, o.watch)
        runMeasured(jsRunCommand(jsFile), coverage, o, runEnvOf(directives, o))
      case "package" =>
        if jsOpts.splitStyle != "fewest" then fail("package writes one file: a js module split style is not supported here (use a jsClient with --js-client-out)")
        val (mainClass, jsFile) = link(Nil)
        val ext = jsFile.getFileName.toString.substring(jsFile.getFileName.toString.lastIndexOf('.'))
        val out = Paths.get(o.out.getOrElse(mainClass.substring(mainClass.lastIndexOf('.') + 1) + ext))
        if Files.isDirectory(out) then fail(s"output path '$out' is a directory")
        if jsOpts.wasm then copyWasmLink(jsFile, out) else copyJs(jsFile, out)
        if !o.quiet then
          val shown = if out.isAbsolute || out.startsWith("..") then out.toString else "./" + out
          val base = out.getFileName.toString.replaceAll("\\.(mjs|js|wasm)$", "")
          if jsOpts.wasmModule then
            println(s"Wrote ${out.toAbsolutePath.normalize}, a standalone WebAssembly module: its host instantiates it with the modules its @WasmImports name")
          else if jsOpts.wasm then
            println(s"Wrote ${out.toAbsolutePath.normalize} (with $base.loader.mjs and $base.wasm next to it), run it with\n  node $shown")
          else println(s"Wrote ${out.toAbsolutePath.normalize}, run it with\n  node $shown")
        0
      case "compile" =>
        compileOnly(expanded, extraClasspath, options, extraCompileOnlyClasspath, !o.noIncremental, js = true)
        0

  // `scalino test` on Scala.js. Same structure as the native pipeline (see the note above
  // `readAllBytes`): find the sbt-testing Frameworks on the class path, run a probe program for their
  // fingerprints, match the project's classes against them, generate a driver, run it. What differs:
  //  - Scala.js jars have no class files, so the class hierarchy comes from `scalino-jslink --class-table`;
  //  - the probe and the driver are JavaScript programs run by node;
  //  - Scala.js frameworks are asynchronous (`Task.execute` with a continuation), and the driver exits
  //    by setting `process.exitCode` once the last continuation has run;
  //  - no `--test-only` link trimming: the linker only keeps what the driver reaches.

  /** Class name -> `ClassInfo` for every class in `entries` (directories and jars). The IR has no access
   *  flags: everything is public, and `abstract` means "declares a method without a body". */
  def jsClassTable(entries: List[String]): Map[String, ClassInfo] =
    // Reading every jar of a test class path takes a second or two and a jar does not change in
    // place: their part of the table is kept, keyed by each jar's path, size and time.
    val (jars, rest) = entries.partition(e => Files.isRegularFile(Paths.get(e)))
    def scan(es: List[String]): String =
      if es.isEmpty then ""
      else
        val (code, out) = runCaptureStdout(List(tool("scalino-jslink"), "--class-table") ++ es)
        if code != 0 then fail("could not read the class hierarchy of the test class path")
        out
    val fromJars =
      if jars.isEmpty then ""
      else
        val key = hashKey(jars.map { j => val f = new java.io.File(j); s"$j ${f.length()} ${f.lastModified()}" }.mkString("\n"))
        val cacheFile = Paths.get(".scalino-build", "test-framework-cache", s"js-classes-$key.tsv")
        if Files.isRegularFile(cacheFile) then readFile(cacheFile)
        else
          val out = scan(jars)
          // whole or not at all: a cut-off table would name no test framework until `scalino clean`
          Files.createDirectories(cacheFile.getParent)
          val tmp = Files.createTempFile(cacheFile.getParent, "js-classes-", ".tmp")
          Files.write(tmp, out.getBytes("UTF-8"))
          Files.move(tmp, cacheFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
          out
    // The directories win over the jars, as in one scan of `entries` (the project's classes come
    // first there, and scalino-jslink keeps the first definition of a class): the map below keeps
    // the last line of a name, so the jars' lines go first.
    val out = if rest.isEmpty then fromJars else if jars.isEmpty then scan(rest) else fromJars + "\n" + scan(rest)
    out.linesIterator.flatMap { line =>
      line.split("\t", -1) match
        case Array(name, kind, sup, ifaces, flags) =>
          val fl = flags.split(",").toSet
          val access = 0x0001 | (if kind == "interface" then 0x0200 else 0) | (if fl("abstract") then 0x0400 else 0)
          Some(name -> ClassInfo(name, Option.when(sup != "-")(sup), if ifaces == "-" then Nil else ifaces.split(",").toList,
            access, kind == "module", fl("noargctor")))
        case _ => None
    }.toMap

  /** `findFrameworkClasses` over a class table. */
  def findFrameworkClassesJs(table: Map[String, ClassInfo]): List[String] =
    table.values.filter { info =>
      !info.thisClass.contains("$") && (info.accessFlags & (0x0200 | 0x0400)) == 0 && info.hasPublicNoArgCtor &&
        info.thisClass != sbtTestingFramework && isAssignableVia(info.thisClass, sbtTestingFramework, table.get)
    }.map(_.thisClass).toList.sorted

  /** `probeFingerprints`, with the probe compiled with -scalajs, linked by scalino-jslink and run on node. */
  def probeFingerprintsJs(frameworkFqcns: List[String], testClasspath: String, cc: CompileClasspath, userClassesDir: Path, cacheDir: Path, logLevel: String): List[SubclassSpec] =
    Files.createDirectories(cacheDir)
    val key = "js-" + sanitizeKey(frameworkFqcns.sorted.mkString(",")) + "-" + hashKey(testClasspath)
    val cacheFile = cacheDir.resolve(s"probe-$key.tsv")
    if Files.exists(cacheFile) then parseProbeOutput(readFile(cacheFile))
    else
      val scratch = Paths.get(".scalino-build", "_scratch", "probe-js")
      Files.createDirectories(scratch)
      val probeSrc = scratch.resolve("ScalinoCliProbeMain.scala")
      Files.write(probeSrc, probeSourceFor(frameworkFqcns).getBytes("UTF-8"))
      val probeClasses = scratch.resolve("classes")
      compileToClasses(List(probeSrc), probeClasses, cc.copy(compileCp = s"$userClassesDir$CP_SEP${cc.compileCp}"), Nil, true, js = true, daemon = false)
      val jsFile = linkJs("ScalinoCliProbeMain", scratch.resolve("link"),
        probeClasses.toString :: userClassesDir.toString :: testClasspath.split(CP_SEP).filter(_.nonEmpty).toList,
        Nil, logLevel, JsOpts(sourceMaps = false))
      val (exit, out) = runCaptureStdout(jsRuntimeCommand() :+ jsFile.toString)
      if exit != 0 then fail("test-framework probe failed to run")
      Files.write(cacheFile, out.getBytes("UTF-8"))
      parseProbeOutput(out)

  /** The JavaScript counterpart of `generateTestMain`: one `Framework` per distinct framework class, a
   *  `TaskDef` per discovered suite, tasks run through the asynchronous `execute` until none are left. */
  def generateTestMainJs(matches: List[TestMatch]): String =
    val groups = matches.groupBy(_.frameworkFqcn).toList.zipWithIndex.map { case ((fqcn, ms), idx) =>
      val taskDefs = ms.map { m =>
        s"""        new sbt.testing.TaskDef(${'"'}${m.className}${'"'}, pick(${'"'}${m.superclassName}${'"'}, ${m.isModule}), false, Array(new sbt.testing.SuiteSelector))"""
      }.mkString(",\n")
      s"""      (next: () => Unit) =>
         |        val fw: sbt.testing.Framework = new $fqcn()
         |        val fps = fw.fingerprints()
         |        def pick(superclassName: String, isModule: Boolean): sbt.testing.Fingerprint =
         |          fps.collectFirst { case s: sbt.testing.SubclassFingerprint if s.superclassName() == superclassName && s.isModule() == isModule => s }.get
         |        val taskDefs: Array[sbt.testing.TaskDef] = Array(
         |$taskDefs
         |        )
         |        val runner = fw.runner(args, Array.empty[String], null)
         |        runTasks(runner.tasks(taskDefs), () => {
         |          val summary = runner.done()
         |          if summary != null && summary.nonEmpty then println(summary)
         |          next()
         |        })""".stripMargin
    }.mkString(",\n")

    s"""import scala.scalajs.js
       |
       |object ScalinoCliTestMain:
       |  def main(args: Array[String]): Unit =
       |    val process = js.Dynamic.global.process
       |    def env(name: String): Option[String] = process.env.selectDynamic(name).asInstanceOf[js.UndefOr[String]].toOption
       |    // Same NO_COLOR/CLICOLOR_FORCE/TERM=dumb/isatty convention as scalino itself (cli/ScalinoCli.scala's Color).
       |    val colorOn =
       |      env("NO_COLOR").isEmpty &&
       |      ((env("CLICOLOR_FORCE").exists(_ != "0")) ||
       |       (!env("TERM").contains("dumb") && process.stdout.isTTY.asInstanceOf[js.UndefOr[Boolean]].getOrElse(false)))
       |    def paint(code: String, s: String): String = if colorOn then code + s + "\\u001b[0m" else s
       |    def red(s: String): String = paint("\\u001b[1;31m", s)
       |    def green(s: String): String = paint("\\u001b[1;32m", s)
       |
       |    val logger = new sbt.testing.Logger:
       |      def ansiCodesSupported(): Boolean = false
       |      def error(msg: String): Unit = System.err.println(msg)
       |      def warn(msg: String): Unit = System.err.println(msg)
       |      def info(msg: String): Unit = println(msg)
       |      def debug(msg: String): Unit = ()
       |      def trace(t: Throwable): Unit = t.printStackTrace()
       |    val loggers = Array[sbt.testing.Logger](logger)
       |
       |    var passed = 0
       |    var failed = 0
       |    var errored = 0
       |    var skipped = 0
       |    val handler = new sbt.testing.EventHandler:
       |      def handle(e: sbt.testing.Event): Unit =
       |        e.status() match
       |          case sbt.testing.Status.Success => passed += 1
       |          case sbt.testing.Status.Failure =>
       |            failed += 1
       |            println(red("FAILED: " + e.fullyQualifiedName()))
       |            if e.throwable().isDefined() then e.throwable().get().printStackTrace()
       |          case sbt.testing.Status.Error =>
       |            errored += 1
       |            println(red("ERROR: " + e.fullyQualifiedName()))
       |            if e.throwable().isDefined() then e.throwable().get().printStackTrace()
       |          case sbt.testing.Status.Skipped | sbt.testing.Status.Ignored | sbt.testing.Status.Pending | sbt.testing.Status.Canceled =>
       |            skipped += 1
       |
       |    // Runs `tasks`, then the tasks they return, and so on; `done` after the last one.
       |    def runTasks(tasks: Array[sbt.testing.Task], done: () => Unit): Unit =
       |      if tasks.isEmpty then done()
       |      else
       |        var pending = tasks.length
       |        val following = scala.collection.mutable.ArrayBuffer.empty[sbt.testing.Task]
       |        for t <- tasks do
       |          t.execute(handler, loggers, (more: Array[sbt.testing.Task]) => {
       |            following ++= more
       |            pending -= 1
       |            if pending == 0 then runTasks(following.toArray, done)
       |          })
       |
       |    def finish(): Unit =
       |      val summaryLine = "scalino: " + passed + " passed, " + failed + " failed, " + errored + " errored, " + skipped + " skipped"
       |      println(if failed > 0 || errored > 0 then red(summaryLine) else green(summaryLine))
       |      if failed > 0 || errored > 0 then process.exitCode = 1
       |
       |    def runGroups(groups: List[(() => Unit) => Unit]): Unit = groups match
       |      case Nil => finish()
       |      case group :: rest => group(() => runGroups(rest))
       |
       |    runGroups(List(
       |$groups
       |    ))
       |""".stripMargin

  def testJs(expanded: List[Path], o: RunOpts, directives: Directives, moduleCp: List[String] = Nil, coverage: Option[Coverage.Config] = None): Int =
    val repos = (directives.repositories ++ o.cliRepositories).distinct
    val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
    // One resolution for main and test dependencies: resolved apart, a framework's own (older) Scala 3
    // and Scala.js libraries would sit next to ours on the class path.
    val testDeps = (jsBaseDeps ++ directives.deps ++ o.cliDeps ++ directives.testDeps).distinct
    val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
    val testClasspath = (moduleCp ++ List(resolveJsDeps(testDeps, depsCache, repos)) ++ directives.jars ++ directives.resourceDirs).filter(_.nonEmpty).mkString(CP_SEP)
    val options = directives.options ++ o.cliOptions ++ directives.testOptions
    val jsOpts = resolveJsOpts(directives, o)
    if jsOpts.wasmModule then
      fail("scalino test does not support --js-module-kind wasm: test frameworks (munit, utest, ...) and the test driver use JavaScript interop, which a standalone Wasm module has none of (--js-emit-wasm tests on WebAssembly)")
    val cc = computeJsCompileClasspath(testClasspath, extraCompileOnlyClasspath)

    // Pass 1: the project's own sources, to scan before the driver (which names those classes) exists.
    val classesDir = Paths.get(".scalino-build", "_scratch", "test-classes-js")
    compileToClasses(expanded, classesDir, cc, options, !o.noIncremental, js = true)

    val testJars = testClasspath.split(CP_SEP).filter(_.nonEmpty).toList
    val table = jsClassTable(classesDir.toString :: testJars)
    val explicitFramework = o.testFrameworkOpt.orElse(directives.testFramework)
    val frameworkFqcns = explicitFramework.map(List(_)).getOrElse(findFrameworkClassesJs(table))
    if frameworkFqcns.isEmpty then
      fail("no test framework found on the classpath -- add a `//> using test.dep \"org::name::version\"` for " +
        "a framework with a Scala.js port (e.g. munit, utest, scalatest, zio-test-sbt), or pass --test-framework <class>")

    val specs = probeFingerprintsJs(frameworkFqcns, testClasspath, cc, classesDir, Paths.get(".scalino-build").resolve("test-probe-cache"), o.logLevel)
    if specs.isEmpty then
      fail(s"${frameworkFqcns.mkString(", ")}: no SubclassFingerprint reported -- annotation-based (JUnit4-style) test discovery isn't supported")

    val local = jsClassTable(List(classesDir.toString)).values.toList
    val discovered = matchTestClasses(local, specs, table.get)
    val matches = o.testOnly match
      case Some(glob) => discovered.filter(m => testOnlyMatches(glob, m.className))
      case None => discovered
    if matches.isEmpty then
      if !o.quiet then
        val why = if discovered.isEmpty then "no tests found" else s"no test class matches --test-only ${o.testOnly.get}"
        println(Color.action(s"scalino: $why", System.out))
      if discovered.isEmpty || o.testOnly.isEmpty then 0 else 1
    else
      val driverSrc = Paths.get(".scalino-build", "_scratch", "ScalinoCliTestMain.scala")
      Files.write(driverSrc, generateTestMainJs(matches).getBytes("UTF-8"))
      val driverClasses = compileTestDriver(driverSrc, "test-driver-classes-js", classesDir, cc, options, !o.noIncremental, js = true)
      // `--coverage`: pass 2 is the instrumented one (pass 1 above, scanned for suites, is not); the
      // suites, the driver and the JavaScript coverage runtime are compiled without instrumentation.
      val (sources, buildOptions) =
        if coverage.isEmpty then (expanded, options)
        else
          val invoker = Coverage.jsRuntimeSource()
          val suiteNames = discovered.map(m => m.className.substring(m.className.lastIndexOf('.') + 1)).toSet
          val suites = expanded.filter(p => isCoverageTestSource(p) || extractDeclaredNames(readFile(p)).exists(suiteNames))
          (expanded :+ invoker, options ++ Coverage.optionsFor(expanded, suites :+ invoker))
      // The framework's arguments (`--tests=...`) are the driver's `args`, linked in like any Scala.js program's.
      // Into the test scope's own directory, not `classes-js`: that one is the main scope's, and
      // rewriting it with test sources and dependencies would make the next `run` rebuild everything.
      val (_, jsFile) = buildJs(sources, o.progArgs, Some("ScalinoCliTestMain"), testClasspath, buildOptions, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, jsOpts,
        classesDir = Some(Paths.get(".scalino-build", "_scratch", Coverage.classesDirName("test-classes-js"))),
        linkOnlyClasspath = List(driverClasses.toString))
      val exit = runInherited(jsRuntimeCommand() :+ jsFile.toString, extraEnv = runEnvOf(directives, o))
      finishCoverage(coverage, exit, o)

  // CLI surface, scala-cli-shaped:
  //   scalino <sources...>                       run (default command, like
  //                                            `scala-cli Foo.scala`)
  //   scalino run <sources...> [options]
  //   scalino compile [options]      (sources default to `.`; explicit
  //                                  <sources...> accepted, scala-cli compat)
  //   scalino package <sources...> -o <out> [options]
  //   scalino version / scalino --help
  // options: --main-class X | --dep coord | -S/--scala ver |
  //          -O/--scalac-option opt | -w/--watch | -o/--output path
  //          (package only) | -v/--verbose | -q/--quiet | -- <program args...>

  def printVersion(): Unit =
    println(s"scalino ${BuildInfo.scalinoVersion} -- Scala ${BuildInfo.scalaVersion}, Scala Native ${BuildInfo.nativeVersion}, Scala.js ${BuildInfo.scalaJsVersion}")

  private def oMain: String =
    s"""|  --main-class <name>        explicit entry point (skips auto-detection); repeatable or
       |                             comma-separated for `package`: one binary per main class
       |""".stripMargin

  private def oDeps: String =
    s"""|  --dep <coord>              add a dependency (repeatable; no -d short form -- real
       |                             scala-cli's -d means --output, not --dependency)
       |  --compile-dep <coord>      add a compile-time-only dependency (repeatable)
       |""".stripMargin

  private def oRepo: String =
    s"""|  -r, --repository <repo>   extra Maven repository for dependency resolution (repeatable;
       |                             passed straight through to `cs fetch -r`, e.g. a URL or
       |                             `sonatype:snapshots`)
       |""".stripMargin

  private def oScala: String =
    s"""|  -S, --scala <version>      declare a Scala version (must match ${BuildInfo.scalaVersion})
       |""".stripMargin

  private def oScalac: String =
    s"""|  -O, --scalac-option <opt>  pass an extra compiler flag (repeatable)
       |""".stripMargin

  private def oWatch: String =
    s"""|  -w, --watch                rebuild on source changes; for `run`, the program keeps running while it
       |                             builds, and is restarted once the build succeeds (a failed build leaves it alone)
       |  --watching, --watching-path <path>   extra path to watch under -w (repeatable;
       |                             file or directory, watched recursively)
       |""".stripMargin

  private def oArgsFile: String =
    s"""|  --args-file <path>         expand to the file's contents as extra scalac options
       |                             (dotc's own native `@file` response-file expansion --
       |                             one option per line, `#` starts a line comment)
       |""".stripMargin

  private def oOut: String =
    s"""|  -o, --output <path>        output path (package only)
       |""".stripMargin

  private def oPackage: String =
    s"""|  --format <list>            distribution format(s), comma-separated or repeated:
       |                               binary  bare native executable (default; uses -o <file>)
       |                               tar     <name>-<ver>-<triple>.tar.gz + .sha256 (Linux, macOS)
       |                               deb     Debian/Ubuntu package (Linux/glibc)
       |                               rpm     RHEL/Fedora/SUSE package (Linux/glibc; needs rpmbuild)
       |                               docker  Dockerfile + image (builds with docker/podman if present)
       |                               brew    Homebrew formula over every tarball in the output dir
       |                             with any non-binary format, -o is an output *directory* (default: packages)
       |  --pkg-name <name>         package name (default: the main class, lowercased)
       |  --pkg-version <version>   package version
       |  --release-url <url>       where the tarballs will be published (brew)
       |  --sbom                    also write <out>.cdx.json, a CycloneDX bill of materials (see `deps sbom`)
       |  --no-audit                do not look the dependencies up for known vulnerabilities afterwards
       |                             (see `deps audit`)
       |""".stripMargin

  private def packageDirectivesBlock: String =
    s"""|packaging directives (for `--format`):
       |  //> using packageName my-app
       |  //> using packageVersion 1.2.3
       |  //> using packageDescription "One-line summary"   (quote values containing spaces)
       |  //> using packageMaintainer "Jane Doe <jane@example.com>"
       |  //> using packageLicense MIT
       |  //> using packageHomepage https://example.com
       |  //> using packageDep libssl3             (extra runtime dependency, repeatable; deb/rpm)
       |  //> using packageFile ./my-app.service:/lib/systemd/system/my-app.service   (extra installed file)
       |  //> using packageDockerBase gcr.io/distroless/cc-debian13   (default debian:stable-slim, alpine on musl)
       |  //> using packageDockerImage ghcr.io/me/my-app
       |  //> using packageReleaseUrl https://github.com/me/my-app/releases/download/v1.2.3
       |
       |There is no cross-compilation: every package holds the binary built on this host. Build
       |each OS/arch on its own CI runner into the same output dir, then run `--format brew` last.
       |""".stripMargin

  private def oVerbose: String =
    s"""|  -v, --verbose              show full build-tool debug output (raw clang/linker invocations)
       |""".stripMargin

  private def oQuiet: String =
    s"""|  -q, --quiet                only show warnings/errors
       |""".stripMargin

  private def oColor: String =
    s"""|  --color <always|auto|never>   colorize output (auto by default; also honors
       |                             NO_COLOR/CLICOLOR_FORCE, cargo/scala-cli-style)
       |""".stripMargin

  private def oDebug: String =
    s"""|  --test                     debug the tests (what `scalino test` runs) instead of the program
       |  --break <where>            stop there, then run: `Main.scala:12`, or a method, `Main.main`;
       |                             repeatable. Without one, LLDB waits for `run`
       |  --lldb-command <cmd>       an LLDB command to run after those; repeatable
       |  --batch                    run LLDB's commands and quit (scripts, CI)
       |  --dap                      be the debug adapter of an editor (Debug Adapter Protocol on stdio)
       |""".stripMargin

  private def debugNote: String =
    s"""|The build is in debug mode with the optimizer off (--native-mode and --native-optimize
       |change that) and has debug info. LLDB comes from the PATH, the Xcode Command Line Tools,
       |or next to clang; SCALINO_LLDB picks one. It loads Scala Native's LLDB script: values are
       |shown by their runtime class (`List(1, 2, 3)`, `Some("x")`, case classes by field),
       |backtraces have Scala names, and `sn help` lists its commands (`sn bt`, `sn break`,
       |`sn catch`, `sn print`, `sn threads`).
       |
       |`scalino debug --dap` is for editors: it starts lldb-dap (SCALINO_LLDB_DAP picks one) and
       |builds the program when the editor launches it. Its launch configuration:
       |  "sources"      files or directories to build (default: the "cwd")
       |  "cwd"          the project directory, where the program runs
       |  "mainClass", "args", "env", "test", "testOnly"   as on the command line
       |  "scalinoArgs"  more options for the build, e.g. ["--native-mode", "release-fast"]
       |Anything else goes to lldb-dap as it is ("stopOnEntry", "initCommands", ...).
       |""".stripMargin

  private def oTestFw: String =
    s"""|  --test-framework <class>   explicit test framework class (skips auto-detection; test only)
       |""".stripMargin

  private def oTestOnly: String =
    s"""|  --test-only <glob>         only run test classes whose fully-qualified name matches the glob
       |                             (test only); the rest are left out of the linked binary entirely
       |""".stripMargin

  private def oBench: String =
    s"""|  --only <pattern>           only the benchmarks whose id (`Group/name`) contains <pattern>, or
       |                             matches it when it has `*` or `?` (bench only)
       |  --save <name>              keep the results as the baseline <name> (bench only)
       |  --compare <name>           compare with the baseline <name>; `last` is the previous run (bench only)
       |  --fail-on-regression       with --compare: exit with 1 when a benchmark got slower (bench only)
       |  --time <duration>          time spent measuring each benchmark: 1s by default (bench only)
       |  --warmup <duration>        time spent warming each one up first: 300ms by default, 1s on
       |                             Scala.js (bench only)
       |  --samples <n>              samples per benchmark: 20 by default (bench only)
       |  --noise <percent>          a change smaller than this is no change: 2 by default (bench only)
       |  --format json              the results as JSON on stdout, the table on stderr (bench only)
       |  --list                     print the benchmark ids, run nothing (bench only)
       |""".stripMargin

  private def oFuzz: String =
    s"""|  --time <duration>          stop after this long (whole seconds: 30s, 10m); with --minimize,
       |                             how long to look for smaller inputs, 60s by default (fuzz only)
       |  --runs <n>                 stop after n inputs (fuzz only)
       |  --jobs <n>                 fuzz in n processes at once, sharing the corpus (fuzz only)
       |  --max-len <n>              inputs of at most n bytes; libFuzzer picks 4096 otherwise (fuzz only)
       |  --minimize                 shrink the crashing input given after the target (fuzz only)
       |  --list                     print the fuzz targets, run nothing (fuzz only)
       |  -- <libFuzzer options>     passed to libFuzzer as they are: `-- -dict=fuzz/json.dict -timeout=5`
       |""".stripMargin

  private def fuzzNote: String =
    s"""|`fuzz` builds the main sources with the fuzz targets: `<name>.fuzz.scala` files and
       |the files under a `fuzz/` directory, which `run`, `test` and `package` leave out. A
       |target is an object extending scalino.fuzz.FuzzTarget (the small library `fuzz`
       |compiles in with them):
       |
       |  object ParseFuzz extends scalino.fuzz.FuzzTarget:
       |    def fuzz(data: Array[Byte]): Unit =
       |      Parser.parse(new String(data, "UTF-8"))
       |
       |libFuzzer calls `fuzz` with input after input, keeping the ones that reach code no
       |earlier input reached and changing those. An exception escaping `fuzz`, a crash, a
       |sanitizer report, a timeout (libFuzzer's -timeout, 1200s by default) or running out
       |of memory stops the run; the input is written to fuzz/artifacts/<target>/ and the
       |command prints how to replay it. scalino.fuzz.Input(data) reads typed values off the
       |input (int(0, 10), boolean(), string(16), pick(choices)) for targets that take more
       |than bytes.
       |
       |The corpus, the inputs worth keeping, is fuzz/corpus/<target>/: put seed inputs there
       |and commit it, each run starts from it. Without --time or --runs a run goes on until
       |Ctrl+C. A magic value compared byte by byte is often found only with libFuzzer's value
       |profile (`-- -use_value_profile=1`), a keyword compared as a String with a dictionary
       |(`-- -dict=<file>`) or a seed input that has it.
       |
       |The program is linked in release-fast mode with AddressSanitizer, so memory errors in
       |C code and in Ptr/stackalloc/Zone code are bugs it finds too (Scala objects are the
       |GC's, which AddressSanitizer doesn't look into: an out-of-bounds Array index is an
       |exception anyway). `--native-mode` picks another mode, `--sanitize undefined` another
       |sanitizer, `--sanitize none` none, for 10-15% more inputs a second.
       |
       |libFuzzer comes with clang's compiler-rt: Homebrew's llvm has it, Apple's clang doesn't;
       |on Debian/Ubuntu it is in libclang-rt-<version>-dev. Linux and macOS only.
       |""".stripMargin

  private def benchNote: String =
    s"""|`bench` builds the main sources with the benchmark ones: `<name>.bench.scala` files and
       |the files under a `bench/` or `benches/` directory, which `run`, `test` and `package`
       |leave out. A benchmark group is an object extending scalino.bench.Benchmarks (the
       |small library `bench` compiles in with them):
       |
       |  object Sorting extends scalino.bench.Benchmarks:
       |    val data = Array.fill(10_000)(scala.util.Random.nextInt())
       |    bench("sorted")(data.sorted)
       |    bench("sort in place", data.clone())(a => java.util.Arrays.sort(a))
       |
       |The second form builds a fresh input for each call, outside the timing. What a body
       |returns is kept, so the optimizer can't skip the work; inside a body,
       |scalino.bench.Blackhole.consume(x) does the same for a value. The program is linked
       |in release-fast mode (Scala.js: fullLinkJS) unless `--native-mode`, `--js-mode` or their
       |directives say otherwise.
       |
       |Each benchmark is warmed up, then timed in samples; the table shows the median time per
       |call, the spread of the samples (standard deviation) and the bytes allocated per call.
       |Results are kept in .scalino-build/bench/: `last` is always the previous run, `--save`
       |names one. A change against `--compare` counts when it is bigger than `--noise` and the
       |samples of the two runs differ (a Mann-Whitney U test, 95%); `--fail-on-regression`
       |then fails the command when one got slower, for CI. Under `-w` each run is compared with
       |the one before. A baseline belongs to the platform it was measured on: a Scala.js run
       |can't be compared with a Scala Native one. Scala.js runs on node (`--js-runtime`), each
       |benchmark in a process of its own (V8 would otherwise optimize a benchmark's code with
       |what it saw in the earlier ones), and has no allocation column.
       |""".stripMargin

  private def oCoverage: String =
    s"""|  --coverage                 build with coverage instrumentation, run, and print a coverage
       |                             table (`run` and `test`; see "coverage" below)
       |  --coverage-report <fmts>   also write reports, comma-separated: ${Coverage.Formats.mkString(", ")}
       |  --coverage-dir <dir>       where reports go (default: coverage)
       |  --coverage-fail-under <pct>            fail when statement coverage is lower
       |  --coverage-fail-under-branches <pct>   fail when branch coverage is lower
       |  --coverage-fail-under-file <pct>       fail when any file's statement coverage is lower
       |""".stripMargin

  private def oProfile: String =
    s"""|  --profile                  run with the sampling profiler and write a flamegraph
       |                             (`run` and `test`, Scala Native; see "profile" below)
       |  --profile=alloc            sample allocations instead of CPU time
       |  --profile-dir <dir>        where the flamegraph goes (default: profile)
       |  --profile-rate <hz>        CPU samples per second of each thread's CPU time
       |                             (default 100)
       |""".stripMargin

  private def profileNote: String =
    s"""|profile:
       |  `--profile` runs the program with Scala Native's sampling profiler on: 100
       |  times a second of each thread's CPU time, its stack is recorded. When the
       |  program exits, scalino prints the hottest functions and writes
       |  profile/cpu.html (a flamegraph to open in a browser), cpu.speedscope.json
       |  (https://www.speedscope.app) and cpu.folded (flamegraph.pl, inferno).
       |  `--profile=alloc` records where memory is allocated instead, sampled about
       |  every 512 KiB. Builds in release-fast unless --native-mode says otherwise.
       |  The profile is written at exit: System.exit, the end of main, or Ctrl+C;
       |  not when the program is killed. Not on Windows, Cosmopolitan or Scala.js.
       |  A short run gives few samples: raise the rate with `--profile-rate 1000`.
       |  With --native-debug-info, functions and the hottest lines get file and line
       |  numbers (from llvm-symbolizer, atos or addr2line).
       |
       |  scalino run . --profile
       |  scalino test --profile=alloc --test-only MySuite
       |""".stripMargin

  private def coverageNote: String =
    s"""|`--coverage` compiles the program with the Scala 3 compiler's own coverage
       |instrumentation (`-coverage-out`, scoverage's data format), runs it, and
       |prints statement and branch coverage per file. `test --coverage` measures
       |the program, not the suites: sources under a `test` directory, `*.test.scala`
       |files and files declaring a test class are not instrumented. `dependsOn`
       |modules are measured with the root. Instrumented classes are kept apart
       |from the normal build, so switching between the two stays incremental.
       |
       |  scalino test --coverage
       |  scalino test --coverage-report html,lcov --coverage-fail-under 80
       |  scalino coverage --coverage-report cobertura   (reports again from the last run's data)
       |
       |Formats: `html` (coverage/index.html), `lcov` (lcov.info), `cobertura`
       |(cobertura.xml), `scoverage` (scoverage.xml, as sbt-scoverage writes it) and
       |`json` (coverage.json); the table is always printed, also with -q. The raw
       |data stays in .scalino-build/coverage-data for scoverage's own tools. Below a
       |threshold the command exits with 1 (when the program itself succeeded).
       |Code between `// $$COVERAGE-OFF$$` and `// $$COVERAGE-ON$$` is not measured.
       |Directives (flags win):
       |  //> using coverage.report html lcov
       |  //> using coverage.dir target/coverage
       |  //> using coverage.failUnder 80
       |  //> using coverage.failUnderBranches 60
       |  //> using coverage.failUnderFile 50
       |  //> using coverage.exclude "src/generated/**"   (glob, relative to the current directory)
       |  //> using coverage.excludeClass ".*Codec"        (regex on fully-qualified class names)
       |Scala.js works on node, bun and deno. `run -w --coverage` prints the table
       |each time the program ends: on its own, stopped for a rebuild, or by Ctrl+C.
       |--interpret is not supported.
       |""".stripMargin

  private def oNoInc: String =
    s"""|  --no-incremental           always fully recompile (skip the incremental-compile cache)
       |  --no-daemon                compile with a fresh scalino-dotc instead of the background one
       |                             that keeps the compiler warm between builds (also
       |                             SCALINO_DOTC_DAEMON=0; off by default when $$CI is set)
       |""".stripMargin

  private def oInterpret: String =
    s"""|  --interpret                run the program on scalino-dotc's tree interpreter instead of
       |                             linking a native binary: no link step, for a fast edit-run
       |                             loop. Code that needs the native runtime (@extern,
       |                             scala.scalanative.unsafe, threads, Future) is linked as usual
       |                             (also when the interpreter hits an unsupported construct
       |                             before the program printed anything)
       |""".stripMargin

  private def replNote: String =
    s"""|repl:
       |  Inputs are compiled in one warm scalino-dotc and run on its tree interpreter: no JVM,
       |  no linking. The given sources (and dependencies) are on the classpath.
       |  :help :quit :type <expr> :imports :reset :load <file>
       |  Not supported: code needing the native runtime (@extern, scala.scalanative.unsafe,
       |  threads), line editing/history (pipe through rlwrap for that).
       |""".stripMargin

  private def oRepl: String =
    s"""|  --repl-init-script <code>  run <code> before the first prompt
       |  --repl-quit-after-init     exit after the init script
       |""".stripMargin

  private def scriptsNote: String =
    s"""|scripts:
       |  A `.sc` file given as a source is a script: top-level statements run in order,
       |  the program arguments are `args`. Directories never pick up `.sc` files.
       |""".stripMargin

  private def oOffline: String =
    s"""|  --offline                  never touch the network: resolve from $LockFileName and the
       |                             local artifact cache only (also SCALINO_OFFLINE=1). Cache dir:
       |                             $$SCALINO_CACHE (-> COURSIER_CACHE), else coursier's default
       |""".stripMargin

  private def lockNote: String =
    s"""|lockfile:
       |  `scalino deps lock <sources...>` resolves all dependencies and writes $LockFileName
       |  (per artifact: cache-relative path, URL, sha256; per set, the dependency graph). While
       |  it exists, builds and `deps tree` use it instead of resolving -- reproducible, and
       |  fetchable up front by Nix and friends. Like `package`, it then warns about dependencies
       |  with known vulnerabilities (`deps audit`); --no-audit to skip that.
       |""".stripMargin

  private def publishOpts(local: Boolean): String =
    s"""|  --organization <org>       groupId (default: io.github.<owner> of a GitHub `origin`${if local then ", else `default`" else ""})
       |  --name <name>              artifact name, before the platform suffix (default: the directory name)
       |  --module-name <name>       full artifactId (default: <name>_native${BuildInfo.nativeBinaryVersion}_3 or <name>_sjs1_3)
       |  --project-version <ver>    version${if local then " (default 0.1.0-SNAPSHOT)" else ""}
       |  --compute-version <how>    git:tag (HEAD's tag, v dropped) or git:dynver (sbt-dynver style)
       |  --url, --license, --vcs, --description, --developer, --version-scheme   POM metadata,
       |                             as the publish.* directives below
       |  --sources=false, --doc=false   leave out the sources / javadoc jar
       |""".stripMargin + (
      if local then
        s"""|  --ivy2-home <dir>          ivy home to publish into (default ~/.ivy2; the repository is <dir>/local)
           |  --m2                       publish to the Maven local repository (~/.m2/repository) instead
           |  --m2-home <dir>            Maven local repository to publish into (implies --m2)
           |""".stripMargin
      else
        s"""|  -R, --publish-repository <repo>   central (default: Sonatype Central Portal; -SNAPSHOT
       |                             versions go to its snapshots repository), an https:// Maven
       |                             repository (HTTP PUT), a directory or file: URL, ivy2-local, m2-local
       |  --user, --password <secret>   repository credentials: env:NAME, file:path or value:text
       |                             (default $$SONATYPE_USERNAME / $$SONATYPE_PASSWORD, the portal's user token)
       |  --signer <gpg|none>        gpg by default for Central and when a key is given
       |  --gpg-key <id>             key to sign with (gpg --local-user)
       |  --gpg-option <opt>         extra gpg flag (repeatable)
       |  --secret-key <secret>      armored secret key, or its base64 (default $$PGP_SECRET), imported
       |                             into a throwaway GNUPGHOME; --secret-key-password <secret>
       |                             (default $$PGP_PASSPHRASE)
       |  --manual-release           leave the Central deployment validated, for publishing from
       |                             the portal (default: published automatically once validated)
       |  --dummy                    build and sign everything, upload nothing
       |""".stripMargin)

  private def publishNote: String =
    s"""|publish directives (scala-cli's; `publish.ci.<key>` overrides `publish.<key>` when $$CI is set):
       |  //> using publish.organization io.github.me
       |  //> using publish.name mylib
       |  //> using publish.version 1.2.3            (or: publish.computeVersion git:tag)
       |  //> using publish.description "One-line summary"
       |  //> using publish.url https://github.com/me/mylib
       |  //> using publish.license Apache-2.0       (SPDX id, or "name:url")
       |  //> using publish.versionControl github:me/mylib
       |  //> using publish.developer "me|My Name|https://github.com/me"   (repeatable; |email optional)
       |  //> using publish.versionScheme early-semver
       |  //> using publish.repository central
       |  //> using publish.gpgKey 0123ABCD          publish.secretKey env:PGP_SECRET
       |  //> using publish.user env:SONATYPE_USERNAME   publish.password env:SONATYPE_PASSWORD
       |
       |The main jar holds the .tasty and the .nir (Scala Native) or .sjsir (Scala.js) dotc wrote,
       |plus the resource directories; there are no .class files (no JVM backend). Use --js to
       |publish the Scala.js artifact (<name>_sjs1_3). A project depends on the result with
       |`//> using dep <org>::<name>::<version>`.
       |""".stripMargin

  private def oProgArgs: String =
    s"""|  -- <args...>               program args (run) or test-framework filter args (test),
       |                             e.g. `scalino test . -- "*MySuite*"` (munit/utest-style filter)
       |""".stripMargin

  private def nativeOpts: String =
    s"""|  --native-mode <mode>       debug|release-fast|release-size|release-full (debug by default)
       |  --native-gc <gc>           immix|commix|boehm|none (immix by default)
       |  --native-lto <lto>         none|thin|full (none by default)
       |  --native-clang <path>      path to the clang command (autodetected from PATH by default)
       |  --native-clangpp <path>    path to the clang++ command (autodetected from PATH by default)
       |  --native-pkg-config <mod>  add `pkg-config --cflags/--libs <mod>` to the compile and link options (repeatable)
       |  --native-linking <opt>     extra option passed to clang verbatim during linking (repeatable)
       |  --post-link <cmd>          run <cmd> on the linked binary before it is started or packaged: its
       |                             absolute path is the last argument and $$SCALINO_OUTPUT. Split like a shell
       |                             would, no expansion (repeatable, run in order; a non-zero exit fails the
       |                             build, a failed rebuild under -w keeps the old program). Scala.js: not run
       |  --run-env <KEY=VALUE>     extra environment variable for the program run/test start, on top of
       |                             scalino's own (repeatable; applied again after every -w restart)
       |  --native-compile <opt>     extra compile option, all sources (repeatable)
       |  --native-c-compile <opt>   extra compile option, C and assembler (.S) files, not C++ (repeatable): guard
       |                             -include'd headers with __ASSEMBLER__
       |  --native-cpp-compile <opt> extra compile option, C++ files only (repeatable)
       |  --native-prune <pattern>   link-time prune: replace the bodies of every method of a class
       |                             (`pkg.Class`), package (`pkg.sub`) or method (`pkg.Class#name`) with a
       |                             throw, dropping whatever was reachable only through them (repeatable)
       |  --native-target <target>  app|static|dynamic (app by default). `package` with dynamic writes a shared
       |                             library (libNAME.so, libNAME.dylib, NAME.dll) exporting the @exported
       |                             functions, named after -o, packageName or the project directory
       |  --native-target-triple <t> cross-compile for this target triple, e.g. aarch64-unknown-linux-musl
       |                             (repeatable or comma-separated; one link process builds all of them,
       |                             `package` only; several targets write `<out>-<triple>`)
       |  --native-sysroot <t>=<dir> sysroot for cross target <t> (repeatable)
       |  --embed-resources          embed resources into the binary (readable via the Java resources API)
       |  --native-multithreading[=true|false]  Scala Native multithreading support
       |                                        (on by default; pass =false to opt out)
       |  --native-gc-stw-sweep      commix GC only: keep mutators paused through the
       |                             parallel sweep too, instead of resuming them once
       |                             marking finishes (off by default; throughput over
       |                             concurrency -- trades commix's concurrent/lazy sweep
       |                             bookkeeping for a longer, fully parallel STW pause)
       |  --native-debug-info[=true|false]  emit source-level debug info (DWARF) so debuggers
       |                                  and profilers see Scala sources/lines (off by default;
       |                                  makes binaries bigger and links slower)
       |  --native-optimize[=true|false]  Scala Native's Interflow NIR optimizer pass
       |                                  (on by default; pass =false to skip it, e.g. for
       |                                  faster iterative builds or clearer debug binaries)
       |  --sanitize <address|thread|undefined|none>  build with one of clang's sanitizers,
       |                             and with debug info unless --native-debug-info=false
       |                             (see "sanitizers" below); none: without (`fuzz` uses
       |                             address unless told otherwise)
       |""".stripMargin

  private def sanitizeNote: String =
    """|`--sanitize` builds the program with one of clang's sanitizers. `run` and
       |`test` print their reports with Scala names (`Main$.fill(Ptr, Int)`), and
       |file:line from the debug info --sanitize turns on (--native-debug-info=false
       |to leave it out).
       |  address    out-of-bounds and use-after-free on memory from malloc, stackalloc
       |             and C code, through `Ptr` or `@extern` calls. Not the GC heap: Scala
       |             objects and arrays are bounds-checked already. Exits with 1.
       |  thread     data races on fields and array elements between threads, in Scala
       |             and C code. `@volatile`, atomics, `synchronized` and locks count as
       |             synchronization. Exits with 66. Uses 10-50x the CPU time.
       |  undefined  undefined behavior in the program's C code (signed overflow, bad
       |             shifts, misaligned pointers...); Scala code has none to check.
       |             Stops at the first error and exits with 1.
       |The *SAN_OPTIONS environment variables still work (ASAN_OPTIONS, TSAN_OPTIONS,
       |UBSAN_OPTIONS). Builds for this machine only, not on Windows, not with --js.
       |  scalino run --sanitize address
       |  scalino test --sanitize thread
       |""".stripMargin

  private def jsHeader: String =
    """|Scala.js options (no JVM: dotc -scalajs, then scalino-jslink; run with node):
       |  --js                      build for Scala.js, `//> using platform js`
       |  --platform scala-js|scala-native   same as --js / --native
       |  --js-mode dev|release     fastLinkJS (default), or fullLinkJS: optimizer + minifier
       |  --js-client-out <dir>     write a `jsClient` (all linked files + manifest.json) to <dir> instead of embedding it
       |  --js-module-kind <kind>   commonjs/common, esmodule/es (writes .mjs), nomodule/none (default), or wasm:
       |                            a standalone WebAssembly module, no JavaScript (where @WasmImport/@WasmExport link)
       |  --js-emit-wasm            link to WebAssembly (main.wasm, loaded by the ES module main.mjs)
       |  --js-emit-source-maps     emit source maps (off by default)
       |  --js-no-opt               no optimizer, even with --js-mode release
       |  --js-module-split-style fewestmodules|smallestmodules|smallmodulesfor   (esmodule only; many files,
       |                            needs --js-client-out for a client)
       |  --js-small-module-for-package <pkg>   small modules for a package and its subpackages (repeatable)
       |  --js-check-ir  --js-header <text>  --js-es-version <es2015...es2026>
       |  --js-avoid-classes  --js-avoid-lets-and-consts  --js-allow-big-ints-for-longs
       |  --js-runtime node|deno|bun  what `run` and `test` execute the program with
       |  `org::name::version` dependencies resolve to `name_sjs1_3`; `package -o app.js` copies the bundle.
       |  `test` and `setup-ide` work too (test frameworks need a Scala.js port). Not supported yet: --format.
       |""".stripMargin

  private def directivesBlock: String =
    s"""|directives (in source files), one per line -- `dep`/`options`/etc also
       |accept scala-cli's own longer spellings (`dependency`/`scalacOption`/...):
       |  //> using dep org::name::version
       |  //> using compileOnly.dep org::name::version
       |  //> using test.dep org::name::version    (test scope; e.g. munit, utest, scalatest, zio-test-sbt)
       |  //> using toolkit default               (Scala Toolkit: os-lib, upickle, sttp; munit for tests)
       |  //> using toolkit typelevel:default     (Typelevel Toolkit; also latest, a version, or org:version)
       |  //> using test.toolkit default          (toolkit in test scope only)
       |  //> using testFramework fully.qualified.Framework   (explicit override)
       |  //> using scala 3.x
       |  //> using mainClass Foo
       |  //> using options -flag1, -flag2
       |  //> using test.scalacOption -flag        (test scope only, in addition to `options` above)
       |  //> using lint.options -flag             (`scalino lint` only, after its own checks)
       |  //> using lint.maxWarnings 10             (`scalino lint` fails only above 10 warnings)
       |  //> using jar ./lib/local.jar            (add a local jar straight to the classpath)
       |  //> using resourceDir ./resources        (dir on the classpath; combine with
       |                                             --embed-resources/nativeEmbedResources
       |                                             to actually bake its files into the binary)
       |  //> using repository https://my.org/maven   (extra Maven repo, repeatable)
       |  //> using file ./Other.scala             (extra source, relative to this file's dir)
       |  //> using exclude generated/**            (glob; drop matching sources, cwd-relative)
       |  //> using dependsOn ../core               (a module: that directory is compiled on its own first and its
       |                                             classes, dep/jar/resourceDir/repository directives join this
       |                                             project's; relative to this file, else to the cwd; repeatable)
       |  //> using nativeMode release-fast
       |  //> using nativeGc immix
       |  //> using nativeLto thin
       |  //> using nativeClang /path/to/clang
       |  //> using nativeClangPP /path/to/clang++
       |  //> using nativePkgConfig gtk4
       |  //> using nativeLinking -L/opt/homebrew/lib
       |  //> using postLink snunit bundle           (command run on the linked binary, see --post-link; repeatable)
       |  //> using runEnv PORT=8080                 (environment for run/test, see --run-env; repeatable)
       |  //> using nativeCompile -flag
       |  //> using nativeCCompile -flag
       |  //> using nativeCppCompile -flag
       |  //> using nativePrune org.http4s.ember.core.h2   (class, package or Class#method; bodies become a throw)
       |  //> using nativeTarget application   (application|library-dynamic|library-static)
       |  //> using nativeTargetTriple aarch64-unknown-linux-musl   (cross target, repeatable)
       |  //> using nativeSysroot aarch64-unknown-linux-musl=/path/to/sysroot
       |  //> using nativeEmbedResources true
       |  //> using nativeMultithreading false   (on by default)
       |  //> using nativeGcStwSweep true   (commix GC only; off by default)
       |  //> using nativeHeapHistogram true   (live-heap histogram GC debug dump; off by default, adds ~7.5MB to binary)
       |  //> using nativeDebugInfo true   (source-level debug info; off by default)
       |  //> using nativeOptimize false   (Interflow NIR optimizer; on by default)
       |  //> using nativeSanitize address   (address|thread|undefined|none, see --sanitize)
       |  //> using jsClient ../client         (a Scala.js project, built to a browser script and embedded in this
       |                                             binary as resource /client/main.js; relative to this file, and
       |                                             not compiled into this project)
       |  //> using shared ../shared           (sources, files or directories, compiled into this project and
       |                                             its jsClient; relative to this file, else to the cwd)
       |  //> using platform js                (Scala.js instead of Scala Native)
       |  //> using jsMode release             (dev|release)
       |  //> using jsModuleKind esmodule      (commonjs|esmodule|nomodule|wasm)
       |  //> using jsEmitSourceMaps true       (also jsNoOpt, jsCheckIr, jsHeader, jsEsVersionStr, jsModuleSplitStyleStr,
       |                                             jsSmallModuleForPackage, jsAvoidClasses,
       |                                             jsAvoidLetsAndConsts, jsAllowBigIntsForLongs, jsEmitWasm)
       |  //> using target.platform scala-js     (this file is only compiled for that platform)
       |""".stripMargin

  private def testNote: String =
    s"""|`test` auto-detects the test framework structurally (scans the resolved
       |test classpath for a class implementing sbt.testing.Framework -- no
       |hardcoded list, so any framework with a scala-native port works, not
       |just the ones this was verified against). Only SubclassFingerprint-based
       |frameworks are supported (covers munit/utest/scalatest/zio-test-sbt);
       |JUnit4-style @Test-annotated discovery is not. Whole test classes are
       |selected (no per-test-method filtering) -- use `-- <pattern>` to filter,
       |forwarded to the framework's own runner untouched.
       |
       |`--test-only <glob>` (scala-cli's own flag; `*`/`**` match any characters,
       |`?` one) keeps only the test classes whose fully-qualified name matches, and
       |leaves every other discovered test class out of the link. Scala Native roots
       |each reflectively-instantiable class's static initializer, so merely not
       |mentioning a suite in the generated driver would not let the optimizer drop
       |it; excluding its NIR from the link classpath does. The link is therefore
       |smaller and faster. Ancestors of a selected test stay linked; if a selected
       |test references another test class some other way and the trimmed link
       |fails, scalino retries with every test class linked.
       |""".stripMargin

  private def setupIdeNote: String =
    s"""|`setup-ide` writes `.scalino-build/scalino-lsp.json` -- dotty's own
       |pre-Metals IDE config format (compilerArguments/sourceDirectories/
       |dependencyClasspath), read by dist/scalino-lsp on
       |startup. Same command name as scala-cli's `setup-ide`, but a
       |different output file: this toolchain's LSP speaks that format
       |directly, no BSP layer needed.
       |""".stripMargin

  private def completionsNote: String =
    s"""|A brew/apt/dnf/arch/nix install already has the completions of the three shells
       |where they look for them. After install.sh or from a tarball:
       |  scalino completions install         writes the script of your shell ($$SHELL) into your home:
       |                                      ~/.config/fish/completions/scalino.fish,
       |                                      ~/.local/share/zsh/site-functions/_scalino or
       |                                      ~/.local/share/bash-completion/completions/scalino
       |  scalino completions install zsh     the same for the shell you name
       |`completions <bash|zsh|fish>` prints the script to stdout, to put it elsewhere:
       |  scalino completions bash > /etc/bash_completion.d/scalino
       |The first run on a terminal says so once when your shell has none; a script that
       |`install` wrote is rewritten when scalino is upgraded.
       |""".stripMargin

  private def sourcesNote: String =
    s"""|a source argument may be a directory: every .scala file under it is
       |included (skipping hidden and build-output directories). files under
       |a `test/` directory (or sbt-style `src/test/scala/`) and files called
       |`<name>.test.scala` are test scope
       |and excluded from `run`/`compile` -- scala-cli's convention. `test`
       |compiles both scopes together (test sources depend on main scope).
       |files called `<name>.bench.scala` and files under `bench/` or `benches/`
       |are benchmarks: only `bench` builds them, with the main scope. Likewise
       |`<name>.fuzz.scala` files and files under `fuzz/` are fuzz targets, for `fuzz`.
       |""".stripMargin

  private def incrementalNote: String =
    s"""|compilation is incremental by default: unchanged sources (and
       |anything that doesn't textually mention a changed name) are reused
       |from the last build instead of being recompiled -- pass
       |--no-incremental to always fully recompile.
       |""".stripMargin

  private def nativeHeader: String =
    """|Scala Native options (no --native-version -- this toolchain only ever
       |targets the one pinned scala-native version it was built for):
       |""".stripMargin

  private val FlagLine = java.util.regex.Pattern.compile(
    "^(  )((?:-{1,2}[A-Za-z][\\w-]*|--)(?:, -{1,2}[A-Za-z][\\w-]*)*)")
  private val CommandLine = java.util.regex.Pattern.compile("^(  scalino )(\\S+)")

  private val DirectiveLine = java.util.regex.Pattern.compile(
    "^(\\s*)(//>)( using )(\\S+)(.*?)((?: {2,}\\(.*)?)$")

  private val InlineCode = java.util.regex.Pattern.compile("`([^`\\n]+)`")
  private val InlineFlag = "(^|[^\\w/.-])(-{1,2}[A-Za-z][\\w-]*)"

  private def colorizeFlags(t: String, out: java.io.PrintStream, restore: String): String =
    if !t.contains('-') then t else t.replaceAll(InlineFlag, "$1" + Color.yellow("$2", out) + restore)

  /** Prose inside the help: option flags yellow, inline `code` cyan (backticks
   *  dropped). `restore` is the ANSI code to resume after each colored span when
   *  the surrounding text is itself colored. */
  private def colorizeTicks(t: String, out: java.io.PrintStream, restore: String = ""): String =
    val m = InlineCode.matcher(t)
    val sb = new StringBuilder
    var last = 0
    while m.find() do
      sb.append(colorizeFlags(t.substring(last, m.start), out, restore))
      sb.append(Color.cyan(colorizeFlags(m.group(1), out, "\u001b[36m"), out)).append(restore)
      last = m.end
    sb.append(colorizeFlags(t.substring(last), out, restore)).toString

  /** Editor-like colors for a `//> using key value   (note)` example line:
   *  comment marker gray, `using` magenta, key cyan, value green, note gray. */
  private def colorizeDirective(m: java.util.regex.Matcher, out: java.io.PrintStream): String =
    val value = m.group(5)
    val note = m.group(6)
    m.group(1) + Color.gray(m.group(2), out) + Color.magenta(m.group(3), out) +
      Color.cyan(m.group(4), out) + (if value.trim.isEmpty then value else Color.green(value, out)) +
      (if note.isEmpty then "" else Color.gray(colorizeTicks(note, out, "\u001b[90m"), out))

  /** scala-cli-style help colors: commands bold, option flags yellow,
   *  `//> using` directives like an editor. */
  private def colorizeHelp(text: String, out: java.io.PrintStream): String =
    if !Color.enabled(out) then text
    else
      var depth = 0 // inside a directive's multi-line `(note ...)`
      def parens(t: String) = t.count(_ == '(') - t.count(_ == ')')
      text.linesWithSeparators.map { line =>
        val body = line.stripLineEnd
        val eol = line.substring(body.length)
        val f = FlagLine.matcher(line)
        val c = CommandLine.matcher(line)
        val d = DirectiveLine.matcher(body)
        if depth > 0 then
          depth += parens(body)
          val lead = body.takeWhile(_ == ' ')
          lead + Color.gray(colorizeTicks(body.substring(lead.length), out, "\u001b[90m"), out) + eol
        else if d.matches() then
          depth = math.max(0, parens(d.group(6)))
          colorizeDirective(d, out) + eol
        else if f.find() then
          val flags = f.group(2).replaceAll("(-{1,2}[A-Za-z][\\w-]*|--)", Color.yellow("$1", out))
          f.group(1) + flags + colorizeTicks(line.substring(f.end), out)
        else if c.find() && HelpCommands.contains(c.group(2)) then
          c.group(1) + Color.bold(c.group(2), out) + colorizeTicks(line.substring(c.end), out)
        else colorizeTicks(line, out)
      }.mkString

  /** `scalino --help`: the commands and the few options everybody uses. */
  def printUsage(out: java.io.PrintStream): Unit =
    out.print(colorizeHelp(
      s"""scalino ${BuildInfo.scalinoVersion}: a mini scala-cli, self-hosted on scalino (no JVM anywhere)
         |
         |${Color.bold("usage:", out)} scalino <command> [sources...] [options] [-- <program args>]
         |
         |${Color.bold("build and run:", out)}
         |  scalino <sources...>     run (the default command): `scalino Hello.scala`, `scalino .`
         |  scalino run              compile and run
         |  scalino test             compile and run the tests
         |  scalino bench            compile and run the benchmarks (release build)
         |  scalino fuzz             fuzz the fuzz targets with libFuzzer, replay or shrink a crash
         |  scalino debug            run it in the debugger (LLDB): `scalino debug . --break Main.scala:12`
         |  scalino repl             interactive Scala REPL
         |  scalino compile          compile only
         |  scalino package          link a native binary (`-o <out>`), or package it (`--format deb,rpm,docker,tar,brew`)
         |
         |${Color.bold("project:", out)}
         |  scalino init             start a project from a template
         |  scalino deps add         add a dependency at its latest version: `scalino deps add com.lihaoyi::upickle`
         |  scalino deps remove      remove a dependency
         |  scalino deps outdated    the dependencies that have a newer version
         |  scalino deps update      move them to it
         |  scalino deps             the dependency tree; `deps why <dep>`: what pulls a library in
         |  scalino deps lock        resolve dependencies and write $LockFileName
         |  scalino fmt              format the sources (scalafmt)
         |  scalino lint             the compiler's checks: unused code, discarded values, ... (`--fix`)
         |  scalino migrate          rewrite Scala 2 or older Scala 3 code for this Scala version
         |  scalino publish          publish the library to Maven Central
         |  scalino publish-local    publish the library to ~/.ivy2/local
         |  scalino coverage         reports from the last `--coverage` run
         |  scalino profile          the flamegraph from the last `--profile` run, or from a file
         |  scalino setup-ide        set the project up for the editor (scalino-lsp)
         |
         |${Color.bold("toolchain:", out)}
         |  scalino sysroot          sysroots for cross-compiling (`--native-target-triple`)
         |  scalino daemon           list or stop the background compilers
         |  scalino clean            delete the .scalino-build directory
         |  scalino completions      install shell completions (`completions install`)
         |  scalino doctor           check the installation and what it needs from this machine
         |  scalino upgrade          install the latest scalino
         |  scalino version          print version info
         |
         |${Color.bold("common options:", out)}
         |  -w, --watch                rebuild (and restart) on source changes
         |  --dep <org::name:version>  add a dependency (in a source file: `//> using dep ...`)
         |  --native-mode <mode>       debug|release-fast|release-size|release-full
         |  --js                       build for Scala.js instead of Scala Native
         |  --interpret                run on the interpreter, without linking
         |  -v, --verbose              the whole build log
         |  -q, --quiet                only warnings and errors
         |
         |  scalino <command> --help   the options of one command
         |  scalino --help-full        every option and directive
         |""".stripMargin, out))

  /** `scalino --help-full`: everything. */
  def printFullUsage(out: java.io.PrintStream): Unit =
    out.print(colorizeHelp(
      s"""scalino: a mini scala-cli, self-hosted on scalino (no JVM anywhere)
         |
         |${Color.bold("usage:", out)}
         |  scalino <sources...>                   run (default command)
         |  scalino run <sources...> [options]     compile and run
         |  scalino compile [options]               compile only, no link (see build output)
         |  scalino package <sources...> [options] -o <out>   compile and link a native binary
         |  scalino test [options] [-- <framework args>]   compile and run tests in the current directory
         |  scalino bench [options]                compile, link (release-fast) and run the benchmarks
         |  scalino fuzz [target] [options]        fuzz a target with libFuzzer (`fuzz <target> <file>`: replay an input)
         |  scalino debug <sources...> [options]   build with debug info and run under LLDB (`--test`: the tests)
         |  scalino debug --dap                    the debug adapter, for editors (launch configuration: see `debug --help`)
         |  scalino repl [sources...] [options]    interactive Scala REPL (interpreted, no linking)
         |  scalino setup-ide <sources...> [options]   write .scalino-build/scalino-lsp.json for editor LSP support
         |  scalino publish-local [options]         publish the library to ~/.ivy2/local (`publish local` too)
         |  scalino publish [options]               publish the library to Maven Central (or -R <repository>)
         |  scalino completions install [shell]    install the completions of your shell (bash, zsh, fish)
         |  scalino completions <bash|zsh|fish>    print a shell completion script to stdout
         |  scalino sysroot build <triple>...      set up the sysroot for cross-compiling to <triple> (see --native-target-triple)
         |  scalino clean                         delete the .scalino-build directory
         |  scalino daemon [status|stop [all]]    list or stop the background compilers (see --no-daemon)
         |  scalino coverage [options]             coverage reports from the last `test --coverage` / `run --coverage`
         |  scalino profile [file] [options]       profile reports from the last `--profile` run, or from a SCALANATIVE_PROFILE file
         |  scalino init [dir] [-t <template>]     the files of a new project (templates: ${Init.templates.map(_.name).mkString(", ")})
         |  scalino deps [tree] [sources...]       each dependency with what it pulls in
         |  scalino deps why <dep> [sources...]    every path from the project to a library
         |  scalino deps add <dep>... [--test]     add `//> using dep` lines, at the latest stable version when none is given
         |  scalino deps remove <dep>...           remove them
         |  scalino deps outdated [dep...]         the dependencies that have a newer stable version
         |  scalino deps update [dep...]           move them to it
         |  scalino deps lock <sources...>         resolve dependencies and write scalino.lock.json
         |  scalino deps audit [options]           check the dependencies for known vulnerabilities (osv.dev)
         |  scalino deps sbom [-o file]            a CycloneDX bill of materials of the dependencies
         |  scalino fmt [scalafmt options] [path...]  format the sources with scalafmt (the version in .scalafmt.conf)
         |  scalino lint [sources...] [--fix] [--max-warnings <n>|--warn-only] [options]  the compiler's warnings for the main and test sources; fails on any
         |  scalino migrate [sources...] [--future] [options]  rewrite the sources for this Scala version
         |  scalino doctor                         check the installation and what it needs from this machine
         |  scalino upgrade [version]              install the latest scalino (or that version)
         |  scalino version                        print version info
         |  scalino --help                         the commands and the common options
         |  scalino --help-full                    this message
         |  scalino <command> --help               help for one command
         |
         |$sourcesNote
         |$incrementalNote
         |${Color.bold("options:", out)}
         |$oMain$oDeps$oRepo$oScala$oScalac$oWatch$oInterpret$oArgsFile$oOut$oVerbose$oQuiet$oColor$oTestFw$oTestOnly$oCoverage$oBench$oProfile$oNoInc$oOffline$oProgArgs$oRepl
         |$nativeHeader$nativeOpts
         |$directivesBlock
         |$lockNote
         |$testNote
         |$benchNote
         |$coverageNote
         |$profileNote
         |$sanitizeNote
         |$scriptsNote
         |$replNote
         |$setupIdeNote
         |$completionsNote""".stripMargin, out))

  val HelpCommands: Set[String] =
    Set("run", "compile", "package", "test", "bench", "fuzz", "debug", "repl", "setup-ide", "publish", "publish-local", "completions", "clean", "sysroot", "daemon", "coverage", "profile", "init", "deps", "doctor", "upgrade", "version", "fmt", "lint", "migrate") ++
      Deps.Commands.map("deps " + _)

  /** `scalino <command> --help`: usage plus only the options/notes that apply to
   *  that command. */
  def printCommandHelp(cmd: String, out: java.io.PrintStream): Unit =
    def head(usage: String, desc: String): String =
      s"$desc\n\n${Color.bold("usage:", out)}\n  $usage\n\n"
    def opts(parts: String*): String =
      s"${Color.bold("options:", out)}\n${parts.mkString}\n"
    val common = oDeps + oRepo + oScala + oScalac + oArgsFile + oVerbose + oQuiet + oColor + oNoInc + oOffline
    val text = cmd match
      case "run" =>
        head("scalino run <sources...> [options] [-- <program args>]", "Compile and run.") +
          sourcesNote + "\n" + incrementalNote + "\n" +
          opts(oMain + common + oWatch + oInterpret + oCoverage + oProfile + oProgArgs) +
          nativeHeader + nativeOpts + "\n" + jsHeader + "\n" + directivesBlock + "\n" + scriptsNote + "\n" + coverageNote + "\n" + profileNote + "\n" + sanitizeNote
      case "compile" =>
        head("scalino compile [options]", "Compile only, no link (see build output), the current directory by default.") +
          sourcesNote + "\n" + incrementalNote + "\n" +
          opts(common + oWatch) + jsHeader + "\n" + directivesBlock
      case "package" =>
        head("scalino package <sources...> -o <out> [--format <formats>] [options]", "Compile and link a native binary, or package it (deb, rpm, docker, tar, brew).") +
          sourcesNote + "\n" + incrementalNote + "\n" +
          opts(oMain + common + oOut + oPackage + oWatch) +
          nativeHeader + nativeOpts + "\n" + jsHeader + "\n" + directivesBlock + "\n" + packageDirectivesBlock
      case "test" =>
        head("scalino test [options] [-- <framework args>]", "Compile and run tests in the current directory.") +
          sourcesNote + "\n" + incrementalNote + "\n" +
          opts(common + oWatch + oTestFw + oTestOnly + oCoverage + oProfile + oProgArgs) +
          nativeHeader + nativeOpts + "\n" + directivesBlock + "\n" + testNote + "\n" + coverageNote + "\n" + profileNote + "\n" + sanitizeNote
      case "bench" =>
        head("scalino bench [options]", "Compile, link (release-fast or fullLinkJS) and run the benchmarks in the current directory.") +
          sourcesNote + "\n" + incrementalNote + "\n" +
          opts(common + oWatch + oBench) +
          nativeHeader + nativeOpts + "\n" + jsHeader + "\n" + directivesBlock + "\n" + benchNote
      case "fuzz" =>
        head("scalino fuzz [target] [options] [-- <libFuzzer options>]\n  scalino fuzz <target> <input files...>\n  scalino fuzz <target> --minimize <crash file>",
          "Fuzz a target with libFuzzer, replay inputs on it, or shrink a crashing input.") +
          sourcesNote + "\n" + incrementalNote + "\n" +
          opts(common + oFuzz) +
          nativeHeader + nativeOpts + "\n" + directivesBlock + "\n" + fuzzNote
      case "debug" =>
        head("scalino debug <sources...> [options] [-- <program args>]\n  scalino debug --test [options] [-- <framework args>]\n  scalino debug --dap",
          "Build with debug info and run the program, or the tests, under LLDB.") +
          debugNote + "\n" +
          opts(oDebug + oMain + common + oTestFw + oTestOnly + oProgArgs) +
          nativeHeader + nativeOpts + "\n" + directivesBlock
      case "repl" =>
        head("scalino repl [sources...] [options]", "Start an interactive Scala REPL.") +
          opts(common + oRepl) + directivesBlock + "\n" + replNote
      case "setup-ide" =>
        head("scalino setup-ide <sources...> [options]", "Write .scalino-build/scalino-lsp.json for editor LSP support.") +
          sourcesNote + "\n" + opts(common) + directivesBlock + "\n" + setupIdeNote
      case "deps lock" =>
        head("scalino deps lock <sources...> [options]", s"Resolve all dependencies and write $LockFileName.") +
          sourcesNote + "\n" + opts(oDeps + oRepo + oScala + oScalac + oArgsFile + oVerbose + oQuiet + oColor + oOffline) +
          directivesBlock + "\n" + lockNote
      case "publish" | "publish-local" =>
        val local = cmd == "publish-local"
        head(s"scalino $cmd <sources...> [options]",
          if local then "Publish the library to ~/.ivy2/local, where any scalino project's `//> using dep` finds it."
          else "Publish the library to Maven Central (Sonatype Central Portal), or another repository.") +
          sourcesNote + "\n" + opts(common + publishOpts(local)) + jsHeader + "\n" + directivesBlock + "\n" + publishNote
      case "completions" =>
        head("scalino completions install [shell] | <bash|zsh|fish>", "Install the completions of your shell, or print a completion script.") + completionsNote
      case "clean" =>
        head("scalino clean", "Delete the .scalino-build directory.")
      case "daemon" =>
        head("scalino daemon [status|stop [all]]", "List or stop the background scalino-dotc compilers.") +
          s"""|Builds compile through a background scalino-dotc (one per build directory) that
              |keeps the compiler and the loaded dependencies warm, so a small edit recompiles
              |in a fraction of the cold time. Each exits after 15 minutes without a build
              |($$SCALINO_DOTC_DAEMON_IDLE seconds), at most 3 run at once
              |($$SCALINO_DOTC_DAEMON_MAX), and one using more than 4096 MB is restarted
              |($$SCALINO_DOTC_DAEMON_MAX_RSS_MB). Off with --no-daemon or SCALINO_DOTC_DAEMON=0,
              |and by default when $$CI is set; SCALINO_DOTC_DAEMON=verify also compiles cold
              |and fails on any difference.
              |
              |  scalino daemon [status]   the running daemons: pid, memory, compiles (or what one is busy
              |                            with), build directory
              |  scalino daemon stop       stop the ones building this directory
              |  scalino daemon stop all   stop them all
              |
              |A daemon that does not answer is killed. Each one's requests, with how long they took,
              |are logged in <cache>/scalino/dotc-daemon/<id>.log; a compile still running after 5
              |minutes ($$SCALINO_DOTC_DAEMON_SLOW seconds) is reported, on macOS with a stack sample.
              |""".stripMargin
      case "sysroot" =>
        head("scalino sysroot <build|list|path> ...", "Manage the sysroots used to cross-compile (`--native-target-triple`).") +
          s"""|  scalino sysroot build <triple>... [--force] [--with <lib>]
              |      assemble the sysroot from upstream packages (checksum-verified; needs curl and tar)
              |      into ${Sysroot.cacheRoot} (override with $$SCALINO_SYSROOT_DIR; downloads are
              |      cached in <that>/.sources, or $$SCALINO_SYSROOT_SOURCES, which can be pre-filled)
              |      --with <lib> also installs static <lib> for them (${Sysroot.Addons.keys.toList.sorted.mkString(", ")}); `package` does that by itself
              |      when the classpath has a dependency that links it (e.g. http4s-crypto, fs2-core, skunk-core)
              |  scalino sysroot list           supported targets and whether they are installed
              |  scalino sysroot path <triple>  where an installed sysroot lives
              |
              |available: ${Sysroot.Supported.mkString(", ")}
              |Linux targets are static musl binaries that run on any distro. Every
              |--native-target-triple uses these sysroots, on a Mac too, so builds match across machines.
              |""".stripMargin
      case "coverage" =>
        head("scalino coverage [report] [options]", "Print and write coverage reports from the last instrumented run, without building or running.") +
          opts(oCoverage.linesIterator.drop(2).mkString("", "\n", "\n") + oQuiet) + coverageNote
      case "profile" =>
        head("scalino profile [file] [options]", "Print and write the profile reports again: from the last `--profile` run, or from the file a program wrote with SCALANATIVE_PROFILE set.") +
          opts(oProfile.linesIterator.slice(3, 4).mkString("", "\n", "\n") + oQuiet) + profileNote
      case "init" =>
        head("scalino init [dir] [-t <template>] [-y]", "Write the files of a new project, here or in a new directory.") +
          s"""|On a terminal it asks which template; -t names one, and -y takes the first.
              |Files that already exist are left alone.
              |
              |${Init.templates.map(t => s"  ${t.name.padTo(10, ' ')} ${t.description}").mkString("\n")}
              |""".stripMargin
      case "deps add" =>
        head("scalino deps add <dep>... [--test | --compile-only]", "Add dependencies to the project in the current directory.") +
          s"""|A dependency is `org::name` (a Scala library, for the platform the project builds for),
              |`org::name::version`, or `org:name:version` for a Java one. Without a version, the latest
              |stable one is looked up and written.
              |
              |  scalino deps add com.lihaoyi::upickle          //> using dep com.lihaoyi::upickle::4.4.3
              |  scalino deps add --test org.scalameta::munit   //> using test.dep org.scalameta::munit::1.2.1
              |  scalino deps add com.lihaoyi::upickle::4.1.0   that version; also changes the one already there
              |
              |The line goes into project.scala if there is one, into the only source file if there is just
              |one, else into a new project.scala. A dependency the project already has gets its version
              |changed where it is.
              |""".stripMargin
      case "deps remove" =>
        head("scalino deps remove <dep>...", "Remove dependencies from the project in the current directory.") +
          s"""|  scalino deps remove com.lihaoyi::upickle
              |  scalino deps remove upickle           the name alone is enough
              |""".stripMargin
      case "deps outdated" =>
        head("scalino deps outdated [dep...]", "List the dependencies that have a newer stable version.") +
          s"""|Looks at every `//> using dep`, `test.dep` and `compileOnly.dep` with a version, in the
              |repositories the project uses. Release candidates and milestones are not suggested.
              |`toolkit` lines are not looked at.
              |""".stripMargin
      case "deps update" =>
        head("scalino deps update [dep...]", "Move dependencies to their latest stable version.") +
          s"""|Rewrites the versions `scalino deps outdated` lists, all of them or the ones named.
              |
              |  scalino deps update
              |  scalino deps update upickle
              |""".stripMargin
      case "deps" =>
        head("scalino deps <command> [options]", "Look at and change the project's dependencies.") +
          s"""|  scalino deps tree [sources]          each dependency with what it pulls in (plain `scalino deps` too)
              |  scalino deps why <dep> [sources]     every path from the project to a library
              |  scalino deps add <dep>...            add `//> using dep` lines, at the latest stable version when none is given
              |  scalino deps remove <dep>...         remove them
              |  scalino deps outdated [dep...]       the dependencies that have a newer stable version
              |  scalino deps update [dep...]         move them to it
              |  scalino deps lock [sources]          resolve every dependency set and write $LockFileName
              |  scalino deps audit [sources]         check them for known vulnerabilities (osv.dev)
              |  scalino deps sbom [sources] [-o f]   a CycloneDX bill of materials of them
              |
              |`scalino deps <command> --help` for one command's options.
              |""".stripMargin
      case "deps tree" | "deps why" =>
        head("scalino deps tree [sources] [options]\n  scalino deps why <dependency> [sources] [options]",
          "The dependencies a build resolves, as a tree, or every path to one of them.") +
          s"""|`deps tree` (or just `deps`) shows each dependency with what it pulls in. `1.2.0 -> 1.3.0`
              |means 1.2.0 was asked for and 1.3.0 is what the build gets; `(*)` means the dependencies of
              |that library are already shown above.
              |
              |  --depth <n>         n levels: --depth 1 shows only the project's own dependencies
              |  --test, -t          the test dependencies too, resolved with the main ones as `test` does
              |  --duplicates, -d    libraries the build gets more than once (for Scala 3 and 2.13, or
              |                      the compile-only set at another version); exits with 1 if there are any
              |  --json              the graph as JSON
              |  --charset <c>       utf8 or ascii, for the tree's lines; ascii by default when LC_ALL,
              |                      LC_CTYPE or LANG names a locale that is not UTF-8, and in the
              |                      Windows console outside Windows Terminal
              |
              |`deps why <dependency>` turns the tree upside down: the library, then what depends on it,
              |up to the project's own dependencies. The dependency is `org::name`, `org:name`, or the
              |name alone, and can have `*`: `scalino deps why 'cats-*'`. Test dependencies are included.
              |
              |  scalino deps why cats-kernel
              |  scalino deps tree --js --depth 2
              |
              |The build options that change what is resolved apply: --js, --dep, -r, --offline.
              |With $LockFileName the graph it recorded is shown; else only POMs are read.
              |""".stripMargin
      case "deps audit" | "deps sbom" =>
        head("scalino deps audit [options]\n  scalino deps sbom [-o <file>] [options]",
          "Check the dependencies for known vulnerabilities, or list them as a bill of materials.") +
          s"""|`deps audit` looks every dependency of the build up in the OSV database (https://osv.dev),
              |which has GitHub's advisories for Maven artifacts. A Scala Native or Scala.js artifact is
              |also looked up under its JVM name (http4s-core_native0.5_3 as http4s-core_3), which is what
              |advisories name. The versions are the ones scalino.lock.json pins, or a fresh resolution.
              |Exit status: 1 when it finds a vulnerability at or above --severity, 2 when it could not check.
              |
              |What is sent to osv.dev is each dependency's group:artifact:version, nothing else. To send
              |nothing, download OSV's Maven database once (about 11 MB) and check against that copy:
              |
              |  --update-db              download it into ${Audit.dbRoot} ($$SCALINO_OSV_DB)
              |  --offline                check against it, no network
              |  --db <dir>               check against the database in <dir> (all.zip + index.tsv, or OSV .json files)
              |  --test                   the test dependencies too
              |  --severity <level>       fail only from this level up: low (default), medium, high, critical;
              |                           an advisory that gives no severity counts as medium
              |  --ignore <id>[,<id>]     do not fail on these advisories (GHSA or CVE id); or in a source file:
              |                             //> using audit.ignore "GHSA-xxxx-xxxx-xxxx: why it does not apply"
              |  --format json            machine-readable output
              |
              |On GitHub Actions each finding is also an annotation.
              |
              |`deps lock` and `package` run the same check when they are done, as a warning that never
              |fails them: against the downloaded database when there is one, else osv.dev with a short
              |timeout. Not on CI ($$CI set) unless SCALINO_AUDIT=1; never with --no-audit,
              |SCALINO_AUDIT=0, or in a source file:
              |                             //> using audit.warn false
              |
              |`deps sbom` prints a CycloneDX 1.5 JSON bill of materials (or writes it with -o): every
              |dependency with its purl and SHA-256, the Scala Native or Scala.js runtime scalino adds, and
              |which depends on which. `scalino package --sbom -o app` writes app.cdx.json next to the binary.
              |
              |  scalino deps audit
              |  scalino deps audit --severity high --test
              |  scalino deps sbom -o bom.json
              |""".stripMargin
      case "fmt" =>
        head("scalino fmt [scalafmt options] [files or directories...]", "Format Scala sources with scalafmt.") +
          s"""|Runs scalafmt on the current directory, or on what is named. The scalafmt is the version
              |.scalafmt.conf asks for (`version = "3.11.5"`), linked from its Scala Native artifacts the
              |first time that version is used (about a minute) and kept in ${Fmt.cacheRoot}.
              |With no .scalafmt.conf, the latest scalafmt formats with its defaults for Scala 3.
              |
              |Every option is scalafmt's own:
              |  --test       report the files that are not formatted, change nothing, exit with 1
              |  --list       print their names only
              |  --stdin      format standard input to standard output
              |  --mode changed   only the files `git status` lists
              |
              |  scalino fmt
              |  scalino fmt --test
              |  scalino fmt src/Main.scala
              |""".stripMargin
      case "lint" =>
        head("scalino lint [sources...] [--fix] [--max-warnings <n> | --warn-only] [options]", "Compile the main and test sources with the compiler's checks, and fail on any warning.") +
          s"""|The checks are the Scala compiler's own: ${Lint.DefaultOptions.mkString(" ")}. That is unused imports,
              |private members, local definitions, parameters and pattern variables, discarded non-Unit
              |values, implausible patterns, `toString` in interpolations, @nowarn that silences nothing,
              |deprecations and language features. Add or silence some in a source file:
              |
              |  //> using lint.options -Wsafe-init                  one more check
              |  //> using lint.options "-Wconf:msg=unused value:s"  silence those warnings
              |
              |`@nowarn("msg=...")` silences one place. The project's `//> using options` apply too.
              |`scalino setup-ide` gives the editor the same checks, so it shows these warnings as you
              |type, with the compiler's fixes (an unused import) as quick fixes.
              |
              |The compile goes to its own directory, so it never makes the next build start over, and
              |it is incremental: the files that changed and those that use them are compiled again,
              |the others' warnings are the ones they had (--no-incremental compiles everything).
              |Under GitHub Actions each warning is also printed as an annotation for the pull request.
              |
              |  --fix                apply the fixes the compiler knows (it removes unused imports)
              |                       and show them, then report what is left
              |  --max-warnings <n>   fail only with more than n warnings
              |                       (in a source file: //> using lint.maxWarnings <n>)
              |  --warn-only          report the warnings and never fail on them
              |
              |Exits with 1 when there are errors or more warnings than allowed (none by default).
              |
              |""".stripMargin +
          opts(oDeps + oRepo + oScalac + oArgsFile + oVerbose + oQuiet + oColor + oOffline) + jsHeader
      case "migrate" =>
        head("scalino migrate [sources...] [--future] [options]", "Rewrite the sources for this Scala version, with the compiler's migration rewrites.") +
          s"""|For Scala 2 code and code written for an older Scala 3. It compiles with
              |-source:<this version>-migration -rewrite, which rewrites what this version deprecates
              |(`_` to `?` in types, `(using x)` for implicit arguments given by hand, ...). When that does
              |not compile because of Scala 2 syntax (procedure syntax, symbol literals, ...), it rewrites
              |with -source:3.0-migration first. What can't be rewritten is reported as errors, to fix by
              |hand. The files are changed in place: commit first, and look at the diff after.
              |
              |  --future    go on to -source:future-migration (what the next versions will deprecate)
              |
              |Then it compiles the result with the project's own options.
              |
              |""".stripMargin +
          opts(oDeps + oRepo + oScalac + oArgsFile + oVerbose + oQuiet + oColor + oOffline) + jsHeader
      case "doctor" =>
        head("scalino doctor", "Check the installation and what it needs from this machine.") +
          s"""|Prints the version and how it was installed, whether clang and a JavaScript runtime are
              |there, and where the downloaded dependencies and sysroots are and how big. Exits with 1
              |when something a build needs is missing. Paste its output into a bug report.
              |""".stripMargin
      case "upgrade" =>
        head("scalino upgrade [version] [--check]", "Install the latest release of scalino, or the version named.") +
          s"""|For a scalino that install.sh or install.ps1 installed: the release's own install script
              |downloads it and checks its sha256, and the version it replaces is removed. One installed
              |by Homebrew, apt, dnf or Nix is upgraded by them, and `upgrade` says how.
              |
              |  scalino upgrade           the latest release
              |  scalino upgrade 0.0.37    that release (a downgrade too)
              |  scalino upgrade --check   only say whether there is a newer release
              |""".stripMargin
      case "version" =>
        head("scalino version", "Print version info.")
    out.print(colorizeHelp(text, out))


  case class RunOpts(
    sources: List[Path] = Nil,
    mainClassOpt: Option[String] = None,
    out: Option[String] = None,
    watch: Boolean = false,
    cliWatchingPaths: List[String] = Nil,
    cliDeps: List[String] = Nil,
    cliCompileOnlyDeps: List[String] = Nil,
    cliRepositories: List[String] = Nil,
    cliScala: Option[String] = None,
    cliOptions: List[String] = Nil,
    progArgs: List[String] = Nil,
    verbose: Boolean = false,
    quiet: Boolean = false,
    testFrameworkOpt: Option[String] = None,
    testOnly: Option[String] = None,
    noIncremental: Boolean = false,
    interpret: Boolean = false,
    replInitScript: Option[String] = None,
    replQuitAfterInit: Boolean = false,
    cliNativeMode: Option[String] = None,
    cliNativeGc: Option[String] = None,
    cliNativeLto: Option[String] = None,
    cliNativeClang: Option[String] = None,
    cliNativeClangpp: Option[String] = None,
    cliNativeTarget: Option[String] = None,
    cliNativeTargetTriples: List[String] = Nil,
    cliNativeSysroots: List[String] = Nil,
    cliNativeLinking: List[String] = Nil,
    cliNativeCompile: List[String] = Nil,
    cliNativeCCompile: List[String] = Nil,
    cliNativeCppCompile: List[String] = Nil,
    cliNativePkgConfig: List[String] = Nil,
    cliNativePrune: List[String] = Nil,
    cliEmbedResources: Boolean = false,
    cliNativeMultithreading: Option[Boolean] = None,
    cliNativeGcStwSweep: Boolean = false,
    cliNativeHeapHistogram: Boolean = false,
    cliNativeDebugInfo: Option[Boolean] = None,
    cliNativeOptimize: Option[Boolean] = None,
    cliSanitize: Option[String] = None,
    formats: List[String] = Nil,
    pkgName: Option[String] = None,
    pkgVersion: Option[String] = None,
    releaseUrl: Option[String] = None,
    cliPlatform: Option[String] = None,
    cliJsModuleKind: Option[String] = None,
    cliJsMode: Option[String] = None,
    cliJsClientOut: Option[String] = None,
    cliJsSourceMaps: Option[Boolean] = None,
    cliJsNoOpt: Boolean = false,
    cliJsCheckIr: Boolean = false,
    cliJsHeader: Option[String] = None,
    cliJsEsVersion: Option[String] = None,
    cliJsModuleSplitStyle: Option[String] = None,
    cliJsSmallModulePackages: List[String] = Nil,
    cliJsAvoidClasses: Boolean = false,
    cliJsAvoidLetsAndConsts: Boolean = false,
    cliJsAllowBigInts: Boolean = false,
    cliJsEmitWasm: Boolean = false,
    cliJsRuntime: Option[String] = None,
    cliPostLink: List[String] = Nil,
    cliRunEnv: List[String] = Nil,
    coverage: Coverage.Flags = Coverage.Flags(),
    profile: Profile.Flags = Profile.Flags()
  ):
    // scala-cli-style: -v shows the full build-tool debug trace (clang/linker invocations,
    // NativeConfig dumps), the default ("info") progress lines, -q only warnings/errors. -v wins.
    def logLevel: String = if verbose then "verbose" else if quiet then "quiet" else "info"

  /** Every option of every command (the completion scripts' list). */
  def knownOptions: List[String] = completionOptions.split(" ").toList

  /** `unknown option`, naming the option it looks like a typo of. */
  def unknownOption(f: String): Nothing =
    die(s"unknown option: $f${Suggest.hint(f.takeWhile(_ != '='), knownOptions)}")

  /** No source args -> default to the current directory, scala-cli-alike. */
  def defaultToCwd(o: RunOpts): RunOpts =
    if o.sources.isEmpty then o.copy(sources = List(Paths.get("."))) else o

  def parseRunOpts(args: Array[String]): RunOpts =
    var o = RunOpts()
    var i = 0
    var inProgArgs = false
    while i < args.length do
      if inProgArgs then o = o.copy(progArgs = o.progArgs :+ args(i))
      else args(i) match
        case "--" => inProgArgs = true
        // repeatable, or comma-separated: `scalino package` links one binary per main class
        case "--main-class" => o = o.copy(mainClassOpt = Some(o.mainClassOpt.fold(args(i + 1))(_ + "," + args(i + 1)))); i += 1
        case "-o" | "--output" => o = o.copy(out = Some(args(i + 1))); i += 1
        case "-w" | "--watch" => o = o.copy(watch = true)
        case "--watching" | "--watching-path" => o = o.copy(cliWatchingPaths = o.cliWatchingPaths :+ args(i + 1)); i += 1
        case "--args-file" => o = o.copy(cliOptions = o.cliOptions :+ s"@${args(i + 1)}"); i += 1
        // no `-d` short form: scala-cli's `-d` means `--output`, not `--dependency`.
        case "--dep" | "--dependency" => o = o.copy(cliDeps = o.cliDeps :+ args(i + 1)); i += 1
        case "--compile-dep" | "--compile-only-dependency" => o = o.copy(cliCompileOnlyDeps = o.cliCompileOnlyDeps :+ args(i + 1)); i += 1
        case "-r" | "--repo" | "--repository" => o = o.copy(cliRepositories = o.cliRepositories :+ args(i + 1)); i += 1
        case "-S" | "--scala" | "--scala-version" => o = o.copy(cliScala = Some(args(i + 1))); i += 1
        case "-O" | "--scalac-option" | "--scalac-opt" => o = o.copy(cliOptions = o.cliOptions :+ args(i + 1)); i += 1
        case "-v" | "--verbose" => o = o.copy(verbose = true); Progress.verbose = true
        case "-q" | "--quiet" => o = o.copy(quiet = true)
        case "--test-framework" => o = o.copy(testFrameworkOpt = Some(args(i + 1))); i += 1
        case "--test-only" => o = o.copy(testOnly = Some(args(i + 1))); i += 1
        case "--no-incremental" => o = o.copy(noIncremental = true)
        case "--interpret" => o = o.copy(interpret = true)
        case "--repl-init-script" => o = o.copy(replInitScript = Some(args(i + 1))); i += 1
        case "--repl-quit-after-init" => o = o.copy(replQuitAfterInit = true)
        case "--no-daemon" => DotcDaemon.mode = DotcDaemon.Mode.Off
        case "--offline" => offlineMode = true
        case "--js" => o = o.copy(cliPlatform = Some("js"))
        case "--native" => o = o.copy(cliPlatform = Some("native"))
        case "--platform" => o = o.copy(cliPlatform = Some(args(i + 1))); i += 1
        case "--js-mode" => o = o.copy(cliJsMode = Some(args(i + 1))); i += 1
        case "--js-client-out" => o = o.copy(cliJsClientOut = Some(args(i + 1))); i += 1
        case "--js-module-kind" => o = o.copy(cliJsModuleKind = Some(args(i + 1))); i += 1
        case "--js-emit-source-maps" => o = o.copy(cliJsSourceMaps = Some(true))
        case f if f.startsWith("--js-emit-source-maps=") =>
          val v = f.drop("--js-emit-source-maps=".length)
          if (v != "true" && v != "false") die(s"--js-emit-source-maps=$v: expected true or false")
          o = o.copy(cliJsSourceMaps = Some(v == "true"))
        case "--js-no-opt" => o = o.copy(cliJsNoOpt = true)
        case "--js-check-ir" => o = o.copy(cliJsCheckIr = true)
        case "--js-header" => o = o.copy(cliJsHeader = Some(args(i + 1))); i += 1
        case "--js-es-version" => o = o.copy(cliJsEsVersion = Some(args(i + 1))); i += 1
        case "--js-avoid-classes" => o = o.copy(cliJsAvoidClasses = true)
        case "--js-avoid-lets-and-consts" => o = o.copy(cliJsAvoidLetsAndConsts = true)
        case "--js-allow-big-ints-for-longs" => o = o.copy(cliJsAllowBigInts = true)
        case "--js-runtime" => o = o.copy(cliJsRuntime = Some(args(i + 1))); i += 1
        case "--js-version" =>
          die("--js-version is not supported -- this toolchain only ever targets the one pinned Scala.js version it was built for")
        case "--js-module-split-style" => o = o.copy(cliJsModuleSplitStyle = Some(args(i + 1))); i += 1
        case "--js-small-module-for-package" => o = o.copy(cliJsSmallModulePackages = o.cliJsSmallModulePackages :+ args(i + 1)); i += 1
        case "--js-emit-wasm" => o = o.copy(cliJsEmitWasm = true)
        case f @ ("--js-dom" | "--js-es-module-import-map" | "--js-source-maps-path") =>
          die(s"$f is not supported")
        case "--native-version" =>
          die("--native-version is not supported -- this toolchain only ever targets the one pinned scala-native version it was built for")
        case "--native-mode" => o = o.copy(cliNativeMode = Some(args(i + 1))); i += 1
        case "--native-gc" => o = o.copy(cliNativeGc = Some(args(i + 1))); i += 1
        case "--native-lto" => o = o.copy(cliNativeLto = Some(args(i + 1))); i += 1
        case "--native-clang" => o = o.copy(cliNativeClang = Some(args(i + 1))); i += 1
        case "--native-clangpp" => o = o.copy(cliNativeClangpp = Some(args(i + 1))); i += 1
        case "--native-target" => o = o.copy(cliNativeTarget = Some(args(i + 1))); i += 1
        case "--native-target-triple" => o = o.copy(cliNativeTargetTriples = o.cliNativeTargetTriples :+ args(i + 1)); i += 1
        case "--native-sysroot" => o = o.copy(cliNativeSysroots = o.cliNativeSysroots :+ args(i + 1)); i += 1
        case "--native-linking" => o = o.copy(cliNativeLinking = o.cliNativeLinking :+ args(i + 1)); i += 1
        case "--native-compile" => o = o.copy(cliNativeCompile = o.cliNativeCompile :+ args(i + 1)); i += 1
        case "--native-c-compile" => o = o.copy(cliNativeCCompile = o.cliNativeCCompile :+ args(i + 1)); i += 1
        case "--native-pkg-config" => o = o.copy(cliNativePkgConfig = o.cliNativePkgConfig :+ args(i + 1)); i += 1
        case "--native-cpp-compile" => o = o.copy(cliNativeCppCompile = o.cliNativeCppCompile :+ args(i + 1)); i += 1
        case "--native-prune" => o = o.copy(cliNativePrune = o.cliNativePrune :+ args(i + 1)); i += 1
        case "--post-link" => o = o.copy(cliPostLink = o.cliPostLink :+ args(i + 1)); i += 1
        case "--run-env" =>
          if !args(i + 1).drop(1).contains('=') then die(s"--run-env ${args(i + 1)}: expected KEY=VALUE")
          o = o.copy(cliRunEnv = o.cliRunEnv :+ args(i + 1)); i += 1
        case "--format" | "--formats" =>
          Packaging.parseFormats(List(args(i + 1))) match
            case Left(err) => die(err)
            case Right(fs) => o = o.copy(formats = (o.formats ++ fs).distinct)
          i += 1
        case "--pkg-name" | "--package-name" => o = o.copy(pkgName = Some(args(i + 1))); i += 1
        case "--pkg-version" | "--package-version" => o = o.copy(pkgVersion = Some(args(i + 1))); i += 1
        case "--release-url" => o = o.copy(releaseUrl = Some(args(i + 1))); i += 1
        case "--embed-resources" => o = o.copy(cliEmbedResources = true)
        case "--native-multithreading" => o = o.copy(cliNativeMultithreading = Some(true))
        case f if f.startsWith("--native-multithreading=") =>
          val v = f.drop("--native-multithreading=".length)
          if (v != "true" && v != "false")
            die(s"--native-multithreading=$v: expected true or false")
          o = o.copy(cliNativeMultithreading = Some(v == "true"))
        case "--native-gc-stw-sweep" => o = o.copy(cliNativeGcStwSweep = true)
        case "--native-heap-histogram" => o = o.copy(cliNativeHeapHistogram = true)
        case "--native-debug-info" => o = o.copy(cliNativeDebugInfo = Some(true))
        case f if f.startsWith("--native-debug-info=") =>
          val v = f.drop("--native-debug-info=".length)
          if (v != "true" && v != "false")
            die(s"--native-debug-info=$v: expected true or false")
          o = o.copy(cliNativeDebugInfo = Some(v == "true"))
        case "--native-optimize" => o = o.copy(cliNativeOptimize = Some(true))
        case f if f.startsWith("--native-optimize=") =>
          val v = f.drop("--native-optimize=".length)
          if (v != "true" && v != "false")
            die(s"--native-optimize=$v: expected true or false")
          o = o.copy(cliNativeOptimize = Some(v == "true"))
        case f if Coverage.isFlag(f) =>
          val (flags, used) = Coverage.parseFlag(args, i, o.coverage)
          o = o.copy(coverage = flags); i += used
        case f if Profile.isFlag(f) =>
          val (flags, used) = Profile.parseFlag(args, i, o.profile)
          o = o.copy(profile = flags); i += used
        case f if Sanitize.isFlag(f) =>
          val (v, used) = Sanitize.parseFlag(args, i)
          o = o.copy(cliSanitize = Some(v)); i += used
        case f if f.startsWith("-") => unknownOption(f)
        case f => o = o.copy(sources = o.sources :+ Paths.get(f))
      i += 1
    o

  /** A test source as far as coverage goes: `isTestSource`, or scala-cli's `*.test.scala`. */
  def isCoverageTestSource(p: Path): Boolean =
    isTestSource(p)

  /** `--coverage` (cli/Coverage.scala): checks it applies, then starts the instrumented build. */
  def startCoverage(o: RunOpts, sources: List[Path], mode: String): Option[Coverage.Config] =
    if !o.coverage.enabled then None
    else
      if mode != "run" && mode != "test" then fail(s"--coverage: only `run` and `test` measure coverage, not `$mode`")
      if o.interpret then fail("--coverage: the interpreter (--interpret) isn't instrumented, drop one of the two")
      // `run -w`: the running program records against the statement map this build is about to
      // rewrite, so it is stopped (and reported) now rather than once the build has succeeded.
      if mode == "run" && o.watch then stopManagedApp()
      val cfg = Coverage.config(o.coverage, Coverage.parseDirectiveSettings(sources))
      Coverage.begin(cfg)
      Some(cfg)

  /** The reports after the instrumented program exited with `exit`; a failed threshold fails a
   *  command that would otherwise succeed. */
  def finishCoverage(coverage: Option[Coverage.Config], exit: Int, o: RunOpts, only: Set[Path] = Coverage.instrumentedSources): Int =
    coverage match
      case None => exit
      case Some(cfg) =>
        if !o.quiet then println()
        val ok = Coverage.report(cfg, Some(only), o.quiet)
        if exit != 0 then exit else if ok then 0 else 1

  /** `--profile` (cli/Profile.scala): checks it applies to this build. */
  def checkProfile(o: RunOpts, mode: String): Unit =
    if o.profile.enabled then
      if mode != "run" && mode != "test" then fail(s"--profile: only `run` and `test` profile a program, not `$mode`")
      if o.interpret then fail("--profile: the interpreter (--interpret) isn't profiled, drop one of the two")
      if o.coverage.enabled then fail("--profile: coverage instrumentation would be in the profile, drop --coverage")
      if jsPlatform then fail("--profile: only Scala Native programs can be profiled; for Scala.js, run node with --cpu-prof")
      if isWindows then fail("--profile: not supported on Windows yet")

  /** iOS and Apple's other devices: the runtime has no profiler there (it needs to suspend threads). */
  def checkProfileTargets(o: RunOpts, triples: List[String]): Unit =
    val devices = List("-apple-ios", "-apple-tvos", "-apple-watchos")
    if o.profile.enabled then
      triples.find(t => devices.exists(t.contains)).foreach(t => fail(s"--profile: $t programs can't be profiled"))

  /** The environment that starts the runtime's profiler, when `--profile` asks for it. */
  def profileEnv(o: RunOpts): Map[String, String] = if o.profile.enabled then Profile.env(o.profile) else Map.empty

  /** The profile reports once the program exited with `exit`. */
  def finishProfile(exit: Int, o: RunOpts): Int =
    if o.profile.enabled then
      if !o.quiet then println()
      try Profile.report(o.profile, o.quiet)
      catch case e: BuildFailed => System.err.println(Color.error(s"scalino: profile: ${e.getMessage}"))
    exit

  /** Runs the program; with `--coverage`, reports once it has exited. Under `-w` the program runs in the
   *  background, and the report comes whenever it ends: by itself, stopped for a rebuild, or by Ctrl+C. */
  /** `scalino debug` (cli/Debug.scala): runs the program built by `run` or `test` under the debugger
   *  instead, and sets the options it is built with. */
  var programLauncher: Option[(List[String], Map[String, String]) => Int] = None
  var debugOptions: Option[RunOpts => RunOpts] = None

  /** The options of a `run`, `test`, ... command line, the current directory by default. */
  def commandOpts(args: Array[String]): RunOpts =
    val o = defaultToCwd(parseRunOpts(args))
    debugOptions.fold(o)(_(o))

  def runMeasured(cmd: List[String], coverage: Option[Coverage.Config], o: RunOpts, env0: Map[String, String],
      filterStderr: Boolean = false): Int =
    val env = env0 ++ profileEnv(o)
    if o.profile.enabled then
      if o.watch then runManaged(cmd, env, onExit = Some(_ => finishProfile(0, o)), filterStderr = filterStderr)
      else finishProfile(runProgram(cmd, o.watch, env, filterStderr), o)
    else if coverage.isDefined && o.watch then
      val only = Coverage.instrumentedSources
      runManaged(cmd, env, onExit = Some { _ =>
        try finishCoverage(coverage, 0, o, only)
        catch case e: BuildFailed => System.err.println(Color.error(s"scalino: coverage: ${e.getMessage}"))
        ()
      }, filterStderr = filterStderr)
    else finishCoverage(coverage, runProgram(cmd, o.watch, env, filterStderr), o)

  /** Runs for every rebuild: re-parses directives (they may change under `-w`), resolves deps,
   *  detects the entry point, compiles and links, and for `run` executes the result. Throws
   *  BuildFailed on recoverable failures, never `die`/`sys.exit`, so watch mode keeps watching. */
  def buildAndMaybeRun(mode: String, expandedIn: List[Path], o: RunOpts): Int =
    try buildAndMaybeRunOnce(mode, expandedIn, o) finally Coverage.end()

  private def buildAndMaybeRunOnce(mode: String, expandedIn: List[Path], o: RunOpts): Int =
    val directives0 = parseDirectives(expandedIn)
    // `//> using target.platform` files drop out for the other platform (the platform itself comes from the rest)
    val expandedOrig = forPlatform(expandedIn, if resolvePlatform(directives0, o) == "js" then "js" else "native")
    val ownDirectives = if expandedOrig.size == expandedIn.size then directives0 else parseDirectives(expandedOrig)
    // Directives come from the sources as written; `.sc` scripts compile as their generated wrappers.
    val expanded = wrapScripts(expandedOrig)
    ownDirectives.scalaVersion.orElse(o.cliScala).foreach { v =>
      if !BuildInfo.scalaVersion.startsWith(v) then
        System.err.println(
          Color.warn(s"scalino: warning: scala \"$v\" requested, but this toolchain only supports ${BuildInfo.scalaVersion} -- ignoring")
        )
    }
    jsPlatform = resolvePlatform(ownDirectives, o) == "js"
    jsRuntime = o.cliJsRuntime.getOrElse("node")
    checkProfile(o, mode)
    if Sanitize.chosen(o.cliSanitize).isDefined then
      if jsPlatform then fail("--sanitize: a Scala.js program runs on node, which has no clang sanitizers")
      if o.interpret then fail("--sanitize: the interpreter (--interpret) runs no native code, drop one of the two")
    val coverage = startCoverage(o, expandedOrig, mode)
    // `//> using dependsOn`: upstream modules are compiled first, their classes go first on the class path
    val (directives, moduleCp) = Modules.prepare(ownDirectives, expandedOrig, if jsPlatform then "js" else "native", o)
    if jsPlatform && programLauncher.isDefined then fail("debug: only Scala Native programs can be debugged, this one is for Scala.js")
    if jsPlatform then return buildJsAndMaybeRun(mode, expanded, o, directives, moduleCp, coverage)
    if directives.jsClients.size > 1 then fail(s"only one jsClient is supported, found ${directives.jsClients.size}")
    // `compile` only type-checks the server: it doesn't need the bundle.
    val clientResources = if mode == "compile" then Nil else directives.jsClients.flatMap(buildJsClient(_, directives.shared, o, out = o.cliJsClientOut.orElse(directives.jsClientOut), serverNativeMode = o.cliNativeMode.orElse(directives.nativeMode)))
    val allDeps = (directives.deps ++ o.cliDeps).distinct
    val repos = (directives.repositories ++ o.cliRepositories).distinct
    val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
    // `scalino debug`: the debug info names the libraries' sources too, when they have them
    if programLauncher.isDefined then fetchSourcesBestEffort(allDeps, depsCache, repos)
    val extraClasspath = (moduleCp ++ List(resolveDeps(allDeps, depsCache, repos)) ++ directives.jars ++ directives.resourceDirs ++ clientResources.map(_.toString)).filter(_.nonEmpty).mkString(CP_SEP)
    val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
    val explicitMainClass = o.mainClassOpt.orElse(directives.mainClass)
    val options = directives.options ++ o.cliOptions
    val nativeOpts0 =
      val n = resolveNativeOpts(directives, o)
      if clientResources.nonEmpty then n.copy(embedResources = true) else n
    // Cross targets need a sysroot each: the one given, else the installed one. `run` builds a Cosmopolitan one too.
    if programLauncher.isDefined && nativeOpts0.targetTriples.nonEmpty then
      fail(s"debug: the program has to be built for this machine, not for ${nativeOpts0.targetTriples.mkString(", ")}")
    val runsTarget = mode == "run" && nativeOpts0.targetTriples.size == 1 && nativeOpts0.targetTriples.forall(runsHereToo)
    val nativeOpts =
      if (mode == "package" || runsTarget) && nativeOpts0.targetTriples.nonEmpty then
        nativeOpts0.copy(
          sysroots = Sysroot.resolve(nativeOpts0.targetTriples, nativeOpts0.sysroots),
          libAddons = Sysroot.resolveAddons(nativeOpts0.targetTriples, extraClasspath),
          ldPath = Sysroot.ensureLld(nativeOpts0.targetTriples))
      else nativeOpts0

    val library = libraryKind(nativeOpts)
    mode match
      case "run" if library.isDefined =>
        fail(s"run: this builds a ${library.get} library (native target ${nativeOpts.target.get}), which has no main to run -- " +
          "build it with `scalino package`, or pass --native-target application")
      case "package" if library.isDefined && o.formats.nonEmpty && o.formats != List("binary") =>
        fail(s"package --format ${o.formats.mkString(",")}: packages hold programs, this builds a ${library.get} library")
      case "package" if library.isDefined =>
        // `-o`: the file to write, whatever its name. Several targets: the target goes before the extension.
        val name = libraryName(o.out, o.pkgName.orElse(directives.pkg.get("packageName").flatMap(_.lastOption)), o.sources)
        if explicitMainClass.isDefined && !o.quiet then
          System.err.println(Color.warn(s"scalino: warning: a library has no main class, ignoring ${explicitMainClass.get}: its entry points are its @exported functions"))
        if library.contains("static") && nativeOpts.targetTriples.exists(t => t == "universal2-apple-darwin" || Sysroot.isCosmo(t)) then
          fail(s"--native-target static: no static library for ${nativeOpts.targetTriples.mkString(", ")} -- build each architecture and join them with `lipo -create`")
        def outFor(t: Option[String]): Path =
          val p = Paths.get(o.out.getOrElse(libraryFileName(name, library.get, t)))
          if nativeOpts.targetTriples.size <= 1 then p
          else
            val n = p.getFileName.toString
            val ext = libraryExtensions.find(n.toLowerCase.endsWith).getOrElse("")
            p.resolveSibling(s"${n.dropRight(ext.length)}-${t.get}$ext")
        buildBinaries(expanded, None, extraClasspath, _ => outFor(None), options, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental,
          nativeOpts, o.watch, outForTriple = (_, t) => outFor(Some(t)), library = Some(name))
        if !o.quiet then
          val outs = if nativeOpts.targetTriples.isEmpty then List(outFor(None)) else nativeOpts.targetTriples.map(t => outFor(Some(t)))
          for p <- outs do println(s"Wrote ${p.toAbsolutePath.normalize}")
        0
      case "run" =>
        checkProfileTargets(o, nativeOpts.targetTriples)
        // Only the host's own binary can be run here, or a Cosmopolitan one (it runs everywhere), or a universal Mac one.
        if !runsTarget && (nativeOpts.targetTriples.exists(t => Packaging.hostFromTriple(t) != Packaging.detectHost()) || nativeOpts.targetTriples.size > 1) then
          fail(s"run: can't execute a binary for ${nativeOpts.targetTriples.mkString(", ")} on this machine -- use `scalino package`")
        val hostOpts = if runsTarget then nativeOpts else nativeOpts.copy(targetTriples = Nil, sysroots = Nil)
        val runsCosmo = runsTarget && nativeOpts.targetTriples.exists(Sysroot.isCosmo)
        if runsCosmo && o.profile.enabled then fail("--profile: Cosmopolitan binaries can't be profiled")
        def binPathFor(mc: String): Path = Paths.get(".scalino-build").resolve(mc).resolve(hostBinName)
        def targetPathFor(mc: String): Path =
          Paths.get(".scalino-build").resolve(mc).resolve(if runsCosmo then (if isWindows then "bin-cosmo.com" else "bin-cosmo") else "bin-target")
        def command(mc: String): List[String] =
          if runsCosmo then apeCommand(targetPathFor(mc))
          else if runsTarget then List(targetPathFor(mc).toString)
          else List(binPathFor(mc).toString)
        if o.interpret then
          interpretProgram(expanded, explicitMainClass, extraClasspath, options, extraCompileOnlyClasspath, o, runEnvOf(directives, o)) match
            case Some(exit) => return exit
            case None => if !o.quiet then System.err.println(Color.gray("Linking it instead"))
        val buildOptions = options ++ Coverage.optionsFor(expanded, expanded.filter(isCoverageTestSource))
        val mainClass = buildBinary(expanded, explicitMainClass, extraClasspath, binPathFor, buildOptions, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, hostOpts, o.watch,
          outForTriple = (mc, _) => targetPathFor(mc))
        programLauncher match
          case Some(launch) => launch(command(mainClass) ++ o.progArgs, runEnvOf(directives, o))
          case None => runMeasured(command(mainClass) ++ o.progArgs, coverage, o, runEnvOf(directives, o), filterStderr = hostOpts.sanitize.isDefined)
      case "package" if o.formats.nonEmpty && o.formats != List("binary") =>
        def binPathFor(mc: String): Path = Paths.get(".scalino-build").resolve(mc).resolve(hostBinName)
        def binPathForTriple(mc: String, t: String): Path = Paths.get(".scalino-build").resolve(mc).resolve(s"bin-$t")
        val mainClass = buildBinary(expanded, explicitMainClass, extraClasspath, binPathFor, options, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, nativeOpts, o.watch, outForTriple = binPathForTriple)
        val meta = Packaging.resolveMeta(directives.pkg, mainClass, o.pkgName, o.pkgVersion, o.releaseUrl)
        try
          if nativeOpts.targetTriples.isEmpty then
            Packaging.packageAll(o.formats, binPathFor(mainClass), meta, Paths.get(o.out.getOrElse("packages")), o.quiet)
          else
            for t <- nativeOpts.targetTriples do
              Packaging.packageAll(o.formats, binPathForTriple(mainClass, t), meta, Paths.get(o.out.getOrElse("packages")), o.quiet, Some(t))
        catch case e: java.io.IOException => fail(s"packaging failed: ${e.getMessage}")
        0
      case "package" =>
        // Several main classes: one binary each, named after it, in `-o`'s directory (default: here).
        val several = splitMainClasses(explicitMainClass).size > 1
        def outPathFor(mc: String): Path =
          val name = mc.substring(mc.lastIndexOf('.') + 1)
          val p = if several then Paths.get(o.out.getOrElse(".")).resolve(name) else Paths.get(o.out.getOrElse(name))
          // a Windows program only runs with the .exe
          if isWindows && !p.getFileName.toString.toLowerCase.endsWith(".exe") then p.resolveSibling(s"${p.getFileName}.exe") else p
        // One cross target: -o as given. Several: `<out>-<triple>`.
        def outPathForTriple(mc: String, t: String): Path =
          val base = outPathFor(mc)
          val named = if nativeOpts.targetTriples.size == 1 then base else base.resolveSibling(s"${base.getFileName}-$t")
          // Windows binaries only run with .exe
          if t.contains("windows") && !named.getFileName.toString.endsWith(".exe") then named.resolveSibling(s"${named.getFileName}.exe") else named
        val mainClasses = buildBinaries(expanded, explicitMainClass, extraClasspath, outPathFor, options, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, nativeOpts, o.watch, outForTriple = outPathForTriple)
        val outPaths = mainClasses.flatMap(mainClass =>
          if nativeOpts.targetTriples.isEmpty then List(outPathFor(mainClass)) else nativeOpts.targetTriples.map(outPathForTriple(mainClass, _)))
        if !o.quiet then
          for outPath <- outPaths do
            val shown = if outPath.isAbsolute || outPath.startsWith("..") then outPath.toString else "./" + outPath
            if nativeOpts.targetTriples.isEmpty then println(s"Wrote ${outPath.toAbsolutePath.normalize}, run it with\n  $shown")
            else println(s"Wrote ${outPath.toAbsolutePath.normalize}")
        0
      case "compile" =>
        compileOnly(expanded, extraClasspath, options, extraCompileOnlyClasspath, !o.noIncremental)
        0

  /** What `scalino publish` packages: the compiled classes, the sources they came from (after
   *  `target.platform` filtering) and their directives. */
  case class PublishBuild(classesDir: Path, sources: List[Path], directives: Directives, js: Boolean)

  /** `compile`'s path for `scalino publish`/`publish-local` (no jsClient bundle, no link). Sets
   *  `jsPlatform` like `buildAndMaybeRun`, so `toCoursierCoord` then names `::` dependencies for
   *  the platform being published. */
  def compileForPublish(expandedIn: List[Path], o: RunOpts): PublishBuild =
    val directives0 = parseDirectives(expandedIn)
    val platform = resolvePlatform(directives0, o)
    val expanded = forPlatform(expandedIn, platform)
    val directives = if expanded.size == expandedIn.size then directives0 else parseDirectives(expanded)
    jsPlatform = platform == "js"
    val repos = (directives.repositories ++ o.cliRepositories).distinct
    val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
    val deps = (directives.deps ++ o.cliDeps).distinct
    val resolved = if jsPlatform then resolveJsDeps((jsBaseDeps ++ deps).distinct, depsCache, repos) else resolveDeps(deps, depsCache, repos)
    val extraClasspath = (List(resolved) ++ directives.jars ++ directives.resourceDirs).filter(_.nonEmpty).mkString(CP_SEP)
    val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
    val options = directives.options ++ o.cliOptions
    val classesDir = compileOnly(expanded, extraClasspath, options, extraCompileOnlyClasspath, !o.noIncremental, js = jsPlatform)
    PublishBuild(classesDir, expanded, directives, jsPlatform)

  /** Polls source mtimes every 500ms and reruns `attempt` on change (java.nio.file.WatchService is
   *  unverified in this javalib port). Runs once immediately, like scala-cli's `-w`. */
  def watchLoop(resolve: () => (List[Path], List[Path]))(attempt: List[Path] => Unit): Unit =
    // Re-resolved every poll: files can be added, renamed or deleted while watching.
    def mtimes(): Map[Path, Long] =
      val (build, extra) = resolve()
      (build ++ extra).distinct.flatMap { p =>
        try Some(p -> Files.getLastModifiedTime(p).toMillis)
        catch case _: java.io.IOException => None // vanished between listing and stat
      }.toMap
    def run(): Unit =
      val (build, _) = resolve()
      if build.isEmpty then System.err.println(Color.gray("No .scala files found"))
      else attempt(build)
    // scala-cli's wording after every iteration.
    def watching(): Unit =
      System.err.println(Color.gray("Watching sources, press Ctrl+C to exit, or press Enter to re-run."))
    // Enter on stdin forces a rebuild (as in scala-cli); a closed stdin never reports bytes.
    def enterPressed(): Boolean =
      try
        val n = System.in.available()
        if n > 0 then { System.in.read(new Array[Byte](n)); true } else false
      catch case _: java.io.IOException => false
    def checkSignal(): Unit = if Signals.pending != 0 then shutdownOnSignal()
    run()
    checkSignal()
    watching()
    var last = mtimes()
    while true do
      // 50ms: the poll interval is the average edit-to-rebuild latency floor (it was 500ms), and
      // a SIGTERM is answered promptly
      if Signals.pending == 0 then Thread.sleep(50)
      checkSignal()
      val cur = mtimes()
      val enter = enterPressed()
      if cur != last || enter then
        // The writer may still be at it (an editor that truncates and then writes, a tool that writes in
        // pieces): build once the files have stopped changing, not from half a file, and not twice for
        // one save (the second build would only report "Build skipped").
        var settled = cur
        var changing = true
        while changing && Signals.pending == 0 do
          Thread.sleep(50)
          val next = mtimes()
          changing = next != settled
          settled = next
        checkSignal()
        last = settled
        run()
        checkSignal()
        watching()

  /** `afterBuild` runs once a build without `-w` has succeeded, before scalino exits (`package --sbom`). */
  def handleRunOrCompile(mode: String, args: Array[String], afterBuild: () => Unit = () => ()): Unit =
    val o = commandOpts(args)
    if mode == "compile" && o.out.isDefined then
      die("compile: -o/--output is not valid here -- use 'scalino package -o' to produce a binary")
    // Fail before compiling if the output path can't possibly work.
    if mode == "package" then
      val packagesOnly = o.formats.nonEmpty && o.formats != List("binary")
      o.out.map(Paths.get(_)).foreach { out =>
        // Several main classes make -o the directory their binaries go to. They can also come from
        // `//> using mainClass`, not parsed yet: then a directory is left to buildBinaries' own check.
        val severalMains = splitMainClasses(o.mainClassOpt).size > 1
        if packagesOnly || severalMains then
          if Files.exists(out) && !Files.isDirectory(out) then die(s"output path '$out' is not a directory")
        else if Files.isDirectory(out) && o.mainClassOpt.isDefined then die(s"output path '$out' is a directory")
      }
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val allExpanded = expandSources(o.sources)
    if allExpanded.isEmpty then die("no .scala files found")
    val (expanded, testSources) = partitionSources(allExpanded)

    if o.watch then
      def resolve() =
        val srcs = try partitionSources(expandSources(o.sources.filter(Files.exists(_))))._1 catch case _: java.io.IOException => Nil
        // the sources of a `jsClient` are not in `srcs` (they are another project) but a change rebuilds the server too
        val d = try Some(parseDirectives(srcs)) catch case _: java.io.IOException => None
        val clients = d.toList.flatMap(_.jsClients.map(Paths.get(_)).filter(Files.exists(_)))
        // so are the modules it depends on (and the client's)
        val modules = d.toList.flatMap(Modules.watchedSources) ++ clients.flatMap(c => Modules.watchedSources(parseDirectives(collectScalaFiles(c))))
        (srcs, expandWatchPaths(o.cliWatchingPaths.map(Paths.get(_)).filter(Files.exists(_)) ++ clients) ++ modules)
      watchLoop(resolve) { current =>
        try buildAndMaybeRun(mode, current, o)
        catch case BuildFailed(msg) => reportBuildFailure(msg)
      }
    else
      try
        val exit = buildAndMaybeRun(mode, expanded, o)
        if exit == 0 then afterBuild()
        sys.exit(exit)
      catch case BuildFailed(msg) => exitBuildFailure(msg)

  // `run --interpret` and `repl`: scalino-dotc runs the program's TASTy on its tree interpreter (the
  // one macros run on, see docs/findings.md), so no link step at all. `scalino-dotc --interpret`
  // exits with `InterpretFallbackExit` when the program needs what only a native binary has
  // (`@extern`, threads, an interpreter gap hit before any output); `run` then links it as usual.

  val InterpretFallbackExit = 3

  /** The compile step of `run`, then `scalino-dotc --interpret` on the result. The program's exit
   *  code, or None when it has to be linked instead. Under `-w` the program runs in the background
   *  and never falls back (its exit code isn't waited for). */
  def interpretProgram(sources: List[Path], explicitMainClass: Option[String], extraClasspath: String, options: List[String],
      extraCompileOnlyClasspath: String, o: RunOpts, env: Map[String, String]): Option[Int] =
    val classesDir = compileOnly(sources, extraClasspath, options, extraCompileOnlyClasspath, !o.noIncremental)
    val mainClass = splitMainClasses(explicitMainClass) match
      case Nil => detectMainClass(classesDir, None)
      case List(one) => one
      case several => fail(s"several main classes given (${several.mkString(",")}): `run` runs one")
    val cc = computeCompileClasspath(extraClasspath, extraCompileOnlyClasspath)
    val cmd = List(tool("scalino-dotc"), "--interpret") ++ (if o.watch then Nil else List("--fallback-exit")) ++
      List(mainClass, classesDir.toString, "-javabootclasspath", cc.javaBase, "-classpath", s"$classesDir$CP_SEP${cc.compileCp}") ++
      javalibTastyOptions ++ options ++ ("--" :: o.progArgs)
    val exit = runProgram(cmd, o.watch, env)
    if exit == InterpretFallbackExit && !o.watch then None else Some(exit)

  /** `scalino repl [inputs]`: compiles the inputs (if any) and starts `scalino-dotc --repl` with them
   *  and the dependencies on the classpath. scala-cli's flags: `--dep`, `-O`, `--repl-init-script`,
   *  `--repl-quit-after-init`. */
  def handleRepl(args: Array[String]): Unit =
    val o = parseRunOpts(args)
    if o.watch then die("repl: --watch is not supported")
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val expandedOrig = partitionSources(expandSources(o.sources))._1
    val directives = parseDirectives(expandedOrig)
    if resolvePlatform(directives, o) == "js" then die("repl: Scala.js is not supported, the REPL runs on the native toolchain's interpreter")
    if o.progArgs.nonEmpty then die("repl: program arguments (after `--`) are not supported")
    val expanded = wrapScripts(expandedOrig)
    try
      val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
      val repos = (directives.repositories ++ o.cliRepositories).distinct
      val extraClasspath = (List(resolveDeps((directives.deps ++ o.cliDeps).distinct, depsCache, repos)) ++ directives.jars ++ directives.resourceDirs)
        .filter(_.nonEmpty).mkString(CP_SEP)
      val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
      val options = directives.options ++ o.cliOptions
      val cc = computeCompileClasspath(extraClasspath, extraCompileOnlyClasspath)
      val classpath =
        if expanded.isEmpty then cc.compileCp
        else s"${compileOnly(expanded, extraClasspath, options, extraCompileOnlyClasspath, !o.noIncremental)}$CP_SEP${cc.compileCp}"
      val initScript = o.replInitScript.toList.flatMap(s => List("--init-script", s))
      val quit = if o.replQuitAfterInit then List("--quit-after-init") else Nil
      val stdinTty = scala.scalanative.posix.unistd.isatty(0) != 0
      val interactive = if stdinTty then List("--interactive") else Nil
      // the line editor needs both ends on a terminal it can drive with ANSI sequences and `stty`
      val edit =
        if stdinTty && scala.scalanative.posix.unistd.isatty(1) != 0 && System.getenv("TERM") != "dumb" && !isWindows then List("--edit")
        else Nil
      val color = if Color.enabled(System.out) then List("--color") else Nil
      val cmd = List(tool("scalino-dotc"), "--repl") ++ interactive ++ edit ++ color ++ initScript ++ quit ++
        List("-javabootclasspath", cc.javaBase, "-classpath", classpath) ++ javalibTastyOptions ++ options
      sys.exit(runInherited(cmd, extraEnv = runEnvOf(directives, o)))
    catch case BuildFailed(msg) => exitBuildFailure(msg)

  /** `test` and `bench` run what they build here: only a triple this machine runs, built like `package`
   *  builds it (the sysroot, its static C-library addons, lld), e.g. to test against the sysroot's OpenSSL.
   *  A musl binary is static: it also runs on a glibc machine of the same architecture, which is how a CI
   *  runner tests what it deploys. */
  def runnableHere(n0: NativeOpts, classpath: String, cmd: String, what: String): NativeOpts =
    val n = asProgram(n0)
    if n.targetTriples.isEmpty then n
    else
      val host = Packaging.detectHost()
      def runsHere(t: String): Boolean =
        val target = Packaging.hostFromTriple(t)
        target == host || (target.os == "linux" && host.os == "linux" && target.arch == host.arch && target.isMusl) || runsHereToo(t)
      if n.targetTriples.size > 1 || !n.targetTriples.forall(runsHere) then
        fail(s"$cmd: can't run $what built for ${n.targetTriples.mkString(", ")} on this machine (${host.triple}) -- only a triple it can run works")
      n.copy(
        sysroots = Sysroot.resolve(n.targetTriples, n.sysroots),
        libAddons = Sysroot.resolveAddons(n.targetTriples, classpath),
        ldPath = Sysroot.ensureLld(n.targetTriples))

  /** `scalino test`; approach in the design note above `readAllBytes`/`ClassInfo`. Unlike
   *  `run`/`compile`, compiles main *and* test scope together in one pass (no `partitionSources`). */
  def handleTest(args: Array[String]): Unit =
    val o = commandOpts(args)
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val expanded = expandSources(o.sources).filterNot(isOwnScopeSource)
    if expanded.isEmpty then die("no .scala files found")

    def attempt(expandedIn: List[Path]): Int =
      try attemptOnce(expandedIn) finally Coverage.end()

    def attemptOnce(expandedIn: List[Path]): Int =
      val directives0 = parseDirectives(expandedIn)
      val expanded = forPlatform(expandedIn, if resolvePlatform(directives0, o) == "js" then "js" else "native")
      val ownDirectives = if expanded.size == expandedIn.size then directives0 else parseDirectives(expanded)
      jsPlatform = resolvePlatform(ownDirectives, o) == "js"
      jsRuntime = o.cliJsRuntime.getOrElse("node")
      checkProfile(o, "test")
      if Sanitize.chosen(o.cliSanitize).isDefined && jsPlatform then fail("--sanitize: Scala.js tests run on node, which has no clang sanitizers")
      val coverage = startCoverage(o, expanded, "test")
      // The root module's tests, with its upstream modules (main scope) on the class path.
      val (directives, moduleCp) = Modules.prepare(ownDirectives, expanded, if jsPlatform then "js" else "native", o)
      if jsPlatform && programLauncher.isDefined then fail("debug: only Scala Native tests can be debugged, these are for Scala.js")
      if jsPlatform then return testJs(expanded, o, directives, moduleCp, coverage)
      directives.scalaVersion.orElse(o.cliScala).foreach { v =>
        if !BuildInfo.scalaVersion.startsWith(v) then
          System.err.println(
            s"scalino: warning: scala \"$v\" requested, but this toolchain only supports ${BuildInfo.scalaVersion} -- ignoring"
          )
      }
      if directives.jsClients.size > 1 then fail(s"only one jsClient is supported, found ${directives.jsClients.size}")
      // Same as `run`: the client is built (dev mode unless --js-mode says otherwise) and embedded, so tests can read /client/main.js.
      val clientResources = directives.jsClients.flatMap(buildJsClient(_, directives.shared, o, out = o.cliJsClientOut.orElse(directives.jsClientOut), serverNativeMode = o.cliNativeMode.orElse(directives.nativeMode)))
      val repos = (directives.repositories ++ o.cliRepositories).distinct
      val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
      // Main and test dependencies in one resolution, as on Scala.js: resolved apart, a library both
      // need could come in twice, at two versions.
      val depsClasspath = resolveDeps((directives.deps ++ o.cliDeps ++ directives.testDeps).distinct, depsCache, repos)
      if programLauncher.isDefined then fetchSourcesBestEffort((directives.deps ++ o.cliDeps ++ directives.testDeps).distinct, depsCache, repos)
      val extraCompileOnlyClasspath = resolveDeps((directives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct, depsCache, repos)
      val testClasspath = (moduleCp ++ List(depsClasspath) ++ directives.jars ++ directives.resourceDirs ++ clientResources.map(_.toString)).filter(_.nonEmpty).mkString(CP_SEP)
      val options = directives.options ++ o.cliOptions ++ directives.testOptions
      val cc = computeCompileClasspath(testClasspath, extraCompileOnlyClasspath)

      // Pass 1: compile only the user's sources, to scan for tests before generating the driver
      // (which names those classes).
      val classesDir = Paths.get(".scalino-build", "_scratch", "test-classes")
      compileToClasses(expanded, classesDir, cc, options, !o.noIncremental)

      val testJars = testClasspath.split(CP_SEP).filter(_.nonEmpty).toList
      val explicitFramework = o.testFrameworkOpt.orElse(directives.testFramework)
      val frameworkFqcns = explicitFramework match
        case Some(fqcn) => List(fqcn)
        case None =>
          val cacheDir = Paths.get(".scalino-build").resolve("test-framework-cache")
          Files.createDirectories(cacheDir)
          val key = hashKey(testClasspath)
          val cacheFile = cacheDir.resolve(s"fw-$key.txt")
          if Files.exists(cacheFile) then readFile(cacheFile).linesIterator.filter(_.nonEmpty).toList
          else
            val fws = findFrameworkClasses(testJars)
            Files.write(cacheFile, fws.mkString("\n").getBytes("UTF-8"))
            fws
      if frameworkFqcns.isEmpty then
        fail("no test framework found on the classpath -- add a `//> using test.dep \"org::name::version\"` for " +
          "a framework with a scala-native port (e.g. munit, utest, scalatest, zio-test-sbt), or pass --test-framework <class>")

      // lazy: runs pkg-config, needed only by a probe that isn't cached or by a link
      lazy val testNativeOpts =
        val n0 = resolveNativeOpts(directives, o)
        runnableHere(if clientResources.nonEmpty then n0.copy(embedResources = true) else n0, testClasspath, "test", "tests")
      val probeCacheDir = Paths.get(".scalino-build").resolve("test-probe-cache")
      val specs = probeFingerprints(frameworkFqcns, testClasspath, cc, classesDir, probeCacheDir, o.logLevel, testNativeOpts)
      if specs.isEmpty then
        fail(s"${frameworkFqcns.mkString(", ")}: no SubclassFingerprint reported -- annotation-based " +
          "(JUnit4-style) test discovery isn't supported")

      val discovered = discoverTestClasses(classesDir, specs, testJars)
      val matches = o.testOnly match
        case Some(glob) => discovered.filter(m => testOnlyMatches(glob, m.className))
        case None => discovered
      // A selected test's ancestors must stay linkable even if they are discovered test classes
      // themselves (e.g. a concrete base suite).
      val keep = scala.collection.mutable.Set.empty[String]
      def collectAncestors(name: String): Unit =
        if keep.add(name) then
          findClassInfo(name, classesDir, testJars).foreach { info =>
            info.superClass.foreach(collectAncestors)
            info.interfaces.foreach(collectAncestors)
          }
      matches.foreach(m => collectAncestors(if m.isModule then m.className + "$" else m.className))
      val excluded = discovered.filterNot(matches.contains).map(_.className).filterNot(keep).toSet
      if matches.isEmpty then
        if !o.quiet then
          val why = if discovered.isEmpty then "no tests found" else s"no test class matches --test-only ${o.testOnly.get}"
          println(Color.action(s"scalino: $why", System.out))
        if discovered.isEmpty || o.testOnly.isEmpty then 0 else 1
      else
        val driverSrc = Paths.get(".scalino-build", "_scratch", "ScalinoCliTestMain.scala")
        Files.write(driverSrc, generateTestMain(matches).getBytes("UTF-8"))
        val driverClasses = compileTestDriver(driverSrc, "test-driver-classes", classesDir, cc, options, !o.noIncremental, js = false)
        val binPath = Paths.get(".scalino-build", "ScalinoCliTestMain", hostBinName)
        // --coverage: the program's sources are instrumented, not the suites (any file declaring a
        // discovered test class counts as one, wherever it is) nor the generated driver.
        val buildOptions =
          if coverage.isEmpty then options
          else
            val suiteNames = discovered.map(m => m.className.substring(m.className.lastIndexOf('.') + 1)).toSet
            val suites = expanded.filter(p => isCoverageTestSource(p) || extractDeclaredNames(readFile(p)).exists(suiteNames))
            options ++ Coverage.optionsFor(expanded, suites)
        // Pass 1's directory again, not `_scratch/classes`: that one is the main scope's, and
        // rewriting it with the test sources and dependencies made the next `run` recompile and
        // relink everything. --coverage builds into a directory of its own.
        val testBuildClasses = Paths.get(".scalino-build", "_scratch", Coverage.classesDirName("test-classes"))
        def build(exclude: Set[String]) =
          buildBinary(expanded, Some("ScalinoCliTestMain"), testClasspath, _ => binPath, buildOptions, extraCompileOnlyClasspath, o.logLevel, !o.noIncremental, testNativeOpts, o.watch, exclude,
            outForTriple = (_, _) => binPath, classesDir = Some(testBuildClasses), linkOnlyClasspath = List(driverClasses.toString))
        // A selected test could reference an excluded class other than by inheritance: if the
        // trimmed link fails, fall back to the full link.
        try build(excluded)
        catch case BuildFailed(_) if excluded.nonEmpty =>
          System.err.println("scalino: warning: link with --test-only exclusions failed (a selected test references an excluded test class?) -- retrying with every test class linked")
          build(Set.empty)
        if testNativeOpts.targetTriples.exists(Sysroot.isCosmo) && o.profile.enabled then fail("--profile: Cosmopolitan binaries can't be profiled")
        checkProfileTargets(o, testNativeOpts.targetTriples)
        val cmd = if testNativeOpts.targetTriples.exists(Sysroot.isCosmo) then apeCommand(binPath) else List(binPath.toString)
        programLauncher match
          case Some(launch) => launch(cmd ++ o.progArgs, runEnvOf(directives, o))
          case None =>
            val exit = runInheritedOrSignal(cmd ++ o.progArgs, None, runEnvOf(directives, o) ++ profileEnv(o), exitOnSignal = true,
              filterStderr = testNativeOpts.sanitize.isDefined)
            finishProfile(finishCoverage(coverage, exit, o), o)

    if o.watch then
      def resolve() =
        val srcs = try expandSources(o.sources.filter(Files.exists(_))).filterNot(isOwnScopeSource) catch case _: java.io.IOException => Nil
        (srcs, try Modules.watchedSources(parseDirectives(srcs)) catch case _: java.io.IOException => Nil)
      watchLoop(resolve) { current =>
        try attempt(current)
        catch case BuildFailed(msg) => reportBuildFailure(msg)
      }
    else
      try sys.exit(attempt(expanded))
      catch case BuildFailed(msg) => exitBuildFailure(msg)

  /** JSON string/array literals for `.scalino-build/scalino-lsp.json`: the shape is fixed (see
   *  ProjectConfig) and values are paths or flag lists, so escaping quotes/backslashes suffices. */
  def jsonStr(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
  def jsonArr(xs: List[String]): String = xs.map(jsonStr).mkString("[", ", ", "]")

  /** `scalino setup-ide`: unlike scala-cli's BSP connection file, writes
   *  `.scalino-build/scalino-lsp.json` (dotty's IDE config format, `ProjectConfig.java`), which
   *  dist/scalino-lsp reads on `initialize`. Uses buildBinary's compile flags and classpath
   *  (via computeCompileClasspath) so the IDE type-checks against what a build uses. */
  def handleSetupIde(args: Array[String]): Unit =
    val o = defaultToCwd(parseRunOpts(args))
    o.sources.find(!Files.exists(_)).foreach(p => fileNotFound(p))
    val allExpanded = expandSources(o.sources)
    if allExpanded.isEmpty then die("no .scala files found")
    val (expanded, testSources) = partitionSources(allExpanded)
    if expanded.isEmpty then die("no main-scope .scala files found (only test sources under test/)")

    // One IDE project per compilation scope, mirroring buildBinary (main) and handleTest (main +
    // test, test seeing main's). Separate classpaths keep test-only dependencies invisible to main.
    // `platform`/`dependsOn` let a multi-target layout add entries without format changes.
    val ownDirectives = parseDirectives(expanded)
    jsPlatform = resolvePlatform(ownDirectives, o) == "js"
    // `//> using dependsOn`: one more project per module, the root's seeing its modules' dependencies
    val modules =
      try Modules.resolve(ownDirectives, expanded, if jsPlatform then "js" else "native")
      catch case BuildFailed(msg) => die(msg)
    val mainDirectives = Modules.withUpstream(ownDirectives, modules)
    val allDirectives = if testSources.isEmpty then mainDirectives else Modules.withUpstream(parseDirectives(allExpanded), modules)
    val depsCache = Paths.get(".scalino-build").resolve("deps-cache")
    val repos = (allDirectives.repositories ++ mainDirectives.repositories ++ o.cliRepositories).distinct
    val mainDeps = ((if jsPlatform then jsBaseDeps else Nil) ++ mainDirectives.deps ++ o.cliDeps).distinct
    val testDeps = (allDirectives.testDeps ++ mainDirectives.testDeps).distinct
    val compileOnlyDeps = (mainDirectives.compileOnlyDeps ++ o.cliCompileOnlyDeps).distinct
    val extraCompileOnlyClasspath = resolveDeps(compileOnlyDeps, depsCache, repos)
    fetchSourcesBestEffort((mainDeps ++ (if testSources.isEmpty then Nil else testDeps) ++ compileOnlyDeps).distinct, depsCache, repos)
    fetchStdlibSourcesBestEffort()

    // Unlike buildBinary, drop -Xplugin/-Xplugin-require:scalanative: InteractiveCompiler
    // (vendor/scala3 dotc.interactive) runs a fixed phase list (no backend/scalanative phase) and
    // scalino-lsp doesn't bundle nscplugin, so requiring the plugin fails to load and every request
    // after `initialize` times out.
    // The editor shows what `scalino lint` reports: its checks follow the project's own options, as there.
    val rootLint = Lint.DefaultOptions ++ Lint.directiveOptions(allExpanded)
    def project(
        id: String, dependsOn: List[String], sources: List[Path], classpathParts: List[String], options: List[String],
        lint: List[String] = rootLint
    ): String =
      val cpArg = classpathParts.filter(_.nonEmpty).mkString(CP_SEP)
      val cc = if jsPlatform then computeJsCompileClasspath(cpArg, extraCompileOnlyClasspath) else computeCompileClasspath(cpArg, extraCompileOnlyClasspath)
      // `-scalajs` makes the interactive compiler use SJSPlatform (js.| pseudo-unions, JS SAMs, ...).
      val compilerArguments = List("-javabootclasspath", cc.javaBase) ++ (if jsPlatform then List("-scalajs") else Nil) ++
        List("-Yretain-trees") ++ javalibTastyOptions ++ options ++ lint
      val sourceDirectories = sources.map(_.toAbsolutePath.getParent.toString).distinct.sorted
      val dependencyClasspath = cc.compileCp.split(CP_SEP).filter(_.nonEmpty).toList
      s"""  {
         |    "id": ${jsonStr(id)},
         |    "platform": ${jsonStr(if jsPlatform then "js" else "native")},
         |    "dependsOn": ${jsonArr(dependsOn)},
         |    "compilerArguments": ${jsonArr(compilerArguments)},
         |    "sourceDirectories": ${jsonArr(sourceDirectories)},
         |    "dependencyClasspath": ${jsonArr(dependencyClasspath)}
         |  }""".stripMargin

    val mainCp = if jsPlatform then resolveJsDeps(mainDeps, depsCache, repos) else resolveDeps(mainDeps, depsCache, repos)
    // A `jsClient` is a Scala.js project of its own: its sources plus the shared ones, its own class
    // path, its own modules (built for js).
    case class Client(sources: List[Path], own: Directives, modules: List[Modules.Module])
    val clients = mainDirectives.jsClients.map { dir =>
      val (clientSources, _) = partitionSources(forPlatform(expandSources(Paths.get(dir) :: mainDirectives.shared.map(Paths.get(_))), "js"))
      val ownClient = parseDirectives(clientSources)
      val clientModules =
        try Modules.resolve(ownClient, clientSources, "js")
        catch case BuildFailed(msg) => die(msg)
      Client(clientSources, ownClient, clientModules)
    }
    def moduleIds(d: Directives, among: List[Modules.Module]): List[String] =
      d.dependsOn.flatMap(dir => among.find(_.dir == Paths.get(dir)).map(Modules.lspId))
    // A module's sources reach its dependents through `dependsOn` (scalino-lsp puts them on the
    // presentation compiler's source path), so its classes directory is not on their class paths.
    def moduleProjects(ms: List[Modules.Module]): List[String] = ms.map { m =>
      val cp = Modules.classpathOf(m.closure, Some(m), o, depsCache).split(CP_SEP).filter(_.nonEmpty)
        .filterNot(e => m.closure.exists(_.classesDir.toString == e)).toList
      project(Modules.lspId(m), moduleIds(m.directives, ms), m.sources, cp, m.directives.options ++ o.cliOptions,
        Lint.DefaultOptions ++ Lint.directiveOptions(m.sources))
    }
    val mainProject = project(
      "main", moduleIds(ownDirectives, modules), expanded,
      List(mainCp) ++ mainDirectives.jars ++ mainDirectives.resourceDirs,
      mainDirectives.options ++ o.cliOptions)
    val projects =
      if testSources.isEmpty then List(mainProject)
      else
        // Same classpath handleTest compiles tests with: main's, test.dep, and the test sources' jars/resources.
        val testCp =
          List(resolveDeps(((if jsPlatform then jsBaseDeps else Nil) ++ allDirectives.deps ++ o.cliDeps ++ testDeps).distinct, depsCache, repos)) ++
            allDirectives.jars ++ allDirectives.resourceDirs
        List(
          mainProject,
          project("test", "main" :: moduleIds(ownDirectives, modules), testSources, testCp,
            allDirectives.options ++ o.cliOptions ++ allDirectives.testOptions))
    // Benchmarks see main and the `scalino.bench` library `bench` compiles in with them.
    val benchSources = allExpanded.filter(isBenchSource)
    val benchProjects =
      if benchSources.isEmpty then Nil
      else
        val benchDirectives = Modules.withUpstream(parseDirectives(benchSources), modules)
        val benchCp =
          if jsPlatform then resolveJsDeps((jsBaseDeps ++ mainDirectives.deps ++ benchDirectives.deps ++ o.cliDeps).distinct, depsCache, repos)
          else resolveDeps((mainDirectives.deps ++ benchDirectives.deps ++ o.cliDeps).distinct, depsCache, repos)
        List(project("bench", "main" :: moduleIds(ownDirectives, modules), benchSources :+ Bench.writeApiSource(js = jsPlatform),
          List(benchCp) ++ mainDirectives.jars ++ mainDirectives.resourceDirs ++ benchDirectives.jars ++ benchDirectives.resourceDirs,
          mainDirectives.options ++ benchDirectives.options ++ o.cliOptions))
    val clientProjects = clients.flatMap { c =>
      val saved = jsPlatform
      jsPlatform = true
      try
        val cd = Modules.withUpstream(c.own, c.modules)
        val cp = resolveJsDeps((jsBaseDeps ++ cd.deps).distinct, depsCache, repos)
        project("client", moduleIds(c.own, c.modules), c.sources, List(cp) ++ cd.jars ++ cd.resourceDirs, cd.options ++ o.cliOptions,
          Lint.DefaultOptions ++ Lint.directiveOptions(c.sources)) ::
          moduleProjects(c.modules)
      finally jsPlatform = saved
    }
    // Fuzz targets see main and the `scalino.fuzz` library `fuzz` compiles in with them (Scala Native only).
    val fuzzSources = allExpanded.filter(p => isFuzzSource(p) && !isBenchSource(p))
    val fuzzProjects =
      if fuzzSources.isEmpty || jsPlatform then Nil
      else
        val fuzzDirectives = Modules.withUpstream(parseDirectives(fuzzSources), modules)
        val fuzzCp = resolveDeps((mainDirectives.deps ++ fuzzDirectives.deps ++ o.cliDeps).distinct, depsCache, repos)
        List(project("fuzz", "main" :: moduleIds(ownDirectives, modules), fuzzSources :+ Fuzz.writeApiSource(),
          List(fuzzCp) ++ mainDirectives.jars ++ mainDirectives.resourceDirs ++ fuzzDirectives.jars ++ fuzzDirectives.resourceDirs,
          mainDirectives.options ++ fuzzDirectives.options ++ o.cliOptions))
    val json = (projects ++ benchProjects ++ fuzzProjects ++ moduleProjects(modules) ++ clientProjects).mkString("[\n", ",\n", "\n]\n")

    // Inside .scalino-build/ (patches/scala3-0015) rather than dotty's ".dotty-ide.json" at the
    // root, so one .gitignore entry covers it.
    val configPath = Paths.get(".scalino-build", "scalino-lsp.json")
    Files.createDirectories(configPath.getParent)
    Files.write(configPath, json.getBytes("UTF-8"))
    // scalino-lsp reruns setup-ide with these when the config names files that are gone (an
    // upgraded scalino, a cleared cache): see PcLanguageServer.loadConfig.
    Files.write(configPath.resolveSibling("setup-ide-args"), args.mkString("", "\n", "\n").getBytes("UTF-8"))
    println(s"Wrote configuration file for ide in: ${configPath.toAbsolutePath}")

    // No editor settings are written: install.sh puts scalino-lsp on PATH and both extensions fall
    // back to a PATH lookup (vscode-extension's findOnPath, zed-extension's worktree.which). Zed
    // users with metals-zed also need the `file_types` override in zed-extension/README.md.

  // `scalino completions <bash|zsh|fish>`: hand-written static scripts covering subcommands, every
  // option `parseRunOpts`/`main` accept, the options of the commands that are not builds (`init`,
  // `add`, `upgrade`, `fmt`) after their name, options with closed value sets (`--color`, `--native-mode`,
  // `--native-gc`, `--native-lto`, `--native-target`, `--native-target-triple`, the last from
  // `Sysroot.Supported`) and `sysroot`'s sub-arguments. Prints to stdout, like cargo/rustup
  // (e.g. `scalino completions bash > /etc/bash_completion.d/scalino`).

  private val completionSubcommands = "run compile package test bench fuzz debug repl setup-ide publish publish-local clean sysroot daemon coverage profile init deps fmt lint migrate doctor upgrade version completions help"
  private val completionSysrootActions = "build list path"
  private val completionDaemonActions = "status stop"
  private val completionDepsActions = "tree why add remove outdated update lock audit sbom"
  private val completionDepsOptions = "--depth --test -t --duplicates -d --json --charset -h --help"
  private val completionAuditOptions = "--test --format --severity --ignore --db --update-db --offline -h --help"
  private val completionCompletionsActions = "bash zsh fish install"
  private def completionTemplates: String = Init.templates.map(_.name).mkString(" ")
  // The commands that are not builds have options of their own, offered after their name only.
  // `fmt`'s are scalafmt's.
  private val completionInitOptions = "-t --template -y --yes -h --help"
  private val completionAddOptions = "-t --test --compile-only -h --help"
  private val completionUpgradeOptions = "--check -h --help"
  private val completionFmtOptions =
    "--test --check --list --stdin --stdout --assume-filename --mode -c --config --config-str --exclude " +
    "--respect-project-filters --reportError --quiet --debug --no-progress-bar --non-interactive --diff-config -h --help"
  private val completionFmtModes = "changed diff diff-base any anygit"
  // commands that take neither files nor build options
  private val completionBareCommands = "doctor version clean"
  // Closed value sets of the Scala.js options (scala-cli's spellings, see resolveJsOpts/platformName)
  private val completionJsModuleKinds = "commonjs common esmodule es nomodule none wasm"
  private val completionJsModes = "dev fast fastLinkJS release full fullLinkJS"
  private val completionPlatforms = "scala-js scala-native js native"
  private val completionJsRuntimes = "node deno bun"
  private val completionJsSplitStyles = "fewestmodules smallestmodules smallmodulesfor"
  private val completionJsEsVersions = "es5_1 es2015 es2016 es2017 es2018 es2019 es2020 es2021 es2022 es2023 es2024 es2025 es2026"
  private def completionTriples: String = Sysroot.Supported.mkString(" ")
  private def completionCoverageFormats: String = Coverage.Formats.mkString(" ")
  private val completionOptions =
    "--main-class --dep --dependency --compile-dep --compile-only-dependency " +
    "-r --repo --repository -S --scala --scala-version -O --scalac-option --scalac-opt " +
    "-w --watch --watching --watching-path --args-file -o --output --format --pkg-name --pkg-version --release-url -v --verbose -q --quiet " +
    "--color --test-framework --test-only --only --fail-on-regression --save --compare --time --warmup --samples --noise --list --runs --jobs --max-len --minimize --coverage --coverage-report --coverage-dir --coverage-fail-under --coverage-fail-under-branches --coverage-fail-under-file --profile --profile-dir --profile-rate --no-incremental --no-daemon --offline --interpret --repl-init-script --repl-quit-after-init --native-mode --native-gc --native-lto " +
    "--native-target-triple --native-sysroot --native-clang --native-clangpp --native-linking --post-link --run-env --native-compile --native-c-compile " +
    "--native-cpp-compile --native-pkg-config --native-prune --native-target --embed-resources --native-multithreading " +
    "--native-gc-stw-sweep --native-heap-histogram --native-debug-info --native-optimize --sanitize " +
    "--js --native --platform --js-mode --js-client-out --js-module-kind --js-emit-source-maps --js-no-opt --js-check-ir --js-header --js-es-version --js-module-split-style --js-small-module-for-package " +
    "--js-avoid-classes --js-avoid-lets-and-consts --js-allow-big-ints-for-longs --js-emit-wasm --js-runtime " +
    "--formats --package-name --package-version --sbom --no-audit " +
    "--organization --name --module-name --project-version --compute-version --url --license --vcs --description --developer " +
    "--version-scheme --publish-repository --gpg-key --gpg-option --secret-key --secret-key-password --signer --user --password " +
    "--sources --doc --ivy2-home --m2 --m2-home --dummy --manual-release --test --break --lldb-command --batch --dap --fix --future --max-warnings --warn-only -h --help --help-full"

  private def bashCompletion: String =
    s"""_scalino() {
       |  local cur prev
       |  cur="$${COMP_WORDS[COMP_CWORD]}"
       |  prev="$${COMP_WORDS[COMP_CWORD-1]}"
       |  local subcommands="$completionSubcommands"
       |  local options="$completionOptions"
       |
       |  if [[ "$${COMP_WORDS[1]}" == sysroot ]]; then
       |    case $$COMP_CWORD in
       |      2) COMPREPLY=($$(compgen -W "$completionSysrootActions" -- "$$cur")); return ;;
       |      *)
       |        case "$${COMP_WORDS[2]}" in
       |          build) COMPREPLY=($$(compgen -W "$completionTriples --force" -- "$$cur")); return ;;
       |          path) COMPREPLY=($$(compgen -W "$completionTriples" -- "$$cur")); return ;;
       |        esac
       |        return ;;
       |    esac
       |  fi
       |
       |  case "$${COMP_WORDS[1]}" in
       |    help) [[ $$COMP_CWORD -eq 2 ]] && COMPREPLY=($$(compgen -W "$$subcommands" -- "$$cur")); return ;;
       |    daemon)
       |      case $$COMP_CWORD in
       |        2) COMPREPLY=($$(compgen -W "$completionDaemonActions" -- "$$cur")) ;;
       |        3) [[ "$${COMP_WORDS[2]}" == stop ]] && COMPREPLY=($$(compgen -W "all" -- "$$cur")) ;;
       |      esac
       |      return ;;
       |    init)
       |      case "$$prev" in -t|--template) COMPREPLY=($$(compgen -W "$completionTemplates" -- "$$cur")); return ;; esac
       |      if [[ "$$cur" == -* ]]; then COMPREPLY=($$(compgen -W "$completionInitOptions" -- "$$cur")); else COMPREPLY=($$(compgen -d -- "$$cur")); fi
       |      return ;;
       |    deps)
       |      if [[ $$COMP_CWORD -eq 2 && "$$cur" != -* ]]; then COMPREPLY=($$(compgen -W "$completionDepsActions" -- "$$cur")); return; fi
       |      case "$${COMP_WORDS[2]}" in
       |        add) [[ "$$cur" == -* ]] && COMPREPLY=($$(compgen -W "$completionAddOptions" -- "$$cur")); return ;;
       |        remove|outdated|update) [[ "$$cur" == -* ]] && COMPREPLY=($$(compgen -W "-h --help" -- "$$cur")); return ;;
       |        lock) ;;
       |        audit|sbom)
       |          case "$$prev" in
       |            --severity) COMPREPLY=($$(compgen -W "low medium high critical" -- "$$cur")); return ;;
       |            --format) COMPREPLY=($$(compgen -W "text json" -- "$$cur")); return ;;
       |            --ignore) return ;;
       |            --db) COMPREPLY=($$(compgen -d -- "$$cur")); return ;;
       |          esac
       |          if [[ "$$cur" == -* ]]; then COMPREPLY=($$(compgen -W "$completionAuditOptions $$options" -- "$$cur")); return; fi ;;
       |        *)
       |          case "$$prev" in --depth) return ;; --charset) COMPREPLY=($$(compgen -W "utf8 ascii" -- "$$cur")); return ;; esac
       |          if [[ "$$cur" == -* ]]; then COMPREPLY=($$(compgen -W "$completionDepsOptions $$options" -- "$$cur")); return; fi ;;
       |      esac
       |      ;;
       |    upgrade) [[ "$$cur" == -* ]] && COMPREPLY=($$(compgen -W "$completionUpgradeOptions" -- "$$cur")); return ;;
       |    ${completionBareCommands.replace(' ', '|')}) [[ "$$cur" == -* ]] && COMPREPLY=($$(compgen -W "-h --help" -- "$$cur")); return ;;
       |    fmt)
       |      case "$$prev" in
       |        --mode) COMPREPLY=($$(compgen -W "$completionFmtModes" -- "$$cur")); return ;;
       |        --config-str) return ;;
       |      esac
       |      if [[ "$$cur" == -* ]]; then COMPREPLY=($$(compgen -W "$completionFmtOptions" -- "$$cur")); else COMPREPLY=($$(compgen -f -- "$$cur")); fi
       |      return ;;
       |  esac
       |
       |  case "$$prev" in
       |    --color) COMPREPLY=($$(compgen -W "always auto never" -- "$$cur")); return ;;
       |    --native-mode) COMPREPLY=($$(compgen -W "debug release-fast release-size release-full" -- "$$cur")); return ;;
       |    --native-gc) COMPREPLY=($$(compgen -W "immix commix boehm none" -- "$$cur")); return ;;
       |    --native-lto) COMPREPLY=($$(compgen -W "none thin full" -- "$$cur")); return ;;
       |    --sanitize) COMPREPLY=($$(compgen -W "address thread undefined" -- "$$cur")); return ;;
       |    --native-target) COMPREPLY=($$(compgen -W "app static dynamic" -- "$$cur")); return ;;
       |    --native-target-triple) COMPREPLY=($$(compgen -W "$completionTriples" -- "$$cur")); return ;;
       |    --js-module-kind) COMPREPLY=($$(compgen -W "$completionJsModuleKinds" -- "$$cur")); return ;;
       |    --js-mode) COMPREPLY=($$(compgen -W "$completionJsModes" -- "$$cur")); return ;;
       |    --platform) COMPREPLY=($$(compgen -W "$completionPlatforms" -- "$$cur")); return ;;
       |    --js-runtime) COMPREPLY=($$(compgen -W "$completionJsRuntimes" -- "$$cur")); return ;;
       |    --js-es-version) COMPREPLY=($$(compgen -W "$completionJsEsVersions" -- "$$cur")); return ;;
       |    --js-module-split-style) COMPREPLY=($$(compgen -W "$completionJsSplitStyles" -- "$$cur")); return ;;
       |    --js-header) return ;;
       |    --format|--formats) COMPREPLY=($$(compgen -W "binary tar deb rpm docker brew" -- "$$cur")); return ;;
       |    --coverage-report) COMPREPLY=($$(compgen -W "$completionCoverageFormats" -- "$$cur")); return ;;
       |    --coverage-fail-under|--coverage-fail-under-branches|--coverage-fail-under-file|--max-warnings) return ;;
       |    --pkg-name|--pkg-version|--package-name|--package-version|--release-url) return ;;
       |    completions) COMPREPLY=($$(compgen -W "$completionCompletionsActions" -- "$$cur")); return ;;
       |    --main-class|--dep|--dependency|--compile-dep|--compile-only-dependency|-r|--repo|--repository| \\
       |    -S|--scala|--scala-version|-O|--scalac-option|--scalac-opt|--watching|--watching-path| \\
       |    --args-file|-o|--output|--test-framework|--test-only|--coverage-dir|--profile-dir|--profile-rate|--native-sysroot|--native-clang|--native-clangpp|--native-linking|--post-link|--run-env| \\
       |    --native-compile|--native-c-compile|--native-cpp-compile|--native-prune|--break|--lldb-command)
       |      COMPREPLY=($$(compgen -f -- "$$cur")); return ;;
       |  esac
       |
       |  if [[ "$$cur" == -* ]]; then
       |    COMPREPLY=($$(compgen -W "$$options" -- "$$cur"))
       |  elif [[ $$COMP_CWORD -eq 1 ]]; then
       |    COMPREPLY=($$(compgen -W "$$subcommands" -- "$$cur") $$(compgen -f -- "$$cur"))
       |  else
       |    COMPREPLY=($$(compgen -f -- "$$cur"))
       |  fi
       |}
       |complete -F _scalino scalino
       |""".stripMargin

  private def zshCompletion: String =
    val subQuoted = completionSubcommands.split(" ").map(s => s"'$s'").mkString(" ")
    val optQuoted = completionOptions.split(" ").map(s => s"'$s'").mkString(" ")
    s"""#compdef scalino
       |
       |_scalino() {
       |  local -a subcommands options
       |  subcommands=($subQuoted)
       |  options=($optQuoted)
       |
       |  if [[ "$${words[2]}" == sysroot ]]; then
       |    case $$CURRENT in
       |      3) _values 'action' $completionSysrootActions; return ;;
       |      *)
       |        case "$${words[3]}" in
       |          build) _values 'target triple' $completionTriples --force; return ;;
       |          path) _values 'target triple' $completionTriples; return ;;
       |        esac
       |        return ;;
       |    esac
       |  fi
       |
       |  case "$${words[2]}" in
       |    help) (( CURRENT == 3 )) && _describe 'command' subcommands; return ;;
       |    daemon)
       |      case $$CURRENT in
       |        3) _values 'action' $completionDaemonActions ;;
       |        4) [[ "$${words[3]}" == stop ]] && _values 'which' all ;;
       |      esac
       |      return ;;
       |    init)
       |      case "$${words[CURRENT-1]}" in -t|--template) _values 'template' $completionTemplates; return ;; esac
       |      if [[ "$$words[CURRENT]" == -* ]]; then compadd -- $completionInitOptions; else _files -/; fi
       |      return ;;
       |    deps)
       |      if (( CURRENT == 3 )) && [[ "$$words[CURRENT]" != -* ]]; then _values 'action' $completionDepsActions; return; fi
       |      case "$$words[3]" in
       |        add) [[ "$$words[CURRENT]" == -* ]] && compadd -- $completionAddOptions; return ;;
       |        remove|outdated|update) [[ "$$words[CURRENT]" == -* ]] && compadd -- -h --help; return ;;
       |        lock) if [[ "$$words[CURRENT]" == -* ]]; then compadd -- $${options[@]}; else _files; fi; return ;;
       |        audit|sbom)
       |          case "$${words[CURRENT-1]}" in
       |            --severity) _values 'severity' low medium high critical; return ;;
       |            --format) _values 'format' text json; return ;;
       |            --db) _files -/; return ;;
       |          esac
       |          if [[ "$$words[CURRENT]" == -* ]]; then compadd -- $completionAuditOptions $${options[@]}; else _files; fi
       |          return ;;
       |      esac
       |      case "$${words[CURRENT-1]}" in --depth) return ;; --charset) _values 'charset' utf8 ascii; return ;; esac
       |      if [[ "$$words[CURRENT]" == -* ]]; then compadd -- $completionDepsOptions $${options[@]}; else _files; fi
       |      return ;;
       |    upgrade) [[ "$$words[CURRENT]" == -* ]] && compadd -- $completionUpgradeOptions; return ;;
       |    ${completionBareCommands.replace(' ', '|')}) [[ "$$words[CURRENT]" == -* ]] && compadd -- -h --help; return ;;
       |    fmt)
       |      case "$${words[CURRENT-1]}" in
       |        --mode) _values 'mode' $completionFmtModes; return ;;
       |        --config-str) return ;;
       |      esac
       |      if [[ "$$words[CURRENT]" == -* ]]; then compadd -- $completionFmtOptions; else _files; fi
       |      return ;;
       |  esac
       |
       |  case "$${words[CURRENT-1]}" in
       |    --color) _values 'color' always auto never; return ;;
       |    --native-mode) _values 'mode' debug release-fast release-size release-full; return ;;
       |    --native-gc) _values 'gc' immix commix boehm none; return ;;
       |    --native-lto) _values 'lto' none thin full; return ;;
       |    --sanitize) _values 'sanitizer' address thread undefined; return ;;
       |    --native-target) _values 'target' app static dynamic; return ;;
       |    --native-target-triple) _values 'target triple' $completionTriples; return ;;
       |    --js-module-kind) _values 'module kind' $completionJsModuleKinds; return ;;
       |    --js-mode) _values 'mode' $completionJsModes; return ;;
       |    --platform) _values 'platform' $completionPlatforms; return ;;
       |    --js-runtime) _values 'runtime' $completionJsRuntimes; return ;;
       |    --js-es-version) _values 'ECMAScript version' $completionJsEsVersions; return ;;
       |    --js-module-split-style) _values 'split style' $completionJsSplitStyles; return ;;
       |    --js-header) return ;;
       |    --format|--formats) _values 'format' binary tar deb rpm docker brew; return ;;
       |    --coverage-report) _values -s , 'report format' $completionCoverageFormats; return ;;
       |    --coverage-fail-under|--coverage-fail-under-branches|--coverage-fail-under-file|--max-warnings) return ;;
       |    --pkg-name|--pkg-version|--package-name|--package-version|--release-url) return ;;
       |    completions) _values 'shell' $completionCompletionsActions; return ;;
       |    --main-class|--dep|--dependency|--compile-dep|--compile-only-dependency|-r|--repo|--repository|\\
       |    -S|--scala|--scala-version|-O|--scalac-option|--scalac-opt|--watching|--watching-path|\\
       |    --args-file|-o|--output|--test-framework|--test-only|--coverage-dir|--profile-dir|--profile-rate|--native-sysroot|--native-clang|--native-clangpp|--native-linking|--post-link|--run-env|\\
       |    --native-compile|--native-c-compile|--native-cpp-compile|--native-prune|--break|--lldb-command)
       |      _files; return ;;
       |  esac
       |
       |  if [[ "$$words[CURRENT]" == -* ]]; then
       |    _describe 'option' options
       |  else
       |    _alternative 'subcommands:subcommand:(($$subcommands))' 'files:file:_files'
       |  fi
       |}
       |
       |_scalino "$$@"
       |""".stripMargin

  private def fishCompletion: String =
    val subFish = completionSubcommands.split(" ")
      .map(s => s"complete -c scalino -n '__fish_use_subcommand' -f -a $s")
      .mkString("\n")
    val own = s"init add upgrade fmt help daemon $completionBareCommands"
    val optFish = completionOptions.split(" ")
      .filter(_.startsWith("--"))
      .map(o => s"complete -c scalino -l ${o.stripPrefix("--")}")
      .mkString("\n")
    def ownOptions(cmd: String, options: String): String =
      options.split(" ").filter(_.startsWith("--")).map { o =>
        // a short form only where the command's own list has it (`fmt --test` has no -t)
        val short = o match
          case "--template" | "--test" if options.split(" ").contains("-t") => "-s t "
          case "--yes" => "-s y "
          case "--config" => "-s c "
          case "--help" => "-s h "
          case _ => ""
        s"complete -c scalino -n '__fish_seen_subcommand_from $cmd' $short-l ${o.stripPrefix("--")}"
      }.mkString("\n")
    val script = s"""function __fish_use_subcommand
       |    set -l cmd (commandline -opc)
       |    test (count $$cmd) -eq 1
       |end
       |
       |$subFish
       |
       |$optFish
       |
       |complete -c scalino -l color -x -a "always auto never"
       |complete -c scalino -l native-mode -x -a "debug release-fast release-size release-full"
       |complete -c scalino -l native-gc -x -a "immix commix boehm none"
       |complete -c scalino -l native-lto -x -a "none thin full"
       |complete -c scalino -l sanitize -x -a "address thread undefined"
       |complete -c scalino -l native-target -x -a "app static dynamic"
       |complete -c scalino -l native-target-triple -x -a "$completionTriples"
       |complete -c scalino -l js-module-kind -x -a "$completionJsModuleKinds"
       |complete -c scalino -l js-mode -x -a "$completionJsModes"
       |complete -c scalino -l platform -x -a "$completionPlatforms"
       |complete -c scalino -l js-runtime -x -a "$completionJsRuntimes"
       |complete -c scalino -l js-es-version -x -a "$completionJsEsVersions"
       |complete -c scalino -l js-module-split-style -x -a "$completionJsSplitStyles"
       |complete -c scalino -l js-header -x
       |complete -c scalino -l format -x -a "binary tar deb rpm docker brew"
       |complete -c scalino -l formats -x -a "binary tar deb rpm docker brew"
       |complete -c scalino -l coverage-report -x -a "$completionCoverageFormats"
       |complete -c scalino -l coverage-fail-under -x
       |complete -c scalino -l coverage-fail-under-branches -x
       |complete -c scalino -l coverage-fail-under-file -x
       |complete -c scalino -l post-link -x
       |complete -c scalino -l run-env -x
       |complete -c scalino -l pkg-name -x
       |complete -c scalino -l pkg-version -x
       |complete -c scalino -l package-name -x
       |complete -c scalino -l package-version -x
       |complete -c scalino -l release-url -x
       |complete -c scalino -n '__fish_seen_subcommand_from sysroot; and not __fish_seen_subcommand_from $completionSysrootActions' -f -a "$completionSysrootActions"
       |complete -c scalino -n '__fish_seen_subcommand_from sysroot; and __fish_seen_subcommand_from build path' -f -a "$completionTriples"
       |complete -c scalino -n '__fish_seen_subcommand_from sysroot; and __fish_seen_subcommand_from build' -l force
       |complete -c scalino -n '__fish_seen_subcommand_from completions' -f -a "$completionCompletionsActions"
       |complete -c scalino -n '__fish_seen_subcommand_from help; and test (count (commandline -opc)) -eq 2' -f -a "$completionSubcommands"
       |complete -c scalino -n '__fish_seen_subcommand_from daemon; and not __fish_seen_subcommand_from $completionDaemonActions' -f -a "$completionDaemonActions"
       |complete -c scalino -n '__fish_seen_subcommand_from deps; and __fish_seen_subcommand_from audit' -l severity -x -a "low medium high critical"
       |complete -c scalino -n '__fish_seen_subcommand_from deps; and __fish_seen_subcommand_from audit' -l ignore -x
       |complete -c scalino -n '__fish_seen_subcommand_from deps; and __fish_seen_subcommand_from audit' -l db -x -a "(__fish_complete_directories)"
       |complete -c scalino -n '__fish_seen_subcommand_from deps; and __fish_seen_subcommand_from audit' -l update-db
       |complete -c scalino -n '__fish_seen_subcommand_from daemon; and __fish_seen_subcommand_from stop' -f -a "all"
       |complete -c scalino -n '__fish_seen_subcommand_from deps; and not __fish_seen_subcommand_from $completionDepsActions' -f -a "$completionDepsActions"
       |${ownOptions("deps", completionDepsOptions)}
       |complete -c scalino -n '__fish_seen_subcommand_from deps' -l depth -x
       |complete -c scalino -n '__fish_seen_subcommand_from deps' -l charset -x -a "utf8 ascii"
       |${ownOptions("init", completionInitOptions)}
       |complete -c scalino -n '__fish_seen_subcommand_from init' -s t -l template -x -a "$completionTemplates"
       |${ownOptions("add", completionAddOptions)}
       |complete -c scalino -n '__fish_seen_subcommand_from deps; and __fish_seen_subcommand_from add remove outdated update' -f
       |${ownOptions("upgrade", completionUpgradeOptions)}
       |complete -c scalino -n '__fish_seen_subcommand_from upgrade' -f
       |${ownOptions(completionBareCommands, "--help")}
       |complete -c scalino -n '__fish_seen_subcommand_from $completionBareCommands' -f
       |${ownOptions("fmt", completionFmtOptions)}
       |complete -c scalino -n '__fish_seen_subcommand_from fmt' -l mode -x -a "$completionFmtModes"
       |complete -c scalino -n '__fish_seen_subcommand_from fmt' -l config-str -x
       |""".stripMargin
    // the build options (the lines with no condition) are not for the commands with options of their own
    val unconditional = "complete -c scalino -l "
    script.linesIterator.map { l =>
      if l.startsWith(unconditional) then s"complete -c scalino -n 'not __fish_seen_subcommand_from $own' -l ${l.substring(unconditional.length)}" else l
    }.mkString("", "\n", "\n")

  /** The completion script of `shell` (bash, zsh or fish). */
  def completionScript(shell: String): Option[String] = shell match
    case "bash" => Some(bashCompletion)
    case "zsh" => Some(zshCompletion)
    case "fish" => Some(fishCompletion)
    case _ => None

  def handleCompletions(args: Array[String]): Unit =
    args.toList match
      case "install" :: rest => Completions.install(rest)
      case List(shell) =>
        print(completionScript(shell).getOrElse(die(s"completions: unsupported shell '$shell' -- expected bash, zsh, or fish")))
      case _ => die("completions: expected bash, zsh or fish (prints the script), or `install`")

  /** A link that ends without an error of its own was killed: say by what. 137 is SIGKILL, which is what
   *  the kernel's out-of-memory killer sends (a release link of a large program takes several GB). */
  def linkFailure(exit: Int): String =
    if exit == 137 then "linking failed: scalino-linkdriver was killed (SIGKILL), most likely for running out of memory"
    else if exit > 128 && exit < 160 then s"linking failed: scalino-linkdriver died with signal ${exit - 128}"
    else "linking failed"

  def handleClean(args: Array[String]): Unit =
    if args.nonEmpty then die(s"clean: unexpected argument '${args(0)}'")
    val buildDir = Paths.get(".scalino-build")
    DotcDaemon.stopUnder(buildDir)
    if Files.exists(buildDir) then
      deleteRecursively(buildDir)

  /** What built `.scalino-build`: the install directory, the version, and the size and mtime of every
   *  tool binary and library jar of this scalino. */
  private def toolchainStamp: String =
    def stat(p: Path): String =
      try s"${p.getFileName}:${Files.size(p)}:${Files.getLastModifiedTime(p).toMillis}"
      catch case _: java.io.IOException => s"${p.getFileName}:-"
    val distDir = Paths.get(dist)
    def children(d: Path): List[Path] =
      if !Files.isDirectory(d) then Nil
      else
        val st = Files.list(d)
        try
          val b = List.newBuilder[Path]
          st.forEach(p => b += p)
          b.result().sortBy(_.toString)
        finally st.close()
    val files = children(distDir).filter(p => Files.isRegularFile(p) && p.getFileName.toString != "scalino" && p.getFileName.toString != "scalino.exe") ++
      children(distDir.resolve("lib")).filter(Files.isRegularFile(_))
    hashKey((distDir.toAbsolutePath.normalize.toString :: BuildInfo.scalinoVersion :: files.map(stat)).mkString("\n"))

  /** Empties `.scalino-build` when another scalino built it (an upgrade, a rebuilt dist/). Its caches are
   *  only keyed by the project's own inputs: the classes carry the old compiler's and javalib's assumptions,
   *  and the link reuses the object file of every package whose NIR did not change, generated by the old
   *  code generator against the old runtime's object layout. Mixing those with freshly generated ones gave a
   *  program that ran and read a field wrong. A directory without a stamp predates the stamp: same thing. */
  def resetBuildDirIfToolchainChanged(): Unit =
    val buildDir = Paths.get(".scalino-build")
    val stampFile = buildDir.resolve("toolchain")
    val stamp = toolchainStamp
    if Files.isDirectory(buildDir) then
      val prev = try Some(readFile(stampFile).trim) catch case _: java.io.IOException => None
      if !prev.contains(stamp) then
        System.err.println("scalino: .scalino-build was made by another scalino build -- rebuilding from scratch")
        DotcDaemon.stopUnder(buildDir)
        // the IDE's project file is not a cache: `setup-ide` wrote it, and scalino-lsp refreshes it by itself;
        // nor are the benchmark baselines, which say how fast the program was with the scalino before
        val keep = Set("scalino-lsp.json", "bench")
        val st = Files.list(buildDir)
        val entries =
          try
            val b = List.newBuilder[Path]
            st.forEach(p => b += p)
            b.result()
          finally st.close()
        for p <- entries if !keep.contains(p.getFileName.toString) do deleteRecursively(p)
    Files.createDirectories(buildDir)
    if !Files.exists(stampFile) then Files.write(stampFile, stamp.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  // Boolean flags are also accepted before the sub-command (`scalino -w compile`, mill/bun-style)
  // and hoisted after it. Value-taking flags aren't: their value looks like the sub-command.
  private val HoistableFlags = Set("-w", "--watch", "-v", "--verbose", "-q", "--quiet", "--no-incremental", "--no-daemon", "--offline")
  private val HoistTargets = Set("run", "compile", "package", "test", "bench", "fuzz", "setup-ide", "deps", "publish", "publish-local", "repl")

  def hoistLeadingFlags(args: Array[String]): Array[String] =
    val lead = args.takeWhile(HoistableFlags.contains)
    val rest = args.drop(lead.length)
    if lead.nonEmpty && rest.nonEmpty && HoistTargets.contains(rest(0)) then rest(0) +: (lead ++ rest.drop(1))
    else args

  /** Last-resort handler for uncaught exceptions. Every step is guarded: the runtime's own path
   *  reports only the class name when printing the exception throws. */
  def main(rawArgs: Array[String]): Unit =
    try run(rawArgs)
    catch case e: Throwable =>
      def safe[A](a: => A, default: A): A = try a catch case _: Throwable => default
      val msg = safe(e.getMessage, null)
      val what = if msg != null then s"${e.getClass.getName}: $msg" else e.getClass.getName
      System.err.println(Color.error(s"scalino: unexpected error: $what"))
      safe(e.printStackTrace(), ())
      sys.exit(1)

  private val KnownCommands = Set("version", "setup-ide", "completions", "clean", "sysroot", "daemon", "coverage", "profile", "upgrade", "help", "init", "deps", "doctor", "fmt")

  /** A command that is not a build: what the shared code reports with `fail` (a directive it cannot
   *  read, a tool missing from the PATH) is this command's error message, not an unexpected one. */
  private def plain(body: => Unit): Unit =
    try body catch case BuildFailed(msg) => die(msg)

  def run(rawArgs: Array[String]): Unit =
    val args = hoistLeadingFlags(extractColorFlag(rawArgs))
    if args.isEmpty then { printUsage(System.err); sys.exit(1) }
    // `scalino <command> --help`: per-command help. Stops at `--` (program/
    // framework args) so `scalino run . -- --help` still reaches the program.
    if HelpCommands.contains(args(0)) && args.drop(1).takeWhile(_ != "--").exists(a => a == "-h" || a == "--help") then
      // `scalino deps add --help`: that command's
      val sub = args.drop(1).find(a => !a.startsWith("-")).map(a => s"${args(0)} $a").filter(HelpCommands.contains)
      printCommandHelp(sub.getOrElse(args(0)), System.out)
      return
    Completions.check(args(0))
    // commands that build into ./.scalino-build
    val builds = args(0) match
      case "run" | "compile" | "package" | "test" | "bench" | "fuzz" | "debug" | "repl" | "console" | "publish-local" | "publish" | "lint" | "migrate" => true
      case "-h" | "--help" | "--help-full" | "--full-help" | "--version" => false
      case first => first.startsWith("-") || (!KnownCommands.contains(first) && Files.exists(Paths.get(first)))
    if builds then resetBuildDirIfToolchainChanged()
    args(0) match
      case "-h" | "--help" => printUsage(System.out)
      // scala-cli's spellings
      case "--help-full" | "--full-help" => printFullUsage(System.out)
      case "--version" | "version" => printVersion()
      case "run" => handleRunOrCompile("run", args.drop(1))
      // `compile` only compiles (like real scala-cli's `compile .`): no link
      // step, no native binary, no -o requirement. `package` is the one that
      // links a native binary and requires -o.
      case "compile" => handleRunOrCompile("compile", args.drop(1))
      case "package" => Audit.packageCommand(args.drop(1))
      case "test" => handleTest(args.drop(1))
      case "bench" => Bench.handle(args.drop(1))
      case "fuzz" => Fuzz.handle(args.drop(1))
      case "debug" => Debug.handle(args.drop(1))
      case "lint" => Lint.handleLint(args.drop(1))
      case "migrate" => Lint.handleMigrate(args.drop(1))
      case "repl" | "console" => handleRepl(args.drop(1))
      case "setup-ide" => handleSetupIde(args.drop(1))
      case "completions" => handleCompletions(args.drop(1))
      case "clean" => handleClean(args.drop(1))
      case "sysroot" => Sysroot.handle(args.drop(1))
      case "daemon" => DotcDaemon.handle(args.drop(1))
      case "coverage" => Coverage.handle(args.drop(1))
      case "profile" => Profile.handle(args.drop(1))
      case "upgrade" => plain(Upgrade.handle(args.drop(1)))
      case "init" => plain(Init.handle(args.drop(1)))
      case "deps" => plain(Deps.handle(args.drop(1)))
      case "doctor" => plain(Doctor.handle(args.drop(1)))
      case "fmt" => plain(Fmt.handle(args.drop(1)))
      case "help" if args.length > 2 && HelpCommands.contains(s"${args(1)} ${args(2)}") => printCommandHelp(s"${args(1)} ${args(2)}", System.out)
      case "help" if args.length > 1 && HelpCommands.contains(args(1)) => printCommandHelp(args(1), System.out)
      case "help" => printUsage(System.out)
      case "publish-local" => Publish.handle(args.drop(1), local = true)
      // scala-cli's spelling
      case "publish" if args.length > 1 && args(1) == "local" => Publish.handle(args.drop(2), local = true)
      case "publish" => Publish.handle(args.drop(1), local = false)
      case first if first.startsWith("-") || Files.exists(Paths.get(first)) =>
        handleRunOrCompile("run", args) // implicit `run`, e.g. `scalino Foo.scala`
      case other if Deps.Commands.contains(other) =>
        die(s"unknown command or file '$other' (did you mean `scalino deps $other`?)")
      case other =>
        die(s"unknown command or file '$other'${Suggest.hint(other, completionSubcommands.split(" "))} -- run 'scalino --help'")

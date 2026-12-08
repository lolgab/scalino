// Build progress. The build log (scalino-linkdriver's `[info]` lines, the "Compiling project" lines)
// is not the program's output: it goes to stderr, so `scalino run . | jq` sees only the program.
//
// On a terminal the log is one status line that is rewritten in place and erased when the step is
// done, so a build that works leaves nothing on the screen (bun, cargo's progress bar). Warnings
// and errors stay. Redirected, or with -v, every line is printed as before.

import java.lang.{ProcessBuilder => JProcessBuilder}
import scala.jdk.CollectionConverters.*
import ScalinoCli.*

object Progress:
  /** `-v`: the full log, nothing transient. */
  var verbose = false

  private lazy val terminal: Boolean = Color.isTty(2) && System.getenv("TERM") != "dumb"

  /** Whether progress is the one rewritten status line. */
  def live: Boolean = !verbose && terminal

  private var shown = false

  /** Replaces the status line. `ESC[?7l` turns line wrap off while it is written: a status longer
   *  than the terminal is cut instead of wrapping, which `\r` could not erase. */
  def status(msg: String): Unit =
    if live then
      System.err.print(s"\r\u001b[2K\u001b[?7l${Color.gray(msg)}\u001b[?7h")
      System.err.flush()
      shown = true

  /** Erases the status line. Called before anything else is printed, and before a program starts. */
  def clear(): Unit =
    if shown then
      System.err.print("\r\u001b[2K")
      System.err.flush()
      shown = false

  /** A step's start: the status line on a terminal, else the line scala-cli prints. */
  def begin(statusText: String, logLine: => String): Unit =
    if live then status(statusText) else System.err.println(Color.gray(logLine))

  /** A step's end: a log line when not live, nothing on a terminal. */
  def end(logLine: => String): Unit =
    clear()
    if !live then System.err.println(Color.gray(logLine))

  // scalino-linkdriver reports a phase when it is over; the status shows the one that follows.
  private val nextPhase = List(
    "Linking (" -> "Optimizing",
    "Optimizing (" -> "Generating code",
    "Generating intermediate code (" -> "Compiling to native code",
    "Compiling to native code (" -> "Linking native code"
  )

  // One link of several in a row (cosmo's two architectures, several targets or main classes), and cosmo's last step
  private val BuildingLine = raw"Building (\d+/\d+): (.+)".r
  // `Making the APE of x86_64 + aarch64: <path>`, `Making the universal binary of ...`: what joins the links
  private val JoinLine = raw"(Making the .+ of [^:]+): .*".r

  /** A linker's log, line by line. The status is `label`, then with `phases` the linker's current phase; when the
   *  linker makes several binaries, prefixed with the one it is on: `[2/2] aarch64: Optimizing`. */
  final class Relay(label: String, phases: Boolean = true):
    private var building = ""
    private def show(s: String): Unit = status(building + s)
    if live then status(label)

    def line(l: String): Unit =
      if !live then System.err.println(l)
      else if l.startsWith("[info] ") then
        l.substring("[info] ".length) match
          case BuildingLine(n, what) =>
            building = s"[$n] $what: "
            show(label)
          case JoinLine(what) =>
            building = ""
            status(what)
          case msg =>
            if phases then nextPhase.collectFirst { case (prefix, next) if msg.startsWith(prefix) => next }.foreach(show)
      else
        // warnings, errors, and what clang or the system linker printed
        clear()
        System.err.println(l)

    def done(): Unit = clear()

  /** Runs a build tool whose stdout and stderr are both its log, and returns its exit code. As
   *  `runInherited`, a Ctrl+C that arrived meanwhile ends scalino once the tool is gone. */
  def runTool(cmd: List[String], label: String, extraEnv: Map[String, String] = Map.empty, phases: Boolean = true): Int =
    val pb = new JProcessBuilder(cmd.asJava)
    pb.redirectErrorStream(true)
    pb.redirectInput(JProcessBuilder.Redirect.INHERIT)
    extraEnv.foreach { case (k, v) => pb.environment().put(k, v) }
    val proc = pb.start()
    val relay = new Relay(label, phases)
    // The log is read on a thread of its own: this one waits for the tool with the signal handlers
    // in place from the start, so that a Ctrl+C or a SIGTERM during the link is forwarded and the
    // status line erased, as with `runInherited`.
    val reader = new Thread(() => {
      val out = new java.io.BufferedReader(new java.io.InputStreamReader(proc.getInputStream, java.nio.charset.StandardCharsets.UTF_8))
      try
        var l = out.readLine()
        while l != null do
          relay.line(l)
          l = out.readLine()
      catch case _: java.io.IOException => ()
    }, "scalino-tool-log")
    reader.setDaemon(true)
    reader.start()
    val (code, sig) =
      try Signals.waitThrough(proc)
      finally
        // a process the tool started (clang) may hold the pipe a little longer: don't wait for it forever
        reader.join(5000)
        relay.done()
    if sig != 0 then sys.exit(if code != 0 then code else 128 + (if sig > 0 then sig else 15))
    code

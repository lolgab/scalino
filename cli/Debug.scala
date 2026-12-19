// `scalino debug`: builds the program (or the tests) with debug info, in debug mode and without the
// optimizer, and runs it under LLDB with Scala Native's LLDB script loaded (dist/share/lldb, from
// vendor/scala-native/ScalaNativeLLDBFormatter.py): Scala names in backtraces, values shown by their
// runtime class, the `sn` command. `scalino debug --dap` is the debug adapter editors start: it
// forwards the Debug Adapter Protocol to lldb-dap, and builds the program when the editor asks to
// launch it.

import java.io.{InputStream, OutputStream}
import java.nio.file.{Files, Path, Paths}
import java.nio.charset.StandardCharsets.UTF_8
import java.lang.{ProcessBuilder => JProcessBuilder}
import scala.jdk.CollectionConverters.*
import ScalinoCli.*

object Debug:

  /** The LLDB script, see build/06-package.sh. */
  def formatterPath: Path = Paths.get(dist, "share", "lldb", "ScalaNativeLLDBFormatter.py")

  /** The line `--print-launch` prints the program it built on, after the build's own output. */
  private val LaunchMarker = "scalino-debug-launch: "

  // ---- finding LLDB --------------------------------------------------------------------------------

  private def isMac: Boolean = sys.props.getOrElse("os.name", "").toLowerCase.contains("mac")

  private def executable(p: Path): Option[String] =
    Option.when(Files.isRegularFile(p) && Files.isExecutable(p))(p.toString)

  /** `xcrun -f <name>`: the Command Line Tools' or Xcode's copy, not on the PATH. */
  private def xcrun(name: String): Option[String] =
    if !isMac then None
    else
      try
        val (code, out) = runCaptureStdout(List("xcrun", "-f", name))
        if code == 0 then executable(Paths.get(out.trim)) else None
      catch case _: java.io.IOException => None

  /** Next to the clang builds use: Linux distributions install LLVM's tools together. */
  private def nextToClang(name: String): Option[String] =
    findOnPathOpt("clang").flatMap { clang =>
      try executable(Paths.get(clang).toRealPath().resolveSibling(name + (if isWindows then ".exe" else "")))
      catch case _: java.io.IOException => None
    }

  /** The newest `/usr/lib/llvm-<n>/bin/<name>`: Debian and Ubuntu's versioned LLVM packages. */
  private def versionedLlvm(name: String): Option[String] =
    val root = Paths.get("/usr/lib")
    if isWindows || !Files.isDirectory(root) then None
    else
      val dirs = Option(root.toFile.listFiles()).toList.flatten.map(_.getName).filter(_.matches("llvm-\\d+"))
      dirs.sortBy(-_.stripPrefix("llvm-").toInt).iterator.flatMap(d => executable(root.resolve(d).resolve("bin").resolve(name))).nextOption()

  private def find(envVar: String, names: List[String]): Option[String] =
    Option(System.getenv(envVar)).filter(_.nonEmpty)
      .orElse(names.iterator.flatMap(findOnPathOpt).nextOption())
      .orElse(names.iterator.flatMap(xcrun).nextOption())
      .orElse(names.iterator.flatMap(nextToClang).nextOption())
      .orElse(names.iterator.flatMap(versionedLlvm).nextOption())

  def findLldb(): Option[String] = find("SCALINO_LLDB", List("lldb"))

  /** lldb-dap was called lldb-vscode up to LLVM 17. */
  def findLldbDap(): Option[String] = find("SCALINO_LLDB_DAP", List("lldb-dap", "lldb-vscode"))

  private def missing(what: String): String =
    val how =
      if isMac then "it comes with the Xcode Command Line Tools: xcode-select --install"
      else if isWindows then "install LLVM's (llvm-mingw has it)"
      else "install LLDB, e.g. apt install lldb, dnf install lldb"
    s"$what not found -- $how, or set ${if what == "lldb" then "SCALINO_LLDB" else "SCALINO_LLDB_DAP"} to its path"

  /** LLDB commands that load the script. A dSYM next to the program has a copy too (see
   *  `copySymbols`): LLDB is told not to offer it, this one is already loaded. */
  def initCommands: List[String] =
    if Files.isRegularFile(formatterPath) then
      List("settings set target.load-script-from-symbol-file false", s"command script import \"$formatterPath\"")
    else
      System.err.println(Color.warn(s"scalino: warning: $formatterPath is missing: values and backtraces show as Scala Native compiles them"))
      Nil

  // ---- debug symbols next to a built binary ------------------------------------------------------

  /** LLDB names a dSYM's script after the program, as a Python module (see Scala Native's
   *  LLVM.embedLLDBScript). */
  private def scriptModule(program: String): String =
    val keywords = Set("False", "None", "True", "and", "as", "assert", "async", "await", "break", "class", "continue",
      "def", "del", "elif", "else", "except", "finally", "for", "from", "global", "if", "import", "in", "is", "lambda",
      "nonlocal", "not", "or", "pass", "raise", "return", "try", "while", "with", "yield")
    val sanitized = program.map(c => if c == '.' || c == '-' || c == ' ' then '_' else c)
    if keywords(sanitized) then "_" + sanitized else sanitized

  /** On macOS the debug info of a binary linked with it is not in the binary but in `<binary>.dSYM`,
   *  which the link writes next to the link output. Puts a copy next to `out`, the binary built
   *  from it, renamed after it, and with the LLDB script that LLDB loads from there; removes a
   *  stale one when the build has none. Elsewhere the debug info stays in the binary. */
  def copySymbols(linked: Path, out: Path): Unit =
    val from = linked.resolveSibling(linked.getFileName.toString + ".dSYM")
    val to = out.resolveSibling(out.getFileName.toString + ".dSYM")
    if from.toAbsolutePath.normalize == to.toAbsolutePath.normalize then return
    deleteRecursively(to)
    if Files.isDirectory(from) then
      val linkedName = linked.getFileName.toString
      val outName = out.getFileName.toString
      Files.walk(from).iterator().asScala.foreach { src =>
        val rel = from.relativize(src)
        val parts = rel.iterator().asScala.map(_.toString).toList
        // Contents/Resources/DWARF/<program> and Contents/Resources/Python/<module>.py
        val renamed = parts match
          case List("Contents", "Resources", "DWARF", `linkedName`) => List("Contents", "Resources", "DWARF", outName)
          case List("Contents", "Resources", "Python", _) => Nil
          case other => other
        if renamed.nonEmpty || parts.isEmpty then
          val dst = renamed.foldLeft(to)(_.resolve(_))
          if Files.isDirectory(src) then Files.createDirectories(dst)
          else copyBinary(src, dst)
      }
      if Files.isRegularFile(formatterPath) then
        val python = to.resolve("Contents").resolve("Resources").resolve("Python")
        Files.createDirectories(python)
        Files.copy(formatterPath, python.resolve(scriptModule(outName) + ".py"), java.nio.file.StandardCopyOption.REPLACE_EXISTING)

  // ---- the command ---------------------------------------------------------------------------------

  private case class Flags(
    dap: Boolean = false,
    printLaunch: Boolean = false,
    test: Boolean = false,
    breaks: List[String] = Nil,
    commands: List[String] = Nil,
    batch: Boolean = false,
    rest: List[String] = Nil
  )

  private def parseFlags(args: Array[String]): Flags =
    var f = Flags()
    var i = 0
    // everything after `--` is the program's
    while i < args.length do
      args(i) match
        case "--" =>
          f = f.copy(rest = f.rest ++ args.drop(i)); i = args.length
        case "--dap" => f = f.copy(dap = true)
        case "--print-launch" => f = f.copy(printLaunch = true)
        case "--test" => f = f.copy(test = true)
        case "--batch" => f = f.copy(batch = true)
        case "--break" | "--lldb-command" if i + 1 >= args.length => die(s"${args(i)} expects an argument")
        case "--break" => f = f.copy(breaks = f.breaks :+ args(i + 1)); i += 1
        case "--lldb-command" => f = f.copy(commands = f.commands :+ args(i + 1)); i += 1
        case other => f = f.copy(rest = f.rest :+ other)
      i += 1
    f

  def handle(args: Array[String]): Unit =
    val f = parseFlags(args)
    if f.dap then
      if f.rest.nonEmpty || f.test || f.breaks.nonEmpty then die("debug --dap: the editor's launch configuration says what to build")
      sys.exit(DapProxy.run())
    val rest = f.rest.toArray
    if rest.exists(a => a == "-w" || a == "--watch") then die("debug: -w is not supported")
    if rest.exists(a => a == "--js" || a == "--interpret") then die("debug: only Scala Native programs can be debugged")
    // Debug info always; debug mode and no optimizer unless asked for: an optimized
    // binary has its methods inlined into each other and most local variables gone.
    def configure(o: RunOpts): RunOpts =
      if o.cliNativeTargetTriples.nonEmpty then die("debug: the program has to run here, without --native-target-triple")
      if o.coverage.enabled then die("debug: --coverage is not supported")
      o.copy(
        cliNativeDebugInfo = Some(true),
        cliNativeMode = o.cliNativeMode.orElse(Some("debug")),
        cliNativeOptimize = o.cliNativeOptimize.orElse(Some(false)),
        interpret = false)
    val launch: (List[String], Map[String, String]) => Int =
      if f.printLaunch then printLaunch
      else (cmd, env) => runLldb(cmd, env, f)
    if !f.printLaunch && findLldb().isEmpty then die(missing("lldb"))
    debugOptions = Some(configure)
    programLauncher = Some(launch)
    if f.test then handleTest(rest) else handleRunOrCompile("run", rest)

  /** `--print-launch`: what the editor's debugger is to start, after the build's output. */
  private def printLaunch(cmd: List[String], env: Map[String, String]): Int =
    val program = Paths.get(cmd.head).toAbsolutePath.normalize.toString
    val launch = Map(
      "program" -> program,
      "args" -> cmd.tail,
      "cwd" -> Paths.get("").toAbsolutePath.normalize.toString,
      "env" -> env)
    System.out.println(LaunchMarker + Json.render(launch))
    System.out.flush()
    0

  /** LLDB on the program, with the script loaded and the breakpoints set. */
  private def runLldb(cmd: List[String], env: Map[String, String], f: Flags): Int =
    val lldb = findLldb().getOrElse(fail(missing("lldb")))
    val breaks = f.breaks.map(breakpointCommand)
    // With breakpoints there is nothing to do before running it
    val start = if breaks.nonEmpty then List("run") else Nil
    val commands = initCommands ++ breaks ++ start ++ f.commands
    // Before the program is loaded, or LLDB already offered its dSYM's copy of the script
    val before = List("-O", "settings set target.load-script-from-symbol-file false")
    val lldbCmd = List(lldb) ++ (if f.batch then List("--batch") else Nil) ++ before ++
      commands.flatMap(c => List("-o", c)) ++ List("--", cmd.head) ++ cmd.tail
    if !f.batch then
      val hint = if breaks.isEmpty then "`b File.scala:<line>` or `sn break <Class.method>`, then `run`" else "`c` continues"
      System.err.println(Color.gray(s"Starting LLDB: $hint; `sn help` lists the Scala commands"))
    runInheritedOrSignal(lldbCmd, None, env, exitOnSignal = false)

  /** `File.scala:12` is a line, anything else a Scala method (see `sn break`). */
  def breakpointCommand(spec: String): String =
    val line = """(.+\.scala):(\d+)""".r
    spec match
      case line(file, n) => s"breakpoint set --file \"$file\" --line $n"
      case name => s"sn break $name"

  // ---- the debug adapter ---------------------------------------------------------------------------

  /** Messages in the Debug Adapter Protocol's framing: `Content-Length: n` headers, a blank line,
   *  then n bytes of JSON. */
  private object Dap:
    def read(in: InputStream): Option[String] =
      var length = -1
      var line = readLine(in)
      while line.exists(_.nonEmpty) do
        val l = line.get
        val colon = l.indexOf(':')
        if colon > 0 && l.substring(0, colon).trim.equalsIgnoreCase("Content-Length") then
          length = l.substring(colon + 1).trim.toInt
        line = readLine(in)
      if line.isEmpty || length < 0 then None
      else
        val body = in.readNBytes(length)
        if body.length < length then None else Some(new String(body, UTF_8))

    private def readLine(in: InputStream): Option[String] =
      val sb = new StringBuilder
      var c = in.read()
      if c < 0 then return None
      while c >= 0 && c != '\n' do
        if c != '\r' then sb.append(c.toChar)
        c = in.read()
      Some(sb.toString)

    def write(out: OutputStream, json: String): Unit =
      val body = json.getBytes(UTF_8)
      out.synchronized {
        out.write(s"Content-Length: ${body.length}\r\n\r\n".getBytes(UTF_8))
        out.write(body)
        out.flush()
      }

  /** Between the editor and lldb-dap. Everything goes through unchanged but the `launch` request,
   *  which names what to build instead of a program: the proxy builds it (`scalino debug
   *  --print-launch`, its output shown in the editor's debug console), then sends lldb-dap the
   *  program, with the LLDB script loaded. */
  private object DapProxy:
    private val out: OutputStream = new java.io.FileOutputStream(java.io.FileDescriptor.out)

    private def send(message: Map[String, Any]): Unit = Dap.write(out, Json.render(message + ("seq" -> 0)))

    private def console(text: String): Unit =
      send(Map("type" -> "event", "event" -> "output", "body" -> Map("category" -> "console", "output" -> text)))

    private def fail(request: Map[String, Any], message: String): Unit =
      send(Map(
        "type" -> "response", "request_seq" -> request.getOrElse("seq", 0), "command" -> request.getOrElse("command", ""),
        "success" -> false, "message" -> message,
        "body" -> Map("error" -> Map("id" -> 1, "format" -> message, "showUser" -> true))))

    def run(): Int =
      val adapter = findLldbDap()
      val proc = adapter.map { a =>
        val pb = new JProcessBuilder(List(a).asJava)
        pb.redirectError(JProcessBuilder.Redirect.INHERIT)
        pb.start()
      }
      // lldb-dap -> editor
      proc.foreach { p =>
        val t = new Thread(() => {
          val in = p.getInputStream
          var msg = Dap.read(in)
          while msg.isDefined do
            Dap.write(out, msg.get)
            msg = Dap.read(in)
        })
        t.setDaemon(true)
        t.start()
      }
      val toAdapter = proc.map(_.getOutputStream)
      val in = System.in
      var msg = Dap.read(in)
      while msg.isDefined do
        val raw = msg.get
        val parsed = try Json.parse(raw) catch case _: Exception => null
        parsed match
          case request: Map[String, Any] @unchecked if proc.isEmpty && request.get("type").contains("request") =>
            // Nothing to talk to: every request fails with the reason
            fail(request, missing("lldb-dap"))
          case request: Map[String, Any] @unchecked if request.get("type").contains("request") && request.get("command").contains("launch") =>
            launch(request) match
              case Right(rewritten) => toAdapter.foreach(Dap.write(_, Json.render(rewritten)))
              case Left(error) => fail(request, error)
          case _ => toAdapter.foreach(Dap.write(_, raw))
        msg = Dap.read(in)
      toAdapter.foreach(_.close())
      proc.fold(0)(_.waitFor())

    private def strings(v: Any): List[String] = v match
      case xs: List[?] => xs.map(String.valueOf)
      case null => Nil
      case s: String => List(s)
      case other => List(String.valueOf(other))

    /** Builds what the configuration names; the `launch` request for lldb-dap, or the error. */
    private def launch(request: Map[String, Any]): Either[String, Map[String, Any]] =
      val args = request.get("arguments") match
        case Some(m: Map[String, Any] @unchecked) => m
        case _ => Map.empty[String, Any]
      val cwd = args.get("cwd").map(String.valueOf).map(Paths.get(_)).getOrElse(Paths.get("").toAbsolutePath)
      val scalinoArgs =
        List("debug", "--print-launch") ++
          (if args.get("test").contains(true) then List("--test") else Nil) ++
          strings(args.getOrElse("sources", Nil)) ++
          args.get("mainClass").toList.flatMap(m => List("--main-class", String.valueOf(m))) ++
          args.get("testOnly").toList.flatMap(t => List("--test-only", String.valueOf(t))) ++
          strings(args.getOrElse("scalinoArgs", Nil)) ++
          (strings(args.getOrElse("args", Nil)) match
            case Nil => Nil
            case progArgs => "--" :: progArgs)
      console(("scalino" :: scalinoArgs.drop(2)).mkString(" ") + "\n")
      val pb = new JProcessBuilder((tool("scalino") :: scalinoArgs).asJava)
      pb.directory(cwd.toFile)
      pb.redirectErrorStream(true)
      pb.redirectInput(JProcessBuilder.Redirect.PIPE)
      pb.environment().put("NO_COLOR", "1")
      val child = try pb.start() catch case e: java.io.IOException => return Left(s"could not start scalino: ${e.getMessage}")
      child.getOutputStream.close()
      val reader = new java.io.BufferedReader(new java.io.InputStreamReader(child.getInputStream, UTF_8))
      var launched: Option[Map[String, Any]] = None
      val log = new StringBuilder
      var line = reader.readLine()
      while line != null do
        if line.startsWith(LaunchMarker) then
          launched = Json.parse(line.drop(LaunchMarker.length)) match
            case m: Map[String, Any] @unchecked => Some(m)
            case _ => None
        else
          console(line + "\n")
          log.append(line).append('\n')
        line = reader.readLine()
      val code = child.waitFor()
      launched match
        case Some(built) if code == 0 =>
          // The program's environment: the project's (`//> using runEnv`), then the configuration's
          val env = (built.get("env") match
            case Some(m: Map[String, Any] @unchecked) => m
            case _ => Map.empty) ++ (args.get("env") match
            case Some(m: Map[String, Any] @unchecked) => m
            case _ => Map.empty)
          // The debug info names the sources by their real path: when the editor's differs (a
          // link in the way, like macOS's /var -> /private/var), map one to the other
          val asGiven = cwd.toAbsolutePath.normalize
          val real = try asGiven.toRealPath() catch case _: java.io.IOException => asGiven
          val sourceMap =
            if real == asGiven || args.contains("sourceMap") then Map.empty
            else Map("sourceMap" -> List(List(real.toString, asGiven.toString)))
          val ours = Set("sources", "mainClass", "test", "testOnly", "scalinoArgs", "args", "env", "cwd", "program", "initCommands")
          val passed = args.filterNot((k, _) => ours(k))
          Right(request + ("arguments" -> (passed ++ Map(
            "program" -> built("program"),
            "args" -> built.getOrElse("args", Nil),
            "cwd" -> built.getOrElse("cwd", cwd.toString),
            // "K=V" strings: what every version of lldb-dap (and lldb-vscode) takes
            "env" -> env.toList.map((k, v) => s"$k=$v"),
            "initCommands" -> (initCommands ++ strings(args.getOrElse("initCommands", Nil)))) ++ sourceMap ++
            // Scala names in the call stack, as `bt` shows them (lldb-dap 17 and later)
            (if args.contains("customFrameFormat") || !Files.isRegularFile(formatterPath) then Map.empty
             else Map("customFrameFormat" -> "${script.frame:ScalaNativeLLDBFormatter.frame_function_name}")))))
        case _ =>
          val last = log.toString.linesIterator.filter(_.trim.nonEmpty).toList.takeRight(1).mkString
          Left(if last.nonEmpty then s"The build failed: $last" else s"The build failed (exit code $code)")

/** JSON for the debug adapter's messages: `parseJson`'s values (objects as Map, arrays as List,
 *  numbers as Double) back to text. */
object Json:
  def parse(s: String): Any = parseJson(s)

  def render(v: Any): String =
    val sb = new StringBuilder
    write(sb, v)
    sb.toString

  private def write(sb: StringBuilder, v: Any): Unit = v match
    case null => sb.append("null")
    case s: String => string(sb, s)
    case b: Boolean => sb.append(b)
    case d: Double =>
      if d.isWhole && math.abs(d) < 1e15 then sb.append(d.toLong) else sb.append(d)
    case n: Int => sb.append(n)
    case n: Long => sb.append(n)
    case m: Map[?, ?] =>
      sb.append('{')
      var first = true
      for (k, x) <- m do
        if !first then sb.append(',')
        first = false
        string(sb, String.valueOf(k))
        sb.append(':')
        write(sb, x)
      sb.append('}')
    case xs: Iterable[?] =>
      sb.append('[')
      var first = true
      for x <- xs do
        if !first then sb.append(',')
        first = false
        write(sb, x)
      sb.append(']')
    case other => string(sb, String.valueOf(other))

  private def string(sb: StringBuilder, s: String): Unit =
    sb.append('"')
    for c <- s do
      c match
        case '"' => sb.append("\\\"")
        case '\\' => sb.append("\\\\")
        case '\n' => sb.append("\\n")
        case '\r' => sb.append("\\r")
        case '\t' => sb.append("\\t")
        case c if c < ' ' => sb.append(f"\\u${c.toInt}%04x")
        case c => sb.append(c)
    sb.append('"')

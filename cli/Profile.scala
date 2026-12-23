// Profiling: `scalino run --profile` (and `test --profile`) runs a Scala Native program with the
// runtime's sampling profiler switched on and turns what it records into a flamegraph.
//
// The profiler is in the runtime (nativelib's profiler.c, patch scala-native-0015), started by the
// SCALANATIVE_PROFILE environment variable, so the program is built as usual: no instrumentation,
// no extra tools, no root. CPU samples come from a SIGPROF timer and walk the frame pointers the
// toolchain keeps; `--profile=alloc` samples the GC's allocation slow paths instead, about once every
// 512 KiB a thread allocates. At exit the runtime names the sampled addresses and writes them as
// text, which is read here, demangled, and written as:
//
//   <dir>/<mode>.html               a self-contained flamegraph
//   <dir>/<mode>.speedscope.json    for https://www.speedscope.app
//   <dir>/<mode>.folded             collapsed stacks (flamegraph.pl, inferno)
//
// plus a short table of the hottest functions in the terminal.

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable
import ScalinoCli.{BuildFailed, Color, die, fail, unknownOption}

object Profile:

  // ---- options ----------------------------------------------------------------------------------

  final case class Flags(mode: Option[String] = None, outDir: Option[String] = None, rate: Option[Int] = None):
    def enabled: Boolean = mode.isDefined
    def dir: Path = Paths.get(outDir.getOrElse("profile"))

  val Modes: List[String] = List("cpu", "alloc")

  /** Bytes between allocation samples: Go's default MemProfileRate. */
  val AllocInterval: Long = 512 * 1024

  /** CPU samples per second of a thread's CPU time, by default: Go's. */
  val DefaultRate: Int = 100
  val MaxRate: Int = 10000

  private val ValueFlags = List("--profile-dir", "--profile-rate")

  def isFlag(a: String): Boolean =
    a == "--profile" || a.startsWith("--profile=") || ValueFlags.exists(v => a == v || a.startsWith(v + "="))

  /** Parses the flag at `args(i)`; returns the updated flags and how many extra arguments it used. */
  def parseFlag(args: Array[String], i: Int, f: Flags): (Flags, Int) =
    val a = args(i)
    if a == "--profile" then (f.copy(mode = Some(f.mode.getOrElse("cpu"))), 0)
    else if a.startsWith("--profile=") then
      val m = a.drop("--profile=".length)
      if !Modes.contains(m) then die(s"--profile=$m: expected one of ${Modes.mkString(", ")}")
      (f.copy(mode = Some(m)), 0)
    else
      val flag = ValueFlags.find(v => a == v || a.startsWith(v + "=")).get
      val (value, used) =
        if a.startsWith(flag + "=") then (a.drop(flag.length + 1), 0)
        else if i + 1 < args.length then (args(i + 1), 1)
        else die(s"$a: missing value")
      val withMode = f.copy(mode = Some(f.mode.getOrElse("cpu")))
      if flag == "--profile-dir" then (withMode.copy(outDir = Some(value)), used)
      else
        val hz = value.toIntOption.filter(r => r >= 1 && r <= MaxRate)
          .getOrElse(die(s"--profile-rate $value: expected samples per second, 1 to $MaxRate"))
        (withMode.copy(rate = Some(hz)), used)

  /** Where the runtime writes the raw profile. */
  def rawPath: Path = Paths.get(".scalino-build", "profile", "raw.txt").toAbsolutePath

  /** The environment that switches the runtime's profiler on; the previous raw profile is removed so
   *  a program that dies without writing one is not reported with stale data. */
  def env(flags: Flags): Map[String, String] =
    val raw = rawPath
    Files.createDirectories(raw.getParent)
    Files.deleteIfExists(raw)
    if flags.mode.contains("alloc") && flags.rate.isDefined then
      die("--profile-rate sets the rate of CPU samples; --profile=alloc samples every 512 KiB allocated")
    val alloc = if flags.mode.contains("alloc") then Map("SCALANATIVE_PROFILE_ALLOC" -> AllocInterval.toString) else Map.empty
    val rate = flags.rate.map(r => Map("SCALANATIVE_PROFILE_HZ" -> r.toString)).getOrElse(Map.empty)
    Map("SCALANATIVE_PROFILE" -> raw.toString) ++ alloc ++ rate

  // ---- the runtime's output -----------------------------------------------------------------------

  private def baseName(file: String): String = file.substring(math.max(file.lastIndexOf('/'), file.lastIndexOf('\\')) + 1)

  /** A frame of a sample: a function and, when the executable has debug info, where the function
   *  starts (`file`, `start`) and the line the sample is at (`lineFile`, `line`), which can be in
   *  another file when code was inlined. Empty and 0 when unknown. */
  final case class Frame(name: String, file: String = "", start: Int = 0, lineFile: String = "", line: Int = 0):
    /** What the reports show: `Main$.fib(Int) Main.scala:3` */
    def label: String = if file.isEmpty then name else s"$name ${baseName(file)}:$start"
    def lineLabel: String = if lineFile.isEmpty || line <= 0 then "" else s"${baseName(lineFile)}:$line"

  final case class Stack(thread: Long, weight: Long, frames: Array[Int]) // addresses, innermost first

  final case class Raw(
    mode: String,
    hz: Long,
    interval: Long,
    dropped: Long,
    mainThread: Long,
    executable: String,
    names: Array[String], // demangled, per symbol
    starts: Array[Long], // where each symbol's function starts in the executable's file, or -1
    symbols: Array[Int], // per address
    fileAddresses: Array[Long], // per address: in the executable's file, or -1
    stacks: Array[Stack],
    // per address, innermost first: more than one when the debug info has inlined functions there
    frames: Array[Array[Frame]]
  )

  def parse(text: String): Raw =
    val lines = text.split('\n')
    var i = 0
    def next(): String =
      if i >= lines.length then fail("the profile ended early")
      val l = lines(i); i += 1; l
    def field(name: String): String =
      val l = next()
      if !l.startsWith(name + " ") && l != name then fail(s"unexpected line in the profile: $l")
      l.drop(name.length + 1)
    def hex(s: String): Long = if s == "-" || s.isEmpty then -1L else java.lang.Long.parseUnsignedLong(s, 16)
    if next() != "scalino-profile 2" then fail("not a profile this version of scalino can read")
    val mode = field("mode")
    var hz = 0L
    var interval = 0L
    if mode == "cpu" then hz = field("hz").toLong else interval = field("interval").toLong
    val dropped = field("dropped").toLong
    val mainThread = field("main").toLong
    val executable = field("executable")
    val n = field("symbols").toInt
    val names = new Array[String](n)
    val starts = new Array[Long](n)
    for k <- 0 until n do
      val parts = next().split('\t')
      names(k) = demangle(parts(0))
      starts(k) = if parts.length > 2 then hex(parts(2)) else -1L
    val a = field("addresses").toInt
    val symbols = new Array[Int](a)
    val fileAddresses = new Array[Long](a)
    for k <- 0 until a do
      val parts = next().split('\t')
      symbols(k) = parts(0).toInt
      fileAddresses(k) = if parts.length > 1 then hex(parts(1)) else -1L
    val m = field("stacks").toInt
    val stacks = new Array[Stack](m)
    for k <- 0 until m do
      val parts = next().split('\t')
      val frames = if parts.length < 3 || parts(2).isEmpty then Array.emptyIntArray else parts(2).split(' ').map(_.toInt)
      stacks(k) = Stack(parts(0).toLong, parts(1).toLong, frames)
    val frames = symbols.map(sym => Array(Frame(names(sym))))
    Raw(mode, hz, interval, dropped, mainThread, executable, names, starts, symbols, fileAddresses, stacks, frames)

  // ---- file and line numbers ----------------------------------------------------------------------

  /** What a symbolizer says of an address, innermost first: (function, file, line) */
  private type Located = List[(String, String, Int)]

  private def runTool(cmd: List[String], input: String): Option[String] =
    val in = Files.createTempFile("scalino-symbolize", ".txt")
    try
      Files.write(in, input.getBytes(UTF_8))
      val pb = new java.lang.ProcessBuilder(cmd*)
      pb.redirectInput(in.toFile)
      pb.redirectError(java.lang.ProcessBuilder.Redirect.DISCARD)
      val proc = pb.start()
      val out = new String(proc.getInputStream.readAllBytes(), UTF_8)
      if proc.waitFor() == 0 then Some(out) else None
    catch case _: java.io.IOException => None
    finally Files.deleteIfExists(in)

  /** Splits a symbolizer's output into one group of lines per address. */
  private def groups(out: String, startsGroup: String => Boolean): List[List[String]] =
    val all = mutable.ListBuffer.empty[List[String]]
    var cur = mutable.ListBuffer.empty[String]
    def flush(): Unit = if cur.nonEmpty then { all += cur.toList; cur = mutable.ListBuffer.empty }
    for l <- out.split('\n') do
      if l.isEmpty then flush()
      else
        if startsGroup(l) then flush()
        cur += l
    flush()
    all.toList

  private def knownFile(f: String): Boolean = f.nonEmpty && !f.startsWith("??")

  private val WithColumn = """^(.*):(\d+):\d+$""".r
  private val WithLine = """^(.*):(\d+)$""".r

  /** `/src/Main.scala:3:7` or `/src/Main.scala:3` -> (file, line) */
  private def fileLine(s: String): (String, Int) =
    s.replaceAll(" \\(discriminator \\d+\\)$", "") match
      case WithColumn(f, l) => (f, l.toInt)
      case WithLine(f, l) => (f, l.toInt)
      case t => (t, 0)

  private def llvmSymbolizer(tool: String, exe: String, addrs: Seq[Long]): Option[Seq[Located]] =
    runTool(List(tool, s"--obj=$exe", "--functions=linkage", "--no-demangle", "--inlines"),
      addrs.map(a => f"0x$a%x").mkString("", "\n", "\n")).map { out =>
      groups(out, _ => false).map(_.grouped(2).collect { case List(fn, loc) =>
        val (file, line) = fileLine(loc)
        (fn, file, line)
      }.toList)
    }.filter(_.length == addrs.length)

  private val AtosLine = """^(.*) \(in [^)]*\)(?: \+ \d+)? \((.*):(\d+)\)$""".r

  private def atos(exe: String, addrs: Seq[Long]): Option[Seq[Located]] =
    val in = Files.createTempFile("scalino-atos", ".txt")
    try
      Files.write(in, addrs.map(a => f"0x$a%x").mkString("", "\n", "\n").getBytes(UTF_8))
      runTool(List("atos", "-o", exe, "-i", "-f", in.toString), "").map { out =>
        groups(out, _ => false).map(_.collect { case AtosLine(fn, file, line) => (fn, file, line.toInt) })
      }.filter(_.length == addrs.length)
    finally Files.deleteIfExists(in)

  private def addr2line(exe: String, addrs: Seq[Long]): Option[Seq[Located]] =
    runTool(List("addr2line", "-a", "-f", "-i", "-e", exe), addrs.map(a => f"0x$a%x").mkString("", "\n", "\n")).map { out =>
      groups(out, _.matches("0x[0-9a-fA-F]+")).map(_.drop(1).grouped(2).collect { case List(fn, loc) =>
        val (file, line) = fileLine(loc)
        (fn, file, line)
      }.toList)
    }.filter(_.length == addrs.length)

  /** llvm-symbolizer on the PATH or next to clang. */
  private def findLlvmSymbolizer: Option[String] =
    ScalinoCli.findOnPathOpt("llvm-symbolizer").orElse {
      ScalinoCli.findOnPathOpt("clang").flatMap { clang =>
        val dir = Paths.get(clang).toRealPath().getParent
        Some(dir.resolve("llvm-symbolizer")).filter(Files.isExecutable).map(_.toString)
      }
    }

  /** Looks up file and line numbers in the executable's debug info: with llvm-symbolizer, with atos
   *  on macOS (it also reads the debug info a link leaves in the object files, where there is no
   *  dSYM), or with addr2line. Without debug info, or without any of them, the frames keep the
   *  names the runtime gave them. */
  def withLines(raw: Raw): Raw =
    val exe = raw.executable
    if exe.isEmpty || !Files.isRegularFile(Paths.get(exe)) then return raw
    val wanted = (raw.fileAddresses.iterator ++ raw.starts.iterator).filter(_ >= 0).toArray.distinct.sorted
    if wanted.isEmpty then return raw
    val mac = sys.props.getOrElse("os.name", "").toLowerCase.contains("mac")
    val llvm = findLlvmSymbolizer
    def resolved(r: Seq[Located]): Boolean = r.exists(_.exists((_, f, _) => knownFile(f)))
    val tries: List[() => Option[Seq[Located]]] =
      llvm.map(t => () => llvmSymbolizer(t, exe, wanted.toSeq)).toList ++
        (if mac then List(() => atos(exe, wanted.toSeq)) else List(() => addr2line(exe, wanted.toSeq)))
    val results = tries.iterator.map(t => t()).collectFirst { case Some(r) if resolved(r) => r }
    results match
      case None => raw
      case Some(r) =>
        val byAddress = wanted.zip(r).toMap
        def outer(a: Long): Option[(String, String, Int)] = byAddress.get(a).flatMap(_.lastOption).filter((_, f, _) => knownFile(f))
        // Where each function starts: its symbol's start address, looked up like the samples
        val startOf = mutable.HashMap.empty[String, (String, Int)]
        for k <- raw.names.indices if raw.starts(k) >= 0 do
          outer(raw.starts(k)).filter(_._3 > 0).foreach((_, f, l) => startOf.getOrElseUpdate(raw.names(k), (f, l)))
        val frames = raw.symbols.indices.map { k =>
          val sym = raw.symbols(k)
          val located = if raw.fileAddresses(k) >= 0 then byAddress.getOrElse(raw.fileAddresses(k), Nil) else Nil
          if !located.exists(l => knownFile(l._2)) then
            raw.frames(k).map(f => startOf.get(f.name).fold(f)((file, start) => f.copy(file = file, start = start)))
          else
            val n = located.length
            located.zipWithIndex.map { case ((fn, file, line), i) =>
              // the outermost is the function the address is in, named as the runtime named it
              val name =
                if i == n - 1 || fn.isEmpty || fn.startsWith("??") then raw.names(sym) else demangle(fn)
              val (defFile, start) = startOf.getOrElse(name, ("", 0))
              if !knownFile(file) then Frame(name, defFile, start)
              else Frame(name, defFile, start, file, line)
            }.toArray
        }.toArray
        raw.copy(frames = frames)

  // ---- names --------------------------------------------------------------------------------------

  private val Operators = List(
    "$plus" -> "+", "$minus" -> "-", "$times" -> "*", "$div" -> "/", "$percent" -> "%", "$eq" -> "=",
    "$less" -> "<", "$greater" -> ">", "$bang" -> "!", "$amp" -> "&", "$bar" -> "|", "$up" -> "^",
    "$tilde" -> "~", "$colon" -> ":", "$hash" -> "#", "$qmark" -> "?", "$at" -> "@", "$bslash" -> "\\"
  )

  private def decodeOperators(name: String): String =
    if !name.contains('$') then name
    else
      val sb = new StringBuilder
      var k = 0
      while k < name.length do
        Operators.find((code, _) => name.startsWith(code, k)) match
          case Some((code, op)) => sb.append(op); k += code.length
          case None => sb.append(name.charAt(k)); k += 1
      sb.toString

  private def shortClass(name: String): String = name.substring(name.lastIndexOf('.') + 1)

  /** `_SM5Main$D3fibiiEO` -> `Main$.fib(Int)`, following Scala Native's mangling grammar
   *  (docs/contrib/mangling.md). Names that are not Scala Native's are returned as they are. */
  def demangle(symbol: String): String =
    // atos leaves out the leading underscore
    val s =
      if symbol.startsWith("__S") then symbol.drop(1)
      else if symbol.startsWith("SM") then "_" + symbol
      else symbol
    if !s.startsWith("_S") then return symbol
    var pos = 2
    def peek: Char = if pos < s.length then s.charAt(pos) else '\u0000'
    def read(): Char = { val c = peek; pos += 1; c }
    def number(): Int =
      val start = pos
      while peek.isDigit do pos += 1
      if start == pos then throw new IllegalArgumentException("number") else s.substring(start, pos).toInt
    def name(): String =
      val n = number()
      if peek == '-' then pos += 1
      if pos + n > s.length then throw new IllegalArgumentException("name")
      val r = s.substring(pos, pos + n)
      pos += n
      r
    def types(): List[String] =
      val out = mutable.ListBuffer.empty[String]
      while peek != 'E' && peek != '\u0000' do out += tpe()
      read() // E
      out.toList
    def tpe(): String = read() match
      case 'v' => "..."
      case 'z' => "Boolean"
      case 'c' => "Char"
      case 'f' => "Float"
      case 'd' => "Double"
      case 'u' => "Unit"
      case 'l' => "Null"
      case 'n' => "Nothing"
      case 'b' => "Byte"
      case 's' => "Short"
      case 'i' => "Int"
      case 'j' => "Long"
      case 'R' =>
        if peek == '_' then { pos += 1; "Ptr" }
        else s"CFuncPtr(${types().mkString(", ")})"
      case 'S' => s"Struct(${types().mkString(", ")})"
      case 'A' =>
        val elem = tpe()
        if peek.isDigit then { val n = number(); read(); s"CArray[$elem, $n]" }
        else { read(); s"Array[$elem]" }
      case 'L' => tpe()
      case 'X' => shortClass(name())
      case c if c.isDigit => pos -= 1; shortClass(name())
      case c => throw new IllegalArgumentException(s"type $c")
    def method(owner: String, n: String, params: List[String]): String =
      val ps = if params.isEmpty then "" else params.mkString("(", ", ", ")")
      s"$owner.${decodeOperators(n)}$ps"
    def sig(owner: String): String = read() match
      case 'F' => s"$owner.${name()}"
      case 'R' => method(owner, "<init>", types().dropRight(1))
      case 'D' =>
        val n = name()
        // a symbol table entry stops after the name: `D<len><name>E`
        val ts = types()
        method(owner, n, ts.dropRight(1))
      case 'P' => val n = name(); method(owner, n, types().dropRight(1))
      case 'C' => name()
      case 'G' => s"$owner.${name()}"
      case 'K' => sig(owner)
      case 'I' => s"$owner.<clinit>"
      case c => throw new IllegalArgumentException(s"signature $c")
    try
      read() match
        case 'M' => val owner = name(); sig(owner)
        case 'T' => name()
        case _ => symbol
    catch case _: IllegalArgumentException | _: NumberFormatException => symbol

  // ---- cleaning the stacks ------------------------------------------------------------------------

  /** Frames below the program's own code: process and thread start, the C `main`. */
  private val StartFrames = Set(
    "start", "_start", "main", "__libc_start_main", "__libc_start_call_main", "thread_start", "_pthread_start",
    "start_thread", "clone", "clone3", "__clone", "__pthread_start"
  )

  /** The innermost frames of an allocation sample that are the GC's own slow path, or the runtime's. */
  private def isAllocator(n: String): Boolean =
    n.startsWith("scalanative_GC_alloc") || n.startsWith("Allocator_") || n.startsWith("LargeAllocator_") ||
      n.startsWith("Heap_") || n.startsWith("scalanative_profiler") ||
      // the runtime's helpers that `new` and array creation call, e.g. IntArray$.alloc
      n.startsWith("scala.scalanative.runtime.")

  /** Root-first frames of a sample, without the start-up frames (and in allocation profiles,
   *  without the allocator's). */
  def rootFirst(raw: Raw, stack: Stack): Array[Frame] =
    var frames = stack.frames.flatMap(raw.frames)
    if raw.mode == "alloc" then
      val keep = frames.indexWhere(f => !isAllocator(f.name))
      frames = if keep < 0 then frames else frames.drop(keep)
    val rooted = frames.reverse
    // and the unnamed ones of the C library that starts threads
    val start = rooted.indexWhere(f => !StartFrames.contains(f.name) && !f.name.startsWith("0x"))
    if start < 0 then rooted else rooted.drop(start)

  // ---- reports ------------------------------------------------------------------------------------

  def threadName(raw: Raw, t: Long): String = if t == raw.mainThread then "main thread" else s"thread $t"

  def formatValue(mode: String, v: Double): String =
    if mode == "alloc" then
      if v >= (1L << 30) then f"${v / (1L << 30)}%.2f GiB"
      else if v >= (1L << 20) then f"${v / (1L << 20)}%.1f MiB"
      else if v >= 1024 then f"${v / 1024}%.1f KiB"
      else f"$v%.0f B"
    else
      if v >= 1e9 then f"${v / 1e9}%.2f s" else f"${v / 1e6}%.1f ms"

  /** A tree of stacks, root first: one root per thread. */
  final class Node(val name: String):
    var total: Long = 0
    var self: Long = 0
    val children: mutable.LinkedHashMap[String, Node] = mutable.LinkedHashMap.empty
    def child(n: String): Node = children.getOrElseUpdate(n, new Node(n))

  def tree(raw: Raw): Node =
    val root = new Node("all")
    for s <- raw.stacks do
      var node = root.child(threadName(raw, s.thread))
      root.total += s.weight
      node.total += s.weight
      for f <- rootFirst(raw, s) do
        node = node.child(f.label)
        node.total += s.weight
      node.self += s.weight
    root

  /** Reads the raw profile the program left and writes the reports. Returns false when there is none. */
  def report(flags: Flags, quiet: Boolean, from: Path = rawPath): Boolean =
    if !Files.exists(from) then
      System.err.println(Color.warn("scalino: the program wrote no profile (killed by a signal, or it called _exit?)"))
      return false
    val raw = withLines(parse(new String(Files.readAllBytes(from), UTF_8)))
    val mode = raw.mode
    val dir = flags.dir
    Files.createDirectories(dir)
    val root = tree(raw)
    val html = dir.resolve(s"$mode.html")
    val speedscope = dir.resolve(s"$mode.speedscope.json")
    val folded = dir.resolve(s"$mode.folded")
    Files.write(html, htmlReport(raw, root).getBytes(UTF_8))
    Files.write(speedscope, speedscopeReport(raw).getBytes(UTF_8))
    Files.write(folded, foldedReport(raw).getBytes(UTF_8))
    if !quiet then printSummary(raw, root)
    val shown = if dir.isAbsolute || dir.startsWith("..") then dir.toString else "./" + dir
    println(s"Flamegraph: $shown/$mode.html")
    if !quiet then println(Color.gray(s"Also $shown/$mode.speedscope.json (speedscope.app) and $shown/$mode.folded", System.out))
    if !quiet && !raw.frames.exists(_.exists(_.file.nonEmpty)) then
      println(Color.gray("For file and line numbers, build with --native-debug-info", System.out))
    if !quiet && mode == "cpu" && raw.stacks.length < 100 && raw.hz < Profile.MaxRate then
      println(Color.gray(s"Few samples: --profile-rate ${math.min(raw.hz * 10, Profile.MaxRate)} takes more", System.out))
    true

  /** `scalino profile [file]`: the reports again, from the last `--profile` run or from the file a
   *  program wrote with SCALANATIVE_PROFILE set (a packaged binary, say). */
  def handle(args: Array[String]): Unit =
    var flags = Flags(mode = Some("cpu"))
    var file: Option[Path] = None
    var quiet = false
    var i = 0
    while i < args.length do
      args(i) match
        case a if a == "--profile-dir" || a.startsWith("--profile-dir=") =>
          val (f, used) = parseFlag(args, i, flags); flags = f; i += used
        case "-q" | "--quiet" => quiet = true
        case a if a.startsWith("-") => unknownOption(a)
        case a if file.isEmpty => file = Some(Paths.get(a))
        case a => die(s"profile: one file at a time, not $a too")
      i += 1
    val from = file.getOrElse(rawPath)
    if !Files.exists(from) then
      die(if file.isDefined then s"profile: no such file: $from" else "profile: no profile yet, run `scalino run --profile` first")
    val ok =
      try report(flags, quiet, from)
      catch case BuildFailed(msg) => ScalinoCli.exitBuildFailure(msg)
    sys.exit(if ok then 0 else 1)

  def printSummary(raw: Raw, root: Node): Unit =
    val total = root.total.toDouble
    val samples = raw.stacks.length
    val threads = raw.stacks.map(_.thread).distinct.length
    val threadWord = if threads == 1 then "thread" else "threads"
    if raw.mode == "cpu" then
      println(s"CPU profile: ${formatValue("cpu", total)} on $threads $threadWord, $samples samples")
    else
      println(s"Allocation profile: ${formatValue("alloc", total)} allocated on $threads $threadWord, " +
        s"sampled every ${formatValue("alloc", raw.interval.toDouble)} ($samples samples)")
    if raw.dropped > 0 then println(Color.warn(s"  ${raw.dropped} samples did not fit in the buffer and are missing", System.out))
    if samples == 0 then return
    val self = mutable.HashMap.empty[String, Long].withDefaultValue(0L)
    val incl = mutable.HashMap.empty[String, Long].withDefaultValue(0L)
    // the hottest lines: where the innermost frames are
    val lines = mutable.HashMap.empty[(String, String), Long].withDefaultValue(0L)
    for s <- raw.stacks do
      val frames = rootFirst(raw, s)
      if frames.nonEmpty then
        self(frames.last.label) += s.weight
        if frames.last.lineLabel.nonEmpty then lines((frames.last.lineLabel, frames.last.name)) += s.weight
      for f <- frames.map(_.label).distinct do incl(f) += s.weight
    val top = self.toList.sortBy(-_._2).take(10)
    println(f"${"self"}%8s ${"total"}%7s  function")
    for (name, v) <- top do
      println(f"${100.0 * v / total}%7.1f%% ${100.0 * incl(name) / total}%6.1f%%  $name")
    if lines.nonEmpty then
      val hot = lines.toList.sortBy(-_._2).take(5)
      val width = hot.map(_._1._1.length).max
      println(f"${"self"}%8s  line")
      for ((line, fn), v) <- hot do
        println(f"${100.0 * v / total}%7.1f%%  ${line.padTo(width, ' ')}  $fn")

  private def esc(s: String): String =
    val sb = new StringBuilder("\"")
    s.foreach {
      case '"' => sb.append("\\\"")
      case '\\' => sb.append("\\\\")
      case '\n' => sb.append("\\n")
      case '<' => sb.append("\\u003c") // the HTML report embeds the JSON in a <script>
      case c if c < ' ' => sb.append(f"\\u${c.toInt}%04x")
      case c => sb.append(c)
    }
    sb.append('"').toString

  def foldedReport(raw: Raw): String =
    val counts = mutable.LinkedHashMap.empty[String, Long]
    for s <- raw.stacks do
      val line = (threadName(raw, s.thread) +: rootFirst(raw, s).map(_.label)).map(_.replace(';', ',')).mkString(";")
      // microseconds or bytes: flamegraph.pl counts integers
      counts(line) = counts.getOrElse(line, 0L) + (if raw.mode == "cpu" then s.weight / 1000 else s.weight)
    counts.iterator.map((k, v) => s"$k $v").mkString("", "\n", "\n")

  def speedscopeReport(raw: Raw): String =
    val frameIndex = mutable.LinkedHashMap.empty[String, Int]
    val frameOf = mutable.HashMap.empty[String, Frame]
    def idx(f: Frame): Int = frameIndex.getOrElseUpdate(f.label, { frameOf(f.label) = f; frameIndex.size })
    val byThread = raw.stacks.groupBy(_.thread).toList.sortBy((_, ss) => -ss.map(_.weight).sum)
    val unit = if raw.mode == "cpu" then "nanoseconds" else "bytes"
    val profiles = byThread.map { (t, ss) =>
      val samples = ss.map(s => rootFirst(raw, s).map(idx).mkString("[", ",", "]")).mkString("[", ",", "]")
      val weights = ss.map(_.weight).mkString("[", ",", "]")
      val end = ss.map(_.weight).sum
      s"""{"type":"sampled","name":${esc(threadName(raw, t))},"unit":"$unit","startValue":0,"endValue":$end,"samples":$samples,"weights":$weights}"""
    }
    val frames = frameIndex.keys.map { l =>
      val f = frameOf(l)
      val where = if f.file.isEmpty then "" else s""","file":${esc(f.file)}""" + (if f.start > 0 then s""","line":${f.start}""" else "")
      s"""{"name":${esc(f.name)}$where}"""
    }.mkString("[", ",", "]")
    s"""{"$$schema":"https://www.speedscope.app/file-format-schema.json","exporter":"scalino","name":"${raw.mode} profile","activeProfileIndex":0,"shared":{"frames":$frames},"profiles":${profiles.mkString("[", ",", "]")}}"""

  /** The tree as nested arrays `[name index, total, self, [children]]`, with the names apart. */
  def treeJson(root: Node): (String, String) =
    val names = mutable.LinkedHashMap.empty[String, Int]
    def idx(n: String): Int = names.getOrElseUpdate(n, names.size)
    val sb = new StringBuilder
    def go(n: Node): Unit =
      sb.append('[').append(idx(n.name)).append(',').append(n.total).append(',').append(n.self).append(",[")
      var first = true
      for c <- n.children.values.toList.sortBy(-_.total) do
        if !first then sb.append(',')
        first = false
        go(c)
      sb.append("]]")
    go(root)
    (names.keys.map(esc).mkString("[", ",", "]"), sb.toString)

  def htmlReport(raw: Raw, root: Node): String =
    val (names, tree) = treeJson(root)
    val title = if raw.mode == "cpu" then "CPU profile" else "Allocation profile"
    HtmlTemplate
      .replace("@TITLE@", title)
      .replace("@MODE@", raw.mode)
      .replace("@NAMES@", names)
      .replace("@TREE@", tree)

  private val HtmlTemplate: String =
    """<!DOCTYPE html>
<html><head><meta charset="utf-8"><title>@TITLE@</title>
<style>
body{margin:0;font:12px -apple-system,BlinkMacSystemFont,"Segoe UI",sans-serif;background:#fff;color:#222}
header{display:flex;gap:12px;align-items:center;padding:8px 12px;border-bottom:1px solid #ddd}
header h1{font-size:14px;margin:0;font-weight:600}
#search{width:240px;padding:3px 6px}
#info{color:#555;white-space:nowrap;overflow:hidden;text-overflow:ellipsis;flex:1}
#reset{display:none}
canvas{display:block}
#tip{position:fixed;pointer-events:none;background:#222;color:#fff;padding:4px 6px;border-radius:3px;display:none;max-width:70vw;word-break:break-all}
</style></head><body>
<header><h1>@TITLE@</h1><input id="search" placeholder="Search (regex)"><button id="reset">Reset zoom</button><span id="info"></span></header>
<canvas id="c"></canvas><div id="tip"></div>
<script>
const mode="@MODE@", names=@NAMES@, tree=@TREE@;
const H=18, canvas=document.getElementById("c"), ctx=canvas.getContext("2d");
const tip=document.getElementById("tip"), info=document.getElementById("info"), reset=document.getElementById("reset");
function fmt(v){if(mode=="alloc"){if(v>=1<<30)return(v/(1<<30)).toFixed(2)+" GiB";if(v>=1<<20)return(v/(1<<20)).toFixed(1)+" MiB";if(v>=1024)return(v/1024).toFixed(1)+" KiB";return v+" B"}
 return v>=1e9?(v/1e9).toFixed(2)+" s":(v/1e6).toFixed(1)+" ms"}
function wrap(t,p){const n={name:names[t[0]],total:t[1],self:t[2],parent:p,children:[]};n.children=t[3].map(c=>wrap(c,n));return n}
const root=wrap(tree,null);
function depth(n){let d=0;for(const c of n.children)d=Math.max(d,depth(c));return d+1}
const rows=depth(root);
let focus=root, query=null, rects=[];
function hue(name){if(/^(thread |main thread|all$)/.test(name))return"hsl(0,0%,80%)";
 let h=0;for(let i=0;i<name.length;i++)h=(h*31+name.charCodeAt(i))|0;const v=Math.abs(h);
 if(/^(java\.|javax\.|scala\.scalanative\.|scala\.)/.test(name))return`hsl(${40+v%20},55%,${72+v%10}%)`;
 if(!/[.$]/.test(name))return`hsl(${200+v%20},35%,${75+v%10}%)`;
 return`hsl(${10+v%30},80%,${62+v%12}%)`}
function draw(){
 const W=document.documentElement.clientWidth;const dpr=window.devicePixelRatio||1;
 canvas.width=W*dpr;canvas.height=rows*H*dpr;canvas.style.width=W+"px";canvas.style.height=rows*H+"px";
 ctx.setTransform(dpr,0,0,dpr,0,0);ctx.clearRect(0,0,W,rows*H);ctx.font="11px Menlo,Consolas,monospace";ctx.textBaseline="middle";
 rects=[];let matched=0;
 const anc=[];for(let n=focus;n;n=n.parent)anc.unshift(n);
 anc.forEach((n,d)=>box(n,0,W,d,true));
 (function walk(n,x,w,d){if(w<0.5)return;let cx=x;for(const c of n.children){const cw=w*c.total/n.total;box(c,cx,cw,d+1,false);walk(c,cx,cw,d+1);cx+=cw}})(focus,0,W,anc.length-1);
 function box(n,x,w,d,dim){const m=query&&query.test(n.name);
  ctx.fillStyle=m?"#e040fb":hue(n.name);ctx.globalAlpha=dim&&n!==focus?0.6:1;ctx.fillRect(x,d*H,Math.max(w-1,0.5),H-1);ctx.globalAlpha=1;
  if(w>30){ctx.fillStyle="#000";let t=n.name;const max=Math.floor((w-6)/6.7);if(t.length>max)t=t.slice(0,Math.max(max-1,0))+"…";ctx.fillText(t,x+3,d*H+H/2)}
  rects.push({n,x,y:d*H,w})}
 if(query){matched=0;(function cnt(n){if(query.test(n.name)){matched+=n.total;return}n.children.forEach(cnt)})(root);
  info.textContent=`Matched ${fmt(matched)} of ${fmt(root.total)} (${(100*matched/root.total).toFixed(1)}%)`}
 else info.textContent=`${fmt(root.total)} in total. Click a frame to zoom in.`;
 reset.style.display=focus===root?"none":"inline"}
function at(e){const r=canvas.getBoundingClientRect(),x=e.clientX-r.left,y=e.clientY-r.top;
 for(let i=rects.length-1;i>=0;i--){const b=rects[i];if(x>=b.x&&x<b.x+b.w&&y>=b.y&&y<b.y+H)return b.n}return null}
canvas.addEventListener("mousemove",e=>{const n=at(e);if(!n){tip.style.display="none";return}
 tip.textContent=`${n.name} — ${fmt(n.total)} (${(100*n.total/root.total).toFixed(1)}%), self ${fmt(n.self)}`;
 tip.style.display="block";tip.style.left=Math.min(e.clientX+12,innerWidth-tip.offsetWidth-8)+"px";tip.style.top=(e.clientY+14)+"px"});
canvas.addEventListener("mouseleave",()=>tip.style.display="none");
canvas.addEventListener("click",e=>{const n=at(e);if(n){focus=n;draw()}});
reset.addEventListener("click",()=>{focus=root;draw()});
document.getElementById("search").addEventListener("input",e=>{try{query=e.target.value?new RegExp(e.target.value):null}catch(_){query=null}draw()});
addEventListener("keydown",e=>{if(e.key=="Escape"){focus=root;draw()}});
addEventListener("resize",draw);draw();
</script></body></html>
"""

import java.io.{InputStream, OutputStream}
import java.nio.charset.StandardCharsets
import scala.collection.mutable

// `--sanitize address|thread|undefined`: builds the program with one of clang's sanitizers
// (Scala Native's NativeConfig.sanitizer, patches/scala-native-0016). The generated code is
// instrumented for address and thread; undefined only checks C code (clang adds its checks
// while compiling C, there is none to add to the bitcode Scala Native hands it).
//
// The program's stderr goes through `pump` while it runs, so the sanitizer's stack traces
// show `Main$.fill(Ptr, Int)` instead of `_SM5Main$D4fillL28scala.scalanative.unsafe.PtriuEO`.
object Sanitize:
  val Names = List("address", "thread", "undefined")

  /** `none`: no sanitizer, for a command that builds with one by default (`fuzz`), or over a directive. */
  val None_ = "none"

  /** The sanitizer a build gets from `--sanitize` or the directive, `none` being none. */
  def chosen(v: Option[String]): Option[String] = v.filter(_ != None_)

  def isFlag(a: String): Boolean = a == "--sanitize" || a.startsWith("--sanitize=")

  /** The sanitizer named at `args(i)`, and how many extra arguments it used. */
  def parseFlag(args: Array[String], i: Int): (String, Int) =
    val (v, used) =
      if args(i).startsWith("--sanitize=") then (args(i).drop("--sanitize=".length), 0)
      else if i + 1 < args.length then (args(i + 1), 1)
      else ScalinoCli.die("--sanitize needs a value: address, thread, undefined or none")
    if !Names.contains(v) && v != None_ then ScalinoCli.die(s"--sanitize $v: expected address, thread, undefined or none")
    (v, used)

  /** The value of a `//> using nativeSanitize` directive. */
  def checkDirective(v: String): String =
    if Names.contains(v) || v == None_ then v
    else ScalinoCli.fail(s"//> using nativeSanitize $v: expected address, thread, undefined or none")

  def runtimeName(sanitizer: String): String = sanitizer match
    case "address" => "asan"
    case "thread" => "tsan"
    case _ => "ubsan"

  /** Where the runtimes come from when the link can't find one. */
  def runtimeHint: String =
    if ScalinoCli.isWindows then "which this clang may not have"
    else if Option(System.getProperty("os.name")).exists(_.toLowerCase.contains("mac")) then
      "which Apple's and Homebrew's clang have: is --native-clang a clang without them?"
    else "which distributions package apart from clang (Debian/Ubuntu: apt install libclang-rt-<version>-dev)"

  /** Copies `in` to `out` line by line, Scala Native symbols demangled, until `in` ends. */
  def pump(in: InputStream, out: OutputStream): Unit =
    val line = new java.io.ByteArrayOutputStream()
    // `scalino fuzz`: after the driver has printed the exception a target threw, libFuzzer reports the
    // abort that follows as a deadly signal, with the stack trace of the abort and a note to use a
    // sanitizer. That block says nothing about the bug: drop it, through its SUMMARY line, and keep
    // what comes after (the input). Whatever else turns up in it goes too, as llvm-symbolizer's
    // complaints about linux-vdso.so.1 on Linux.
    var thrown = false
    var inAbortReport = false
    def endsAbortReport(t: String): Boolean =
      t.startsWith("MS: ") || t.startsWith("artifact_prefix=") || t.startsWith("fuzz: ")
    def flushLine(): Unit =
      val bytes = line.toByteArray
      line.reset()
      val text = new String(bytes, StandardCharsets.UTF_8)
      val bare = text.stripLineEnd
      if bare.startsWith("scalino fuzz: the target threw ") then thrown = true
      else if thrown && bare.matches("==\\d+== ERROR: libFuzzer: deadly signal") then inAbortReport = true
      val drop = inAbortReport && !endsAbortReport(bare)
      if inAbortReport && (bare == "SUMMARY: libFuzzer: deadly signal" || !drop) then { inAbortReport = false; thrown = false }
      // libFuzzer on macOS, in a `scalino fuzz` build without a sanitizer: it looks the sanitizer's hooks
      // up by name and says so for each one it doesn't find, on every run
      if !drop && !text.startsWith("WARNING: Failed to find function \"__sanitizer_") then
        val replaced = if text.contains("_S") then demangleAll(text) else text
        out.write(replaced.getBytes(StandardCharsets.UTF_8))
        out.flush()
    val buf = new Array[Byte](8192)
    var n = in.read(buf)
    while n != -1 do
      var k = 0
      while k < n do
        line.write(buf(k).toInt)
        if buf(k) == '\n' then flushLine()
        k += 1
      // a prompt or a partial line: don't hold it back until its newline
      if in.available() == 0 && line.size() > 0 then flushLine()
      n = in.read(buf)
    if line.size() > 0 then flushLine()

  /** Starts a daemon thread pumping `in` to `out`. */
  def startPump(in: InputStream, out: OutputStream): Thread =
    val t = new Thread(() => try pump(in, out) catch case _: java.io.IOException => (), "scalino-sanitizer-stderr")
    t.setDaemon(true)
    t.start()
    t

  private val SymbolRe = """_{1,2}S[MT][0-9A-Za-z_$.\-]+""".r

  /** Every Scala Native symbol in `text` demangled. Symbolizers print a symbol with an extra leading
   *  underscore on macOS, and with `+0x1c` or ` (in binary)` after it; the rest of the line is kept. */
  def demangleAll(text: String): String =
    SymbolRe.replaceAllIn(text, m => java.util.regex.Matcher.quoteReplacement(Demangle(m.matched)))

// Scala Native's name mangling (docs/contrib/mangling.md) read back. The same grammar as
// cli/Profile.scala's demangler on the profile-command branch: merge the two when both land.
object Demangle:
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

  /** `_SM5Main$D3fibiiEO` -> `Main$.fib(Int)`. Names that are not Scala Native's come back as they are. */
  def apply(symbol: String): String =
    val s = if symbol.startsWith("__S") then symbol.drop(1) else symbol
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

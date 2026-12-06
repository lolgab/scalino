// Questions asked on the terminal. `select` is a list moved through with the arrow keys; where the
// terminal cannot be put in raw mode (Windows, no `stty`) it is a numbered list answered by a line.

import ScalinoCli.*

object Prompt:
  /** Whether a question can be asked at all: stdin and stdout are a terminal. */
  def interactive: Boolean = Color.isTty(0) && Color.isTty(1) && System.getenv("TERM") != "dumb"

  private def stty(args: String*): Boolean =
    findOnPathOpt("stty").exists { bin =>
      try
        val pb = new java.lang.ProcessBuilder((bin +: args)*)
        pb.redirectInput(java.lang.ProcessBuilder.Redirect.INHERIT)
        pb.redirectOutput(java.lang.ProcessBuilder.Redirect.DISCARD)
        pb.redirectError(java.lang.ProcessBuilder.Redirect.DISCARD)
        pb.start().waitFor() == 0
      catch case _: java.io.IOException => false
    }

  /** The terminal's settings as `stty -g` prints them, to put them back as they were. */
  private def saved(): Option[String] =
    findOnPathOpt("stty").flatMap { bin =>
      try
        val pb = new java.lang.ProcessBuilder(bin, "-g")
        pb.redirectInput(java.lang.ProcessBuilder.Redirect.INHERIT)
        pb.redirectError(java.lang.ProcessBuilder.Redirect.DISCARD)
        val p = pb.start()
        val text = readAll(p.getInputStream).trim
        Option.when(p.waitFor() == 0 && text.nonEmpty)(text)
      catch case _: java.io.IOException => None
    }

  /** Asks `question` and returns the index of the chosen option (`name`, `description`). */
  def select(question: String, options: List[(String, String)], default: Int = 0): Int =
    val out = System.out
    val width = options.map(_._1.length).max
    def line(i: Int, current: Int): String =
      val (name, description) = options(i)
      val text = s"${name.padTo(width, ' ')}  ${Color.gray(description, out)}"
      if i == current then s"${Color.cyan(">", out)} ${Color.bold(name.padTo(width, ' '), out)}  ${Color.gray(description, out)}" else s"  $text"

    // No echo, a key at a time, and Ctrl+C as a key: a signal would leave the terminal like this.
    // A read gives up after a tenth of a second (`min 0 time 1`), so that a SIGTERM or a SIGINT sent
    // from elsewhere is noticed and the terminal put back before scalino ends.
    val before = if isWindows then None else saved()
    if isWindows || !stty("-echo", "-icanon", "-isig", "min", "0", "time", "1") then
      out.println(question)
      for i <- options.indices do out.println(s"  ${i + 1}) ${options(i)._1.padTo(width, ' ')}  ${options(i)._2}")
      out.print(s"[${default + 1}]: ")
      out.flush()
      val answer = Option(scala.io.StdIn.readLine()).map(_.trim).getOrElse("")
      if answer.isEmpty then default
      else answer.toIntOption.filter(n => n >= 1 && n <= options.length).map(_ - 1)
        .orElse(Some(options.indexWhere(_._1 == answer)).filter(_ >= 0))
        .getOrElse(die(s"'$answer' is not one of: ${options.map(_._1).mkString(", ")}"))
    else
      var current = default
      var chosen = -1
      var interrupted = false
      var signal = 0
      def draw(first: Boolean): Unit =
        if !first then out.print(s"\u001b[${options.length}A")
        for i <- options.indices do out.print(s"\r\u001b[2K${line(i, current)}\n")
        out.flush()
      // the next byte of an escape sequence, which the terminal sends at once
      def next(): Int =
        var tries = 0
        var b = System.in.read()
        while b == -1 && tries < 3 do
          tries += 1
          b = System.in.read()
        b
      try Signals.recording {
        out.println(s"$question ${Color.gray("(arrows, then enter)", out)}")
        draw(first = true)
        while chosen < 0 && !interrupted do
          System.in.read() match
            case -1 => // no key in the last tenth of a second
              if Signals.pending != 0 then
                signal = Signals.pending
                interrupted = true
              else if !Color.isTty(0) then interrupted = true // the terminal went away
            case 3 | 4 => interrupted = true // Ctrl+C, Ctrl+D
            case '\r' | '\n' => chosen = current
            case 'k' => current = (current + options.length - 1) % options.length; draw(false)
            case 'j' | '\t' => current = (current + 1) % options.length; draw(false)
            case 27 => // ESC [ A (up), ESC [ B (down)
              if next() == '[' then
                next() match
                  case 'A' => current = (current + options.length - 1) % options.length; draw(false)
                  case 'B' => current = (current + 1) % options.length; draw(false)
                  case _ =>
            case d if d >= '1' && d < '1' + options.length => chosen = d - '1'
            case _ =>
      }
      finally
        if !before.exists(state => stty(state)) then stty("echo", "icanon", "isig", "min", "1", "time", "0")
      if interrupted then
        out.println()
        sys.exit(if signal > 0 then 128 + signal else 130)
      // the list makes way for the answer
      out.print(s"\u001b[${options.length + 1}A\r\u001b[J")
      out.println(s"$question ${Color.cyan(options(chosen)._1, out)}")
      chosen

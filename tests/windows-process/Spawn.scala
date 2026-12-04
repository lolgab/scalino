// Starts processes from several threads at once, the way the linkdriver runs clang (scala.sys.process with a
// ProcessLogger), each writing more than a pipe buffer to stdout and stderr. A watchdog ends the program with a
// report when no process has finished for STALL_SECONDS: the hang seen on windows-arm64 CI, where a native link
// sat for an hour with the linkdriver and a clang still alive. Failures to start a process print the message,
// which ends with the Windows error code.
//
// Usage: scalino run tests/windows-process/Spawn.scala -- [threads] [iterations per thread]
import java.util.concurrent.atomic.{AtomicInteger, AtomicLong}
import java.util.concurrent.ConcurrentHashMap
import scala.sys.process.*

@main def spawn(args: String*): Unit =
  val threads = args.headOption.map(_.toInt).getOrElse(8)
  val iterations = args.lift(1).map(_.toInt).getOrElse(200)
  val stallSeconds = sys.env.get("STALL_SECONDS").map(_.toInt).getOrElse(60)
  val windows = System.getProperty("os.name").toLowerCase.contains("windows")
  // MERGED=0: scala.sys.process with separate streams instead of the linkdriver's merged ProcessBuilder
  val merged = !sys.env.get("MERGED").contains("0")
  // about 30 KB on each stream: more than a Windows pipe buffer (4 KB), so a reader that stops reading blocks the child
  val lines = 1500
  val command =
    if windows then Seq("cmd", "/c", s"for /L %i in (1,1,$lines) do @(echo out line %i & echo err line %i 1>&2)")
    else Seq("sh", "-c", s"i=0; while [ $$i -lt $lines ]; do echo out line $$i; echo err line $$i >&2; i=$$((i+1)); done")

  val done = AtomicInteger(0)
  val failures = AtomicInteger(0)
  val lastProgress = AtomicLong(System.nanoTime())
  val running = ConcurrentHashMap[String, Long]() // "thread/iteration" -> start time

  val watchdog = Thread(() =>
    while true do
      Thread.sleep(5000)
      val idle = (System.nanoTime() - lastProgress.get) / 1_000_000_000L
      if idle >= stallSeconds then
        System.err.println(s"STALLED: nothing finished for ${idle}s; ${done.get} done, ${failures.get} failed")
        running.forEach((k, t) => System.err.println(s"  still running: $k for ${(System.nanoTime() - t) / 1_000_000_000L}s"))
        System.err.flush()
        scala.scalanative.libc.stdlib.exit(3) // no Runtime.halt in Scala Native; exit doesn't wait for the stuck threads
  )
  watchdog.setDaemon(true)
  watchdog.start()

  val workers = (0 until threads).map { t =>
    Thread(() =>
      for i <- 0 until iterations do
        val key = s"$t/$i"
        running.put(key, System.nanoTime())
        var out = 0
        var err = 0
        try
          if merged then
            // as the linkdriver runs clang (tools' LLVM.runProcess): stderr merged into stdout, read on this thread
            val proc = java.lang.ProcessBuilder(command*).redirectErrorStream(true).start()
            val reader = java.io.BufferedReader(java.io.InputStreamReader(proc.getInputStream))
            while reader.readLine() != null do out += 1
            val exit = proc.waitFor()
            if exit != 0 || out != 2 * lines then
              failures.incrementAndGet()
              System.err.println(s"[$key] exit $exit, $out merged lines (expected ${2 * lines})")
          else
            val exit = Process(command).!(ProcessLogger(_ => out += 1, _ => err += 1))
            if exit != 0 || out != lines || err != lines then
              failures.incrementAndGet()
              System.err.println(s"[$key] exit $exit, $out stdout lines, $err stderr lines (expected $lines each)")
        catch
          case e: Throwable =>
            failures.incrementAndGet()
            System.err.println(s"[$key] ${e.getClass.getName}: ${e.getMessage}")
        running.remove(key)
        done.incrementAndGet()
        lastProgress.set(System.nanoTime())
    )
  }
  val start = System.nanoTime()
  workers.foreach(_.start())
  workers.foreach(_.join())
  val secs = (System.nanoTime() - start) / 1_000_000_000.0
  println(f"${done.get} processes in $secs%.1fs from $threads threads, ${failures.get} failed")
  if failures.get > 0 then sys.exit(1)

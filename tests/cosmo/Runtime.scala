// The runtime services a GUI port tripped over on x86_64 macOS (found under Rosetta 2, see patches/scala-native-0032):
// a collection with the parallel GC's worker threads, a user thread, a child process (Scala Native reaps it from a
// watcher thread under Cosmopolitan), and System.nanoTime, which stood still there.
@main def runtime(): Unit =
  // allocations big enough to collect; the first collection starts the GC's worker threads
  for mb <- Seq(1, 4, 8, 16, 32) do
    val arr = new Array[Byte](mb * 1024 * 1024)
    assert(arr.length == mb * 1024 * 1024)
  System.gc()

  val counter = new java.util.concurrent.atomic.AtomicInteger
  val threads = Seq.fill(8)(new Thread(() => for _ <- 0 until 10000 do counter.incrementAndGet()))
  threads.foreach(_.start())
  threads.foreach(_.join())
  assert(counter.get == 80000, s"threads counted ${counter.get}")

  // sort on Windows: no cat there
  val windows = System.getProperty("os.name").startsWith("Windows")
  val p = new ProcessBuilder((if windows then Seq("cmd.exe", "/c", "sort") else Seq("/bin/cat"))*).start()
  p.getOutputStream.write("hello process\n".getBytes("UTF-8"))
  p.getOutputStream.close()
  val out = new String(p.getInputStream.readAllBytes(), "UTF-8").trim
  assert(p.waitFor() == 0 && out == "hello process", s"child printed '$out', exit ${p.exitValue}")

  // both clocks measure the same sleep: Cosmopolitan's monotonic clock on x86_64 macOS assumed a 3 GHz TSC
  val n0 = System.nanoTime()
  val m0 = System.currentTimeMillis()
  Thread.sleep(200)
  val nanos = (System.nanoTime() - n0) / 1000000.0
  val millis = System.currentTimeMillis() - m0
  assert(millis >= 190 && nanos >= 190 && math.abs(nanos - millis) < 50 + millis / 5,
    s"Thread.sleep(200) took $nanos ms by nanoTime, $millis ms by currentTimeMillis")
  println("runtime ok")

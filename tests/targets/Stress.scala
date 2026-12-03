// Exercises what a new target's runtime most often gets wrong: exceptions and stack traces, deep recursion,
// several threads allocating under the GC (the parallel marker, safepoints), boxing of longs and doubles, file IO.
import java.util.concurrent.{Executors, TimeUnit}
import java.util.concurrent.atomic.AtomicLong
import scala.collection.mutable

@main def stress(): Unit =
  println(s"os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")} 32bit=${scala.scalanative.meta.LinktimeInfo.is32BitPlatform}")
  try throw new IllegalStateException("boom")
  // Scala Native has no stack traces on NetBSD (its libc and signal trampoline lack CFI, see posix/unwind.c)
  catch case e: IllegalStateException => assert(e.getStackTrace.nonEmpty || System.getProperty("os.name") == "NetBSD", "no stack trace")
  def deep(n: Int): Int = if n == 0 then 0 else 1 + deep(n - 1)
  assert(deep(20000) == 20000)
  val total = new AtomicLong
  val pool = Executors.newFixedThreadPool(4)
  for t <- 0 until 4 do pool.submit((() => {
    var acc = 0L
    for i <- 0 until 200 do
      val m = mutable.HashMap.empty[Int, String]
      for j <- 0 until 2000 do m(j) = (j * t).toString
      acc += m.valuesIterator.map(_.length).sum
    total.addAndGet(acc)
  }): Runnable)
  pool.shutdown()
  assert(pool.awaitTermination(10, TimeUnit.MINUTES), "the pool did not finish")
  assert(total.get == 4792600L, s"threads computed ${total.get}")
  val sum = (1 to 300000).map(i => i.toLong * i).sum
  assert(sum == 9000045000050000L && BigInt(2).pow(100).toString == "1267650600228229401496703205376" && "%.3f".format(math.Pi) == "3.142")
  val f = java.nio.file.Files.createTempFile("stress", ".txt")
  java.nio.file.Files.writeString(f, "hello file")
  assert(java.nio.file.Files.readString(f) == "hello file")
  java.nio.file.Files.delete(f)
  println("stress ok")

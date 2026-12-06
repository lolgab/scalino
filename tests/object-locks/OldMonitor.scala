// A lock inflated on an object that is already old, then minor collections, then the lock again.
// With the regular lock word the monitor is only referenced from the object's header: a minor
// collection that scans the object's fields alone frees it.
object OldMonitor:
  @volatile var sink: AnyRef = null

  /** Enough short-lived garbage for several collections. */
  def churn(): Unit =
    var i = 0
    while i < 3000000 do
      sink = new Array[Byte](128)
      i += 1

  def main(args: Array[String]): Unit =
    val locks = Array.fill(256)(new Object)
    churn() // `locks` and its objects are old now
    // a timed wait inflates the lock: each object gets a monitor, a young one
    locks.foreach(l => l.synchronized(l.wait(1)))
    churn() // minor collections
    var entered = 0
    locks.foreach { l =>
      l.synchronized { l.notifyAll(); entered += 1 }
    }
    val waiter = new Thread(() => locks(0).synchronized(locks(0).wait(50)))
    waiter.start()
    waiter.join()
    println(if entered == locks.length then "ALL OK" else s"entered $entered")

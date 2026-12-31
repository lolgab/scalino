//> using platform native
//> using nativeTarget library-dynamic

import scala.scalanative.unsafe.*

// Loaded by host.c, which calls these from its own threads. tests/shared-library/two exports the same names.
object One:
  // Lives across every call and every collection: checked by sl_check
  private val kept = new java.util.concurrent.ConcurrentLinkedQueue[String]()

  /** k + i for k < n, summed through a list of n boxed integers. */
  @exported("sl_work")
  def work(i: CInt, n: CInt): CLongLong =
    val xs = List.tabulate(n)(k => (k + i).toLong)
    if i % 1000 == 0 then kept.add(s"one-$i")
    xs.sum

  @exported("sl_collect")
  def collect(): CInt =
    System.gc()
    0

  /** Whether every string kept so far is still intact. */
  @exported("sl_check")
  def check(): CInt =
    val it = kept.iterator()
    var ok = true
    while it.hasNext do ok &&= it.next().matches("one-[0-9]+")
    if ok then kept.size else -1

  @exported("sl_name")
  def name(): CString = c"one"

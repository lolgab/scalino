//> using platform native
//> using nativeTarget library-dynamic

import scala.scalanative.unsafe.*

// The same exports as tests/shared-library/one, computed another way, so that a host that got one library's
// function from the other sees wrong sums.
object Two:
  private val kept = scala.collection.mutable.ArrayBuffer.empty[Vector[Int]]

  /** 2k + i for k < n, summed through a vector and its string form. */
  @exported("sl_work")
  def work(i: CInt, n: CInt): CLongLong =
    val v = Vector.tabulate(n)(k => 2 * k + i)
    if i % 1000 == 0 then kept.synchronized(kept += v)
    v.map(_.toString).map(_.toLong).sum

  @exported("sl_collect")
  def collect(): CInt =
    System.gc()
    0

  @exported("sl_check")
  def check(): CInt = kept.synchronized {
    if kept.forall(v => v.indices.forall(k => v(k) - v(0) == 2 * k)) then kept.size else -1
  }

  @exported("sl_name")
  def name(): CString = c"two"

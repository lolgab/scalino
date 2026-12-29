// A shared library for the Windows targets (tests the C runtime compile with the clang scalino picks).
// The main method only gives the link an entry point: library targets need one for now.
import scala.scalanative.unsafe.*

object WindowsLib:
  @exported("scalino_add")
  def add(a: CInt, b: CInt): CInt = a + b

  def main(args: Array[String]): Unit = ()

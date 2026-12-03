/** Positions that resolve only through desugared trees (patches/scala3-0069, 0073): a case class
 *  without a companion object, the cases of enums with one, and a call inside the right-hand
 *  side of a tuple-destructuring val. */
final case class Tag(name: String)

enum Color(val hex: String):
  case Red extends Color("#f00")
  case Blue extends Color("#00f")

object Color:
  def parse(hex: String): Option[Color] = values.find(_.hex == hex)

enum Size:
  case Small, Medium, Large

object Size:
  def default: Size = Medium

def tags(): (Tag, Tag) =
  val (first, second) = (Tag("a"), Tag("b"))
  (first, second)

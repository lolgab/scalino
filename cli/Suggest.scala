// "did you mean": the closest known name to a mistyped command or option.

object Suggest:
  /** Edits (insert, delete, replace, swap of two neighbours) that turn `a` into `b`. */
  def distance(a: String, b: String): Int =
    val d = Array.ofDim[Int](a.length + 1, b.length + 1)
    for i <- 0 to a.length do d(i)(0) = i
    for j <- 0 to b.length do d(0)(j) = j
    for i <- 1 to a.length; j <- 1 to b.length do
      val cost = if a(i - 1) == b(j - 1) then 0 else 1
      d(i)(j) = math.min(math.min(d(i - 1)(j) + 1, d(i)(j - 1) + 1), d(i - 1)(j - 1) + cost)
      if i > 1 && j > 1 && a(i - 1) == b(j - 2) && a(i - 2) == b(j - 1) then
        d(i)(j) = math.min(d(i)(j), d(i - 2)(j - 2) + 1)
    d(a.length)(b.length)

  /** The candidate closest to `input`, when close enough to be a typo of it: one edit for every three
   *  letters. Names of one or two letters (`-x`) are a typo of nothing. */
  def closest(input: String, candidates: Iterable[String]): Option[String] =
    val letters = input.dropWhile(_ == '-').length
    if letters < 3 then None
    else
      val max = math.max(1, letters / 3)
      candidates.iterator.map(c => (distance(input, c), c)).filter(_._1 <= max).minByOption(_._1).map(_._2)

  /** ` (did you mean X?)`, or nothing. */
  def hint(input: String, candidates: Iterable[String]): String =
    closest(input, candidates).fold("")(c => s" (did you mean $c?)")

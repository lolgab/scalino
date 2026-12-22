#!/usr/bin/env bash
# Boxed Boolean/Byte/Short/Char/Int/Float are tagged immediates (nir.Type.Smi: tag in bit 63,
# discriminant in bits 58-62), not heap objects. Object#getClass and the monitor check read that
# tag in the runtime (nativelib's Object.scala and runtime/package.scala); both tested bit 0, an
# earlier layout, so getClass on a boxed Char dereferenced the word and crashed with SIGSEGV (seen
# as scalino-dotc crashing on neotype's `comptime('b'.toUpper)`). A boxed Ptr is tagged too
# (nir.Type.PtrTag, low 3 bits): getClass read the pointee as a header, synchronized wrote lock bits
# into the pointee, and Class#isInstance dereferenced any tagged word (SIGSEGV on
# `classOf[Integer].isInstance(42)`, also reached through ClassTag patterns). A boxed Long is tagged
# when it fits the 58-bit payload and a real object otherwise (Longs.scala: both sides of the boundary,
# identity, `new Long`, hashing, type tests, monitors; release-fast also folds `eq` on constant boxes).
# Debug and release-fast.
#
# Usage: tests/smi-boxes/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
export SCALINO_AUDIT=0  # no osv.dev check after `package`/`deps lock`
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0
fail() { echo "FAIL: $*" >&2; exit 1; }
cd "$WORK"
# each program in its own directory: scalino compiles the sources next to (and under) the file
mkdir boxes longs

cat > boxes/Boxes.scala <<'SCALA'
@main def main() =
  // through `Any`, so each one is boxed: the tagged-immediate path, not a primitive
  val boxes: List[Any] = List(true, 1.toByte, 2.toShort, 'b', 42, 1.5f, -7, 'Z'.toUpper)
  println(boxes.map(_.getClass.getName).mkString(" "))
  val lock: AnyRef = Char.box('x')
  val monitor =
    try { lock.synchronized(()); "no error" }
    catch case e: RuntimeException => e.getMessage.takeWhile(_ != '(').trim
  println(monitor)
  val ptr: Any = scala.scalanative.libc.stdlib.malloc(16)
  println(ptr.getClass.getName)
  val ptrMonitor =
    try { ptr.asInstanceOf[AnyRef].synchronized(()); "no error" }
    catch case e: RuntimeException => e.getMessage.takeWhile(_ != '(').trim
  println(ptrMonitor)
  def isA[T: scala.reflect.ClassTag](x: Any) = x match { case _: T => true; case _ => false }
  val i: Any = 42
  println(List(
    classOf[Integer].isInstance(i), classOf[Number].isInstance(i), classOf[Comparable[?]].isInstance(i),
    isA[Integer](i), classOf[String].isInstance(i), classOf[Integer].isInstance(null),
    classOf[scala.scalanative.unsafe.Ptr[?]].isInstance(ptr), classOf[String].isInstance(ptr),
    classOf[String].isInstance("s")
  ).mkString(" "))
SCALA
expected=$'java.lang.Boolean java.lang.Byte java.lang.Short java.lang.Character java.lang.Integer java.lang.Float java.lang.Integer java.lang.Character\nMonitor operations\nscala.scalanative.unsafe.Ptr\nMonitor operations\ntrue true true true false false true false true'

cat > longs/Longs.scala <<'SCALA'
@main def main() =
  val maxTagged = (1L << 57) - 1
  val minTagged = -(1L << 57)
  // through `Any`, so each one is boxed
  val values = List(0L, 1L, -1L, 42L, -42L, maxTagged, minTagged, maxTagged + 1, minTagged - 1,
    Long.MaxValue, Long.MinValue, 1L << 40, -(1L << 50), Int.MaxValue.toLong + 1)
  val boxed: List[Any] = values.map(v => v: Any)
  println(boxed.map(_.getClass.getName).distinct.mkString(" "))
  // unbox round trip, plus methods on the box (static dispatch on a tagged `this`)
  println(boxed.zip(values).forall { case (b, v) => b.asInstanceOf[Long] == v })
  println(boxed.map(b => b.asInstanceOf[java.lang.Long].longValue).sum == values.sum)
  println(boxed.map(_.toString).mkString(","))
  println(boxed.map(_.hashCode).mkString(","))
  println(boxed.map(b => b.asInstanceOf[java.lang.Long].compareTo(java.lang.Long.valueOf(0L))).mkString(","))
  // identity: small values are the same immediate, big ones are separate objects
  def box(v: Long): AnyRef = (v: Any).asInstanceOf[AnyRef]
  @noinline def opaque(v: Long): Long = v
  println(List(
    box(opaque(42L)) eq box(opaque(42L)),
    box(opaque(maxTagged)) eq box(opaque(maxTagged)),
    box(opaque(Long.MaxValue)) eq box(opaque(Long.MaxValue)),
    box(42L) eq box(42L), // constant payloads: folded by the optimizer in release
    box(Long.MaxValue) eq box(Long.MaxValue),
    { val b = box(Long.MaxValue); b eq b },
    java.lang.Long.valueOf(opaque(7L)) eq box(opaque(7L)),
    java.lang.Long.valueOf(opaque(Long.MinValue)) eq java.lang.Long.valueOf(opaque(Long.MinValue))
  ).mkString(" "))
  // the word itself: bit 63 set = tagged immediate (nir.Type.Smi)
  def word(x: AnyRef) = scala.scalanative.runtime.Intrinsics.castRawPtrToLong(scala.scalanative.runtime.Intrinsics.castObjectToRawPtr(x))
  println(List(maxTagged, minTagged, maxTagged + 1, minTagged - 1, -1L).map(v => word(box(opaque(v))) < 0).mkString(" "))
  // `new Long` is a real object: equal, not eq, to the tagged one
  @annotation.nowarn val real: AnyRef = new java.lang.Long(opaque(5L))
  println(List(real == box(5L), real eq box(5L), real.asInstanceOf[Long] + 1, real.getClass.getName, real.hashCode == box(5L).hashCode).mkString(" "))
  // collections keyed by boxed longs, mixing real and tagged boxes
  val m = scala.collection.mutable.HashMap.empty[Any, Int]
  boxed.zipWithIndex.foreach((b, i) => m(b) = i)
  m(real) = 99
  println(List(m.size, m(5L), m(Long.MaxValue), m(minTagged - 1)).mkString(" "))
  val jm = new java.util.HashMap[java.lang.Long, String]()
  values.foreach(v => jm.put(v, v.toString))
  println(values.forall(v => jm.get(v) == v.toString))
  // type tests
  def isA[T: scala.reflect.ClassTag](x: Any) = x match { case _: T => true; case _ => false }
  val small: Any = 3L
  val big: Any = Long.MaxValue
  println(List(
    classOf[java.lang.Long].isInstance(small), classOf[Number].isInstance(small), classOf[Comparable[?]].isInstance(small),
    isA[java.lang.Long](small), isA[java.lang.Long](big), classOf[Integer].isInstance(small), isA[Integer](small),
    small.isInstanceOf[Int], small.isInstanceOf[Long], small == 3, small == 3L, small.equals(3L), small.equals(3)
  ).mkString(" "))
  println((small match { case l: Long => s"long $l"; case i: Int => s"int $i"; case _ => "?" }) + " " + (big match { case l: Long => s"long $l"; case _ => "?" }))
  // monitors: a tagged Long has no lock word, a big one does
  def lock(x: AnyRef) =
    try { x.synchronized(()); "no error" }
    catch case e: RuntimeException => e.getMessage.takeWhile(_ != '(').trim
  println(lock(box(opaque(1L))) + " / " + lock(box(opaque(Long.MaxValue))))
  // inside a tagged reference box (Some keeps a real allocation for a Smi value)
  val opts: List[Option[Long]] = values.map(Some(_))
  println(opts.flatten == values)
  // arrays of boxes, generic code
  val arr: Array[Any] = values.toArray[Any]
  println(arr.map(_.asInstanceOf[Long]).sameElements(values))
  println(values.map(v => (v: Any) match { case x: Long => x / 2 }).sum == values.map(_ / 2).sum)
SCALA
cat > longs.expected <<'EXPECTED'
java.lang.Long
true
true
0,1,-1,42,-42,144115188075855871,-144115188075855872,144115188075855872,-144115188075855873,9223372036854775807,-9223372036854775808,1099511627776,-1125899906842624,2147483648
0,1,0,42,41,-33554432,-33554432,33554432,33554432,-2147483648,-2147483648,256,-262144,-2147483648
0,1,-1,1,-1,1,-1,1,-1,1,-1,1,-1,1
true true false true false true true false
true true false false true
true false 6 java.lang.Long true
15 99 9 8
true
true true true true true false false false true true true true false
long 3 long 9223372036854775807
Monitor operations / no error
true
true
true
EXPECTED

for mode in debug release-fast; do
  echo "== $mode"
  (cd boxes && "$SCALINO" package Boxes.scala -o ../boxes-bin -q --native-mode "$mode") || fail "$mode: package"
  out="$(./boxes-bin)" || fail "$mode: run"
  [[ "$out" == "$expected" ]] || fail "$mode: unexpected output: $out"
  (cd longs && "$SCALINO" package Longs.scala -o ../longs-bin -q --native-mode "$mode") || fail "$mode: package Longs"
  ./longs-bin > longs.out || fail "$mode: run Longs"
  diff longs.expected longs.out || fail "$mode: unexpected Longs output"
done
echo "OK"

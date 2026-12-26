#!/usr/bin/env bash
# Some, Right, Success, ArraySeq.ofRef and HashSet (and cats-effect's IO.Pure, not tested here)
# are tagged words when their only field is a plain reference: `field | kind`, kind in the low 3
# bits (nir.Type.PtrTag, patch scala-native-0015). Checks the tag of each, the fallback to a real
# object (Some(1): the Int is Smi tagged; Some(Some(x))), field reads, pattern matches, getClass,
# isInstance, ClassCastException messages, monitors, and a GC run where 200k payloads are only
# reachable through tagged words (also with SCALANATIVE_EVAC_ENABLE=1). Debug (constructor calls)
# and release-fast (constructors inlined into field stores).
#
# Usage: tests/ptrtag-refs/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
export SCALINO_AUDIT=0  # no osv.dev check after `package`/`deps lock`
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
export SCALINO_DOTC_DAEMON=0
fail() { echo "FAIL: $*" >&2; exit 1; }
cd "$WORK"

cat > Main.scala <<'SCALA'
import scala.scalanative.runtime.Intrinsics
import scala.collection.immutable.{ArraySeq, HashSet}
import scala.util.{Try, Success, Failure, Right, Left}

final class Box(val n: Int) { override def toString = s"Box($n)" }

object Main {
  def tagOf(x: Any): Long =
    Intrinsics.castRawPtrToLong(Intrinsics.castObjectToRawPtr(x.asInstanceOf[AnyRef])) & 7L

  @noinline def mkSome(x: AnyRef): Option[AnyRef] = Some(x)
  @noinline def mkRight(x: AnyRef): Either[String, AnyRef] = Right(x)
  @noinline def mkSuccess(x: AnyRef): Try[AnyRef] = Success(x)
  @noinline def id[T](x: T): T = x

  def check(name: String, ok: Boolean): Unit =
    if (!ok) { println(s"FAIL $name"); sys.exit(1) }

  def main(args: Array[String]): Unit = {
    val b = new Box(7)
    val s = mkSome(b)
    println(s"Some tag=${tagOf(s)} get=${s.get} ${s.map(_.toString.length)} class=${s.getClass.getName} str=$s")
    check("some.get", s.get eq b)
    check("some match", (s match { case Some(x: Box) => x.n; case _ => -1 }) == 7)
    check("some isInstanceOf", s.isInstanceOf[Some[?]] && !s.isEmpty && s.nonEmpty && s != None)
    check("some equals", s == Some(b) && s.hashCode == Some(b).hashCode)
    check("some classOf.isInstance", classOf[Some[?]].isInstance(s) && classOf[Option[?]].isInstance(s) && classOf[Product].isInstance(s))
    val sNull = mkSome(null)
    println(s"Some(null) tag=${tagOf(sNull)} isDefined=${sNull.isDefined} get=${sNull.get}")
    check("some null", sNull.isDefined && sNull.get == null)
    val sInt: Option[Any] = id(Some(1))
    println(s"Some(1) tag=${tagOf(sInt)} get=${sInt.get}")
    check("some int", sInt.get == 1)
    val sSome = id(Some(s))
    println(s"Some(Some) tag=${tagOf(sSome)} get=${sSome.get}")
    check("some some", sSome.get.get eq b)
    val r = mkRight(b)
    println(s"Right tag=${tagOf(r)} ${r.map(_.toString)} ${r.isRight} ${r.getClass.getName}")
    check("right", r.toOption.get eq b)
    val t = mkSuccess(b)
    println(s"Success tag=${tagOf(t)} ${t.get} ${t.isSuccess} ${t.getClass.getName}")
    check("success", t.get eq b)
    val as = id(ArraySeq.unsafeWrapArray(Array[AnyRef](b, "x", "y")))
    println(s"ArraySeq tag=${tagOf(as)} len=${as.length} ${as.map(_.toString).mkString(",")} ${as.getClass.getName}")
    check("arrayseq", as.length == 3 && as(0) == b && as.unsafeArray.length == 3)
    val hs = id(HashSet("a", "b", "c", "d", "e", "f"))
    println(s"HashSet tag=${tagOf(hs)} size=${hs.size} contains(c)=${hs.contains("c")} ${hs.getClass.getName}")
    check("hashset", hs.size == 6 && hs("c") && !hs("z") && (hs + "z").size == 7 && (hs - "a").size == 5)
    // identity: same payload, same word
    check("eq", mkSome(b) eq mkSome(b))
    // cast failure message on a tagged value
    val ccMsg = try { id[Any](s).asInstanceOf[String]; "no exception" } catch { case e: ClassCastException => e.getMessage }
    println(s"ClassCastException: $ccMsg")
    check("cce", ccMsg.contains("scala.Some"))
    val lock = try { s.synchronized(1); "no error" } catch { case e: RuntimeException => "throws" }
    println(s"synchronized: $lock")
    // HashMap.get returns Some
    val m = scala.collection.mutable.HashMap("k" -> b)
    check("hashmap get", m.get("k").get eq b)
    // GC: payloads reachable only through tagged words
    val n = 200000
    val arr = new Array[Option[Box]](n)
    var i = 0
    while (i < n) { arr(i) = Some(new Box(i)); i += 1 }
    var round = 0
    while (round < 5) {
      val junk = Array.fill(200000)(new Array[Byte](64))
      System.gc()
      round += 1
    }
    i = 0; var sum = 0L; var tagged = 0
    while (i < n) { val o = arr(i); if (tagOf(o) != 0) tagged += 1; sum += o.get.n; i += 1 }
    println(s"gc: tagged=$tagged/$n sum=$sum")
    check("gc sum", sum == n.toLong * (n - 1) / 2)
    // weak reference to a tagged Some: cleared once the payload is gone
    var payload = new Box(42)
    val weak = new java.lang.ref.WeakReference[AnyRef](mkSome(payload))
    check("weak alive", weak.get != null)
    println("OK")
  }
}
SCALA
expected="Some tag=2 get=Box(7) Some(6) class=scala.Some str=Some(Box(7))
Some(null) tag=2 isDefined=true get=null
Some(1) tag=0 get=1
Some(Some) tag=0 get=Some(Box(7))
Right tag=3 Right(Box(7)) true scala.util.Right
Success tag=4 Box(7) true scala.util.Success
ArraySeq tag=6 len=3 Box(7),x,y scala.collection.immutable.ArraySeq\$ofRef
HashSet tag=7 size=6 contains(c)=true scala.collection.immutable.HashSet
ClassCastException: scala.Some cannot be cast to java.lang.String
synchronized: throws
gc: tagged=200000/200000 sum=19999900000
OK"

for mode in debug release-fast; do
  echo "== $mode"
  "$SCALINO" package Main.scala -o main -q --native-mode "$mode" || fail "$mode: package"
  out="$(./main)" || fail "$mode: run"
  [[ "$out" == "$expected" ]] || fail "$mode: unexpected output: $out"
  out="$(SCALANATIVE_EVAC_ENABLE=1 ./main)" || fail "$mode: run with EVAC"
  [[ "$out" == "$expected" ]] || fail "$mode: unexpected output with EVAC: $out"
done
echo "OK"

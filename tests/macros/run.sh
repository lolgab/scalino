#!/usr/bin/env bash
# Macros evaluated by scalino-dotc's tree interpreter (vendor/scala3 .../quoted/Interpreter.scala):
# small same-project macros, one per shape that once failed.
#
# Usage: tests/macros/run.sh [path-to-scalino]   (default: dist/scalino)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCALINO="$(cd "$(dirname "${1:-$ROOT/dist/scalino}")" && pwd)/$(basename "${1:-$ROOT/dist/scalino}")"
WORK="$(mktemp -d)"; trap 'rm -rf "$WORK"' EXIT
fail() { echo "FAIL: $*" >&2; exit 1; }

echo "== quote pattern with a type variable inside an intersection (skunk's sql\"...\")"
# skunk folds its encoders with `case ('{ \$a: Encoder[a] }, '{ \$acc: Encoder[t & Tuple] })`: with two
# or more interpolated encoders no case matched and the macro died with a MatchError.
mkdir -p "$WORK/andtype" && cd "$WORK/andtype"
cat > Mac.scala <<'SCALA'
package m
import scala.quoted.*

class Enc[A](val names: List[String])
object Enc:
  val int = Enc[Int](List("int"))
  val str = Enc[String](List("str"))
  val bool = Enc[Boolean](List("bool"))
  def single[A](a: Enc[A]): Enc[A *: EmptyTuple] = Enc(a.names)
  def prepend[A, B <: Tuple](a: Enc[A], b: Enc[B]): Enc[A *: B] = Enc(a.names ++ b.names)

object Mac:
  transparent inline def all(inline encs: Any*): Any = ${ impl('encs) }
  def impl(encs: Expr[Seq[Any]])(using Quotes): Expr[Any] =
    val Varargs(es) = encs: @unchecked
    val last: Expr[Any] = es.last match
      case '{ $a: Enc[a] } => '{ Enc.single($a) }
    es.init.foldRight(last) { case ('{ $a: Enc[a] }, '{ $acc: Enc[t & Tuple] }) =>
      '{ Enc.prepend($a, $acc) }
    }
SCALA
cat > Main.scala <<'SCALA'
import m.*

@main def main() =
  val one: Enc[Int *: EmptyTuple] = Mac.all(Enc.int)
  val two: Enc[Int *: String *: EmptyTuple] = Mac.all(Enc.int, Enc.str)
  val three: Enc[Int *: String *: Boolean *: EmptyTuple] = Mac.all(Enc.int, Enc.str, Enc.bool)
  println(one.names ++ two.names ++ three.names)
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "intersection type variable: run"; }
[[ "$out" == "List(int, int, str, int, str, bool)" ]] || fail "intersection type variable: unexpected output: $out"

echo "== reflect TreeMap, TreeAccumulator and TreeTraverser over every tree shape (utest's Tests{})"
# The walkers are library code (scala/quoted/Quotes.scala) interpreted from TASTy: every copy,
# accessor and extractor they reach must be answered (Import.expr, TermParamClause(...), Bind.copy...).
mkdir -p "$WORK/treemap" && cd "$WORK/treemap"
cat > Mac.scala <<'SCALA'
package tm
import scala.quoted.*

object Mac:
  // identity TreeMap + a node-counting TreeAccumulator + a TreeTraverser over the whole argument
  inline def walk[T](inline x: T): T = ${ walkImpl('x) }
  def walkImpl[T: Type](x: Expr[T])(using Quotes): Expr[T] =
    import quotes.reflect.*
    val owner = Symbol.spliceOwner
    val mapped = new TreeMap {}.transformTerm(x.asTerm)(owner)
    val count = new TreeAccumulator[Int] {
      def foldTree(n: Int, tree: Tree)(owner: Symbol): Int = foldOverTree(n + 1, tree)(owner)
    }.foldTree(0, x.asTerm)(owner)
    var seen = 0
    new TreeTraverser {
      override def traverseTree(tree: Tree)(owner: Symbol): Unit =
        seen += 1
        super.traverseTree(tree)(owner)
    }.traverseTree(x.asTerm)(owner)
    if count != seen then report.errorAndAbort(s"accumulator saw $count trees, traverser $seen")
    mapped.asExprOf[T]
SCALA
cat > Main.scala <<'SCALA'
import tm.Mac.walk

trait Base { def hello: String = "base" }
class Shapes extends Base:
  def run(): List[Any] = walk {
    import scala.math.max
    def poly[A, B <: A](a: A, b: B)(using n: Int): (A, Int) = (a, n)
    given Int = 3
    val v: Int = max(1, 2)
    var w = 0
    w = v + 1
    lazy val lz = w * 2
    class Local(val x: Int) { def get = x }
    object Obj { val y = 5 }
    type Alias = List[Int]
    val m = v match
      case 1 | 2 => "small"
      case n: Int if n > 10 => "big"
      case all @ _ => s"other $all"
    val opt = Some(3) match
      case Some(x) => x
      case None => 0
    val t =
      try { if v > 0 then v else throw new Exception("no") }
      catch { case e: Exception => -1 }
      finally { w += 1 }
    while w < 10 do w += 1
    val f = (a: Int, b: Int) => a + b
    val g: Int => Int = _ * 2
    def named(first: Int, second: Int) = first - second
    val varargs = List(1, 2, 3)
    val spread = List(varargs*)
    val refined: Base { def hello: String } = new Base {}
    val single: v.type = v
    def byName(x: => Int) = x
    val tl = [X] => (x: X) => x
    def ret(): Int = return 7
    val arr = Array.ofDim[Int](2)
    arr(0) = 1
    val sup = super.hello
    val self = this
    List(v, w, lz, Local(1).get, Obj.y, m, opt, t, f(1, 2), g(2), named(second = 1, first = 3),
      spread, refined.hello, single, byName(4), tl(1), ret(), arr(0), sup, self eq this, poly(1, 2), Nil: Alias)
  }

@main def main() = println(Shapes().run())
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "tree walkers: run"; }
[[ "$out" == "List(2, 10, 20, 1, 5, small, 3, 2, 3, 4, 2, List(1, 2, 3), base, 2, 4, 1, 7, 1, base, true, (1,3), List())" ]] ||
  fail "tree walkers: unexpected output: $out"

echo "== type parameters: of the macro in a quote pattern, of an anonymous subclass, of a polymorphic function"
mkdir -p "$WORK/typeparams" && cd "$WORK/typeparams"
cat > Mac.scala <<'SCALA'
package tp
import scala.quoted.*
import scala.deriving.Mirror

object Mac:
  // the macro's own type parameter inside a quote pattern (scala-yaml's and circe's `derives`)
  inline def kind[T](using m: Mirror.Of[T]): String = ${ kindImpl('m) }
  def kindImpl[T: Type](m: Expr[Mirror.Of[T]])(using Quotes): Expr[String] =
    m match
      case '{ $p: Mirror.ProductOf[T] } => Expr("product " + Type.show[T])
      case '{ $s: Mirror.SumOf[T] } => Expr("sum " + Type.show[T])

  // an anonymous subclass whose parent's type argument is the enclosing method's (borer's
  // `new Deriver[Encoder, T, quotes.type] { ... }`), and a polymorphic function literal
  inline def describe[T]: String = ${ describeImpl[T] }
  def describeImpl[T: Type](using quotes: Quotes): Expr[String] =
    new Describer[List, T, quotes.type] { def label = "anon" }.run

abstract class Describer[F[_]: Type, T: Type, Q <: Quotes](using val q: Q):
  import q.reflect.*
  def label: String
  val theT = TypeRepr.of[T]
  def each(xs: List[Int])(f: [X] => Int => Type[X] ?=> Expr[String]): List[Expr[String]] =
    xs.map(i => f[Int](i))
  def run: Expr[String] =
    val parts = each(List(1, 2))([X] => (i: Int) => Expr(s"$i:${Type.show[X]}"))
    val isCase = theT.dealias.widen.typeSymbol.flags.is(Flags.Case)
    Expr(s"$label ${theT.show} ${Type.show[F[T]]} case=$isCase ") match
      case '{ $s: String } => parts.foldLeft(s)((acc, p) => '{ $acc + $p + " " })
SCALA
cat > Main.scala <<'SCALA'
import tp.Mac

case class Point(x: Int, y: Int)
enum Color:
  case Red, Green

@main def main() =
  println(Mac.kind[Point])
  println(Mac.kind[Color])
  println(Mac.describe[Point])
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "type parameters: run"; }
expected=$'product Point\nsum Color\nanon Point scala.collection.immutable.List[Point] case=true 1:scala.Int 2:scala.Int '
[[ "$out" == "$expected" ]] || fail "type parameters: unexpected output: $out"

echo "== a val used across quotes, a mirror at an outer pattern's type variable, case class equality"
mkdir -p "$WORK/borer" && cd "$WORK/borer"
cat > Mac.scala <<'SCALA'
package qo
import scala.quoted.*
import scala.deriving.Mirror

object Mac:
  // a `val` defined by one quote and used from code built after it (borer's `renderEach`)
  inline def sum(): Int = ${ sumImpl }
  def sumImpl(using Quotes): Expr[Int] =
    import quotes.reflect.*
    var captured: Expr[Int] = null
    val defined = '{ val x: Int = 40; ${ captured = 'x; '{ () } } }
    val stat = defined.asTerm match { case Inlined(_, _, Block(List(s), _)) => s }
    Block(List(stat), '{ $captured + 2 }.asTerm).asExprOf[Int]

  // a sum mirror summoned at an outer quote pattern's type variable (borer's `adtChildren`)
  inline def children[T]: String = ${ childrenImpl[T] }
  def childrenImpl[T: Type](using Quotes): Expr[String] =
    import quotes.reflect.*
    TypeRepr.of[T].asType match
      case '[t] =>
        Expr.summon[Mirror.Of[t]].get match
          case '{ $m: Mirror.SumOf[t] { type MirroredElemTypes = subs } } => Expr(Type.show[subs])
          case _ => Expr("no match")

  // case class equality compares the constructor's parameters only (a parent backlink is cyclic)
  case class Node(name: String, subs: List[Node]):
    var parent: Option[Node] = None
  inline def sameTrees(): Boolean = ${ sameTreesImpl }
  def sameTreesImpl(using Quotes): Expr[Boolean] =
    def tree() =
      val c = Node("c", Nil)
      val r = Node("r", List(c))
      c.parent = Some(r)
      r
    Expr(tree() == tree() && tree().## == tree().##)
SCALA
cat > Main.scala <<'SCALA'
import qo.Mac

sealed trait Animal
case class Dog(name: String) extends Animal
case object Cat extends Animal

@main def main() =
  println(Mac.sum())
  println(Mac.children[Animal])
  println(Mac.sameTrees())
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "borer shapes: run"; }
expected=$'42\nscala.*:[Dog, scala.*:[Cat, scala.Tuple$package.EmptyTuple]]\ntrue'
[[ "$out" == "$expected" ]] || fail "borer shapes: unexpected output: $out"

echo "== a custom FromExpr through Varargs(Exprs(...)), ValDef.let (scalatest, scalactic)"
mkdir -p "$WORK/fromexpr" && cd "$WORK/fromexpr"
cat > Mac.scala <<'SCALA'
package fe
import scala.quoted.*

case class Point(x: Int, y: Int)

object Mac:
  // elements read with the macro's own FromExpr, through Varargs(Exprs(...)) (scalatest's assertTypeError)
  given FromExpr[Point] with
    def unapply(e: Expr[Point])(using Quotes): Option[Point] = e match
      case '{ Point(${Expr(x)}, ${Expr(y)}) } => Some(Point(x, y))
      case _ => None
  inline def sumAll(inline ps: Point*): Int = ${ sumAllImpl('ps) }
  def sumAllImpl(ps: Expr[Seq[Point]])(using Quotes): Expr[Int] = ps match
    case Varargs(Exprs(points)) => Expr(points.map(p => p.x + p.y).sum)
    case _ => quotes.reflect.report.errorAndAbort("not constant points")

  // ValDef.let, both forms (scalactic's assert)
  inline def twice(inline n: Int): Int = ${ twiceImpl('n) }
  def twiceImpl(n: Expr[Int])(using Quotes): Expr[Int] =
    import quotes.reflect.*
    val one = ValDef.let(Symbol.spliceOwner, n.asTerm)(r => '{ ${ r.asExprOf[Int] } * 2 }.asTerm)
    val two = ValDef.let(Symbol.spliceOwner, List(n.asTerm, '{ 1 }.asTerm))(rs => '{ ${ rs(0).asExprOf[Int] } + ${ rs(1).asExprOf[Int] } }.asTerm)
    '{ ${ one.asExprOf[Int] } + ${ two.asExprOf[Int] } }
SCALA
cat > Main.scala <<'SCALA'
import fe.*

@main def main() =
  println(Mac.sumAll(Point(1, 2), Point(3, 4)))
  println(Mac.twice(10))
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "fromexpr and let: run"; }
[[ "$out" == $'10\n31' ]] || fail "fromexpr and let: unexpected output: $out"

echo "== a splice inside a type application's qualifier (zio-test's assertTrue)"
mkdir -p "$WORK/typeapply" && cd "$WORK/typeapply"
cat > Mac.scala <<'SCALA'
package ta
import scala.quoted.*

object Mac:
  // a splice inside the qualifier of a type application binds (zio-test's `assertTrue(x.is(...))`)
  inline def describe[A](inline e: A): String = ${ describeImpl('e) }
  def describeImpl[A: Type](e: Expr[A])(using Quotes): Expr[String] = e match
    case '{ type t; Option[t](${ x }: t).getOrElse[t](${ d }) } => Expr(s"getOrElse ${x.show} or ${d.show}: ${Type.show[t]}")
    case _ => Expr("other")
SCALA
cat > Main.scala <<'SCALA'
import ta.Mac

@main def main() =
  println(Mac.describe(Option(1).getOrElse(2)))
  println(Mac.describe(List(1).head))
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "type application: run"; }
[[ "$out" == $'getOrElse 1 or 2: scala.Int\nother' ]] || fail "type application: unexpected output: $out"

echo "== an object extending a case class, VectorMaps at expansion time (ducktape)"
mkdir -p "$WORK/ducktape" && cd "$WORK/ducktape"
cat > Mac.scala <<'SCALA'
package dk
import scala.quoted.*
import scala.collection.immutable.VectorMap

case class Ctx(site: String, depth: Int)

object Mac:
  // an object extending a case class, matched with the case class's extractor (ducktape's
  // `given Context.Total(...)`), and VectorMaps built and mapped at expansion time
  inline def describe(): String = ${ describeImpl }
  def describeImpl(using Quotes): Expr[String] =
    object given_Ctx extends Ctx("definition", 2)
    val site = (given_Ctx: Ctx) match
      case Ctx(s, d) => s"$s/$d"
    val fields = List("a" -> 1, "b" -> 2).to(VectorMap)
    val doubled = fields.map((k, v) => k -> v * 2)
    Expr(s"$site vectorMap=${doubled.isInstanceOf[VectorMap[?, ?]]} ${doubled.toList}")
SCALA
cat > Main.scala <<'SCALA'
import dk.Mac

@main def main() = println(Mac.describe())
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "case class base, VectorMap: run"; }
[[ "$out" == "definition/2 vectorMap=true List((a,2), (b,4))" ]] || fail "case class base, VectorMap: unexpected output: $out"

echo "== untupled extractor values, case classes with repeated parameters, star patterns (monocle's Focus)"
mkdir -p "$WORK/extractors" && cd "$WORK/extractors"
cat > Mac.scala <<'SCALA'
package ux
import scala.quoted.*

object Mac:
  // a curated extractor's single value untupled over several patterns, and a case class with a
  // repeated parameter matched element by element (monocle's Focus parser), at expansion time
  case class Args(name: String, values: Int*)
  inline def check(): String = ${ checkImpl }
  def checkImpl(using Quotes): Expr[String] =
    val r: Either[String, (String, Int)] = Right(("code", 3))
    val a = r match
      case Right(code, n) => s"$code/$n"
      case Left(e) => e
    val b = Args("one", 1) match
      case Args(n, v) => s"$n:$v"
      case _ => "no"
    val c = Args("none") match
      case Args(n) => s"$n:empty"
      case _ => "no"
    val d = Args("many", 1, 2, 3) match
      case Args(n, first, rest*) => s"$n:$first+${rest.mkString(",")}"
      case _ => "no"
    Expr(List(a, b, c, d).mkString(" "))
SCALA
cat > Main.scala <<'SCALA'
import ux.Mac

@main def main() = println(Mac.check())
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "extractors: run"; }
[[ "$out" == "code/3 one:1 none:empty many:1+2,3" ]] || fail "extractors: unexpected output: $out"

echo "== an outer type pattern's variables inside an inner type pattern (tapir's derived inputs)"
mkdir -p "$WORK/typepatterns" && cd "$WORK/typepatterns"
cat > Mac.scala <<'SCALA'
package tq
import scala.quoted.*

object Mac:
  // type variables bound by an outer type pattern, used inside an inner one next to a fresh one
  // (tapir's `case '[ParamConcat.Aux[l, r, lr]]` under `case ('[EndpointInput[l]], '[EndpointInput[r]])`)
  inline def valueOf[K, V]: String = ${ valueOfImpl[K, V] }
  def valueOfImpl[K: Type, V: Type](using Quotes): Expr[String] =
    (Type.of[List[K]], Type.of[Option[V]]) match
      case ('[List[k]], '[Option[v]]) =>
        Type.of[Map[K, (K, V)]] match
          case '[type out; Map[k, out]] => Expr(Type.show[out])
          case _ => Expr("no match")
SCALA
cat > Main.scala <<'SCALA'
import tq.Mac

@main def main() = println(Mac.valueOf[Int, String])
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "type patterns: run"; }
[[ "$out" == "scala.Tuple2[scala.Int, scala.Predef.String]" ]] || fail "type patterns: unexpected output: $out"

echo "== an anonymous subclass of a case class made inside a match case (skunk's id literal)"
mkdir -p "$WORK/anoncase" && cd "$WORK/anoncase"
cat > Mac.scala <<'SCALA'
package an
import scala.quoted.*

// a sealed abstract case class built as an anonymous subclass inside a match case (skunk's
// `Identifier.fromString`), read back with its extractor at expansion time
sealed abstract case class Name(value: String)
object Name:
  private val pat = "([a-z]+)".r
  def parse(s: String): Either[String, Name] = s match
    case pat(v) => Right(new Name(v) {})
    case _ => Left(s"bad name: $s")

object Mac:
  inline def name(inline s: String): String = ${ nameImpl('s) }
  def nameImpl(s: Expr[String])(using Quotes): Expr[String] =
    Name.parse(s.valueOrAbort) match
      case Right(Name(v)) => Expr(s"name $v")
      case Left(err) => Expr(err)
SCALA
cat > Main.scala <<'SCALA'
import an.Mac

@main def main() =
  println(Mac.name("abc"))
  println(Mac.name("A1"))
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "anonymous case class: run"; }
[[ "$out" == $'name abc\nbad name: A1' ]] || fail "anonymous case class: unexpected output: $out"

echo "== closures of 5 parameters, Class#getSimpleName, Character constants (neotype)"
mkdir -p "$WORK/comptime" && cd "$WORK/comptime"
cat > Mac.scala <<'SCALA'
package cs
import scala.quoted.*

object Mac:
  // closures of 5 parameters, Class#getSimpleName, Character constants (neotype's comptime)
  case class Inner(x: Int)
  inline def info(): String = ${ infoImpl }
  def infoImpl(using Quotes): Expr[String] =
    val sum5 = (a: Int, b: Int, c: Int, d: Int, e: Int) => a + b + c + d + e
    Expr(s"${classOf[Inner].getSimpleName} ${Character.MAX_RADIX} ${Integer.toString(255, Character.MAX_RADIX)} ${sum5(1, 2, 3, 4, 5)}")
SCALA
cat > Main.scala <<'SCALA'
import cs.Mac

@main def main() = println(Mac.info())
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "comptime shapes: run"; }
[[ "$out" == "Inner 36 73 15" ]] || fail "comptime shapes: unexpected output: $out"

echo "== a structural call through reflectiveSelectable (sourcecode's RelFile reading XmacroSettings)"
mkdir -p "$WORK/selectable" && cd "$WORK/selectable"
cat > Mac.scala <<'SCALA'
package rs
import scala.quoted.*
import scala.util.control.NonFatal

object Mac:
  // `selectDynamic` tries `getField` first (NoSuchFieldException), then `getMethod`/`invoke`
  inline def settings(): String = ${ settingsImpl }
  def settingsImpl(using Quotes): Expr[String] =
    import quotes.reflect.*
    val found = try {
      import scala.reflect.Selectable.reflectiveSelectable
      val all = CompilationInfo.asInstanceOf[{ def XmacroSettings: List[String] }].XmacroSettings
      all.collectFirst { case s if s.startsWith("rs.root=") => s.stripPrefix("rs.root=") }.getOrElse("unset")
    } catch { case NonFatal(e) => s"failed: $e" }
    Expr(found)
SCALA
cat > Main.scala <<'SCALA'
//> using option -Xmacro-settings:rs.root=/base
import rs.Mac

@main def main() = println(Mac.settings())
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "reflectiveSelectable: run"; }
[[ "$out" == "/base" ]] || fail "reflectiveSelectable: unexpected output: $out"

echo "== Symbol#tree of a class still being typed (shapeless3's TypeAnnotations on a sum)"
mkdir -p "$WORK/symtree" && cd "$WORK/symtree"
cat > Mac.scala <<'SCALA'
package st
import scala.quoted.*

object Mac:
  // a transparent macro expands during typer, before the children's ClassDefs are retained:
  // `tree` synthesizes one from the symbol's info, annotated parents included
  transparent inline def parentAnnots[T]: String = ${ impl[T] }
  def impl[T: Type](using Quotes): Expr[String] =
    import quotes.reflect.*
    def annots(t: TypeRepr): List[String] = t match
      case a: AnnotatedType => a.annotation.tpe.typeSymbol.name :: annots(a.underlying)
      case _ => Nil
    def ofTree(t: Tree): List[String] = t match
      case cd: ClassDef => cd.parents.flatMap(ofTree)
      case a: Annotated => a.annotation.tpe.typeSymbol.name :: ofTree(a.arg)
      case i: TypeTree => annots(i.tpe)
      case _ => Nil
    val kids = TypeRepr.of[T].typeSymbol.children
    Expr(kids.map(k => s"${k.name}:${ofTree(k.tree).mkString("+")}").mkString(" "))
SCALA
cat > Main.scala <<'SCALA'
import scala.annotation.Annotation
class First extends Annotation
class Second extends Annotation
sealed trait Base
case class A(i: Int) extends Base @First
case class B(s: String) extends Base @Second

@main def main() = println(st.Mac.parentAnnots[Base])
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "Symbol#tree: run"; }
[[ "$out" == "A:First B:Second" ]] || fail "Symbol#tree: unexpected output: $out"

echo "== ducktape shapes: type test vs None, name-based extractor, given Type[f], Lambda, higher-order pattern"
mkdir -p "$WORK/ducktape2" && cd "$WORK/ducktape2"
cat > Mac.scala <<'SCALA'
package dt
import scala.quoted.*

// shapes from ducktape's macros
sealed trait Plan
case class Leaf(n: Int) extends Plan
// a name-based product extractor: `unapply` returns the value, `_1` selects
sealed trait Struct extends Product { def _1: String }
case class Named(name: String, extra: Int) extends Struct { def _1 = name }
object Struct:
  def unapply(s: Struct): Struct = s
case class Wrap[F[_]](tpe: Type[F])

object Mac:
  // a host `None` is not a `Plan`
  def refine(p: Plan, fail: Boolean): Plan | None.type = if fail then None else p
  inline def shapes(): String = ${ shapesImpl }
  def shapesImpl(using Quotes): Expr[String] =
    import quotes.reflect.*
    def kind(fail: Boolean) = refine(Leaf(1), fail) match
      case p: Plan => "plan"
      case None => "none"
    val named = (Named("n", 2): Struct) match
      case Struct(name) => name
    // a type variable known through a local `given Type[f]`
    val wrapped = (Wrap(Type.of[Option]): Wrap[?]) match
      case w: Wrap[f] =>
        given Type[f] = w.tpe
        Type.show[f[Int]]
    // `Lambda` with an interpreted body builder
    val mtpe = MethodType(List("x"))(_ => List(TypeRepr.of[Int]), _ => TypeRepr.of[Int])
    val lam = Lambda(Symbol.spliceOwner, mtpe, { case (_, (x: Term) :: Nil) => '{ ${ x.asExprOf[Int] } * 3 }.asTerm }).asExprOf[Int => Int]
    '{ ${ Expr(s"${kind(false)} ${kind(true)} $named $wrapped") } + " " + $lam(7) }

  // a higher-order pattern `$body(arg)`, through the expansion of a transparent inline method
  inline def chain(inline f: Int => Int): Int = ${ chainImpl('f) }
  def chainImpl(f: Expr[Int => Int])(using Quotes): Expr[Int] =
    def depth(e: Expr[Int => Int]): Int = e match
      case '{ (a: Int) => a } => 0
      case '{ (a: Int) => ($body(a): Int) + 1 } => 1 + depth(body)
      case _ => -100
    Expr(depth(f))

object Ops:
  transparent inline def plus2(inline i: Int): Int = i + 1 + 1
SCALA
cat > Main.scala <<'SCALA'
import dt.{Mac, Ops}

@main def main() =
  println(Mac.shapes())
  println(Mac.chain(x => Ops.plus2(x)))
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "ducktape shapes 2: run"; }
[[ "$out" == $'plan none n scala.Option[scala.Int] 21\n2' ]] || fail "ducktape shapes 2: unexpected output: $out"

echo "== pprint/tapir shapes: object implementing a parent's abstract val, host iterator type test, named annotation argument"
mkdir -p "$WORK/pprint1" && cd "$WORK/pprint1"
cat > Mac.scala <<'SCALA'
package pp
import scala.quoted.*

// fansi's `Category`/`ColorCategory`/`object Color`: the parent's lazy val reads `all`,
// which only the object defines
sealed abstract class Cat(val width: Int):
  val all: Vector[String]
  lazy val table = all.map(_ * width).mkString(",")
abstract class SubCat(width: Int, val code: Int) extends Cat(width):
  val extra = Vector("z")
object Colors extends SubCat(2, 7):
  val all = Vector("a", "b") ++ extra

// tapir's `@default(value, encoded = ...)`
class dflt[T](d: T, encoded: Option[Any] = None) extends scala.annotation.StaticAnnotation

object Mac:
  inline def shapes(): String = ${ shapesImpl }
  def shapesImpl(using Quotes): Expr[String] =
    // `IterableOnceOps#foldLeft` tests its receiver against `IndexedSeq`
    val sum = List(1, 2, 3).iterator.map(_ + 1).sum
    Expr(s"${Colors.table} ${Colors.code} $sum")

  inline def pair[T]: Option[(Any, Option[Any])] = ${ pairImpl[T] }
  def pairImpl[T: Type](using q: Quotes): Expr[Option[(Any, Option[Any])]] =
    import q.reflect.*
    TypeRepr.of[T].typeSymbol.annotations.collectFirst {
      case Apply(_, List(a, b)) => '{ Some((${ a.asExprOf[Any] }, ${ b.asExprOf[Option[Any]] })) }
    }.getOrElse('{ None })
SCALA
cat > Main.scala <<'SCALA'
import pp.{Mac, dflt}

@dflt(1, encoded = Some("e")) case class X(v: Int)

@main def main() =
  println(Mac.shapes())
  println(Mac.pair[X])
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "pprint/tapir shapes: run"; }
[[ "$out" == $'aa,bb,zz 7 9\nSome((1,Some(e)))' ]] || fail "pprint/tapir shapes: unexpected output: $out"

echo "== ducktape config shapes: union type test, class type parameter by evidence, singleton type argument, named tuple, ascription, replaceAll"
mkdir -p "$WORK/ducktape3" && cd "$WORK/ducktape3"
cat > Mac.scala <<'SCALA'
package dt3
import scala.quoted.*

enum Instr { case A(n: Int); case B(s: String); case C(k: Int) }
enum Color { case Red, Green }
class W(n: Int) { def tag[T]: Int = n }

object Mark:
  def of[T]: Int = 0
  def nt[S](s: S): Int = 0
  def one(n: Int): W = W(n)
  def two(n: Int): W = W(n)

// a type parameter known only through a `Type[G]` evidence, bound to the class's own `F`
object Dep:
  def check[G[_]: Type](e: Expr[Any])(using Quotes): Boolean = e match
    case '{ Option.empty[G[Int]] } => true
    case _ => false

final class Parser[F[_]: Type]:
  def parse(e: Expr[Any])(using Quotes): String = e match
    case '{ List.empty[F[Int]] } => "list"
    case _ => if Dep.check[F](e) then "dep" else "no"

object Mac:
  def kind(i: Instr): String = i match
    case x: (Instr.A | Instr.B) => "ab"
    case _ => "c"

  inline def shapes(inline a: Any, inline b: Any, inline c: Any, inline d: Any, inline e: Any): String =
    ${ shapesImpl('a, 'b, 'c, 'd, 'e) }
  def shapesImpl(a: Expr[Any], b: Expr[Any], c: Expr[Any], d: Expr[Any], e: Expr[Any])(using Quotes): Expr[String] =
    val kinds = List(Instr.A(1), Instr.B("x"), Instr.C(2)).map(kind).mkString(" ")
    val parser = Parser[Option]
    val singleton = c match
      case '{ Mark.of[t] } => Type.show[t]
      case _ => "-"
    val named = d match
      case '{ Mark.nt[s]($x) } => "nt"
      case _ => "-"
    val ascribed = e match
      case '{ Mark.one($x).tag[t] } => "one"
      case '{ Mark.two($x).tag[t] } => "two"
      case _ => "-"
    val replaced = java.util.regex.Pattern.compile("[0-9]").matcher("a1b2").replaceAll(m => s"<${m.group()}>")
    Expr(s"$kinds ${parser.parse(a)} ${parser.parse(b)} $singleton $named $ascribed $replaced")
SCALA
cat > Main.scala <<'SCALA'
import dt3.{Mac, Mark, Color}
import scala.annotation.nowarn

@main def main() =
  println(Mac.shapes(List.empty[Option[Int]], Option.empty[Option[Int]], Mark.of[Color.Red.type], Mark.nt((a = 1, b = "x")), Mark.two(1).tag[Int]: @nowarn("msg=x")))
SCALA
out="$("$SCALINO" run -q . 2> log)" || { tail -20 log >&2; fail "ducktape config shapes: run"; }
[[ "$out" == 'ab ab c list dep dt3.Color.Red.type nt two a<1>b<2>' ]] || fail "ducktape config shapes: unexpected output: $out"

echo "== enum value toString/productPrefix and a toString override, from a dependency (microbench's suite[T])"
# microbench's `suite[T]` macro reads `Platform.values.map(_.toString)`: the generic toString and
# productPrefix intrinsics answered "$anon()"/"$anon" for the enum values' anonymous class instead of
# running its synthetic overrides, and the benchmark binary died in `Platform.valueOf("$anon()")`.
mkdir -p "$WORK/enumstr/lib" "$WORK/enumstr/app" && cd "$WORK/enumstr"
cat > lib/Lib.scala <<'SCALA'
package es
import scala.quoted.*

enum Color:
  case Red, Green
final class Named(n: String):
  override def toString = s"Named($n!)"
object Mac:
  inline def names: String = ${ namesImpl }
  def namesImpl(using Quotes): Expr[String] =
    Expr(Color.values.toList.map(_.toString).mkString(",") + " " + Color.Green.productPrefix + " " +
      Color.valueOf(Color.Red.toString).ordinal + " " + Named("x").toString)
SCALA
cat > app/Main.scala <<'SCALA'
//> using dependsOn ../lib
@main def main() = println(es.Mac.names)
SCALA
out="$(cd app && "$SCALINO" run -q . 2> log)" || { tail -20 app/log >&2; fail "enum value toString: run"; }
[[ "$out" == 'Red,Green Green 0 Named(x!)' ]] || fail "enum value toString: unexpected output: $out"

echo "OK"

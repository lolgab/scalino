# Focus DSL (field/each/some/index/as/at selectors compiled to optics) and GenLens/GenPrism/GenIso via quote macros.
REPO=optics-dev/Monocle
TAG=v3.3.0
SOURCES=(
  core/shared/src/test/scala core/shared/src/test/scala-3
  macro/src/test/scala
  test/shared/src/test/scala test/js-native/src/test/scala
)
DEPS=(
  dev.optics::monocle-core::3.3.0 dev.optics::monocle-macro::3.3.0 dev.optics::monocle-law::3.3.0
  dev.optics::monocle-state::3.3.0 dev.optics::monocle-unsafe::3.3.0
  org.typelevel::cats-laws::2.12.0 org.typelevel::discipline-munit::2.0.0
)
OPTIONS=(-Ykind-projector -language:implicitConversions,higherKinds,postfixOps)
EXCLUDE=(
  # Iso.fields / GenIso.fields: on 3.10 the macro's precise result type (Iso[S, (Int, Short)]) no longer
  # conforms to the expected type the typer infers for the call (PIso[S, S, Tuple, Tuple]); fails on the JVM too
  core/shared/src/test/scala-3/monocle/internal/IsoFieldsTest.scala
  macro/src/test/scala/monocle/macros/GenIsoSpec.scala
  # typeclass law suites (no macros) sharing Data.scala, whose `SortedMap(kvs: _*)(ok.toOrdering)`
  # does not compile against the 3.10 standard library
  test/shared/src/test/scala/monocle/function
)
XFAIL="interpreter: Focus can't parse the lambda body it is given (Unexpected code structure); assertEquals cascades"

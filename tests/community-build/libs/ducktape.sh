# Transformations between case classes/enums/Java-beans-free ADTs: `.to`, `.into(...).transform(Field.*, Case.*)`, `.via`, fallible variants; all quote macros.
REPO=arainko/ducktape
TAG=v0.2.13
SOURCES=(ducktape/src/test/scala scala-next-tests/src/test/scala)
DEPS=(io.github.arainko::ducktape::0.2.13 org.scalameta::munit::1.3.1)
OPTIONS=(-Ykind-projector:underscores -Xcheck-macros)
# Tuple element selectors (`_.apply(3)`, `_.field2.apply(0)`) are rejected by ducktape 0.2.13's path parser on
# 3.10 ("Couldn't parse '_.apply(0)' as a valid path selector", also on the JVM): the tree the 3.10
# standard library's Tuple.apply produces is not the shape the macro matches
EXCLUDE=(
  ducktape/src/test/scala/io/github/arainko/ducktape/total/TupleTransformationSuite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/total/NestedConfigurationSuite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/total/FlagSuite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/issues/Issue179Suite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/fallible/FUnwrappingSuite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/fallible/failfast/FailFastTupleTransformationSuite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/fallible/failfast/FailFastNestedConfigurationSuite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/fallible/accumulating/AccumulatingTupleTransformationSuite.scala
  ducktape/src/test/scala/io/github/arainko/ducktape/fallible/accumulating/AccumulatingNestedConfigurationSuite.scala
)
XFAIL='interpreter: MatchErrors in config parsing (Field/Case config Failed/Bulk, an Expr), coproduct children by name, Matcher.replaceAll; 28 errors, from 53'

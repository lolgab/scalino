# Codec/Encoder/Decoder derivation (derives Codec.AsObject, ConfiguredCodec, enum codecs) via inline/Mirror, json"" and pointer"" interpolator macros.
REPO=circe/circe
TAG=v0.14.17
SOURCES=(
  modules/tests/shared/src/main/scala modules/tests/shared/src/main/scala-2.13+ modules/tests/jvm-native/src/main/scala
  modules/tests/shared/src/test/scala-3
  modules/literal/src/test/scala
  modules/pointer-literal/src/test/scala modules/pointer-literal/src/test/scala-3
  modules/pointer/src/test/scala
)
DEPS=(
  io.circe::circe-core::0.14.17 io.circe::circe-generic::0.14.17 io.circe::circe-parser::0.14.17
  io.circe::circe-jawn::0.14.17 io.circe::circe-literal::0.14.17 io.circe::circe-pointer-literal::0.14.17
  io.circe::circe-testing::0.14.17
  com.chuusai:shapeless_native0.5_2.13:2.3.13
  org.scalameta::munit::1.3.6 org.scalameta::munit-scalacheck::1.3.1 org.typelevel::discipline-munit::2.0.0
  io.github.cquiroz::scala-java-time::2.7.0
)
EXCLUDE=(
  # the scalatest flavour of the test base trait; nothing selected here extends it
  modules/tests/shared/src/main/scala/io/circe/tests/CirceSuite.scala
  # hand-written forTypedProduct codecs (no macros); the recursive case relies on a local given seeing
  # itself, which Scala 3.7+ given resolution no longer allows
  modules/tests/shared/src/test/scala-3/io/circe/FromProductSuite.scala
)
OPTIONS=(-language:implicitConversions)
XFAIL='interpreter: a codec derived for an ADT declared inside a method gets an error type in its summonInline[Default[A]]; the json literal and the other derives suites compile'

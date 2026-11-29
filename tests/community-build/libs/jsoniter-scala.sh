# JsonCodecMaker.make: whole-codec generation from a type's structure (case classes, sealed traits, enums, opaque types, literal types, tuples).
REPO=plokhotnyuk/jsoniter-scala
TAG=v2.43.0
SOURCES=(
  jsoniter-scala-macros/shared/src/test/scala jsoniter-scala-macros/shared/src/test/scala-3
  jsoniter-scala-macros/native/src/test/scala jsoniter-scala-macros/native/src/test/scala-3
)
DEPS=(
  com.github.plokhotnyuk.jsoniter-scala::jsoniter-scala-core::2.43.0 com.github.plokhotnyuk.jsoniter-scala::jsoniter-scala-macros::2.43.0
  org.scalatest::scalatest::3.2.20 org.scalatestplus::scalacheck-1-19::3.2.20.0
  dev.zio::zio::2.1.27 io.circe::circe-generic::0.14.17 io.circe::circe-parser::0.14.17
  org.scala-lang.modules::scala-collection-compat::2.14.0 io.github.cquiroz::scala-java-time-tzdb::2.7.0
)
OPTIONS=(-Xcheck-macros)
XFAIL='interpreter: JsonCodecMaker cannot evaluate some configs at compile time (an inline given config, field name mappers with alternatives or guards); 3 errors'

# macroRW/derives ReadWriter: case class, sealed trait and enum reader/writer generation via quote macros (field names, defaults, @key annotations); named-tuple ReadWriters.
REPO=com-lihaoyi/upickle
TAG=4.4.3
SOURCES=(
  upickle/test/src upickle/test/src-3 upickle/test/src-js-native upickle/test/src-jvm-native
  upickle/implicits/named-tuples/test/src-3.7
)
DEPS=(
  com.lihaoyi::upickle::4.4.3 com.lihaoyi::ujson-circe::4.4.3 com.lihaoyi::upickle-implicits-named-tuples::4.4.3
  com.lihaoyi::utest::0.8.3
)
OPTIONS=(-Ximplicit-search-limit:200000 -Xmax-inlines:155)
EXCLUDE=(
  # primitive readers/writers, no macros; `Short.MinValue to Short.MaxValue` no longer typechecks on 3.10
  upickle/test/src/upickletest/PrimitiveTests.scala
)

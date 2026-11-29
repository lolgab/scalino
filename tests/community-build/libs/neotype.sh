# Newtype/Subtype with compile-time validation: `comptime` evaluates validate bodies from their trees in a macro.
REPO=kitlangton/neotype
TAG=v0.7.2
SOURCES=(modules/core/shared/src/test/scala modules/comptime/shared/src/test/scala)
DEPS=(io.github.kitlangton::neotype::0.7.2 io.github.kitlangton::comptime::0.7.2 dev.zio::zio-test::2.1.26 dev.zio::zio-test-sbt::2.1.26)
EXCLUDE=(
  # comptime(readFile(...)) reads fixture .txt files next to the source, and the runner drops non-.scala files
  modules/comptime/shared/src/test/scala/comptime/ReadFileSpec.scala
)
XFAIL='comptime cannot evaluate some calls on the interpreter (Intrinsic call was not handled by the toolchain, ofInt.toList); 6 errors'

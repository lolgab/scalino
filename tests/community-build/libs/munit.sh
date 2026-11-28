# Location/Compare/clue macros, compileErrors (typeCheckErrors), assertEquals type-checking.
REPO=scalameta/munit
TAG=v1.3.6
SOURCES=(tests/shared/src/test/scala tests/shared/src/main/scala tests/native/src/test/scala tests/native/src/main/scala)
DEPS=(org.scalameta::munit::1.3.6)
# sbt-buildinfo generates munit.BuildInfo for the tests (BaseSuite needs it)
EXTRA='package munit
object BuildInfo {
  val sourceDirectory: java.io.File = new java.io.File("tests/shared/src/main")
  val scalaVersion: String = "3.10.0"
}'

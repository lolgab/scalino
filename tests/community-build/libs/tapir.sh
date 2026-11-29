# HTTP endpoints: Schema/Validator/Codec derivation (magnolia + own macros: derivedEnumeration, modify, Schema.oneOfUsingField).
REPO=softwaremill/tapir
TAG=v1.14.2
SOURCES=(core/src/test/scala core/src/test/scala-3 core/src/test/scala-3-2.13+ core/src/test/scalanative)
DEPS=(
  com.softwaremill.sttp.tapir::tapir-core::1.14.2
  org.scalatest::scalatest::3.2.18 org.scalacheck::scalacheck::1.20.0 org.scalatestplus::scalacheck-1-20::3.2.20.0
  io.github.cquiroz::scala-java-time-tzdb::2.11.0
)
XFAIL='interpreter: a named argument of an annotation (@default(..., encoded = ...)) reaches the macro as a NamedArg; 2 errors, from 26'

# Postgres client: sql"..." interpolator macros building Fragments/codecs, plus codec derivation (to/as[CaseClass]).
REPO=typelevel/skunk
TAG=v1.0.0
SOURCES=(modules/tests/shared/src/main/scala modules/tests/native/src/main/scala modules/tests/shared/src/test/scala modules/tests/shared/src/test/scala-3)
DEPS=(
  org.tpolecat::skunk-core::1.0.0 org.tpolecat::skunk-circe::1.0.0 org.tpolecat::skunk-refined::1.0.0 org.tpolecat::skunk-postgis::1.0.0
  org.typelevel::scalacheck-effect-munit::2.1.0 org.typelevel::munit-cats-effect::2.2.0 org.typelevel::cats-free::2.13.0
  org.typelevel::cats-laws::2.13.0 org.typelevel::cats-effect-testkit::3.7.0 org.typelevel::discipline-munit::2.0.0
  org.typelevel::cats-time::0.6.0 eu.timepit::refined-cats::0.11.3
  org.typelevel::otel4s-sdk-trace::0.18.0 org.typelevel::otel4s-sdk-exporter-trace::0.18.0
)
# kind-projector syntax (Channel[IO, *, String]); sbt-typelevel adds this flag
OPTIONS=(-Xkind-projector)
XFAIL="interpreter: quote-pattern type variable widens a singleton type (Encoder[ps.type] -> List[Pet])"

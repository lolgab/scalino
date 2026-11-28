# Typeclass derivation (Derivation/AutoDerivation): products, sums, annotations, default values, type names via quote macros.
REPO=softwaremill/magnolia
TAG=scala3-v1.3.24
SOURCES=(examples/src/main/scala test/src/test/scala)
DEPS=(com.softwaremill.magnolia1_3::magnolia::1.3.24 org.scalameta::munit::1.0.0)
EXCLUDE=(
  # uses a Java annotation defined in test/src/test/java (run.sh drops .java sources)
  test/src/test/scala/magnolia1/tests/AnnotationsTests.scala
)
# upstream compiles tests with -pagewidth 80. Without -Xno-enrich-error-messages the 254-field VeryLong
# derivation in ProductsTests fails on 3.10 with "Recursion limit exceeded" (the enriched-message path
# turns a StackOverflowError the typer otherwise recovers from into an error), even with -Xss64m
OPTIONS=(-pagewidth:80 -Xno-enrich-error-messages)
XFAIL="native stack overflow in Inliner.countRefs on the 254-field VeryLong (passes with the JVM compiler)"

# Test framework: SourceLocation implicits and expect/expect.same/clue assertions materialized by macros.
REPO=typelevel/weaver-test
TAG=v0.13.1
SOURCES=(modules/framework-cats/shared/src/test/scala modules/framework-cats/js-native/src/test/scala)
# scalac-compat-annotation (@unused) is published for the JVM only; it is annotations, so the JVM jar works
DEPS=(org.typelevel::weaver-cats::0.13.1 org.typelevel:scalac-compat-annotation_3:0.1.5)

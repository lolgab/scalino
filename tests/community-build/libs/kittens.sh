# Cats typeclass derivation (Eq, Show, Functor, Traverse, Monoid, ... incl. `derives`) on shapeless3-deriving inline/Mirror machinery.
REPO=typelevel/kittens
TAG=v3.5.0
SOURCES=(core/src/test/scala-3)
DEPS=(
  org.typelevel::kittens::3.5.0 org.typelevel::cats-testkit::2.13.0
  org.typelevel::discipline-munit::2.0.0 org.scalameta::munit::1.1.0
)
OPTIONS=(-Xmax-inlines:64 -language:higherKinds -language:implicitConversions)
# upstream compiles with -source:future on 3.3, i.e. 3.4 semantics; 3.10 future rejects the old given syntax
SOURCE_LEVEL=3.4

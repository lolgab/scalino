# K0/K1/K2 generic derivation over Mirrors (inline + erased instances), Typeable/TypeCase macros.
REPO=typelevel/shapeless-3
TAG=v3.6.0
SOURCES=(modules/deriving/src/test/scala modules/typeable/src/test/scala)
DEPS=(org.typelevel::shapeless3-deriving::3.6.0 org.typelevel::shapeless3-typeable::3.6.0
  org.typelevel::shapeless3-test::3.6.0 org.typelevel::cats-core::2.13.0 org.scala-native::junit-runtime::0.5.13)
OPTIONS=(-Xmax-inlines:256)
# kinds.scala has a match type with a type-alias pattern (IdRef[h]), rejected since 3.4 unless -source:3.3
SOURCE_LEVEL=3.3
# Scala 3.10.0 regression: `Traverse[Large]` (a 130-field product, deriving.scala:255) fails with
# "Recursion limit exceeded" (check fully defined Kinds.Tail[...]) even with -Xss64m; 3.3.7-3.9.0
# compile the file fine. The runner can only drop whole files.
EXCLUDE=(modules/deriving/src/test/scala/shapeless3/deriving/deriving.scala)
XFAIL="interpreter: no intrinsic for AnnotatedTypeMethods.underlying; TypeAnnotations silently finds none"

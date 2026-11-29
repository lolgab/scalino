# Transformer/PartialTransformer/Patcher derivation; macros built on hearth.
REPO=scalalandio/chimney
TAG=2.1.1
SOURCES=(chimney/src/test/scala chimney/src/test/scala-3)
DEPS=(io.scalaland::chimney::2.1.1 com.kubuszok::hearth-munit::0.4.4 org.scalameta::munit::1.3.6)
# needs the unpublished chimney-engine-test-extension module (a ServiceLoader-registered macro extension)
EXCLUDE=(chimney/src/test/scala/io/scalaland/chimney/HearthStdExtensionsIntegrationsSpec.scala)
XFAIL="over 40 minutes on the interpreter (hearth derivation); the JVM loop also derives Seq -> IArray wrong"
TIMEOUT=1800 # does not finish today (see XFAIL); before the reflect fallbacks it failed in ~12 min
SKIP='does not finish in 30 minutes on the interpreter (hearth derivation); run it by name'

# CBOR/JSON codecs: deriveCodec/deriveEncoder/deriveAllCodecs (map- and array-based) derivation macros.
REPO=sirthias/borer
TAG=v1.19.0
# the derivation tests extend core's test helpers (AbstractBorerSpec, BorerSuite), so core's tests come along
SOURCES=(core/src/test/scala derivation/src/test/scala)
DEPS=(io.bullet::borer-core::1.19.0 io.bullet::borer-derivation::1.19.0 org.scalameta::munit::1.3.6)
XFAIL="interpreter: the derived type stays the type parameter (messages print Encoder[T]), so no case class is found"

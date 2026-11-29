# CBOR/JSON codecs: deriveCodec/deriveEncoder/deriveAllCodecs (map- and array-based) derivation macros.
REPO=sirthias/borer
TAG=v1.19.0
# the derivation tests extend core's test helpers (AbstractBorerSpec, BorerSuite), so core's tests come along
SOURCES=(core/src/test/scala derivation/src/test/scala)
DEPS=(io.bullet::borer-core::1.19.0 io.bullet::borer-derivation::1.19.0 org.scalameta::munit::1.3.6)
XFAIL='interpreter: sealed-trait children not found (Could not find any sub-types); some derivations still see Deriver.this.T; a val moved from one quote to another escapes its scope'

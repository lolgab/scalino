# DeriveJsonEncoder/Decoder/Codec and `derives JsonCodec` (Mirror + quotes macros, field annotations).
REPO=zio/zio-json
TAG=v1.1.3
SOURCES=(zio-json/shared/src/test/scala zio-json/shared/src/test/scala-3)
DEPS=(dev.zio::zio-json::1.1.3 dev.zio::zio-test::2.1.27)
OPTIONS=(-Yretain-trees -Xmax-inlines:128)
XFAIL="interpreter, zio-test's assertTrue: EmptyTree interpreting `.is(_.right)`"

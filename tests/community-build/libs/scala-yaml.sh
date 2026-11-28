# `derives YamlCodec` / YamlEncoder / YamlDecoder derivation (inline Mirror-based, macro helpers).
REPO=VirtusLab/scala-yaml
TAG=v0.3.3
SOURCES=(core/shared/src/test/scala core/shared/src/test/scala-3)
DEPS=(org.virtuslab::scala-yaml::0.3.3 org.scalameta::munit::1.3.4 com.lihaoyi::pprint::0.9.6)
XFAIL="interpreter: MatchError on ExprImpl in interpretTree0 (derives YamlCodec)"

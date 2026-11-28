# Parser combinators whose P(...)/~/rep/etc. are inline macros expanded at every call site.
REPO=com-lihaoyi/fastparse
TAG=3.1.1
SOURCES=(fastparse/test/src fastparse/test/src-2.12+ scalaparse/test/src cssparse/test/src pythonparse/test/src)
DEPS=(com.lihaoyi::fastparse::3.1.1 com.lihaoyi::scalaparse::3.1.1 com.lihaoyi::cssparse::3.1.1 com.lihaoyi::pythonparse::3.1.1 com.lihaoyi::utest::0.8.3)
# `parser(_)` on a `[$: P]` context-bound method needs the pre-3.6 context-bound semantics; 3.4-migration still accepts it
SOURCE_LEVEL=3.4-migration

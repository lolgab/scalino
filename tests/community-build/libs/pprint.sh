# TPrint type printer macro and sourcecode-based pprint.log; derivation of the product printer.
REPO=com-lihaoyi/PPrint
TAG=0.9.6
# the package dirs are named test/ too, which the runner only renames in SOURCES paths themselves
# (pprint/test/src/TestMain.scala, a benchmark main, is left out)
SOURCES=(pprint/test/src/test/pprint pprint/test/src-3/test/src/pprint)
DEPS=(com.lihaoyi::pprint::0.9.6 com.lihaoyi::utest::0.8.3)
XFAIL="interpreter: fansi's implicit sourcecode.Name reaches a Splice (an inline def body instead of its expansion)"

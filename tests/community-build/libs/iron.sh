# Refined types: compile-time constraint evaluation (`refine`/autoRefine on literals), constraint implication and error-message macros.
REPO=Iltotore/iron
TAG=v3.4.1
SOURCES=(main/test/src)
DEPS=(io.github.iltotore::iron::3.4.1 com.lihaoyi::utest::0.9.5)
XFAIL="hangs in the inliner's type map (Type.dealias); interpreter: ClassCastException EmptyTree -> Option in moduleConstructor"
TIMEOUT=600 # hangs today; fail in 10 minutes, not 20
SKIP='hangs in the inliner (Type.dealias); run it by name'

# Refined types: compile-time constraint evaluation (`refine`/autoRefine on literals), constraint implication and error-message macros.
REPO=Iltotore/iron
TAG=v3.4.1
SOURCES=(main/test/src)
DEPS=(io.github.iltotore::iron::3.4.1 com.lihaoyi::utest::0.9.5)
XFAIL='one case: an extractor match inside a utest assert is reported as an unreachable case (on the JVM the expansion keeps it reachable)'

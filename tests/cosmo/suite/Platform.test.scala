//> using test.dep org.scalameta::munit::1.2.1
import scala.scalanative.meta.LinktimeInfo
import scala.scalanative.runtime.Platform

// `scalino test --native-target-triple cosmo`: the test-framework probe and the tests run as Cosmopolitan binaries
class PlatformTest extends munit.FunSuite:
  test("linked for Cosmopolitan, running on the OS it reports") {
    assert(LinktimeInfo.isCosmopolitan)
    assert(!LinktimeInfo.isLinux && !LinktimeInfo.isMac && !LinktimeInfo.isWindows)
    val os = System.getProperty("os.name")
    val expected =
      if Platform.isWindows() then "Windows"
      else if Platform.isMac() then "Mac OS X"
      else if Platform.isLinux() then "Linux"
      else os
    assertEquals(os, expected)
  }

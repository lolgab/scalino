//> using test.dep org.scalameta::munit::1.2.1
import scala.scalanative.meta.LinktimeInfo

// `scalino test --native-target-triple universal2-apple-darwin`: the probe and the tests run as universal binaries
class PlatformTest extends munit.FunSuite:
  test("linked for macOS, running on this Mac's architecture") {
    assert(LinktimeInfo.isMac)
    assertEquals(System.getProperty("os.name"), "Mac OS X")
  }

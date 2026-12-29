// Cross-compilation sysroots: the target's libc headers and runtime libraries,
// which clang needs to compile and link Scala Native's C runtime for a
// platform other than the host's. `scalino sysroot build <triple>`
// (SysrootBuild.scala) assembles one from upstream packages into the cache;
// `package` finds it there automatically when given `--native-target-triple`.
//
// Linux targets are musl (linked statically, runs on every distro) or gnu
// (glibc 2.31 from Debian 11, dynamic, runs on any distro with glibc >= 2.31;
// 2.41 from Debian 13 for riscv64, which Debian 11 doesn't have).
// macOS, iOS, tvOS and watchOS targets use a small stand-in for Apple's SDK
// (libSystem stubs + the open source Darwin libc headers), on a Mac too, so a
// build behaves the same on every machine. Windows targets use llvm-mingw's
// mingw-w64 data. FreeBSD, NetBSD and OpenBSD targets use the system's own
// release sets, Android targets Termux's NDK sysroot packages.
//
// `cosmo` is Cosmopolitan libc: one Actually Portable Executable for Linux,
// macOS, Windows and the BSDs, on x86_64 and aarch64 at once
// (`x86_64-unknown-cosmo`/`aarch64-unknown-cosmo`: one architecture only). The
// three share one sysroot, named `cosmo`: Cosmopolitan's headers, libc and
// linker scripts plus its tools (GNU ld, apelink), see SysrootBuild.buildCosmo.

import java.nio.file.{Files, Path, Paths}
import java.nio.charset.StandardCharsets.UTF_8
import ScalinoCli.{die, fail, dist}

object Sysroot:

  /** Targets `build` can assemble a sysroot for. */
  val Supported: List[String] =
    List(
      "x86_64-unknown-linux-musl", "aarch64-unknown-linux-musl",
      "x86_64-unknown-linux-gnu", "aarch64-unknown-linux-gnu",
      "x86_64-apple-darwin", "aarch64-apple-darwin",
      "x86_64-pc-windows-gnu", "aarch64-pc-windows-gnu",
      // 32-bit and RISC-V Linux. armv6: Raspberry Pi 1/Zero (Raspbian's hard float ABI). No 32-bit musl:
      // musl's time_t is 64-bit there, Scala Native's posixlib assumes a C long.
      "riscv64-unknown-linux-musl", "riscv64-unknown-linux-gnu",
      "i686-unknown-linux-gnu", "armv7-unknown-linux-gnueabihf", "armv6-unknown-linux-gnueabihf",
      // Android (API level 24, what Termux builds for)
      "aarch64-linux-android", "x86_64-linux-android", "armv7a-linux-androideabi",
      // the BSDs
      "x86_64-unknown-freebsd", "aarch64-unknown-freebsd",
      "x86_64-unknown-netbsd", "aarch64-unknown-netbsd",
      "x86_64-unknown-openbsd", "aarch64-unknown-openbsd",
      // Apple's other platforms (device and simulator)
      "aarch64-apple-ios", "aarch64-apple-ios-simulator", "x86_64-apple-ios-simulator",
      "aarch64-apple-tvos", "aarch64-apple-tvos-simulator",
      "aarch64-apple-watchos-simulator",
      // Cosmopolitan libc: every OS, both architectures (or one)
      "cosmo", "x86_64-unknown-cosmo", "aarch64-unknown-cosmo",
      // one Mach-O for both Mac architectures: the two darwin sysroots (see `parts`)
      "universal2-apple-darwin")

  /** Cosmopolitan libc targets, which share the sysroot named `cosmo`. */
  def isCosmo(triple: String): Boolean = triple == "cosmo" || triple.endsWith("-unknown-cosmo")

  /** The targets `triple` is linked as: universal2-apple-darwin is a link for each Mac architecture, each with
   *  that target's sysroot and addons (src/LinkDriver.scala joins them). */
  def parts(triple: String): List[String] =
    if triple == "universal2-apple-darwin" then List("x86_64-apple-darwin", "aarch64-apple-darwin") else List(triple)

  /** The name of `triple`'s sysroot directory. */
  def dirName(triple: String): String = if isCosmo(triple) then "cosmo" else triple

  /** Targets the addons (static C libraries, see `Addons`) are built for. */
  val AddonTargets: List[String] = Supported.take(8)

  private def env(name: String): Option[String] = Option(System.getenv(name)).filter(_.nonEmpty)

  /** Where `build` installs. */
  def cacheRoot: Path =
    env("SCALINO_SYSROOT_DIR").map(Paths.get(_)).getOrElse(
      if ScalinoCli.isWindows then
        Paths.get(env("LOCALAPPDATA").getOrElse(Paths.get(System.getProperty("user.home"), "AppData", "Local").toString), "scalino", "sysroots")
      else
        env("XDG_CACHE_HOME").map(Paths.get(_)).getOrElse(Paths.get(env("HOME").getOrElse("."), ".cache")).resolve("scalino").resolve("sysroots")
    )

  /** Everything searched, in order. `<dist>/sysroots` is where OS packages
   *  (deb/rpm/brew) put theirs. */
  def roots: List[Path] = List(cacheRoot, Paths.get(dist).resolve("sysroots")).distinct

  /** Unix-style sysroots have usr/, mingw ones (Windows) <arch>-w64-mingw32/, Cosmopolitan's include/ and bin/. */
  private def looksLikeSysroot(d: Path): Boolean =
    Files.isDirectory(d.resolve("usr")) || Files.isDirectory(d.resolve("generic-w64-mingw32")) ||
      Files.isDirectory(d.resolve("include")) && Files.isDirectory(d.resolve("bin"))

  /** Name of the file `SysrootBuild.build` writes into a sysroot: `BuildInfo.sysrootRecipe` at the time. */
  val StampFile = ".scalino-recipe"

  /** Whether an installed sysroot has everything this scalino links against. One in the cache that was
   *  assembled by another recipe (no stamp, as before the stamp existed, or a different one: a scalino that
   *  adds zlib, libobjc, a header, ...) is rebuilt by `SysrootBuild.build` instead of used. Sysroots from an
   *  OS package (`<dist>/sysroots`) are not scalino's to rebuild, and are taken as they are. */
  def complete(triple: String, d: Path): Boolean =
    if d.getParent != cacheRoot then true
    else
      val stamp = d.resolve(StampFile)
      try Files.isRegularFile(stamp) && new String(Files.readAllBytes(stamp), UTF_8).trim == BuildInfo.sysrootRecipe
      catch case _: java.io.IOException => false

  def find(triple: String): Option[Path] =
    roots.map(_.resolve(dirName(triple))).find(d => looksLikeSysroot(d) && complete(triple, d))

  /** `--native-sysroot <triple>=<dir>` entries for `triples`: what the user
   *  gave, else what's installed, else what `SysrootBuild` assembles on the
   *  spot. Fails for targets it can't build. */
  def resolve(triples: List[String], explicit: List[String]): List[String] =
    val explicitTriples = explicit.map(_.takeWhile(_ != '=')).toSet
    val found = triples.flatMap(parts).distinct.filterNot(explicitTriples).flatMap { t =>
      // An explicit `--native-target-triple` always links against scalino's sysroot, even for the
      // host's own triple, so builds are identical on every machine.
      find(t) match
        case Some(dir) => Some(s"$t=$dir")
        case None if Supported.contains(t) =>
          println(s"no sysroot for $t -- building it (`scalino sysroot build $t`)")
          Some(s"$t=${SysrootBuild.build(t, force = false)}")
        case None => fail(s"no sysroot for $t: pass --native-sysroot $t=<dir> (`scalino sysroot build` supports ${Supported.mkString(", ")})")
    }
    explicit ++ found

  /** The `ld.lld` for a build to `triples`, when one is needed and the system has none on PATH:
   *  GNU ld is single-arch and Apple's ld only exists on a Mac, so every target that isn't the host's own
   *  (and every Linux one) links with lld. Downloaded on first use, like the sysroots. */
  def ensureLld(triples: List[String]): Option[String] =
    val host = Packaging.detectHost()
    val needed = triples.flatMap(parts).filterNot(isCosmo).exists { t =>
      val target = Packaging.hostFromTriple(t)
      // Apple's ld (on a Mac) links for every Apple platform
      val apple = Set("macos", "ios", "tvos", "watchos")
      target != host && !(apple(target.os) && host.os == "macos") || !apple(target.os)
    }
    val onPath = Option(System.getenv("PATH")).getOrElse("").split(java.io.File.pathSeparator).exists(d =>
      d.nonEmpty && List("ld.lld", "ld.lld.exe").exists(n => Files.isExecutable(Paths.get(d, n))))
    if !needed || onPath then None
    else
      println("no ld.lld on PATH -- fetching one")
      SysrootBuild.hostLld(host).map(_.toString)

  // ---- clang for Windows targets ---------------------------------------------

  /** The oldest clang a Windows sysroot's libc++ supports, as libc++ states it in `__configuration/compiler.h`
   *  (`_LIBCPP_CLANG_VER < 2101`, `_LIBCPP_APPLE_CLANG_VER < 2100`): major * 100 + minor, for clang and for
   *  AppleClang. None when the sysroot doesn't say. */
  case class ClangNeed(clang: Int, appleClang: Option[Int])

  def windowsClangNeed(sysroot: Path): Option[ClangNeed] =
    val h = sysroot.resolve("generic-w64-mingw32/include/c++/v1/__configuration/compiler.h")
    val text = try new String(Files.readAllBytes(h), UTF_8) catch case _: java.io.IOException => return None
    def min(name: String) = s"$name < ([0-9]+)".r.findFirstMatchIn(text).map(_.group(1).toInt)
    min("_LIBCPP_CLANG_VER").map(ClangNeed(_, min("_LIBCPP_APPLE_CLANG_VER")))

  private def showVersion(v: Int): String = s"${v / 100}.${v % 100}"

  /** What a clang is, as libc++ sees it when compiling for `triple`: its version macros, and `__VERSION__`. */
  case class ClangVersion(clang: Int, appleClang: Option[Int], description: String):
    def satisfies(n: ClangNeed): Boolean = appleClang match
      case Some(a) => n.appleClang.forall(a >= _)
      case None => clang >= n.clang

  private val probed = scala.collection.mutable.Map.empty[String, Option[ClangVersion]]

  /** Runs `clang` once (per process) to read the macros libc++ checks. None when it doesn't run or isn't clang. */
  def clangVersion(clang: String, triple: String): Option[ClangVersion] = probed.getOrElseUpdate(clang, {
    val (code, out) =
      try ScalinoCli.runCaptureStdout(List(clang, s"--target=$triple", "-x", "c++", "-E", "-dM", "/dev/null"))
      catch case _: java.io.IOException => (1, "")
    def define(name: String): Option[String] =
      out.linesIterator.collectFirst { case l if l.startsWith(s"#define $name ") => l.stripPrefix(s"#define $name ").trim }
    def int(name: String) = define(name).flatMap(_.toIntOption)
    if code != 0 then None
    else for major <- int("__clang_major__"); minor <- int("__clang_minor__") yield
      ClangVersion(major * 100 + minor, int("__apple_build_version__").map(_ / 10000),
        define("__VERSION__").map(_.stripPrefix("\"").stripSuffix("\"")).getOrElse(s"$major.$minor"))
  })

  /** clang and clang++ for each Windows target among `sysroots` (`<triple>=<dir>`) that can't use `pathClang`, the
   *  clang on PATH, because it is missing or older than the sysroot's libc++ supports: llvm-mingw's
   *  (`SysrootBuild.hostClang`), from the release the sysroot was taken from. Only for a build that names no clang
   *  of its own; on a Windows host every build uses llvm-mingw's already (`ScalinoCli.hostClangs`). */
  def windowsClangs(sysroots: List[String], pathClang: Option[String]): Map[String, (String, String)] =
    val windows = sysroots.flatMap { s =>
      s.split("=", 2) match
        case Array(t, d) if Packaging.hostFromTriple(t).os == "windows" => windowsClangNeed(Paths.get(d)).map(n => (t, n))
        case _ => None
    }
    if windows.isEmpty then return Map.empty
    val host = Packaging.detectHost()
    if host.os == "windows" then return Map.empty
    val found = pathClang.map(c => (c, clangVersion(c, windows.head._1)))
    val tooOld = windows.filterNot((_, need) => found.exists(_._2.exists(_.satisfies(need))))
    if tooOld.isEmpty then return Map.empty
    val triples = tooOld.map(_._1).mkString(", ")
    val need = tooOld.map(_._2).maxBy(_.clang)
    val needs = s"clang ${showVersion(need.clang)} or newer"
    val what = found match
      case None => "no clang on PATH"
      case Some((c, None)) => s"$c doesn't run as clang"
      case Some((c, Some(v))) => s"${v.description} at $c is older than the Windows sysroot's libc++ supports ($needs)"
    def cannot(why: String): Nothing =
      fail(s"$triples: $what, and $why. Pass --native-clang and --native-clangpp ($needs, e.g. llvm-mingw's or LLVM's own)")
    if SysrootBuild.llvmMingwHostBuild(host).isEmpty then cannot(s"llvm-mingw has no clang for ${host.triple}")
    println(s"$triples: $what -- compiling with llvm-mingw's clang")
    val (clang, clangpp) = SysrootBuild.hostClang(host).getOrElse(cannot(s"llvm-mingw has no clang for ${host.triple}"))
    if !clangVersion(clang.toString, tooOld.head._1).exists(v => tooOld.forall((_, n) => v.satisfies(n))) then
      cannot(s"llvm-mingw's clang ($clang) doesn't run here")
    tooOld.map((t, _) => t -> (clang.toString, clangpp.toString)).toMap

  // ---- addons: static C libraries ------------------------------------------

  /** Static libraries a sysroot doesn't have, by name, with what links them
   *  through `@link`: an artifact (as `/<artifact>_native` in a classpath path) or, when it has a `/`,
   *  a classpath path fragment.
   *  `scalino sysroot build` installs one under `<root>/addons/<lib>/<triple>`
   *  (lib/, include/, optionally `linkflags`), and `package` hands every
   *  cross target's to the link driver when the classpath has one of these. */
  val Addons: Map[String, List[String]] = Map(
    "openssl" -> List(
      "scala-native-crypto", // com.github.lolgab::scala-native-crypto
      "fs2-core", // fs2.hashing
      "http4s-crypto", // org.http4s::http4s-crypto, behind http4s-core
      "smithy4s-aws-kernel", // com.disneystreaming.smithy4s
      "skunk-core"),
    "idn2" -> List(
      "sttp/model/core_native"), // sttp-model's IDN support (idn2_to_ascii_8z)
    "s2n" -> List(
      "fs2-io"), // fs2.io.net.tls, so also skunk and http4s-ember; not on Windows (upstream has no port)
    "curl" -> List(
      "sttp/client3/core_native", "sttp/client4/core_native", // sttp's curl backend
      "scala-native-loop", "libcurl"),
    "utf8proc" -> List(
      "scala-java-locales")) // java.text.Normalizer; behind skunk-core (saslprep, SCRAM passwords)

  /** Addons a library needs installed and linked with it. */
  def addonDeps(lib: String, triple: String): List[String] = lib match
    case "s2n" => List("openssl")
    case "curl" => if triple.contains("windows") then List("openssl", "idn2") else List("openssl")
    case _ => Nil

  def withDeps(libs: List[String], triple: String): List[String] = (libs ++ libs.flatMap(addonDeps(_, triple))).distinct

  /** Targets a library has no build for: skipped silently, since the link only fails if its code is reached. */
  def addonSupports(lib: String, triple: String): Boolean = !(lib == "s2n" && triple.contains("windows"))

  def addonDir(lib: String, triple: String): Path = cacheRoot.resolve("addons").resolve(lib).resolve(triple)

  def findAddon(lib: String, triple: String): Option[Path] =
    roots.map(_.resolve("addons").resolve(lib).resolve(triple)).find(d => Files.isDirectory(d.resolve("lib")))

  /** The addons `classpath` (jar paths) asks for. */
  def neededAddons(classpath: String): List[String] =
    val entries = classpath.split(java.io.File.pathSeparator).toList.map(_.replace('\\', '/'))
    Addons.toList.sortBy(_._1).collect {
      case (lib, triggers) if entries.exists(e => triggers.exists(t => e.contains(if t.contains("/") then t else s"/${t}_native"))) => lib
    }

  /** `--native-lib-addon <triple>=<dir>` entries: for each target in
   *  `triples`, the addons `classpath` needs, installed on the spot when
   *  missing. */
  def resolveAddons(triples: List[String], classpath: String): List[String] =
    val libs = neededAddons(classpath)
    for
      t <- triples.flatMap(parts).distinct
      if libs.nonEmpty && AddonTargets.contains(t)
      lib <- withDeps(libs, t)
      if addonSupports(lib, t)
    yield
      val dir = findAddon(lib, t).getOrElse {
        println(s"no static $lib for $t -- installing it (`scalino sysroot build $t --with $lib`)")
        SysrootBuild.buildAddon(lib, t, force = false)
      }
      s"$t=$dir"

  def handle(args: Array[String]): Unit =
    args.toList match
      case "build" :: rest =>
        var force = false
        var libs = List.empty[String]
        val triples = List.newBuilder[String]
        var i = 0
        while i < rest.length do
          rest(i) match
            case "--force" => force = true
            case "--with" =>
              if i + 1 >= rest.length then die("sysroot build: --with needs a library name")
              libs = libs :+ rest(i + 1); i += 1
            case o if o.startsWith("-") => die(s"sysroot build: unknown option $o")
            case t => triples += t
          i += 1
        val ts = triples.result().flatMap(parts).distinct
        if ts.isEmpty then die(s"sysroot build: expected a target triple, one of: ${SysrootBuild.Buildable.mkString(", ")}")
        ts.foreach(SysrootBuild.build(_, force))
        ensureLld(ts)
        for t <- ts; l <- withDeps(libs, t) if addonSupports(l, t) do SysrootBuild.buildAddon(l, t, force)
      case List("lld") =>
        val host = Packaging.detectHost()
        SysrootBuild.hostLld(host) match
          case Some(p) => println(p)
          case None => die(s"sysroot lld: no prebuilt lld for ${host.triple}, install lld with your package manager")
      case List("list") =>
        for t <- Supported.filterNot(t => isCosmo(t) && t != "cosmo" || parts(t) != List(t)) do
          println(s"$t  ${find(t).map(_.toString).getOrElse("(not installed -- `scalino sysroot build " + t + "`)")}")
      case List("path", t) =>
        find(t) match
          case Some(p) => println(p)
          case None => die(s"sysroot: $t is not installed")
      case _ => die("usage: scalino sysroot <build <triple>... [--force] [--with <lib>] | lld | list | path <triple>>")

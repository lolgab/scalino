// What scalino takes from llvm-mingw's toolchain release for the machine it runs on, as opposed to the
// target data the Windows sysroots are made of (SysrootBuild.buildWindows): ld.lld for cross links when the
// system has none, clang for Windows targets when the system's is older than the sysroot's libc++ supports,
// and the whole toolchain on a Windows host. Kept out of SysrootBuild.scala, whose text is part of the sysroot
// recipe (BuildInfo.sysrootRecipe): a change here must not make every installed sysroot rebuild.

import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.nio.charset.StandardCharsets.UTF_8
import ScalinoCli.{die, fail}
import SysrootBuild.{download, pin, rm, tar, tarExe}

object LlvmMingw:

  // ---- the minimum clang of a Windows sysroot, and the clang a build uses ----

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
   *  (`hostClang`), from the release the sysroot was taken from. Only for a build that names no clang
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
    if llvmMingwHostBuild(host).isEmpty then cannot(s"llvm-mingw has no clang for ${host.triple}")
    println(s"$triples: $what -- compiling with llvm-mingw's clang")
    val (clang, clangpp) = hostClang(host).getOrElse(cannot(s"llvm-mingw has no clang for ${host.triple}"))
    if !clangVersion(clang.toString, tooOld.head._1).exists(v => tooOld.forall((_, n) => v.satisfies(n))) then
      cannot(s"llvm-mingw's clang ($clang) doesn't run here")
    tooOld.map((t, _) => t -> (clang.toString, clangpp.toString)).toMap

  // ---- lld and clang for macOS and Linux hosts --------------------------------

  /** llvm-mingw's build for a macOS or Linux host: the release name and its checksum. None when it has none. */
  def llvmMingwHostBuild(host: Packaging.Host): Option[(String, String)] =
    val ver = pin("LLVM_MINGW_VERSION")
    val suffixSha = (host.os, host.arch, host.libc) match
      case ("linux", "x86_64", "gnu") => Some(("ubuntu-22.04-x86_64", pin("LLVM_MINGW_SHA256")))
      case ("linux", "aarch64", "gnu") => Some(("ubuntu-22.04-aarch64", pin("LLVM_MINGW_LINUX_AARCH64_SHA256")))
      case ("macos", _, _) => Some(("macos-universal", pin("LLVM_MINGW_MACOS_UNIVERSAL_SHA256")))
      case _ => None
    suffixSha.map((suffix, sha) => (s"llvm-mingw-$ver-ucrt-$suffix", sha))

  /** Where `hostLld` and `hostClang` keep what they take from llvm-mingw's tarball. */
  private def llvmMingwHome(lm: String): Path =
    Sysroot.cacheRoot.resolve("tools").resolve("lld-" + lm.replace("-ucrt-", "-"))

  /** An `ld.lld` that runs on this host, for cross links when the system has none: taken from
   *  llvm-mingw's host tarball and kept in the sysroot cache. None when llvm-mingw has no build for this host. */
  def hostLld(host: Packaging.Host): Option[Path] =
    if host.os == "windows" then return Some(windowsHostToolchain(host).lld)
    val build = llvmMingwHostBuild(host)
    if build.isEmpty then return None
    val (lm, sha) = build.get
    val home = llvmMingwHome(lm)
    val dest = home.resolve("bin").resolve("ld.lld")
    if Files.isExecutable(dest) then return Some(dest)
    val tarball = download(s"https://github.com/mstorsjo/llvm-mingw/releases/download/${pin("LLVM_MINGW_VERSION")}/$lm.tar.xz", s"$lm.tar.xz", sha)
    Files.createDirectories(Sysroot.cacheRoot)
    val work = Files.createTempDirectory(Sysroot.cacheRoot, ".build-lld-")
    try
      // lld links the shared libLLVM next to it (rpath ../lib); its names carry the LLVM version
      val (_, listing) = ScalinoCli.runCaptureStdout(List(tarExe, "-tf", tarball.toString))
      val libLlvm = listing.linesIterator.map(_.trim).filter(l => l.startsWith(s"$lm/lib/libLLVM") && !l.endsWith("/")).toList
      if libLlvm.isEmpty then die(s"sysroot build: no libLLVM in $lm")
      tar((List("-xf", tarball.toString, "-C", work.toString, "--strip-components=1", s"$lm/bin/lld", s"$lm/LICENSE.TXT") ++ libLlvm)*)
      // lld picks its flavor from argv[0], so the extracted `lld` is installed under the name ld.lld
      Files.move(work.resolve("bin/lld"), work.resolve("bin/ld.lld"))
      Files.move(work.resolve("LICENSE.TXT"), work.resolve("llvm-LICENSE.TXT"))
      // a clang `hostClang` put there stays: it links the same libLLVM
      if Files.isDirectory(home) then
        for f <- List("bin/ld.lld", "llvm-LICENSE.TXT") ++ libLlvm.map(m => "lib/" + Paths.get(m).getFileName) do
          Files.createDirectories(home.resolve(f).getParent)
          Files.move(work.resolve(f), home.resolve(f), StandardCopyOption.REPLACE_EXISTING)
      else
        Files.createDirectories(home.getParent)
        Files.move(work, home)
      println(s"installed lld -> $dest")
      Some(dest)
    finally ScalinoCli.deleteRecursively(work)

  /** clang and clang++ that run on this host, from the same llvm-mingw tarball as `hostLld`, installed next to its
   *  ld.lld: for Windows targets when the system's clang is older than the sysroot's libc++ needs (the sysroot
   *  comes from that same llvm-mingw release, so its clang always fits). Only what compiling needs is unpacked:
   *  the driver, the libclang-cpp it links, and the resource dir's headers (compiler-rt comes from the sysroot).
   *  None when llvm-mingw has no build for this host. */
  def hostClang(host: Packaging.Host): Option[(Path, Path)] =
    if host.os == "windows" then
      val tc = windowsHostToolchain(host)
      return Some((tc.clang, tc.clangpp))
    // its libLLVM comes with lld
    val lld = hostLld(host)
    if lld.isEmpty then return None
    val (lm, sha) = llvmMingwHostBuild(host).get
    val home = lld.get.getParent.getParent
    val clang = home.resolve("bin").resolve("clang")
    val clangpp = home.resolve("bin").resolve("clang++")
    if Files.exists(clangpp) then return Some((clang, clangpp))
    val tarball = download(s"https://github.com/mstorsjo/llvm-mingw/releases/download/${pin("LLVM_MINGW_VERSION")}/$lm.tar.xz", s"$lm.tar.xz", sha)
    val work = Files.createTempDirectory(Sysroot.cacheRoot, ".build-clang-")
    try
      val (_, listing) = ScalinoCli.runCaptureStdout(List(tarExe, "-tf", tarball.toString))
      val members = listing.linesIterator.map(_.trim).filter(_.nonEmpty).toList
      // clang and clang++ are symlinks to clang-<major>
      val drivers = members.filter(m => m == s"$lm/bin/clang" || m == s"$lm/bin/clang++" || s"\\Q$lm/bin/clang-\\E[0-9]+".r.matches(m))
      val libs = members.filter(m => m.startsWith(s"$lm/lib/libclang-cpp") && !m.endsWith("/"))
      val resource = members.collectFirst { case m if s"\\Q$lm/lib/clang/\\E[0-9]+/".r.matches(m) => m.stripSuffix("/") }
        .getOrElse(die(s"sysroot build: no lib/clang/<version> in $lm"))
      if drivers.size != 3 || libs.isEmpty then die(s"sysroot build: no clang in $lm")
      tar((List("-xf", tarball.toString, "-C", work.toString, "--strip-components=1", s"$resource/include", s"$resource/share") ++ libs ++ drivers)*)
      // clang++ last: it is what says the install is complete
      val rel = libs.map(_.stripPrefix(s"$lm/")) ++ List(resource.stripPrefix(s"$lm/")) ++
        drivers.map(_.stripPrefix(s"$lm/")).sortBy(_.endsWith("++"))
      for f <- rel do
        rm(home.resolve(f))
        Files.createDirectories(home.resolve(f).getParent)
        Files.move(work.resolve(f), home.resolve(f))
      println(s"installed clang -> $clang")
      Some((clang, clangpp))
    finally ScalinoCli.deleteRecursively(work)

  // ---- Windows host toolchain -----------------------------------------------

  /** What a Windows-hosted scalino compiles and links with. */
  case class HostToolchain(clang: Path, clangpp: Path, lld: Path)

  /** clang, clang++ and ld.lld for a Windows host: no C toolchain is assumed there (the runners'
   *  clang is MSVC-flavoured and older than the mingw libc++ needs), so llvm-mingw's own Windows
   *  build is downloaded on first use and kept in the sysroot cache, like the sysroots. Only what a
   *  build runs is unpacked (clang and its shared libraries, lld, llvm-ar, clang's headers). */
  def windowsHostToolchain(host: Packaging.Host): HostToolchain =
    val ver = pin("LLVM_MINGW_VERSION")
    val sha = host.arch match
      case "x86_64" => pin("LLVM_MINGW_WINDOWS_X86_64_SHA256")
      case "aarch64" => pin("LLVM_MINGW_WINDOWS_AARCH64_SHA256")
      case other => die(s"no llvm-mingw build for a Windows $other host")
    val home = Sysroot.cacheRoot.resolve("tools").resolve(s"llvm-mingw-$ver-windows-${host.arch}")
    val bin = home.resolve("bin")
    val tc = HostToolchain(bin.resolve("clang.exe"), bin.resolve("clang++.exe"), bin.resolve("ld.lld.exe"))
    if Files.exists(tc.clang) && Files.exists(tc.clangpp) && Files.exists(tc.lld) then return tc
    val lm = s"llvm-mingw-$ver-ucrt-${host.arch}"
    val zip = download(s"https://github.com/mstorsjo/llvm-mingw/releases/download/$ver/$lm.zip", s"$lm.zip", sha)
    Files.createDirectories(Sysroot.cacheRoot)
    val work = Files.createTempDirectory(Sysroot.cacheRoot, ".build-toolchain-")
    try
      val (_, listing) = ScalinoCli.runCaptureStdout(List(tarExe, "-tf", zip.toString))
      val members = listing.linesIterator.map(_.trim.replace('\\', '/')).filter(_.nonEmpty).toList
      def inBin(m: String): Option[String] =
        Option(m).filter(_.startsWith(s"$lm/bin/")).map(_.stripPrefix(s"$lm/bin/")).filter(n => n.nonEmpty && !n.contains('/'))
      val SharedLibs = List("libLLVM-", "libclang-cpp", "libc++", "libunwind", "libwinpthread", "libffi", "libzstd", "zlib", "libxml2", "liblzma", "libiconv")
      def wanted(n: String): Boolean =
        n.endsWith(".cfg") ||
          Set("clang.exe", "clang++.exe", "clang-target-wrapper.exe", "ld.lld.exe", "lld.exe", "llvm-ar.exe", "llvm-ranlib.exe", "llvm-wrapper.exe").contains(n) ||
          "clang-[0-9]+\\.exe".r.matches(n) ||
          (n.endsWith(".dll") && SharedLibs.exists(n.startsWith))
      val files = members.flatMap(m => inBin(m).filter(wanted).map(_ => m))
      if !files.exists(_.endsWith("/clang.exe")) then die(s"sysroot build: no bin/clang.exe in $lm.zip")
      tar((List("-xf", zip.toString, "-C", work.toString, "--strip-components=1", s"$lm/LICENSE.TXT", s"$lm/lib/clang") ++ files)*)
      Files.move(work.resolve("LICENSE.TXT"), work.resolve("llvm-LICENSE.TXT"))
      rm(home)
      Files.createDirectories(home.getParent)
      Files.move(work, home)
      println(s"installed the llvm-mingw toolchain -> $home")
      tc
    finally ScalinoCli.deleteRecursively(work)

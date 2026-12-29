// `scalino sysroot build <triple>`: assembles a cross-compilation sysroot on the
// user's machine from upstream packages: musl (Debian
// 13's musl-dev) and gnu (Debian 11's glibc), both with Debian 12's prebuilt
// compiler-rt (and zlib: Alpine's for musl, Debian 11's for gnu), from .debs and .apks; apple (Darwin headers from Zig's source tarball +
// a generated libSystem stub) and windows (llvm-mingw's data dirs). Nothing is
// compiled. Versions and checksums come from versions.env (via
// BuildInfo.sysrootPins).
//
// Also the addons: static C libraries (OpenSSL's libcrypto) a classpath dependency
// links through `@link`, installed next to the sysroots (see `buildAddon`).
//
// Needs only `curl` and `tar` (with xz support) on PATH. Every file is fetched from
// scalino's mirror of the upstream files (a GitHub release, see `download`), then from
// upstream, and checked against the same sha256. Downloads are kept in
// <sysroots>/.sources, or $SCALINO_SYSROOT_SOURCES, so a directory pre-seeded
// with the upstream files works offline.

import java.nio.file.{Files, Path, Paths, StandardCopyOption}
import java.nio.charset.StandardCharsets.UTF_8
import ScalinoCli.{die, dist, runInherited, sha256Hex}

object SysrootBuild:

  val Buildable: List[String] = Sysroot.Supported

  private def snapshot = s"https://snapshot.debian.org/archive/debian/${pin("DEBIAN_SNAPSHOT")}/pool/main"
  private val Raspbian = "https://archive.raspbian.org/raspbian/pool/main"

  private def pin(k: String): String =
    BuildInfo.sysrootPins.getOrElse(k, die(s"sysroot build: internal error, no pinned $k"))

  private def sources: Path =
    Option(System.getenv("SCALINO_SYSROOT_SOURCES")).filter(_.nonEmpty).map(Paths.get(_))
      .getOrElse(Sysroot.cacheRoot.resolve(".sources"))

  /** scalino's copy of every file `download` fetches: the assets of one GitHub release, uploaded by
   *  build/14-mirror-sysroot-sources.sh. Distributions drop a package version when the next one lands
   *  (Alpine keeps one per branch, MSYS2 a few), so a pinned upstream URL stops working sooner or later.
   *  $SCALINO_SYSROOT_MIRROR is another base URL, or `off`. */
  private val DefaultMirror = "https://github.com/lolgab/scalino/releases/download/sysroot-sources"

  private def mirror: Option[String] =
    Option(System.getenv("SCALINO_SYSROOT_MIRROR")).map(_.trim).filter(_.nonEmpty) match
      case Some("off") => None
      case Some(base) => Some(base.stripSuffix("/"))
      case None => Some(DefaultMirror)

  /** $SCALINO_SYSROOT_UPSTREAM=off: only the mirror (what the CI check of the mirror runs with). */
  private def upstreamOn: Boolean = System.getenv("SCALINO_SYSROOT_UPSTREAM") != "off"

  /** The asset name of `name` in the mirror: GitHub rewrites characters like `~` and `+` in asset names. */
  def mirrorName(name: String): String =
    name.map(c => if (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-' then c else '-')

  /** `name`, checked against `sha256`; cached in `sources`. Fetched from the mirror, else from `url`
   *  (upstream): the checksum is the same for both. */
  private def download(url: String, name: String, sha256: String, headers: List[String] = Nil): Path =
    Files.createDirectories(sources)
    val f = sources.resolve(name)
    if Files.exists(f) then
      if sha256Hex(Files.readAllBytes(f)) == sha256 then return f
      Files.delete(f)
    val part = sources.resolve(name + ".part")
    // (url, headers, quiet): a file the mirror lacks is not worth a curl error when upstream is tried next
    val attempts =
      mirror.toList.map(m => (s"$m/${mirrorName(name)}", Nil, upstreamOn)) ++
        (if upstreamOn then List((url, headers, false)) else Nil)
    if attempts.isEmpty then die("sysroot build: SCALINO_SYSROOT_MIRROR and SCALINO_SYSROOT_UPSTREAM are both off")
    var problems = List.empty[String]
    for (u, hs, quiet) <- attempts if !Files.exists(f) do
      println(s"downloading $u")
      val curl = List("curl", if quiet then "-fsL" else "-fsSL", "--retry", "3") ++ hs.flatMap(h => List("-H", h)) ++ List("-o", part.toString, u)
      if runInherited(curl) != 0 then problems = problems :+ s"download failed: $u"
      else
        val actual = sha256Hex(Files.readAllBytes(part))
        if actual == sha256 then Files.move(part, f, StandardCopyOption.REPLACE_EXISTING)
        else problems = problems :+ s"checksum mismatch for $u (expected $sha256, got $actual)"
      Files.deleteIfExists(part)
    if !Files.exists(f) then die(s"sysroot build: ${problems.mkString("; ")} (or put $name in $sources)")
    f

  /** Windows' own bsdtar reads zip, xz and zstd; a `tar` further down PATH (Git's GNU tar) may not. */
  private def tarExe: String =
    if ScalinoCli.isWindows then
      Option(System.getenv("SystemRoot")).map(r => Paths.get(r, "System32", "tar.exe")).filter(Files.exists(_)).map(_.toString).getOrElse("tar")
    else "tar"

  private def tar(args: String*): Unit =
    if runInherited(tarExe :: args.toList) != 0 then die(s"sysroot build: `tar ${args.mkString(" ")}` failed")

  /** Unpacks the data.tar.* member of a Debian package into `into`. */
  private def unpackDeb(deb: Path, into: Path): Unit =
    val b = Files.readAllBytes(deb)
    def ascii(off: Int, len: Int) = new String(b, off, len, "US-ASCII").trim
    if ascii(0, 8) != "!<arch>" then die(s"sysroot build: $deb is not a .deb")
    var i = 8
    while i + 60 <= b.length do
      val name = ascii(i, 16).stripSuffix("/")
      val size = ascii(i + 48, 10).toInt
      val start = i + 60
      if name.startsWith("data.tar") then
        val member = Files.createTempFile(into.getParent, "data", name.stripPrefix("data"))
        try
          Files.write(member, java.util.Arrays.copyOfRange(b, start, start + size))
          Files.createDirectories(into)
          tar("-xf", member.toString, "-C", into.toString)
        finally Files.deleteIfExists(member)
        return
      i = start + size + (size % 2)
    die(s"sysroot build: no data.tar in $deb")

  private def copy(from: Path, to: Path): Unit =
    Files.createDirectories(to.getParent)
    Files.copy(from, to, StandardCopyOption.REPLACE_EXISTING)

  private def addLicense(out: Path, from: Path, name: String): Unit =
    copy(from, out.resolve("LICENSES").resolve(name))

  private def writeReadme(out: Path, triple: String, body: String, what: String = "sysroot"): Unit =
    val dir = Files.createDirectories(out.resolve("LICENSES"))
    val text =
      s"""scalino $what for $triple (built by `scalino sysroot build` from scalino ${BuildInfo.scalinoVersion}).
         |
         |This is NOT part of scalino's own Apache-2.0 licensed code: it is third-party software,
         |each component under its own licence, whose text is in this directory's LICENSES/.
         |
         |$body
         |""".stripMargin
    Files.write(dir.resolve("README"), text.getBytes(UTF_8))

  private def list(dir: Path): List[Path] =
    val s = Files.list(dir)
    try
      val b = List.newBuilder[Path]
      s.forEach(p => b += p)
      b.result().sortBy(_.toString)
    finally s.close()

  private def walk(dir: Path): List[Path] =
    val s = Files.walk(dir)
    try
      val b = List.newBuilder[Path]
      s.forEach(p => b += p)
      b.result()
    finally s.close()

  private def rm(p: Path): Unit = if Files.exists(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) then ScalinoCli.deleteRecursively(p)

  /** Installs the sysroot for `triple` into the cache, building it from upstream. */
  def build(triple: String, force: Boolean): Path =
    if !Buildable.contains(triple) then die(s"sysroot build: unknown target '$triple', one of: ${Buildable.mkString(", ")}")
    // the Cosmopolitan targets share one, see Sysroot.dirName
    val dirName = Sysroot.dirName(triple)
    val dest = Sysroot.cacheRoot.resolve(dirName)
    if Files.isDirectory(dest) && Sysroot.complete(triple, dest) && !force then
      println(s"sysroot $triple already installed at $dest (--force to rebuild)")
      return dest
    if Files.isDirectory(dest) && !Sysroot.complete(triple, dest) then
      println(s"sysroot $triple at $dest was built by another scalino recipe -- rebuilding it")
    Files.createDirectories(Sysroot.cacheRoot)
    val work = Files.createTempDirectory(Sysroot.cacheRoot, s".build-$dirName-")
    try
      val out = work.resolve(s"scalino-sysroot-$dirName")
      Files.createDirectories(out)
      val arch = triple.takeWhile(_ != '-')
      val host = Packaging.hostFromTriple(triple)
      host.os match
        case "cosmo" => buildCosmo(work, out)
        case "linux" if host.isMusl => buildMusl(triple, linuxArch(arch), work, out)
        case "linux" => buildGnu(triple, linuxArch(arch), work, out)
        case "macos" | "ios" | "tvos" | "watchos" => buildApple(triple, work, out)
        case "android" => buildAndroid(triple, work, out)
        case "freebsd" => buildFreeBsd(triple, arch, work, out)
        case "netbsd" => buildNetBsd(triple, arch, work, out)
        case "openbsd" => buildOpenBsd(triple, arch, work, out)
        case _ => buildWindows(triple, arch, work, out)
      Files.write(out.resolve(Sysroot.StampFile), BuildInfo.sysrootRecipe.getBytes(UTF_8))
      rm(dest)
      Files.move(out, dest)
      println(s"installed sysroot $dirName -> $dest")
      dest
    finally ScalinoCli.deleteRecursively(work)

  // ---- Cosmopolitan libc --------------------------------------------------------

  /** The files a `cosmo` sysroot takes from cosmocc's release zip: Cosmopolitan's headers, its libc and startup
   *  objects and linker scripts per architecture, and its tools (GNU ld, `apelink`, `fixupobj`, the APE
   *  loaders). Not its compilers: the host's clang compiles for it (cli's LinkDriver passes it cosmocc's flags).
   *  Only regular files: `ld.bfd` and `ape-aarch64.elf` are symlinks to `ld` and `ape-arm64.elf` in the zip. */
  private def cosmoMember(path: String): Boolean =
    val tools = Set("apelink", "fixupobj", "ape-x86_64.elf", "ape-arm64.elf", "ape-m1.c")
    val lib = Map("x86_64" -> Set("libcosmo.a", "crt.o", "ape.o", "ape.lds"), "aarch64" -> Set("libcosmo.a", "crt.o", "aarch64.lds"))
    path.split('/').toList match
      case "include" :: rest => rest.nonEmpty && !path.endsWith("/")
      case List(arch, "lib", f) => lib.get(arch.stripSuffix("-linux-cosmo")).exists(_.contains(f)) && arch.endsWith("-linux-cosmo")
      case List("bin", f) => tools.contains(f)
      case List("libexec", "gcc", arch, _, "ld") => arch.endsWith("-linux-cosmo")
      case List("LICENSE.gpl3") | List("README.md") => true
      case _ => false

  /** Scala Native's data sections (classes, strings, ...), which ape.lds leaves as orphan sections after .data:
   *  then the x86_64 image's PE header (the one Windows loads) says more file data than there is and `apelink`
   *  rejects it. Inside .data, as ape.lds puts Cosmopolitan's own (before .dataepilogue). */
  private val ScalaNativeSections = List("sn_classlist", "sn_global_objects", "sn_strings", "sn_classinfo")

  private def buildCosmo(work: Path, out: Path): Unit =
    val ver = pin("COSMOCC_VERSION")
    val name = s"cosmocc-$ver.zip"
    val files = zipMembers(s"https://github.com/jart/cosmopolitan/releases/download/$ver/$name", name,
      pin("COSMOCC_ZIP_SIZE").toLong, pin("COSMOCC_MEMBERS_SHA256"), cosmoMember)
    def put(member: String, to: Path): Unit = copy(files.resolve(member), to)
    for f <- walk(files.resolve("include")) if Files.isRegularFile(f) do
      copy(f, out.resolve(files.relativize(f).toString))
    // zlib is part of libcosmo (every name prefixed with _Cz_), its header under third_party/
    Files.write(out.resolve("include/zlib.h"),
      "/* scalino: Cosmopolitan libc's zlib, part of libcosmo.a */\n#include \"third_party/zlib/zlib.h\"\n".getBytes(UTF_8))
    for (arch, fs) <- List("x86_64" -> List("libcosmo.a", "crt.o", "ape.o", "ape.lds"), "aarch64" -> List("libcosmo.a", "crt.o", "aarch64.lds")) do
      val lib = out.resolve(arch).resolve("lib")
      for f <- fs do put(s"$arch-linux-cosmo/lib/$f", lib.resolve(f))
      // the libraries `@link` names that are all in libcosmo: empty archives, as cosmocc has
      for l <- List("c", "m", "dl", "pthread", "rt", "resolv", "crypt", "z") do
        Files.write(lib.resolve(s"lib$l.a"), "!<arch>\n".getBytes(UTF_8))
      val ld = walk(files.resolve("libexec/gcc").resolve(s"$arch-linux-cosmo")).find(_.getFileName.toString == "ld")
        .getOrElse(die(s"sysroot build: no ld for $arch in $name"))
      copy(ld, out.resolve("bin").resolve(s"ld.bfd-$arch"))
    val apeLds = new String(Files.readAllBytes(out.resolve("x86_64/lib/ape.lds")), UTF_8)
    val anchor = "    KEEP(*(.dataepilogue))\n"
    if !apeLds.contains(anchor) then die(s"sysroot build: $name's ape.lds has no `${anchor.trim}` to put Scala Native's sections before")
    val snSections = ScalaNativeSections.map(n => s"    . = ALIGN(8);\n    __start_$n = .;\n    KEEP(*($n))\n    __stop_$n = .;\n").mkString
    // .eh_frame_hdr (the FDE search table libunwind uses, see LinkDriver's --eh-frame-hdr) moved to the start of
    // .rodata: GNU ld writes the table's entries relative to the start of the output section that holds it, so
    // in the middle of .rodata (where ape.lds puts it) every entry points that far past its FDE
    val hdr = "    __eh_frame_hdr_start_actual = .;\n    *(.eh_frame_hdr)\n    __eh_frame_hdr_end_actual = .;\n"
    val rodata = "  .rodata ALIGN(CONSTANT(COMMONPAGESIZE)) : {\n    _rodata = .;\n"
    if !apeLds.contains(hdr) || !apeLds.contains(rodata) then die(s"sysroot build: $name's ape.lds has no .eh_frame_hdr in .rodata to move")
    val lds = apeLds.replace(anchor, snSections + anchor).replace(hdr, "").replace(rodata, rodata + hdr)
    Files.write(out.resolve("x86_64/lib/ape-scalanative.lds"), lds.getBytes(UTF_8))
    val bin = out.resolve("bin")
    for t <- List("apelink", "fixupobj", "ape-x86_64.elf", "ape-m1.c") do put(s"bin/$t", bin.resolve(t))
    put("bin/ape-arm64.elf", bin.resolve("ape-aarch64.elf"))
    // The tools are APE programs: on Windows a PE that needs an .exe name, elsewhere a shell script that `sh` runs
    // (no exec bit needed). clang's --ld-path wants one executable: a wrapper script.
    for arch <- List("x86_64", "aarch64") do
      if ScalinoCli.isWindows then copy(bin.resolve(s"ld.bfd-$arch"), bin.resolve(s"ld.bfd-$arch.exe"))
      else
        val w = bin.resolve(s"ld.bfd-$arch.sh")
        Files.write(w, s"#!/bin/sh\nexec /bin/sh \"$$(dirname \"$$0\")/ld.bfd-$arch\" \"$$@\"\n".getBytes(UTF_8))
        w.toFile.setExecutable(true)
    if ScalinoCli.isWindows then for t <- List("apelink", "fixupobj") do copy(bin.resolve(t), bin.resolve(s"$t.exe"))
    // run through `sh` they still check their own exec bit ("ape error: ... maybe chmod +x")
    else for t <- List("apelink", "fixupobj", "ld.bfd-x86_64", "ld.bfd-aarch64") do bin.resolve(t).toFile.setExecutable(true)
    put("LICENSE.gpl3", out.resolve("LICENSES/binutils-COPYING3"))
    writeReadme(out, "cosmo",
      s"""Components (from the cosmocc $ver release, https://github.com/jart/cosmopolitan):
         |  include/, */lib/          Cosmopolitan libc's headers, libc (libcosmo.a), startup code and linker scripts
         |                            (ISC; it also contains code under the licences of musl, the BSDs, zlib, LLVM's
         |                            libcxx/compiler-rt and others, whose notices libcosmo.a embeds in every
         |                            program: see https://github.com/jart/cosmopolitan/blob/$ver/LICENSE and
         |                            its third_party/ directory).
         |  bin/apelink, bin/fixupobj, bin/ape-*   Cosmopolitan's tools and APE loaders (ISC).
         |  bin/ld.bfd-*              GNU ld from GNU Binutils, cosmocc's build of it (GPL-3.0-or-later, see
         |                            binutils-COPYING3; sources: https://www.gnu.org/software/binutils/).
         |cosmocc's own README is README.cosmocc.md.""".stripMargin)
    put("README.md", out.resolve("LICENSES/README.cosmocc.md"))

  /** The `want`ed members of the zip at `url` (`size` bytes), without downloading all of it: its central directory,
   *  then each run of wanted members, with HTTP range requests (from the mirror, else upstream, as `download`).
   *  Cached in `sources`, under `<name>.members`. `manifestSha256` pins them: the sha256 of their
   *  `<sha256>  <path>` lines, sorted by path (what `sha256sum` prints). */
  private def zipMembers(url: String, name: String, size: Long, manifestSha256: String, want: String => Boolean): Path =
    val dir = sources.resolve(s"$name.members")
    def manifestOf(paths: List[String]): String =
      paths.sorted.map(p => s"${sha256Hex(Files.readAllBytes(dir.resolve(p)))}  $p\n").mkString
    val listFile = dir.resolve(".members")
    if Files.isRegularFile(listFile) then
      val paths = new String(Files.readAllBytes(listFile), UTF_8).linesIterator.filter(_.nonEmpty).toList
      if paths.forall(p => Files.isRegularFile(dir.resolve(p))) && sha256Hex(manifestOf(paths).getBytes(UTF_8)) == manifestSha256 then
        return dir
    rm(dir)
    // (url, quiet): a file the mirror lacks is not worth a curl error when upstream is tried next
    val bases = mirror.toList.map(m => (s"$m/${mirrorName(name)}", upstreamOn)) ++ (if upstreamOn then List((url, false)) else Nil)
    if bases.isEmpty then die("sysroot build: SCALINO_SYSROOT_MIRROR and SCALINO_SYSROOT_UPSTREAM are both off")
    var problems = List.empty[String]
    for (base, quiet) <- bases if !Files.isRegularFile(listFile) do
      try
        println(s"downloading part of $base")
        val paths = fetchZipMembers(base, size, want, dir, quiet)
        val manifest = manifestOf(paths)
        if sha256Hex(manifest.getBytes(UTF_8)) != manifestSha256 then
          problems = problems :+ s"$base: the files differ from the pinned ones (manifest sha256 ${sha256Hex(manifest.getBytes(UTF_8))}, expected $manifestSha256)"
          rm(dir)
        else Files.write(listFile, paths.mkString("", "\n", "\n").getBytes(UTF_8))
      catch case e: java.io.IOException =>
        problems = problems :+ s"$base: ${e.getMessage}"
        rm(dir)
    if !Files.isRegularFile(listFile) then die(s"sysroot build: ${problems.mkString("; ")}")
    dir

  /** Bytes `from` to `to` (inclusive) of `url`. --max-filesize: a server that ignores the range sends it all. */
  private def httpRange(url: String, from: Long, to: Long, part: Path, quiet: Boolean): Array[Byte] =
    val n = to - from + 1
    val curl = List("curl", if quiet then "-fsL" else "-fsSL", "--retry", "3", "--max-filesize", n.toString, "-r", s"$from-$to", "-o", part.toString, url)
    if runInherited(curl) != 0 then throw new java.io.IOException(s"download of bytes $from-$to failed")
    val b = Files.readAllBytes(part)
    Files.delete(part)
    if b.length != n then throw new java.io.IOException(s"asked for $n bytes at $from, got ${b.length}")
    b

  /** Writes the members of the remote zip `url` that `want` picks into `dir`; their paths. A symlink member is
   *  written as a copy of the file it points to, which must be a picked member too. */
  private def fetchZipMembers(url: String, size: Long, want: String => Boolean, dir: Path, quiet: Boolean): List[String] =
    Files.createDirectories(dir)
    val part = dir.resolve(".part")
    def u16(b: Array[Byte], i: Int): Int = (b(i) & 0xff) | (b(i + 1) & 0xff) << 8
    def u32(b: Array[Byte], i: Int): Long = (u16(b, i) | u16(b, i + 2).toLong << 16) & 0xffffffffL
    def u64(b: Array[Byte], i: Int): Long = u32(b, i) | u32(b, i + 4) << 32
    // the end of central directory record: in the last 64 KiB + 22 bytes (it ends with a comment of up to 64 KiB)
    val tailStart = math.max(0L, size - 65557)
    val tail = httpRange(url, tailStart, size - 1, part, quiet)
    val eocd = (tail.length - 22 to 0 by -1).find(i => u32(tail, i) == 0x06054b50L)
      .getOrElse(throw new java.io.IOException("no end of central directory record"))
    // ZIP64 (cosmocc 5's zips): the record's fields are 0xffffffff, the real ones in the ZIP64 end of central
    // directory record, which the locator right before it points to
    val (cdSize, cdOffset) =
      if u32(tail, eocd + 16) != 0xffffffffL && u32(tail, eocd + 12) != 0xffffffffL then (u32(tail, eocd + 12), u32(tail, eocd + 16))
      else
        val loc = eocd - 20
        if loc < 0 || u32(tail, loc) != 0x07064b50L then throw new java.io.IOException("no ZIP64 end of central directory locator")
        val at = u64(tail, loc + 8)
        val rec = if at >= tailStart then java.util.Arrays.copyOfRange(tail, (at - tailStart).toInt, (at - tailStart).toInt + 56)
                  else httpRange(url, at, at + 55, part, quiet)
        if u32(rec, 0) != 0x06064b50L then throw new java.io.IOException("bad ZIP64 end of central directory record")
        (u64(rec, 40), u64(rec, 48))
    val cd =
      if cdOffset >= tailStart then java.util.Arrays.copyOfRange(tail, (cdOffset - tailStart).toInt, (cdOffset - tailStart + cdSize).toInt)
      else httpRange(url, cdOffset, cdOffset + cdSize - 1, part, quiet)
    case class Entry(path: String, method: Int, crc: Long, csize: Long, usize: Long, offset: Long, symlink: Boolean)
    val entries = List.newBuilder[Entry]
    var i = 0
    while i + 46 <= cd.length && u32(cd, i) == 0x02014b50L do
      val n = u16(cd, i + 28)
      // the external attributes' high 16 bits: the Unix mode of a zip made on Unix (S_IFLNK = 0xA000)
      val symlink = u16(cd, i + 4) >> 8 == 3 && (u32(cd, i + 38) >> 16 & 0xf000) == 0xa000
      // sizes and offset that are 0xffffffff come, in this order, from the ZIP64 extra field (id 1)
      var usize = u32(cd, i + 24)
      var csize = u32(cd, i + 20)
      var offset = u32(cd, i + 42)
      val extraEnd = i + 46 + n + u16(cd, i + 30)
      var x = i + 46 + n
      while x + 4 <= extraEnd do
        if u16(cd, x) == 1 then
          var f = x + 4
          if usize == 0xffffffffL then { usize = u64(cd, f); f += 8 }
          if csize == 0xffffffffL then { csize = u64(cd, f); f += 8 }
          if offset == 0xffffffffL then { offset = u64(cd, f); f += 8 }
        x += 4 + u16(cd, x + 2)
      entries += Entry(new String(cd, i + 46, n, UTF_8), u16(cd, i + 10), u32(cd, i + 16), csize, usize, offset, symlink)
      i = extraEnd + u16(cd, i + 32)
    val all = entries.result().sortBy(_.offset)
    // a member's bytes end where the next one's local header starts
    val ends = (all.drop(1).map(_.offset) :+ cdOffset).zip(all).map((end, e) => e.offset -> end).toMap
    val wanted = all.filter(e => !e.path.endsWith("/") && want(e.path))
    // runs of wanted members less than 1 MiB apart: one request each
    val runs = wanted.foldLeft(List.empty[List[Entry]]) {
      case (run :: rest, e) if e.offset - ends(run.head.offset) < (1L << 20) => (e :: run) :: rest
      case (acc, e) => List(e) :: acc
    }.reverse.map(_.reverse)
    val links = List.newBuilder[(Path, String)]
    for run <- runs do
      val from = run.head.offset
      val bytes = httpRange(url, from, ends(run.last.offset) - 1, part, quiet)
      for e <- run do
        val h = (e.offset - from).toInt
        if u32(bytes, h) != 0x04034b50L then throw new java.io.IOException(s"bad local header for ${e.path}")
        val data = h + 30 + u16(bytes, h + 26) + u16(bytes, h + 28)
        val content = e.method match
          case 0 => java.util.Arrays.copyOfRange(bytes, data, data + e.csize.toInt)
          case 8 =>
            val inf = new java.util.zip.Inflater(true)
            try
              inf.setInput(bytes, data, e.csize.toInt)
              val outBytes = new Array[Byte](e.usize.toInt)
              var n = 0
              while n < outBytes.length && !inf.finished() do
                val k = inf.inflate(outBytes, n, outBytes.length - n)
                if k == 0 && (inf.needsInput() || inf.needsDictionary()) then throw new java.io.IOException(s"truncated ${e.path}")
                n += k
              outBytes
            finally inf.end()
          case m => throw new java.io.IOException(s"${e.path}: unsupported compression method $m")
        val crc = new java.util.zip.CRC32()
        crc.update(content, 0, content.length)
        if content.length != e.usize || crc.getValue != e.crc then throw new java.io.IOException(s"${e.path}: corrupt (size or CRC-32 mismatch)")
        val f = dir.resolve(e.path)
        Files.createDirectories(f.getParent)
        if e.symlink then links += f -> new String(content, UTF_8)
        else Files.write(f, content)
    for (f, target) <- links.result() do
      val t = f.getParent.resolve(target).normalize
      if !t.startsWith(dir) || !Files.isRegularFile(t) then throw new java.io.IOException(s"$f: a symlink to $target, which is not one of the files taken")
      Files.copy(t, f)
    wanted.map(_.path)

  /** A Linux architecture as the package sources name it. `rt`: compiler-rt's name for it
   *  (libclang_rt.builtins-<rt>.a), `multiarch`: Debian's directory for the triple's libc. */
  private case class LinuxArch(arch: String, deb: String, alpine: String, rt: String, muslMultiarch: String, gnuMultiarch: String):
    def key: String = deb.toUpperCase
    /** Debian 11 (glibc 2.31) has no riscv64: that one comes from Debian 13. */
    def trixieGlibc: Boolean = deb == "riscv64"
    /** Debian's armhf is ARMv7: ARMv6 (Raspberry Pi 1/Zero) comes from Raspbian, the same packages built for ARMv6. */
    def raspbian: Boolean = arch == "armv6"

  private def linuxArch(arch: String): LinuxArch = arch match
    case "x86_64" => LinuxArch(arch, "amd64", "x86_64", "x86_64", "x86_64-linux-musl", "x86_64-linux-gnu")
    case "aarch64" => LinuxArch(arch, "arm64", "aarch64", "aarch64", "aarch64-linux-musl", "aarch64-linux-gnu")
    case "riscv64" => LinuxArch(arch, "riscv64", "riscv64", "riscv64", "riscv64-linux-musl", "riscv64-linux-gnu")
    case "i686" => LinuxArch(arch, "i386", "x86", "i386", "i386-linux-musl", "i386-linux-gnu")
    case "armv7" => LinuxArch(arch, "armhf", "armv7", "armhf", "arm-linux-musleabihf", "arm-linux-gnueabihf")
    case "armv6" => LinuxArch(arch, "armhf", "armhf", "armhf", "arm-linux-musleabihf", "arm-linux-gnueabihf")
    case other => die(s"sysroot build: no Linux packages for $other")

  /** compiler-rt's builtins and crtbegin/crtend, prebuilt by Debian, into
   *  `out`/resource (where LinkDriver looks). Returns the package version. Debian 12's
   *  libclang-rt-14-dev, or Debian 13's libclang-rt-19-dev for riscv64 (not a Debian 12 architecture). */
  private def installCompilerRt(la: LinuxArch, work: Path, out: Path): String =
    if la.raspbian then return installAlpineCompilerRt(work, out)
    val (major, ver, sha) =
      if la.deb == "riscv64" then ("19", pin("LIBCLANG_RT19_DEB_VERSION"), pin("LIBCLANG_RT19_RISCV64_SHA256"))
      else ("14", pin("LIBCLANG_RT_DEB_VERSION"), pin(s"LIBCLANG_RT_${la.key}_SHA256"))
    val deb = s"libclang-rt-$major-dev_${ver}_${la.deb}.deb"
    val dir = work.resolve("deb-rt")
    unpackDeb(download(s"$snapshot/l/llvm-toolchain-$major/${deb.replace("+", "%2B")}", deb, sha), dir)
    val lib = list(dir.resolve(s"usr/lib/llvm-$major/lib/clang")).headOption.map(_.resolve("lib/linux"))
      .filter(Files.isDirectory(_)).getOrElse(die(s"sysroot build: no compiler-rt in $deb"))
    for f <- List(s"libclang_rt.builtins-${la.rt}.a", s"clang_rt.crtbegin-${la.rt}.o", s"clang_rt.crtend-${la.rt}.o") do
      copy(lib.resolve(f), out.resolve("resource/lib/linux").resolve(f))
    addLicense(out, dir.resolve(s"usr/share/doc/libclang-rt-$major-dev/copyright"), s"debian-libclang-rt-$major-dev-copyright")
    s"libclang-rt-$major-dev $ver"

  /** compiler-rt for ARMv6 with hard float: Raspbian's libclang-rt-14-dev has no builtins, Alpine's armhf
   *  compiler-rt (built for exactly that) does. The builtins and crtbegin/crtend don't depend on the libc. */
  private def installAlpineCompilerRt(work: Path, out: Path): String =
    val ver = pin("COMPILER_RT_ALPINE_VERSION")
    val ex = Files.createDirectories(work.resolve("compiler-rt-apk"))
    val apk = download(s"https://dl-cdn.alpinelinux.org/alpine/${pin("OPENSSL_ALPINE_BRANCH")}/main/armhf/compiler-rt-$ver.apk",
      s"compiler-rt-$ver-armhf.apk", pin("COMPILER_RT_ALPINE_ARMHF_SHA256"))
    tar("-xzf", apk.toString, "-C", ex.toString)
    val rtDir = walk(ex).find(_.getFileName.toString == "libclang_rt.builtins-armhf.a").map(_.getParent)
      .getOrElse(die("sysroot build: no compiler-rt builtins in Alpine's compiler-rt"))
    for f <- List("libclang_rt.builtins-armhf.a", "clang_rt.crtbegin-armhf.o", "clang_rt.crtend-armhf.o") do
      copy(rtDir.resolve(f), out.resolve("resource/lib/linux").resolve(f))
    val llvm = pin("LLVM_LICENSE_VERSION")
    addLicense(out, download(s"https://raw.githubusercontent.com/llvm/llvm-project/llvmorg-$llvm/compiler-rt/LICENSE.TXT",
      s"compiler-rt-LICENSE-$llvm.TXT", pin("COMPILER_RT_LICENSE_SHA256")), "compiler-rt-LICENSE.TXT")
    s"compiler-rt $ver (Alpine ${pin("OPENSSL_ALPINE_BRANCH")} armhf)"

  /** Alpine's static zlib (zlib.h, zconf.h, libz.a) into `out`/usr, for a musl sysroot. */
  private def installAlpineZlib(alpineArch: String, work: Path, out: Path): String =
    val zver = pin("ZLIB_ALPINE_VERSION")
    val zex = Files.createDirectories(work.resolve("zlib-apk"))
    for (pkg, k) <- List("zlib-dev" -> "DEV", "zlib-static" -> "STATIC") do
      val apk = download(s"https://dl-cdn.alpinelinux.org/alpine/${pin("OPENSSL_ALPINE_BRANCH")}/main/$alpineArch/$pkg-$zver.apk",
        s"$pkg-$zver-$alpineArch.apk", pin(s"ZLIB_ALPINE_${k}_${alpineArch.toUpperCase}_SHA256"))
      tar("-xzf", apk.toString, "-C", zex.toString)
    // no libz.so: the link is static, and a shared library there would be preferred
    for f <- List("include/zlib.h", "include/zconf.h", "lib/libz.a") do copy(zex.resolve("usr").resolve(f), out.resolve("usr").resolve(f))
    addZlibLicense(out, out.resolve("usr/include/zlib.h"), work)
    zver

  /** zlib's license, which is the notice at the top of zlib.h (the Alpine packages carry no separate file). */
  private def addZlibLicense(out: Path, header: Path, work: Path): Unit =
    val text = new String(Files.readAllBytes(header), UTF_8)
    val end = text.indexOf("*/")
    if end < 0 then die(s"sysroot build: no license notice at the top of $header")
    val f = work.resolve("zlib-LICENSE")
    Files.write(f, (text.substring(0, end).stripPrefix("/*").trim + "\n").getBytes(UTF_8))
    addLicense(out, f, "zlib-LICENSE")

  // ---- musl ----------------------------------------------------------------

  private def buildMusl(triple: String, la: LinuxArch, work: Path, out: Path): Unit =
    // musl >= 1.2 has a 64-bit time_t on 32-bit architectures too, Scala Native's posixlib a C long one
    if Set("i386", "armhf")(la.deb) then die(s"sysroot build: no musl sysroot for 32-bit $triple (Scala Native assumes a 32-bit time_t, musl's is 64-bit): use the gnu one")
    val ver = pin("MUSL_DEB_VERSION")
    val deb = s"musl-dev_${ver}_${la.deb}.deb"
    unpackDeb(download(s"$snapshot/m/musl/$deb", deb, pin(s"MUSL_DEV_${la.key}_SHA256")), out)
    val rtVer = installCompilerRt(la, work, out)
    addLicense(out, out.resolve("usr/share/doc/musl-dev/copyright"), "debian-musl-dev-copyright")
    // Debian keeps musl in multiarch subdirs, which clang only searches for gnu
    // triples: flatten to usr/include and usr/lib.
    for sub <- List("usr/include", "usr/lib") do
      val multiarch = out.resolve(sub).resolve(la.muslMultiarch)
      if Files.isDirectory(multiarch) then
        for p <- list(multiarch) do Files.move(p, out.resolve(sub).resolve(p.getFileName))
        Files.delete(multiarch)
    // musl-gcc wrapper, docs: the link never reads them.
    for d <- List("usr/bin", "usr/share") do rm(out.resolve(d))
    // zlib (javalib's java.util.zip, `@link("z")`): musl has none. Alpine's static build, not Debian's, whose
    // libz.a calls glibc's fortified functions (__snprintf_chk...). Installed after the flattening above.
    val zver = installAlpineZlib(la.alpine, work, out)
    writeReadme(out, triple,
      s"""Components (Debian 13 packages from snapshot.debian.org, files moved from the multiarch
         |directories to usr/include and usr/lib, otherwise unmodified):
         |  musl-dev $ver   musl libc (MIT; a few files under other permissive licences, see
         |                  debian-musl-dev-copyright), linked statically into binaries built against it.
         |                  Source: https://musl.libc.org, https://tracker.debian.org/pkg/musl
         |zlib-dev, zlib-static $zver (Alpine ${pin("OPENSSL_ALPINE_BRANCH")})  zlib.h, zconf.h and libz.a built for musl (java.util.zip): zlib
         |                  license, see zlib-LICENSE. Source: https://zlib.net, https://pkgs.alpinelinux.org/package/${pin("OPENSSL_ALPINE_BRANCH")}/main/${la.alpine}/zlib
         |$rtVer  compiler-rt builtins and crtbegin/crtend (resource/): Apache-2.0 with LLVM
         |                  Exceptions, see debian-libclang-rt-*-copyright. Source: https://github.com/llvm/llvm-project""".stripMargin)

  // ---- gnu -----------------------------------------------------------------

  private def buildGnu(triple: String, la: LinuxArch, work: Path, out: Path): Unit =
    // Debian 11 (glibc 2.31) from archive.debian.org; riscv64 from Debian 13 (glibc 2.41), on snapshot.debian.org
    val (glibc, linux, zver, release) =
      if la.trixieGlibc then (pin("GLIBC13_DEB_VERSION"), pin("LINUX_LIBC_DEV13_VERSION"), pin("ZLIB_DEBIAN13_VERSION"), "Debian 13")
      else if la.raspbian then (pin("RASPBIAN_GLIBC_VERSION"), pin("RASPBIAN_LINUX_LIBC_DEV_VERSION"), pin("ZLIB_DEBIAN_VERSION"), "Raspbian 11 (ARMv6 builds of Debian 11's)")
      else (pin("GLIBC_DEB_VERSION"), pin("LINUX_LIBC_DEV_VERSION"), pin("ZLIB_DEBIAN_VERSION"), "Debian 11")
    val base = if la.trixieGlibc then snapshot else if la.raspbian then Raspbian else "https://archive.debian.org/debian/pool/main"
    val key = la.key
    val sha = (k: String) => pin(
      if la.trixieGlibc then k.replace("GLIBC_", "GLIBC13_").replace("ZLIB_DEBIAN_", "ZLIB_DEBIAN13_")
      else if la.raspbian then "RASPBIAN_" + k.stripSuffix(s"_${key}_SHA256").stripPrefix("GLIBC_") + "_SHA256"
      else k)
    // the source cache is shared: Raspbian's files have Debian's names
    val prefix = if la.raspbian then "raspbian-" else ""
    // Debian 13's linux-libc-dev is Architecture: all (every architecture's asm/ headers in one package)
    val linuxDeb = if la.trixieGlibc then s"linux-libc-dev_${linux}_all.deb" else s"linux-libc-dev_${linux}_${la.deb}.deb"
    val linuxSha = if la.trixieGlibc then pin("LINUX_LIBC_DEV13_ALL_SHA256") else sha(s"LINUX_LIBC_DEV_${key}_SHA256")
    val debs = List(
      (s"libc6_${glibc}_${la.deb}.deb", s"$base/g/glibc", sha(s"GLIBC_LIBC6_${key}_SHA256")),
      (s"libc6-dev_${glibc}_${la.deb}.deb", s"$base/g/glibc", sha(s"GLIBC_LIBC6_DEV_${key}_SHA256")),
      (linuxDeb, s"$base/l/linux", linuxSha))
    for (f, dir, sha) <- debs do unpackDeb(download(s"$dir/${f.replace("+", "%2B")}", prefix + f, sha), out)
    if la.trixieGlibc then
      // the other architectures' asm/ headers from the all-architectures linux-libc-dev
      for d <- list(out.resolve("usr/include")) if d.getFileName.toString.contains("-linux-") && d.getFileName.toString != la.gnuMultiarch do rm(d)
      // merged /usr: the packages only have usr/lib, but libc.so's linker script names /lib/... (base-files' symlink)
      if !Files.exists(out.resolve("lib"), java.nio.file.LinkOption.NOFOLLOW_LINKS) then Files.createSymbolicLink(out.resolve("lib"), Paths.get("usr/lib"))

    val rtVer = installCompilerRt(la, work, out)

    // zlib (javalib's java.util.zip, `@link("z")`): the same Debian release's, whose libz.a calls the same glibc as libc6 above.
    // Only the header and the static library, not the libz.so symlink: the binaries gain no runtime dependency.
    val zdeb = s"zlib1g-dev_${zver}_${la.deb}.deb"
    val zdir = work.resolve("deb-zlib")
    unpackDeb(download(s"$base/z/zlib/${zdeb.replace("+", "%2B")}", prefix + zdeb, sha(s"ZLIB_DEBIAN_${key}_SHA256")), zdir)
    val zlibHeaders = List("zlib.h", "zconf.h").map(h =>
      List(s"usr/include/$h", s"usr/include/${la.gnuMultiarch}/$h").find(f => Files.exists(zdir.resolve(f)))
        .getOrElse(die(s"sysroot build: no $h in $zdeb")))
    for f <- zlibHeaders :+ s"usr/lib/${la.gnuMultiarch}/libz.a" do copy(zdir.resolve(f), out.resolve(f))
    addLicense(out, zdir.resolve("usr/share/doc/zlib1g-dev/copyright"), "debian-zlib1g-dev-copyright")

    // libatomic (32-bit only): LLVM turns 64-bit atomics it can't inline there into __atomic_* calls, which
    // compiler-rt's builtins don't have. GCC's static libatomic.a, so binaries gain no runtime dependency.
    val gccVer = if la.raspbian then pin("RASPBIAN_LIBGCC_VERSION") else pin("LIBGCC_DEB_VERSION")
    val atomic = if Set("i386", "armhf")(la.deb) then
      val gdeb = s"libgcc-10-dev_${gccVer}_${la.deb}.deb"
      val gdir = work.resolve("deb-libgcc")
      val gbase = if la.raspbian then Raspbian else "https://archive.debian.org/debian/pool/main"
      unpackDeb(download(s"$gbase/g/gcc-10/${gdeb.replace("+", "%2B")}", prefix + gdeb, sha(s"LIBGCC_DEV_${key}_SHA256")), gdir)
      val a = walk(gdir.resolve("usr/lib/gcc")).find(_.getFileName.toString == "libatomic.a").getOrElse(die(s"sysroot build: no libatomic.a in $gdeb"))
      copy(a, out.resolve(s"usr/lib/${la.gnuMultiarch}/libatomic.a"))
      true
    else false

    // Debian's dev symlinks are absolute (/lib/...): make them relative so they
    // resolve inside the sysroot.
    for p <- walk(out) if Files.isSymbolicLink(p) do
      val target = Files.readSymbolicLink(p)
      if target.isAbsolute then
        val inside = out.resolve(target.toString.dropWhile(_ == '/'))
        Files.delete(p)
        Files.createSymbolicLink(p, p.getParent.relativize(inside))
    for pkg <- List("libc6", "libc6-dev", "linux-libc-dev") do
      val c = out.resolve(s"usr/share/doc/$pkg/copyright")
      if Files.exists(c) then addLicense(out, c, s"debian-$pkg-copyright")
    for d <- List("etc", "usr/share", s"usr/lib/${la.gnuMultiarch}/gconv", "usr/libexec", "usr/bin", "usr/sbin", "sbin") do rm(out.resolve(d))
    val upstreamGlibc = glibc.takeWhile(_ != '-')
    val pool =
      if la.trixieGlibc then "https://snapshot.debian.org/package/glibc/" + glibc.replace("+", "%2B") + "/"
      else if la.raspbian then s"$Raspbian/g/glibc/"
      else "https://archive.debian.org/debian/pool/main/g/glibc/"
    writeReadme(out, triple,
      s"""Components (unmodified $release packages):
         |  libc6, libc6-dev $glibc   the GNU C Library, LGPL-2.1-or-later (some files under other
         |                                         licences, see debian-*-copyright). Binaries built against this
         |                                         link it dynamically.
         |  linux-libc-dev $linux Linux kernel UAPI headers, GPL-2.0 WITH Linux-syscall-note.
         |  zlib1g-dev $zver  zlib.h, zconf.h and the static libz.a (java.util.zip), linked into binaries:
         |                                         zlib license, see debian-zlib1g-dev-copyright.${if atomic then s"""
         |  libgcc-10-dev $gccVer  only libatomic.a (64-bit atomics on 32-bit), linked into binaries: GPL-3.0-or-later
         |                                         WITH GCC-exception-3.1 (the GCC Runtime Library Exception).""" else ""}
         |Corresponding source, as the LGPL asks for (written offer; valid for as long as these are served):
         |  $pool  (glibc_$upstreamGlibc.orig.tar.xz, glibc_$glibc.debian.tar.xz, glibc_$glibc.dsc)
         |  ${if la.raspbian then s"$Raspbian/l/linux/" else s"https://snapshot.debian.org/package/linux/${linux.replace("+", "%2B")}/"}
         |$rtVer  compiler-rt builtins and crtbegin/crtend (resource/): Apache-2.0 with LLVM
         |                                         Exceptions, see *libclang-rt-*-copyright / compiler-rt-LICENSE.TXT. Source: https://github.com/llvm/llvm-project""".stripMargin)

  // ---- apple ---------------------------------------------------------------

  private val ZlibSymbols =
    ("adler32 adler32_combine adler32_z compress compress2 compressBound crc32 crc32_combine crc32_z deflate deflateBound " +
     "deflateCopy deflateEnd deflateGetDictionary deflateInit2_ deflateInit_ deflateParams deflatePending deflatePrime " +
     "deflateReset deflateResetKeep deflateSetDictionary deflateSetHeader deflateTune get_crc_table gzbuffer gzclearerr " +
     "gzclose gzclose_r gzclose_w gzdirect gzdopen gzeof gzerror gzflush gzfread gzfwrite gzgetc gzgets gzoffset gzopen " +
     "gzopen64 gzprintf gzputc gzputs gzread gzrewind gzseek gzseek64 gzsetparams gztell gztell64 gzungetc gzvprintf gzwrite " +
     "inflate inflateBack inflateBackEnd inflateBackInit_ inflateCopy inflateEnd inflateGetDictionary inflateGetHeader " +
     "inflateInit2_ inflateInit_ inflateMark inflatePrime inflateReset inflateReset2 inflateResetKeep inflateSetDictionary " +
     "inflateSync inflateSyncPoint inflateUndermine inflateValidate uncompress uncompress2 zError zlibCompileFlags zlibVersion"
    ).split(' ').toList

  private def readLines(p: Path): List[String] =
    if !Files.exists(p) then die(s"sysroot build: $p is missing (a scalino install without share/sysroot?)")
    new String(Files.readAllBytes(p), UTF_8).linesIterator.toList

  /** A libSystem-style stub: the symbol names the Darwin headers declare, see
   *  build/gen-libsystem-symbols.py. Same output as the script's. */
  private def symbolsTbd(installName: String, currentVersion: Int, prefix: String, withExtra: Boolean, tbdTargets: List[String]): String =
    val data = Paths.get(dist).resolve("share").resolve("sysroot")
    val extra =
      if withExtra then readLines(data.resolve("libsystem-symbols-extra.txt")).map(_.trim).filter(l => l.nonEmpty && !l.startsWith("#")).toSet
      else Set.empty[String]
    def load(arch: String) = readLines(data.resolve(s"$prefix-symbols-$arch.txt")).map(_.trim).filter(_.startsWith("_")).toSet
    // iOS, tvOS and watchOS have the same libSystem as macOS, give or take the few macOS-only calls no
    // program for them uses: the macOS lists of the same architecture stand in for theirs.
    val bySymbols = tbdTargets.map(t => t -> (load(if t.startsWith("x86_64") then "x86_64" else "arm64") ++ extra))
    val groups = bySymbols match
      case List((a, x), (b, y)) => List((s"$a, $b", x & y), (a, x -- y), (b, y -- x))
      case List((a, x)) => List((a, x))
      case _ => die("sysroot build: internal error, one or two tbd targets expected")
    val sb = new StringBuilder
    sb ++= s"--- !tapi-tbd\ntbd-version:     4\ntargets:         [ ${tbdTargets.mkString(", ")} ]\n"
    sb ++= s"install-name:    '$installName'\ncurrent-version: $currentVersion\ncompatibility-version: 1\nexports:\n"
    for (targets, syms) <- groups if syms.nonEmpty do
      sb ++= s"  - targets:         [ $targets ]\n    symbols:         [ ${syms.toList.sorted.mkString(", ")} ]\n"
    sb ++= "...\n"
    sb.toString

  private def libSystemTbd(targets: List[String]): String = symbolsTbd("/usr/lib/libSystem.B.dylib", 1351, "libsystem", withExtra = true, targets)

  /** The `targets:` of the stubs for an Apple triple, in the tbd format's spelling (arm64-ios-simulator...). */
  private def tbdTargets(triple: String): List[String] =
    val h = Packaging.hostFromTriple(triple)
    if h.os == "macos" then List("x86_64-macos", "arm64-macos")
    else List(s"${if h.arch == "aarch64" then "arm64" else h.arch}-${h.os}${if h.libc.nonEmpty then "-" + h.libc else ""}")

  /** libobjc.tbd: the Objective-C runtime's functions (objc/runtime.h, objc/message.h), so a program that
   *  calls objc_msgSend and friends and `dlopen`s the frameworks links without Apple's SDK. */
  private def libObjcTbd(targets: List[String]): String = symbolsTbd("/usr/lib/libobjc.A.dylib", 228, "libobjc", withExtra = false, targets)

  /** XNU's sys/posix_sem.h, reduced to the one macro Scala Native uses (the maximum length of a POSIX semaphore name). */
  private val PosixSemH =
    """#ifndef _SYS_POSIX_SEM_H_
      |#define _SYS_POSIX_SEM_H_
      |#define PSEMNAMLEN 31
      |#endif
      |""".stripMargin

  private def buildApple(triple: String, work: Path, out: Path): Unit =
    val zig = pin("ZIG_VERSION")
    val tarball = download(s"https://ziglang.org/download/$zig/zig-$zig.tar.xz", s"zig-$zig.tar.xz", pin("ZIG_SHA256"))
    val b = Files.createDirectories(work.resolve("zig"))
    tar("-xf", tarball.toString, "-C", b.toString, "--strip-components=1", s"zig-$zig/LICENSE", s"zig-$zig/lib/libc/include/any-darwin-any")
    val lib = Files.createDirectories(out.resolve("usr/lib"))
    Files.move(b.resolve("lib/libc/include/any-darwin-any"), out.resolve("usr/include"))
    val tbd = lib.resolve("libSystem.tbd")
    val targets = tbdTargets(triple)
    Files.write(tbd, libSystemTbd(targets).getBytes(UTF_8))
    // Scala Native links -lpthread -ldl -lm (-lc): on macOS those are all libSystem.
    for l <- List("c", "m", "pthread", "dl") do Files.copy(tbd, lib.resolve(s"lib$l.tbd"))
    // -lobjc (the Objective-C runtime: objc_msgSend, objc_getClass, ...): a stub for /usr/lib/libobjc.A.dylib.
    Files.write(lib.resolve("libobjc.tbd"), libObjcTbd(targets).getBytes(UTF_8))
    // Zig's libc has no sys/posix_sem.h; the commix GC (gc/commix/Phase.c) includes it for PSEMNAMLEN only.
    Files.write(out.resolve("usr/include/sys/posix_sem.h"), PosixSemH.getBytes(UTF_8))
    // -lz (java.util.zip): zlib's public API, a stub for /usr/lib/libz.1.dylib.
    val z =
      s"""--- !tapi-tbd
         |tbd-version:     4
         |targets:         [ ${targets.mkString(", ")} ]
         |install-name:    '/usr/lib/libz.1.dylib'
         |current-version: 1.2.12
         |exports:
         |  - targets:         [ ${targets.mkString(", ")} ]
         |    symbols:         [ ${ZlibSymbols.map("_" + _).mkString(", ")} ]
         |...
         |""".stripMargin
    Files.write(lib.resolve("libz.tbd"), z.getBytes(UTF_8))
    addLicense(out, b.resolve("LICENSE"), "zig-LICENSE-MIT")
    writeReadme(out, triple,
      s"""Components:
         |  usr/include/**   Darwin libc headers (Apple open source: mostly the Apple Public Source License,
         |                   some BSD-style), unmodified, from the Zig project's lib/libc (zig-$zig,
         |                   MIT, see zig-LICENSE-MIT). Each header keeps its own licence notice.
         |  usr/lib/libSystem.tbd, libc/libm/libpthread/libdl.tbd
         |                   generated by scalino (build/gen-libsystem-symbols.py): the names of the functions
         |                   and variables those headers declare, as a linker stub for
         |                   /usr/lib/libSystem.B.dylib. Symbol names only; not taken from Apple's SDK.
         |  usr/lib/libobjc.tbd generated by scalino (build/gen-libsystem-symbols.py --only objc): the names of the
         |                   functions the objc/ headers declare, as a linker stub for /usr/lib/libobjc.A.dylib.
         |                   Symbol names only; not taken from Apple's SDK.
         |  usr/lib/libz.tbd generated by scalino from zlib's public API (symbol names only).
         |  usr/include/sys/posix_sem.h written by scalino: only PSEMNAMLEN (31), the one macro Scala Native's
         |                   commix GC takes from XNU's header, which Zig's libc lacks.
         |Source of the headers: https://github.com/apple-oss-distributions (Libc, xnu, ...).""".stripMargin)

  // ---- BSDs ----------------------------------------------------------------

  /** A BSD sysroot from the system's own release sets: headers, crt objects and the libraries in /lib and
   *  /usr/lib (shared ones, which binaries link dynamically, and static ones such as libgcc.a or
   *  libcompiler_rt.a, the compiler runtime the BSD's clang driver asks for). Everything else in the sets
   *  (programs, profiled libraries, subdirectories of /usr/lib) is left out. */
  private def bsdSysroot(sets: List[(Path, List[String])], work: Path, out: Path): Unit =
    val ex = Files.createDirectories(work.resolve("sets"))
    for (set, members) <- sets do tar(List("-xf", set.toString, "-C", ex.toString) ++ members*)
    // Shared libraries are what binaries link (dynamically); a static archive only when no shared library has
    // its name (libgcc.a, libc_nonshared.a, libcompiler_rt.a...). FreeBSD's libprivate* are not for linking.
    val sharedBases = List(ex.resolve("lib"), ex.resolve("usr/lib")).filter(Files.isDirectory(_)).flatMap(list)
      .map(_.getFileName.toString).filter(_.contains(".so")).map(n => n.substring(0, n.indexOf(".so"))).toSet
    def wanted(name: String): Boolean =
      (name.endsWith(".o") || name.contains(".so") ||
        name.endsWith(".a") && !name.endsWith("_p.a") && !name.endsWith("_pic.a") && !sharedBases(name.stripSuffix(".a"))) &&
        !name.startsWith("libLLVM") && !name.startsWith("libclang") && !name.startsWith("liblldb") && !name.startsWith("libprivate")
    Files.move(ex.resolve("usr/include"), Files.createDirectories(out.resolve("usr")).resolve("include"))
    for dir <- List("lib", "usr/lib") if Files.isDirectory(ex.resolve(dir)) do
      val to = Files.createDirectories(out.resolve(dir))
      for f <- list(ex.resolve(dir)) if wanted(f.getFileName.toString) && !Files.isDirectory(f, java.nio.file.LinkOption.NOFOLLOW_LINKS) do
        Files.move(f, to.resolve(f.getFileName))
    // absolute symlinks (/lib/libc.so.7) resolve inside the sysroot only when made relative
    for p <- walk(out) if Files.isSymbolicLink(p) do
      val target = Files.readSymbolicLink(p)
      if target.isAbsolute then
        Files.delete(p)
        Files.createSymbolicLink(p, p.getParent.relativize(out.resolve(target.toString.dropWhile(_ == '/'))))

  private def bsdArch(os: String, arch: String): String = (os, arch) match
    case ("freebsd", "x86_64") => "amd64"
    case ("freebsd", "aarch64") => "arm64/aarch64"
    case ("netbsd", "x86_64") => "amd64"
    case ("netbsd", "aarch64") => "evbarm-aarch64"
    case ("openbsd", "x86_64") => "amd64"
    case ("openbsd", "aarch64") => "arm64"
    case _ => die(s"sysroot build: no $os release for $arch")

  private def bsdShaKey(arch: String): String = if arch == "x86_64" then "AMD64" else "ARM64"

  private def buildFreeBsd(triple: String, arch: String, work: Path, out: Path): Unit =
    val ver = pin("FREEBSD_VERSION")
    val a = bsdArch("freebsd", arch)
    val base = download(s"https://download.freebsd.org/releases/$a/$ver-RELEASE/base.txz",
      s"freebsd-$ver-RELEASE-${a.replace('/', '-')}-base.txz", pin(s"FREEBSD_BASE_${bsdShaKey(arch)}_SHA256"))
    bsdSysroot(List(base -> List("./COPYRIGHT", "./usr/include", "./usr/lib", "./lib")), work, out)
    addLicense(out, work.resolve("sets/COPYRIGHT"), "freebsd-COPYRIGHT")
    writeReadme(out, triple,
      s"""Components: headers, crt objects and libraries (/lib, /usr/lib) from FreeBSD $ver-RELEASE's base.txz
         |(https://download.freebsd.org/releases/$a/$ver-RELEASE/), unmodified. FreeBSD is BSD-licensed, with
         |some components under other licences (see freebsd-COPYRIGHT and each header's notice). Binaries built
         |against it link FreeBSD's libc dynamically and run on FreeBSD $ver and later.
         |Source: https://cgit.freebsd.org/src/ (tag release/$ver.0)""".stripMargin)

  private def buildNetBsd(triple: String, arch: String, work: Path, out: Path): Unit =
    val ver = pin("NETBSD_VERSION")
    val a = bsdArch("netbsd", arch)
    // base: /lib and /usr/lib's shared libraries, and the usr/include/machine symlink; comp: headers, crt objects,
    // static libraries
    val sets = List("base" -> List("./lib", "./usr/lib", "./usr/include/machine"), "comp" -> List("./usr/include", "./usr/lib")).map((set, members) =>
      download(s"https://archive.netbsd.org/pub/NetBSD-archive/NetBSD-$ver/$a/binary/sets/$set.tar.xz",
        s"netbsd-$ver-$a-$set.tar.xz", pin(s"NETBSD_${set.toUpperCase}_${bsdShaKey(arch)}_SHA256")) -> members)
    bsdSysroot(sets, work, out)
    writeReadme(out, triple,
      s"""Components: headers, crt objects and libraries (/lib, /usr/lib) from NetBSD $ver's base and comp sets
         |(https://archive.netbsd.org/pub/NetBSD-archive/NetBSD-$ver/$a/binary/sets/), unmodified. NetBSD is
         |BSD-licensed, with some components under other licences: each file carries its own notice (the sets
         |have no combined licence file; see https://www.netbsd.org/about/redistribution.html).
         |Binaries built against it link NetBSD's libc dynamically and run on NetBSD $ver and later.
         |Source: https://archive.netbsd.org/pub/NetBSD-archive/NetBSD-$ver/source/sets/""".stripMargin)

  private def buildOpenBsd(triple: String, arch: String, work: Path, out: Path): Unit =
    val ver = pin("OPENBSD_VERSION")
    val short = ver.replace(".", "")
    val a = bsdArch("openbsd", arch)
    val sets = List("base" -> List("./usr/lib"), "comp" -> List("./usr/include", "./usr/lib")).map((set, members) =>
      download(s"https://cdn.openbsd.org/pub/OpenBSD/$ver/$a/$set$short.tgz",
        s"openbsd-$ver-$a-$set$short.tgz", pin(s"OPENBSD_${set.toUpperCase}_${bsdShaKey(arch)}_SHA256")) -> members)
    bsdSysroot(sets, work, out)
    // OpenBSD's own linker picks the newest libfoo.so.X.Y for -lfoo, lld wants a libfoo.so: point one at it
    val lib = out.resolve("usr/lib")
    val versioned = "(lib.+)\\.so\\.(\\d+)\\.(\\d+)".r
    val newest = list(lib).map(_.getFileName.toString).collect { case n @ versioned(base, maj, min) => (base, (maj.toInt, min.toInt), n) }
      .groupBy(_._1).map { case (base, vs) => base -> vs.maxBy(_._2)._3 }
    for (base, file) <- newest if !Files.exists(lib.resolve(s"$base.so"), java.nio.file.LinkOption.NOFOLLOW_LINKS) do
      Files.createSymbolicLink(lib.resolve(s"$base.so"), Paths.get(file))
    writeReadme(out, triple,
      s"""Components: headers, crt objects and libraries (/usr/lib) from OpenBSD $ver's base and comp sets
         |(https://cdn.openbsd.org/pub/OpenBSD/$ver/$a/), unmodified, plus unversioned libfoo.so symlinks for lld.
         |OpenBSD is ISC/BSD-licensed, with some components under other licences: each file carries its own
         |notice (see https://www.openbsd.org/policy.html).
         |OpenBSD changes its libraries' ABI between releases: binaries built against this run on OpenBSD $ver.
         |Source: https://cdn.openbsd.org/pub/OpenBSD/$ver/src.tar.gz, sys.tar.gz""".stripMargin)

  // ---- android -------------------------------------------------------------

  /** Android, as Termux builds for it (API level 24): the NDK's bionic headers and libraries as Termux
   *  packages them. `ndk-sysroot` has the headers (every architecture's, so one is enough), `ndk-multilib`
   *  the libraries (stubs of the system's libc.so, libm.so, libdl.so..., crt objects) and compiler-rt's
   *  builtins for every architecture, and Termux's zlib the libz.so programs find in Termux's prefix. */
  private def buildAndroid(triple: String, work: Path, out: Path): Unit =
    val arch = triple.takeWhile(_ != '-')
    val (ma, termuxArch, rtArch) = arch match
      case "aarch64" => ("aarch64-linux-android", "aarch64", "aarch64")
      case "x86_64" => ("x86_64-linux-android", "x86_64", "x86_64")
      case "armv7a" => ("arm-linux-androideabi", "arm", "arm")
      case other => die(s"sysroot build: no Android packages for $other")
    val repo = "https://packages.termux.dev/apt/termux-main/pool/main"
    val ndk = pin("TERMUX_NDK_VERSION")
    def termuxDeb(path: String, file: String, sha: String, into: Path): Path =
      unpackDeb(download(s"$repo/$path/$file", s"termux-$file", sha), into)
      into.resolve("data/data/com.termux/files/usr")
    val sysroot = termuxDeb("n/ndk-sysroot", s"ndk-sysroot_${ndk}_aarch64.deb", pin("TERMUX_NDK_SYSROOT_AARCH64_SHA256"), work.resolve("ndk-sysroot"))
    val multilib = termuxDeb("n/ndk-multilib", s"ndk-multilib_${ndk}_all.deb", pin("TERMUX_NDK_MULTILIB_SHA256"), work.resolve("ndk-multilib"))
    val zver = pin("TERMUX_ZLIB_VERSION")
    val zlib = termuxDeb("z/zlib", s"zlib_${zver}_$termuxArch.deb", pin(s"TERMUX_ZLIB_${termuxArch.toUpperCase}_SHA256"), work.resolve("zlib"))
    val usr = Files.createDirectories(out.resolve("usr"))
    Files.move(sysroot.resolve("include"), usr.resolve("include"))
    val lib = Files.createDirectories(usr.resolve("lib").resolve(ma))
    for dir <- List(multilib.resolve(ma).resolve("lib"), multilib.resolve("opt/ndk-multilib").resolve(ma).resolve("lib")); f <- list(dir) do
      copy(f, lib.resolve(f.getFileName))
    // bionic has pthread, rt and util in libc: Termux's linker scripts, so -lpthread & co. link
    for l <- List("pthread", "rt", "util") do Files.write(lib.resolve(s"lib$l.so"), "INPUT(-lc)\n".getBytes(UTF_8))
    val builtins = s"libclang_rt.builtins-$rtArch-android.a"
    copy(multilib.resolve("opt/ndk-multilib/cross-compiler-rt").resolve(builtins), out.resolve("resource/lib/linux").resolve(builtins))
    // zlib (java.util.zip): Termux's own, shared (Termux has no static build), as programs in Termux find it
    for h <- List("zlib.h", "zconf.h") do copy(zlib.resolve("include").resolve(h), usr.resolve("include").resolve(h))
    for f <- list(zlib.resolve("lib")) if f.getFileName.toString.startsWith("libz.so") do
      if Files.isSymbolicLink(f) then Files.createSymbolicLink(lib.resolve(f.getFileName), Files.readSymbolicLink(f))
      else copy(f, lib.resolve(f.getFileName))
    addLicense(out, zlib.resolve("share/doc/zlib/copyright"), "termux-zlib-copyright")
    // POSIX named semaphores (sem_open: bionic has none, Termux's semaphore.h maps it to libandroid_sem_open), which
    // Scala Native's GC uses: Termux's libandroid-posix-semaphore, MIT (from musl), linked statically. wordexp
    // (posixlib's wordexp.h): libandroid-wordexp, GPL-2.0, so only its shared library, which Termux has.
    val semVer = pin("TERMUX_POSIX_SEMAPHORE_VERSION")
    val sem = termuxDeb("liba/libandroid-posix-semaphore", s"libandroid-posix-semaphore-static_${semVer}_$termuxArch.deb",
      pin(s"TERMUX_POSIX_SEMAPHORE_STATIC_${termuxArch.toUpperCase}_SHA256"), work.resolve("semaphore"))
    copy(sem.resolve("lib/libandroid-posix-semaphore.a"), lib.resolve("libandroid-posix-semaphore.a"))
    val semDoc = termuxDeb("liba/libandroid-posix-semaphore", s"libandroid-posix-semaphore_${semVer}_aarch64.deb",
      pin("TERMUX_POSIX_SEMAPHORE_AARCH64_SHA256"), work.resolve("semaphore-doc"))
    addLicense(out, semDoc.resolve("share/doc/libandroid-posix-semaphore/copyright"), "termux-libandroid-posix-semaphore-copyright")
    val wexpVer = pin("TERMUX_WORDEXP_VERSION")
    val wexp = termuxDeb("liba/libandroid-wordexp", s"libandroid-wordexp_${wexpVer}_$termuxArch.deb",
      pin(s"TERMUX_WORDEXP_${termuxArch.toUpperCase}_SHA256"), work.resolve("wordexp"))
    copy(wexp.resolve("include/wordexp.h"), usr.resolve("include/wordexp.h"))
    copy(wexp.resolve("lib/libandroid-wordexp.so"), lib.resolve("libandroid-wordexp.so"))
    val bionicTag = pin("BIONIC_NOTICE_TAG")
    addLicense(out, download(s"https://raw.githubusercontent.com/aosp-mirror/platform_bionic/$bionicTag/libc/NOTICE",
      s"bionic-libc-NOTICE-$bionicTag", pin("BIONIC_NOTICE_SHA256")), "bionic-libc-NOTICE")
    val rtVer = pin("LLVM_LICENSE_VERSION")
    addLicense(out, download(s"https://raw.githubusercontent.com/llvm/llvm-project/llvmorg-$rtVer/compiler-rt/LICENSE.TXT",
      s"compiler-rt-LICENSE-$rtVer.TXT", pin("COMPILER_RT_LICENSE_SHA256")), "llvm-LICENSE.TXT")
    writeReadme(out, triple,
      s"""Components (Termux packages from https://packages.termux.dev, Android NDK r$ndk, unmodified):
         |  usr/include/**     the NDK's headers, from Termux's ndk-sysroot $ndk: bionic (BSD-style and Apache-2.0,
         |                     see bionic-libc-NOTICE, from AOSP $bionicTag), libc++/libunwind (Apache-2.0 with
         |                     LLVM Exceptions, see llvm-LICENSE.TXT) and Linux UAPI headers (GPL-2.0 WITH
         |                     Linux-syscall-note).
         |  usr/lib/$ma/  the NDK's libraries for API level 24 (stubs of the system's libraries, crt objects,
         |                     libc++, libunwind), from Termux's ndk-multilib $ndk; libpthread/librt/libutil.so
         |                     written by scalino (linker scripts: bionic has them in libc).
         |  resource/lib/linux compiler-rt builtins (Apache-2.0 with LLVM Exceptions), from ndk-multilib.
         |  zlib.h, zconf.h, libz.so  Termux's zlib $zver (zlib license, see termux-zlib-copyright).
         |  libandroid-posix-semaphore.a  Termux's libandroid-posix-semaphore $semVer (MIT, from musl), linked statically.
         |  wordexp.h, libandroid-wordexp.so  Termux's libandroid-wordexp $wexpVer (GPL-2.0), linked dynamically (only by
         |                     programs that call wordexp), as Termux has it.
         |Source: https://github.com/termux/termux-packages, https://android.googlesource.com/platform/bionic,
         |https://github.com/llvm/llvm-project, https://zlib.net""".stripMargin)

  // ---- windows -------------------------------------------------------------

  private def buildWindows(triple: String, arch: String, work: Path, out: Path): Unit =
    val ver = pin("LLVM_MINGW_VERSION")
    val lm = s"llvm-mingw-$ver-ucrt-ubuntu-22.04-x86_64"
    val tarball = download(s"https://github.com/mstorsjo/llvm-mingw/releases/download/$ver/$lm.tar.xz", s"$lm.tar.xz", pin("LLVM_MINGW_SHA256"))
    val mw = s"$arch-w64-mingw32"
    val b = Files.createDirectories(work.resolve("llvm-mingw"))
    tar("-xf", tarball.toString, "-C", b.toString, s"$lm/LICENSE.TXT", s"$lm/generic-w64-mingw32", s"$lm/$mw", s"$lm/lib/clang")
    val root = b.resolve(lm)
    Files.move(root.resolve("generic-w64-mingw32"), out.resolve("generic-w64-mingw32"))
    Files.move(root.resolve(mw), out.resolve(mw))
    val builtins = list(root.resolve("lib/clang")).map(_.resolve(s"lib/windows/libclang_rt.builtins-$arch.a")).find(Files.exists(_))
      .getOrElse(die(s"sysroot build: no compiler-rt builtins for $arch in $lm"))
    copy(builtins, out.resolve("resource/lib/windows").resolve(builtins.getFileName))
    addLicense(out, root.resolve("LICENSE.TXT"), "llvm-LICENSE.TXT")
    // zlib (javalib's java.util.zip, `@link("z")`): llvm-mingw has none, MSYS2's static build does.
    // Static archive only: the .dll.a import library next to it would win a -lz lookup.
    val env = if arch == "x86_64" then "clang64" else "clangarm64"
    val zver = pin("ZLIB_MSYS2_VERSION")
    val zf = s"mingw-w64-clang-$arch-zlib-$zver-any.pkg.tar.zst"
    val zpkg = download(s"https://repo.msys2.org/mingw/$env/$zf", zf, pin(s"ZLIB_MSYS2_${arch.toUpperCase}_SHA256"))
    val zex = Files.createDirectories(work.resolve("zlib-extracted"))
    tar("-xf", zpkg.toString, "-C", zex.toString, s"$env/include/zlib.h", s"$env/include/zconf.h", s"$env/lib/libz.a", s"$env/share/licenses/zlib")
    // generic-w64-mingw32/include is where clang finds the headers every mingw arch shares: <arch>-w64-mingw32/include
    // is a symlink to it in the tarball, which a Windows tar can't always extract as one
    copy(zex.resolve(env).resolve("include/zlib.h"), out.resolve("generic-w64-mingw32").resolve("include/zlib.h"))
    copy(zex.resolve(env).resolve("include/zconf.h"), out.resolve("generic-w64-mingw32").resolve("include/zconf.h"))
    val archInclude = out.resolve(mw).resolve("include")
    if ScalinoCli.isWindows && Files.exists(archInclude, java.nio.file.LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(archInclude, java.nio.file.LinkOption.NOFOLLOW_LINKS) then
      Files.delete(archInclude)
    copy(zex.resolve(env).resolve("lib/libz.a"), out.resolve(mw).resolve("lib/libz.a"))
    // javalib's Windows binding is `@link("zlib")` (the MSVC library's name), which makes lld look for libzlib.a
    copy(zex.resolve(env).resolve("lib/libz.a"), out.resolve(mw).resolve("lib/libzlib.a"))
    for f <- walk(zex.resolve(env).resolve("share/licenses/zlib")) if Files.isRegularFile(f) do addLicense(out, f, s"msys2-zlib-${f.getFileName}")
    // The mingw-w64 runtime's licensing files, written for binaries statically linked against it.
    val tag = pin("MINGW_W64_LICENSE_TAG")
    for (f, sha) <- List("COPYING.MinGW-w64-runtime" -> pin("MINGW_W64_RUNTIME_LICENSE_SHA256"), "COPYING.MinGW-w64" -> pin("MINGW_W64_LICENSE_SHA256")) do
      val p = download(s"https://raw.githubusercontent.com/mingw-w64/mingw-w64/$tag/$f/$f.txt", s"$f-$tag.txt", sha)
      addLicense(out, p, s"mingw-w64-$f.txt")
    writeReadme(out, triple,
      s"""Components (from the llvm-mingw $ver release, https://github.com/mstorsjo/llvm-mingw):
         |  $mw/, generic-w64-mingw32/   mingw-w64 headers, CRT and import libraries (ZPL-2.1, public domain and
         |                               BSD/MIT-style, see mingw-w64-COPYING.MinGW-w64*.txt; texts from mingw-w64 $tag),
         |                               winpthreads (MIT-style, same files), libc++, libc++abi and libunwind
         |                               (Apache-2.0 with LLVM Exceptions, see llvm-LICENSE.TXT).
         |  resource/lib/windows/        compiler-rt builtins (Apache-2.0 with LLVM Exceptions).
         |Source: https://github.com/mstorsjo/llvm-mingw, https://www.mingw-w64.org, https://github.com/llvm/llvm-project""".stripMargin)
    // shared-library import stubs and static libs we never link
    rm(out.resolve(mw).resolve("bin"))
    rm(out.resolve(mw).resolve("share"))
    rm(out.resolve("generic-w64-mingw32").resolve("share"))

  // ---- lld and clang from llvm-mingw -----------------------------------------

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

  // ---- addons --------------------------------------------------------------

  /** Installs static `lib` (see `Sysroot.Addons`) for `triple` into the cache:
   *  the .a files in `lib/`, `include/`, `LICENSES/`, and `linkflags` (system libraries the
   *  static archives need, one line) when there are any. */
  def buildAddon(lib: String, triple: String, force: Boolean): Path =
    if !Sysroot.Addons.contains(lib) then die(s"sysroot build: unknown library '$lib', one of: ${Sysroot.Addons.keys.toList.sorted.mkString(", ")}")
    if !Sysroot.AddonTargets.contains(triple) then die(s"sysroot build: no $lib for $triple yet, only for ${Sysroot.AddonTargets.mkString(", ")}")
    val dest = Sysroot.addonDir(lib, triple)
    if Files.isDirectory(dest) && !force then return dest
    Files.createDirectories(Sysroot.cacheRoot)
    val work = Files.createTempDirectory(Sysroot.cacheRoot, s".build-$lib-$triple-")
    try
      val out = Files.createDirectories(work.resolve(s"scalino-$lib-$triple"))
      val arch = triple.takeWhile(_ != '-')
      lib match
        case "openssl" => installOpenssl(triple, arch, work, out)
        case "idn2" => installIdn2(triple, arch, work, out)
        case "s2n" => installS2n(triple, work, out)
        case "curl" => installCurl(triple, work, out)
        case "utf8proc" => installUtf8proc(triple, work, out)
      rm(dest)
      Files.createDirectories(dest.getParent)
      Files.move(out, dest)
      println(s"installed static $lib for $triple -> $dest")
      dest
    finally ScalinoCli.deleteRecursively(work)

  private def copyTree(from: Path, to: Path): Unit =
    for p <- walk(from) if Files.isRegularFile(p) do copy(p, to.resolve(from.relativize(p).toString))

  private def installOpenssl(triple: String, arch: String, work: Path, out: Path): Unit =
    val ex = Files.createDirectories(work.resolve("extracted"))
    def libs(dir: Path): Unit = for l <- List("libcrypto.a", "libssl.a") do copy(dir.resolve(l), out.resolve("lib").resolve(l))
    def linkFlags(flags: String): Unit = Files.write(out.resolve("linkflags"), (flags + "\n").getBytes(UTF_8))
    val (components, source) =
      if triple.endsWith("linux-musl") then
        val ver = pin("OPENSSL_ALPINE_VERSION")
        val key = arch.toUpperCase
        for (pkg, k) <- List("openssl-libs-static" -> "STATIC", "openssl-dev" -> "DEV") do
          val apk = download(s"https://dl-cdn.alpinelinux.org/alpine/${pin("OPENSSL_ALPINE_BRANCH")}/main/$arch/$pkg-$ver.apk",
            s"$pkg-$ver-$arch.apk", pin(s"OPENSSL_ALPINE_${k}_${key}_SHA256"))
          // An .apk is concatenated gzip'd tars (signature, control, data); the first two only add dotfiles.
          tar("-xzf", apk.toString, "-C", ex.toString)
        libs(ex.resolve("usr/lib"))
        copyTree(ex.resolve("usr/include/openssl"), out.resolve("include/openssl"))
        val lv = pin("OPENSSL_ALPINE_LICENSE_VERSION")
        addLicense(out, download(s"https://raw.githubusercontent.com/openssl/openssl/openssl-$lv/LICENSE.txt", s"openssl-LICENSE-$lv.txt",
          pin("OPENSSL_ALPINE_LICENSE_SHA256")), "openssl-LICENSE.txt")
        (s"openssl-libs-static, openssl-dev $ver (Alpine ${pin("OPENSSL_ALPINE_BRANCH")}, OpenSSL $lv)  libcrypto.a, libssl.a built for musl, and headers: Apache-2.0, see openssl-LICENSE.txt.",
         "https://pkgs.alpinelinux.org/package/" + pin("OPENSSL_ALPINE_BRANCH") + "/main/" + arch + "/openssl, https://www.openssl.org")
      else if triple.endsWith("linux-gnu") then
        val ver = pin("OPENSSL_DEBIAN_VERSION")
        val debArch = if arch == "x86_64" then "amd64" else "arm64"
        val deb = s"libssl-dev_${ver}_$debArch.deb"
        unpackDeb(download(s"$snapshot/o/openssl/$deb", deb, pin(s"OPENSSL_DEBIAN_${debArch.toUpperCase}_SHA256")), ex)
        val ma = s"$arch-linux-gnu"
        libs(ex.resolve("usr/lib").resolve(ma))
        copyTree(ex.resolve("usr/include/openssl"), out.resolve("include/openssl"))
        // configuration.h and opensslconf.h differ per architecture
        copyTree(ex.resolve("usr/include").resolve(ma).resolve("openssl"), out.resolve("include/openssl"))
        addLicense(out, ex.resolve("usr/share/doc/libssl-dev/copyright"), "debian-libssl-dev-copyright")
        (s"libssl-dev $ver (Debian 12, OpenSSL 3.0)  libcrypto.a, libssl.a and headers, unmodified: Apache-2.0, see debian-libssl-dev-copyright.",
         "https://tracker.debian.org/pkg/openssl, https://www.openssl.org")
      else if triple.endsWith("apple-darwin") then
        val ver = pin("OPENSSL_BREW_VERSION")
        val (key, tag) = if arch == "x86_64" then ("X86_64", "sonoma") else ("ARM64", "arm64_sonoma")
        val sha = pin(s"OPENSSL_BREW_${key}_SHA256")
        // ghcr.io serves Homebrew's public bottles to an anonymous bearer token ("QQ==")
        val bottle = download(s"https://ghcr.io/v2/homebrew/core/openssl/3/blobs/sha256:$sha", s"openssl-brew-$ver-$tag.tar.gz", sha,
          List("Authorization: Bearer QQ=="))
        tar("-xzf", bottle.toString, "-C", ex.toString, "--strip-components=2")
        libs(ex.resolve("lib"))
        copyTree(ex.resolve("include/openssl"), out.resolve("include/openssl"))
        addLicense(out, ex.resolve("LICENSE.txt"), "openssl-LICENSE.txt")
        (s"openssl@3 $ver (Homebrew bottle $tag)  libcrypto.a, libssl.a and headers, unmodified: Apache-2.0, see openssl-LICENSE.txt.",
         "https://formulae.brew.sh/formula/openssl@3, https://www.openssl.org")
      else
        val ver = pin("OPENSSL_MSYS2_VERSION")
        val (env, pkgArch) = if arch == "x86_64" then ("clang64", "x86_64") else ("clangarm64", "aarch64")
        val f = s"mingw-w64-clang-$pkgArch-openssl-$ver-any.pkg.tar.zst"
        val pkg = download(s"https://repo.msys2.org/mingw/$env/$f", f, pin(s"OPENSSL_MSYS2_${pkgArch.toUpperCase}_SHA256"))
        // zstd: bsdtar reads it itself, GNU tar needs the zstd program
        tar("-xf", pkg.toString, "-C", ex.toString, s"$env/lib/libcrypto.a", s"$env/lib/libssl.a", s"$env/include/openssl", s"$env/share/licenses/openssl")
        libs(ex.resolve(env).resolve("lib"))
        // Windows libraries are often @link'ed by their file name (scala-native-crypto: "libcrypto"),
        // which makes lld look for liblibcrypto.a
        for l <- List("crypto", "ssl") do copy(out.resolve(s"lib/lib$l.a"), out.resolve(s"lib/liblib$l.a"))
        copyTree(ex.resolve(env).resolve("include/openssl"), out.resolve("include/openssl"))
        addLicense(out, ex.resolve(env).resolve("share/licenses/openssl/LICENSE"), "openssl-LICENSE.txt")
        // what libcrypto.a calls into: sockets, the certificate store, entropy and the window station (RAND)
        linkFlags("-lws2_32 -lgdi32 -ladvapi32 -lcrypt32 -luser32")
        (s"mingw-w64-$env-openssl $ver (MSYS2)  libcrypto.a, libssl.a and headers, unmodified: Apache-2.0, see openssl-LICENSE.txt.",
         "https://packages.msys2.org/base/mingw-w64-openssl, https://www.openssl.org")
    writeReadme(out, triple,
      s"""Components:
         |  $components
         |Source: $source""".stripMargin, what = "static OpenSSL")

  /** libidn2 (what sttp-model's `idn2_to_ascii_8z` is) and the libraries its archive calls into:
   *  libunistring everywhere, libiconv on Windows, libintl/libiconv/CoreFoundation on macOS. */
  private def installIdn2(triple: String, arch: String, work: Path, out: Path): Unit =
    val ex = Files.createDirectories(work.resolve("extracted"))
    val key = arch.toUpperCase
    def libs(dir: Path, names: String*): Unit =
      for l <- names do copy(dir.resolve(s"lib$l.a"), out.resolve("lib").resolve(s"lib$l.a"))
    def linkFlags(flags: String): Unit = Files.write(out.resolve("linkflags"), (flags + "\n").getBytes(UTF_8))
    // Alpine's packages carry no licence text: the upstream ones, from the tags.
    def upstreamLicenses(): Unit =
      val v = pin("IDN2_LICENSE_VERSION")
      val uv = pin("UNISTRING_LICENSE_VERSION")
      for (f, k) <- List("COPYING.LESSERv3" -> "IDN2_LICENSE_LESSER_SHA256", "COPYING.unicode" -> "IDN2_LICENSE_UNICODE_SHA256") do
        addLicense(out, download(s"https://gitlab.com/libidn/libidn2/-/raw/v$v/$f", s"libidn2-$v-$f", pin(k)), s"libidn2-$f")
      addLicense(out, download(s"https://raw.githubusercontent.com/gnu-mirror-unofficial/libunistring/0b9fc52683d1de46282f84083639f89379e9a204/COPYING.LIB", s"libunistring-$uv-COPYING.LIB",
        pin("UNISTRING_LICENSE_SHA256")), "libunistring-COPYING.LIB")
    // A linker stub for a system library: the symbols the static archives import from it.
    def tbd(name: String, installName: String, symbols: List[String]): Unit =
      val text =
        s"""--- !tapi-tbd
           |tbd-version:     4
           |targets:         [ x86_64-macos, arm64-macos ]
           |install-name:    '$installName'
           |current-version: 1
           |exports:
           |  - targets:         [ x86_64-macos, arm64-macos ]
           |    symbols:         [ ${symbols.mkString(", ")} ]
           |...
           |""".stripMargin
      Files.createDirectories(out.resolve("lib"))
      Files.write(out.resolve("lib").resolve(s"lib$name.tbd"), text.getBytes(UTF_8))
    val (components, source) =
      if triple.endsWith("linux-musl") then
        val branch = pin("OPENSSL_ALPINE_BRANCH")
        for (pkg, ver, k) <- List(
            ("libidn2-static", pin("IDN2_ALPINE_VERSION"), "IDN2_ALPINE_STATIC"),
            ("libidn2-dev", pin("IDN2_ALPINE_VERSION"), "IDN2_ALPINE_DEV"),
            ("libunistring-static", pin("UNISTRING_ALPINE_VERSION"), "UNISTRING_ALPINE_STATIC")) do
          val apk = download(s"https://dl-cdn.alpinelinux.org/alpine/$branch/main/$arch/$pkg-$ver.apk", s"$pkg-$ver-$arch.apk", pin(s"${k}_${key}_SHA256"))
          tar("-xzf", apk.toString, "-C", ex.toString)
        libs(ex.resolve("usr/lib"), "idn2", "unistring")
        copy(ex.resolve("usr/include/idn2.h"), out.resolve("include/idn2.h"))
        upstreamLicenses()
        linkFlags("-lunistring")
        (s"libidn2-static, libidn2-dev ${pin("IDN2_ALPINE_VERSION")}, libunistring-static ${pin("UNISTRING_ALPINE_VERSION")} (Alpine $branch)  libidn2.a, libunistring.a built for musl, and idn2.h: LGPL-3.0-or-later (libidn2 also GPL-2.0-or-later), see libidn2-COPYING.* and libunistring-COPYING.LIB.",
         "https://pkgs.alpinelinux.org/package/" + branch + "/main/" + arch + "/libidn2, https://www.gnu.org/software/libidn/")
      else if triple.endsWith("linux-gnu") then
        val debArch = if arch == "x86_64" then "amd64" else "arm64"
        for (pkg, dir, ver, k) <- List(
            ("libidn2-dev", "libi/libidn2", pin("IDN2_DEBIAN_VERSION"), "IDN2_DEBIAN"),
            ("libunistring-dev", "libu/libunistring", pin("UNISTRING_DEBIAN_VERSION"), "UNISTRING_DEBIAN")) do
          val deb = s"${pkg}_${ver}_$debArch.deb"
          unpackDeb(download(s"$snapshot/$dir/$deb", deb, pin(s"${k}_${debArch.toUpperCase}_SHA256")), ex)
        libs(ex.resolve("usr/lib").resolve(s"$arch-linux-gnu"), "idn2", "unistring")
        copy(ex.resolve("usr/include/idn2.h"), out.resolve("include/idn2.h"))
        addLicense(out, ex.resolve("usr/share/doc/libidn2-dev/copyright"), "debian-libidn2-dev-copyright")
        addLicense(out, ex.resolve("usr/share/doc/libunistring-dev/copyright"), "debian-libunistring-dev-copyright")
        linkFlags("-lunistring")
        (s"libidn2-dev ${pin("IDN2_DEBIAN_VERSION")}, libunistring-dev ${pin("UNISTRING_DEBIAN_VERSION")} (Debian 12)  libidn2.a, libunistring.a and idn2.h, unmodified: LGPL-3.0-or-later (libidn2 also GPL-2.0-or-later), see debian-*-copyright.",
         "https://tracker.debian.org/pkg/libidn2, https://tracker.debian.org/pkg/libunistring")
      else if triple.endsWith("apple-darwin") then
        val (k, tag) = if arch == "x86_64" then ("X86_64", "sonoma") else ("ARM64", "arm64_sonoma")
        val bottles = for (formula, pfx) <- List("libidn2" -> "IDN2", "libunistring" -> "UNISTRING", "gettext" -> "GETTEXT") yield
          val ver = pin(s"${pfx}_BREW_VERSION")
          val sha = pin(s"${pfx}_BREW_${k}_SHA256")
          val b = download(s"https://ghcr.io/v2/homebrew/core/$formula/blobs/sha256:$sha", s"$formula-brew-$ver-$tag.tar.gz", sha, List("Authorization: Bearer QQ=="))
          tar("-xzf", b.toString, "-C", ex.toString)
          formula -> ex.resolve(formula).resolve(ver)
        val dirs = bottles.toMap
        libs(dirs("libidn2").resolve("lib"), "idn2")
        libs(dirs("libunistring").resolve("lib"), "unistring")
        libs(dirs("gettext").resolve("lib"), "intl")
        copy(dirs("libidn2").resolve("include/idn2.h"), out.resolve("include/idn2.h"))
        addLicense(out, dirs("libidn2").resolve("COPYING.LESSERv3"), "libidn2-COPYING.LESSERv3")
        addLicense(out, dirs("libidn2").resolve("COPYING.unicode"), "libidn2-COPYING.unicode")
        addLicense(out, dirs("libunistring").resolve("COPYING.LIB"), "libunistring-COPYING.LIB")
        addLicense(out, dirs("gettext").resolve("COPYING"), "gettext-COPYING")
        // libintl and libunistring import from these; every Mac has them, the sysroot's stubs do not
        tbd("iconv", "/usr/lib/libiconv.2.dylib", List("_iconv", "_iconv_open", "_iconv_close"))
        tbd("CoreFoundation", "/System/Library/Frameworks/CoreFoundation.framework/Versions/A/CoreFoundation",
          List("___CFConstantStringClassReference", "_CFArrayGetCount", "_CFArrayGetValueAtIndex", "_CFGetTypeID", "_CFLocaleCopyPreferredLanguages",
            "_CFPreferencesCopyAppValue", "_CFRelease", "_CFStringGetCString", "_CFStringGetTypeID", "_kCFPreferencesCurrentApplication"))
        linkFlags("-lunistring -lintl -liconv -lCoreFoundation")
        (s"libidn2 ${pin("IDN2_BREW_VERSION")}, libunistring ${pin("UNISTRING_BREW_VERSION")}, gettext ${pin("GETTEXT_BREW_VERSION")} (Homebrew bottles $tag)  libidn2.a, libunistring.a, libintl.a and idn2.h, unmodified: LGPL-3.0-or-later (libidn2 also GPL-2.0-or-later; libintl LGPL-2.1-or-later), see libidn2-COPYING.*, libunistring-COPYING.LIB, gettext-COPYING.\n  lib/libiconv.tbd, libCoreFoundation.tbd generated by scalino: symbol names only, linker stubs for the system's libiconv and CoreFoundation.",
         "https://formulae.brew.sh/formula/libidn2, https://formulae.brew.sh/formula/libunistring, https://formulae.brew.sh/formula/gettext")
      else
        val env = if arch == "x86_64" then "clang64" else "clangarm64"
        val pkgs = List(("libidn2", pin("IDN2_MSYS2_VERSION"), "IDN2"), ("libunistring", pin("UNISTRING_MSYS2_VERSION"), "UNISTRING"), ("libiconv", pin("ICONV_MSYS2_VERSION"), "ICONV"))
        for (pkg, ver, k) <- pkgs do
          val f = s"mingw-w64-clang-$arch-$pkg-$ver-any.pkg.tar.zst"
          val p = download(s"https://repo.msys2.org/mingw/$env/$f", f, pin(s"${k}_MSYS2_${key}_SHA256"))
          // only the static archive: the .dll.a import libraries next to it would win a -l lookup
          tar("-xf", p.toString, "-C", ex.toString, s"$env/lib/$pkg.a") // zstd, see installOpenssl
          if pkg == "libiconv" then tar("-xf", p.toString, "-C", ex.toString, s"$env/share/licenses/libiconv")
          if pkg == "libidn2" then tar("-xf", p.toString, "-C", ex.toString, s"$env/include/idn2.h")
        libs(ex.resolve(env).resolve("lib"), "idn2", "unistring", "iconv")
        copy(ex.resolve(env).resolve("include/idn2.h"), out.resolve("include/idn2.h"))
        upstreamLicenses() // MSYS2's libidn2 and libunistring packages carry none
        for f <- walk(ex.resolve(env).resolve("share/licenses/libiconv")) if Files.isRegularFile(f) do
          addLicense(out, f, s"msys2-libiconv-${f.getFileName}")
        linkFlags("-lunistring -liconv")
        (s"mingw-w64-$env libidn2 ${pin("IDN2_MSYS2_VERSION")}, libunistring ${pin("UNISTRING_MSYS2_VERSION")}, libiconv ${pin("ICONV_MSYS2_VERSION")} (MSYS2)  static archives and idn2.h, unmodified: LGPL-3.0-or-later (libidn2 also GPL-2.0-or-later; libiconv LGPL-2.0-or-later), see libidn2-COPYING.*, libunistring-COPYING.LIB, msys2-libiconv-*.",
         "https://packages.msys2.org/base/mingw-w64-libidn2")
    writeReadme(out, triple,
      s"""Components:
         |  $components
         |Source: $source
         |These libraries are LGPL: a static link means the linked program must let its users relink it
         |(distribute the object files or this addon's archives alongside, or link dynamically).""".stripMargin, what = "static libidn2")

  // ---- addons built from source (s2n-tls, libcurl) ---------------------------

  /** What `scalino sysroot build` compiles with: the host's clang, and llvm-ar (next to clang: Homebrew,
   *  apt's llvm-N/bin; or on PATH. Apple's ar can't index ELF objects). */
  private def clangAndAr(): (String, String) =
    val clang = ScalinoCli.findOnPath("clang")
    val ar = Option(Paths.get(clang).toRealPath().getParent.resolve("llvm-ar")).filter(Files.isExecutable(_)).map(_.toString)
      .getOrElse(ScalinoCli.findOnPath("llvm-ar"))
    (clang, ar)

  /** clang flags for compiling C for `triple` against its sysroot (the link driver's compile flags). */
  private def targetFlags(triple: String, sysroot: Path): List[String] =
    List(s"--target=$triple") ++
      (if triple.contains("apple") then List("-isysroot", sysroot.toString, "-mmacos-version-min=11.0")
       // the headers every mingw arch shares, see LinkDriver
       else if triple.contains("windows") then List(s"--sysroot=$sysroot", "-idirafter", sysroot.resolve("generic-w64-mingw32/include").toString)
       else List(s"--sysroot=$sysroot"))

  /** `targetFlags` plus the OpenSSL addon's headers. */
  private def targetFlags(triple: String, sysroot: Path, ssl: Path): List[String] =
    targetFlags(triple, sysroot) ++ List("-I" + ssl.resolve("include"))

  /** Compiles every file of `sources` with `clang flags` (in parallel) into `objs`; dies with the first errors. */
  private def compileAll(clang: String, flags: List[String], sources: List[Path], objs: Path, what: String): List[Path] =
    val pool = java.util.concurrent.Executors.newFixedThreadPool(Runtime.getRuntime.availableProcessors().max(1))
    val results =
      try
        sources.zipWithIndex.map { (c, i) =>
          pool.submit(new java.util.concurrent.Callable[(Path, Int, String)]:
            def call() =
              val o = objs.resolve(f"$i%04d-${c.getFileName}.o")
              val (code, output) = ScalinoCli.runCaptureAll(clang :: flags ++ List("-c", c.toString, "-o", o.toString))
              (o, code, output))
        }.map(_.get())
      finally pool.shutdown()
    val failed = results.filter(_._2 != 0)
    if failed.nonEmpty then die(s"sysroot build: compiling $what failed:\n${failed.take(3).map(_._3).mkString("\n")}")
    results.map(_._1)

  /** The static OpenSSL's built-in CA directory is the packager's (Homebrew's /usr/local/etc/openssl@3,
   *  Debian's /usr/lib/ssl...), which most machines lack. Appended to a source file that is always linked
   *  (so the archive member holding it is pulled in): point OpenSSL at the system's CA bundle, unless the
   *  user already chose one. */
  private def addCaBundleConstructor(file: Path): Unit =
    Files.write(file, (new String(Files.readAllBytes(file), UTF_8) +
      """
        |
        |/* scalino: default CA bundle, see `scalino sysroot build` */
        |#include <stdlib.h>
        |#include <unistd.h>
        |__attribute__((constructor)) static void scalino_default_ca_bundle(void)
        |{
        |    static const char *const bundles[] = {
        |        "/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt", "/etc/ssl/ca-bundle.pem",
        |        "/etc/pki/tls/cacert.pem", "/etc/ssl/cert.pem", "/usr/local/share/certs/ca-root-nss.crt" };
        |    if (getenv("SSL_CERT_FILE") != NULL || getenv("SSL_CERT_DIR") != NULL) return;
        |    for (unsigned i = 0; i < sizeof(bundles) / sizeof(bundles[0]); i++) {
        |        if (access(bundles[i], R_OK) == 0) { setenv("SSL_CERT_FILE", bundles[i], 0); return; }
        |    }
        |}
        |""".stripMargin).getBytes(UTF_8))

  private def archive(ar: String, lib: Path, objs: List[Path]): Unit =
    Files.createDirectories(lib.getParent)
    if ScalinoCli.runInherited(List(ar, "rcs", lib.toString) ++ objs.map(_.toString)) != 0 then die(s"sysroot build: $ar failed")

  /** s2n-tls, compiled: the sources' own feature probes (tests/features) pick the -D flags, every
   *  library source goes through clang for `triple`, and llvm-ar makes libs2n.a. Links against the OpenSSL addon's libcrypto. */
  private def installS2n(triple: String, work: Path, out: Path): Unit =
    if triple.contains("windows") then die("sysroot build: s2n-tls does not support Windows")
    val ssl = buildAddon("openssl", triple, force = false)
    val sysroot = Sysroot.find(triple).getOrElse(build(triple, force = false))
    val ver = pin("S2N_VERSION")
    val tarball = download(s"https://github.com/aws/s2n-tls/archive/refs/tags/v$ver.tar.gz", s"s2n-tls-$ver.tar.gz", pin("S2N_SHA256"))
    val src = Files.createDirectories(work.resolve("s2n"))
    tar("-xzf", tarball.toString, "-C", src.toString, "--strip-components=1")
    addCaBundleConstructor(src.resolve("tls/s2n_config.c"))
    val (clang, ar) = clangAndAr()
    val target = targetFlags(triple, sysroot, ssl)
    def flagsOf(f: Path): List[String] = new String(Files.readAllBytes(f), UTF_8).split("\\s+").toList.filter(_.nonEmpty)
    val features = src.resolve("tests/features")
    val global = flagsOf(features.resolve("GLOBAL.flags"))
    val prelude = List("-I" + src, "-include", src.resolve("utils/s2n_prelude.h").toString)
    println(s"s2n-tls $ver: probing $triple")
    val defines = walk(features).filter(_.getFileName.toString.endsWith(".c")).sortBy(_.toString).flatMap { c =>
      val name = c.getFileName.toString.stripSuffix(".c")
      val (code, _) = ScalinoCli.runCaptureAll(clang :: target ++ prelude ++ List("-c") ++ global ++ flagsOf(features.resolve(s"$name.flags")) ++ List(c.toString, "-o", "/dev/null"))
      if code == 0 then Some(s"-D$name=1") else None
    }
    val sources = List("crypto", "error", "stuffer", "utils", "tls").flatMap(d => walk(src.resolve(d))).filter(_.getFileName.toString.endsWith(".c")).sortBy(_.toString)
    println(s"s2n-tls $ver: compiling ${sources.size} files for $triple")
    // -w: s2n's own warnings (it builds with -Werror in its CI), nothing for us to act on
    val flags = target ++ prelude ++ List("-std=gnu99", "-O2", "-fPIC", "-w", "-I" + src.resolve("api"), "-DS2N_BUILD_RELEASE=1") ++ defines
    archive(ar, out.resolve("lib/libs2n.a"), compileAll(clang, flags, sources, Files.createDirectories(work.resolve("s2n-obj")), s"s2n-tls for $triple"))
    copy(src.resolve("api/s2n.h"), out.resolve("include/s2n.h"))
    for h <- walk(src.resolve("api/unstable")) if Files.isRegularFile(h) do copy(h, out.resolve("include/s2n/unstable").resolve(h.getFileName.toString))
    addLicense(out, src.resolve("LICENSE"), "s2n-tls-LICENSE")
    addLicense(out, src.resolve("NOTICE"), "s2n-tls-NOTICE")
    // its libcrypto is the OpenSSL addon's (which `package` passes along)
    Files.write(out.resolve("linkflags"), "-lcrypto\n".getBytes(UTF_8))
    writeReadme(out, triple,
      s"""Components:
         |  s2n-tls $ver  libs2n.a compiled by scalino from the source (clang, -O2) for $triple, and its public headers:
         |  Apache-2.0, see s2n-tls-LICENSE and s2n-tls-NOTICE. Needs the OpenSSL addon's libcrypto. One addition: a
         |  constructor in tls/s2n_config.c that sets SSL_CERT_FILE to the system's CA bundle when neither it nor
         |  SSL_CERT_DIR is set (the static OpenSSL's built-in CA path is its packager's).
         |Source: https://github.com/aws/s2n-tls""".stripMargin, what = "static s2n-tls")

  /** libcurl on Linux and macOS, compiled: HTTP(S) with OpenSSL (the addon's), no zlib/brotli/zstd/HTTP2/
   *  libssh/idn/psl so nothing else has to be linked. curl's configure can't run for a cross target, so
   *  lib/curl_config.h is one scalino ships (build/curl_config-*.h, from a real configure run). */
  private def installCurl(triple: String, work: Path, out: Path): Unit =
    if triple.contains("windows") then return installCurlWindows(triple, work, out)
    val ssl = buildAddon("openssl", triple, force = false)
    val sysroot = Sysroot.find(triple).getOrElse(build(triple, force = false))
    val ver = pin("CURL_VERSION")
    val tarball = download(s"https://curl.se/download/curl-$ver.tar.xz", s"curl-$ver.tar.xz", pin("CURL_SHA256"))
    val src = Files.createDirectories(work.resolve("curl"))
    tar("-xf", tarball.toString, "-C", src.toString, "--strip-components=1")
    val apple = triple.contains("apple")
    val musl = triple.endsWith("linux-musl")
    val data = Paths.get(dist).resolve("share").resolve("sysroot")
    val config = readLines(data.resolve(if apple then "curl_config-darwin.h" else "curl_config-linux.h"))
      // musl's sysroot has no linux/ headers
      .filterNot(l => musl && l.contains("HAVE_LINUX_TCP_H"))
    Files.write(src.resolve("lib/curl_config.h"), (config.mkString("\n") + "\n").getBytes(UTF_8))
    if apple then
      // the IPv6-literal workaround that needs the SystemConfiguration framework (headers and stub we don't have)
      val h = src.resolve("lib/curl_setup.h")
      val text = new String(Files.readAllBytes(h), UTF_8)
      val from = "     defined(USE_IPV6)\n#    define CURL_MACOS_CALL_COPYPROXIES 1"
      if !text.contains(from) then die("sysroot build: curl_setup.h is not what scalino's patch expects (a curl bump?)")
      Files.write(h, text.replace(from, "     0 && defined(USE_IPV6)\n#    define CURL_MACOS_CALL_COPYPROXIES 1").getBytes(UTF_8))
    addCaBundleConstructor(src.resolve("lib/easy.c"))
    // zlib, whose objects go into libcurl.a too
    val zver = pin("ZLIB_VERSION")
    val zsrc = Files.createDirectories(work.resolve("zlib"))
    tar("-xzf", download(s"https://github.com/madler/zlib/releases/download/v$zver/zlib-$zver.tar.gz", s"zlib-$zver.tar.gz", pin("ZLIB_SHA256")).toString,
      "-C", zsrc.toString, "--strip-components=1")
    val (clang, ar) = clangAndAr()
    val zlibFiles = List("adler32", "compress", "crc32", "deflate", "gzclose", "gzlib", "gzread", "gzwrite", "infback", "inffast", "inflate", "inftrees", "trees", "uncompr", "zutil")
      .map(f => zsrc.resolve(s"$f.c"))
    val sources = walk(src.resolve("lib")).filter(_.getFileName.toString.endsWith(".c")).sortBy(_.toString)
    println(s"curl $ver, zlib $zver: compiling ${sources.size + zlibFiles.size} files for $triple")
    val os = if apple then Nil else List("-D_GNU_SOURCE", if musl then "-DHAVE_POSIX_STRERROR_R=1" else "-DHAVE_GLIBC_STRERROR_R=1")
    val zflags = List("-DZ_PREFIX", "-DZ_HAVE_UNISTD_H=1", "-I" + zsrc)
    val common = targetFlags(triple, sysroot, ssl) ++ os ++ List("-O2", "-fPIC", "-w") ++ zflags
    val flags = common ++ List("-DHAVE_CONFIG_H", "-DHAVE_LIBZ=1", "-DBUILDING_LIBCURL", "-DCURL_STATICLIB", "-I" + src.resolve("include"), "-I" + src.resolve("lib"))
    val objs = Files.createDirectories(work.resolve("curl-obj"))
    archive(ar, out.resolve("lib/libcurl.a"),
      compileAll(clang, flags, sources, objs, s"curl for $triple") ++
        compileAll(clang, common, zlibFiles, Files.createDirectories(work.resolve("zlib-obj")), s"zlib for $triple"))
    addLicense(out, zsrc.resolve("LICENSE"), "zlib-LICENSE")
    for h <- walk(src.resolve("include/curl")) if Files.isRegularFile(h) && h.getFileName.toString.endsWith(".h") do copy(h, out.resolve("include/curl").resolve(h.getFileName.toString))
    addLicense(out, src.resolve("COPYING"), "curl-COPYING")
    Files.write(out.resolve("linkflags"), "-lssl -lcrypto\n".getBytes(UTF_8))
    writeReadme(out, triple,
      s"""Components:
         |  curl $ver  libcurl.a compiled by scalino from the source (clang, -O2) for $triple, with its public headers:
         |  the curl licence (MIT-like), see curl-COPYING. HTTP(S), FTP... over the OpenSSL addon's libcrypto/libssl; no
         |  brotli, zstd, HTTP/2, libssh, libpsl or IDN; zlib $zver is compiled into libcurl.a (Z_PREFIX'd), see zlib-LICENSE. Additions: a constructor in lib/easy.c that sets
         |  SSL_CERT_FILE to the system's CA bundle when neither it nor SSL_CERT_DIR is set${if apple then "; curl_setup.h's macOS IPv6 literal workaround (SystemConfiguration) is switched off" else ""}.
         |Source: https://curl.se""".stripMargin, what = "static libcurl")

  /** utf8proc (scala-java-locales' `@link("utf8proc")`, which skunk's SCRAM login reaches through saslprep):
   *  one C file, compiled for every target. */
  private def installUtf8proc(triple: String, work: Path, out: Path): Unit =
    val sysroot = Sysroot.find(triple).getOrElse(build(triple, force = false))
    val ver = pin("UTF8PROC_VERSION")
    val tarball = download(s"https://github.com/JuliaStrings/utf8proc/archive/refs/tags/v$ver.tar.gz", s"utf8proc-$ver.tar.gz", pin("UTF8PROC_SHA256"))
    val src = Files.createDirectories(work.resolve("utf8proc"))
    tar("-xzf", tarball.toString, "-C", src.toString, "--strip-components=1")
    val (clang, ar) = clangAndAr()
    println(s"utf8proc $ver: compiling for $triple")
    // UTF8PROC_STATIC: no dllexport/dllimport on Windows. PE code is position independent as it is.
    val flags = targetFlags(triple, sysroot) ++ List("-O2", "-w", "-DUTF8PROC_STATIC") ++ (if triple.contains("windows") then Nil else List("-fPIC"))
    archive(ar, out.resolve("lib/libutf8proc.a"),
      compileAll(clang, flags, List(src.resolve("utf8proc.c")), Files.createDirectories(work.resolve("utf8proc-obj")), s"utf8proc for $triple"))
    copy(src.resolve("utf8proc.h"), out.resolve("include/utf8proc.h"))
    addLicense(out, src.resolve("LICENSE.md"), "utf8proc-LICENSE.md")
    writeReadme(out, triple,
      s"""Components:
         |  utf8proc $ver  libutf8proc.a compiled by scalino from the source (clang, -O2, UTF8PROC_STATIC) for $triple, and
         |  utf8proc.h: MIT, with Unicode data under the Unicode licence, see utf8proc-LICENSE.md.
         |Source: https://github.com/JuliaStrings/utf8proc""".stripMargin, what = "static utf8proc")

  /** libcurl on Windows: curl's own Windows configuration only supports MSVC, so MSYS2's static build, with
   *  everything it was built with (HTTP/2, HTTP/3, SSH, brotli, zstd, zlib, PSL). OpenSSL and libidn2 are the
   *  addons'. */
  private def installCurlWindows(triple: String, work: Path, out: Path): Unit =
    val ex = Files.createDirectories(work.resolve("extracted"))
    val arch = triple.takeWhile(_ != '-')
    val env = if arch == "x86_64" then "clang64" else "clangarm64"
    val key = arch.toUpperCase
    val pkgs = List(
      "curl" -> List("libcurl"), "libssh2" -> List("libssh2"), "zlib" -> List("libz"), "brotli" -> List("libbrotlicommon", "libbrotlidec"),
      "zstd" -> List("libzstd"), "nghttp2" -> List("libnghttp2"), "ngtcp2" -> List("libngtcp2", "libngtcp2_crypto_ossl"),
      "nghttp3" -> List("libnghttp3"), "libpsl" -> List("libpsl"))
    for (pkg, libs) <- pkgs do
      val ver = pin(s"${pkg.toUpperCase}_MSYS2_VERSION")
      val f = s"mingw-w64-clang-$arch-$pkg-$ver-any.pkg.tar.zst"
      val p = download(s"https://repo.msys2.org/mingw/$env/$f", f, pin(s"${pkg.toUpperCase}_MSYS2_${key}_SHA256"))
      // only the static archives: the .dll.a import libraries next to them would win a -l lookup. zstd, see installOpenssl
      tar(List("-xf", p.toString, "-C", ex.toString) ++ libs.map(l => s"$env/lib/$l.a") ++ List(s"$env/share/licenses/$pkg")*)
      for l <- libs do copy(ex.resolve(env).resolve(s"lib/$l.a"), out.resolve("lib").resolve(s"$l.a"))
      for f <- walk(ex.resolve(env).resolve("share/licenses").resolve(pkg)) if Files.isRegularFile(f) do addLicense(out, f, s"msys2-$pkg-${f.getFileName}")
      if pkg == "curl" then
        tar("-xf", p.toString, "-C", ex.toString, s"$env/include/curl")
        copyTree(ex.resolve(env).resolve("include/curl"), out.resolve("include/curl"))
    // Windows bindings @link the file name ("libcurl"), which makes lld look for liblibcurl.a
    copy(out.resolve("lib/libcurl.a"), out.resolve("lib/liblibcurl.a"))
    // what MSYS2's libcurl.pc lists (Libs.private), the OpenSSL/idn2 addons' libraries among them
    Files.write(out.resolve("linkflags"),
      ("-lssh2 -lidn2 -lssl -lcrypto -lz -lbrotlidec -lbrotlicommon -lzstd -lnghttp2 -lngtcp2_crypto_ossl -lngtcp2 -lnghttp3 -lpsl " +
        "-lwldap32 -lbcrypt -ladvapi32 -lcrypt32 -lsecur32 -lws2_32 -liphlpapi\n").getBytes(UTF_8))
    writeReadme(out, triple,
      s"""Components:
         |  mingw-w64-$env curl ${pin("CURL_MSYS2_VERSION")}, libssh2, zlib, brotli, zstd, nghttp2, ngtcp2, nghttp3, libpsl (MSYS2)
         |  static archives and curl's headers, unmodified; each under its own licence, see msys2-*.
         |  Needs the OpenSSL and libidn2 addons.
         |Source: https://packages.msys2.org/base/mingw-w64-curl""".stripMargin, what = "static libcurl")

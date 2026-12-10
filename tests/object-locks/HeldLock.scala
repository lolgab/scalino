import java.nio.file.*
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

// The shape of the linkdriver's IO.unzip, which threw IllegalMonitorStateException under
// evacuation: a lock kept in a map, held while a jar is copied out through a zip filesystem, and
// other threads allocating. The compiler evaluated the receiver of synchronized again at the exit,
// so no stack slot pinned the lock while it was held; evacuation moved it, and the exit looked up
// the moved object, which was not the one on the lock stack. Layout decides whether the lock
// moves: with the old compiler this failed about 2 runs in 3. See tests/object-locks/run.sh.
//
// Usage: held-lock <dir to extract into> <jar>...
object HeldLock:
  val locks = new ConcurrentHashMap[String, Object]()
  def lockFor(p: Path): Object = locks.computeIfAbsent(p.toAbsolutePath.toString, _ => new Object)

  def unzip(archive: Path, target: Path): Unit =
    Files.createDirectories(target)
    lockFor(archive).synchronized {
      val fs = FileSystems.newFileSystem(archive, null: ClassLoader)
      try
        fs.getRootDirectories.forEach { root =>
          Files.walk(root).forEach { p =>
            val t = target.resolve(root.relativize(p).toString)
            if Files.isDirectory(p) then Files.createDirectories(t)
            else Files.copy(p, t, StandardCopyOption.REPLACE_EXISTING)
          }
        }
      finally fs.close()
    }

  def main(args: Array[String]): Unit =
    val out = Paths.get(args.head)
    val jars = args.toList.tail.map(Paths.get(_))
    val stop = new AtomicBoolean(false)
    val noise = (0 until 4).map { _ => new Thread(() => {
      var keep = List.empty[Array[Byte]]
      var i = 0
      while !stop.get() do
        val a = new Array[Byte](32 + i % 400)
        if i % 50 == 0 then keep = a :: (if i % 20000 == 0 then Nil else keep)
        i += 1
    }) }
    noise.foreach(_.start())
    try for round <- 0 until 6; (jar, k) <- jars.zipWithIndex do unzip(jar, out.resolve(k.toString))
    finally
      stop.set(true)
      noise.foreach(_.join())
    println("ALL OK")

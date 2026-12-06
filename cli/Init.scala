// `scalino init [dir]`: the files of a new project. A template is a list of files; nothing that
// exists is overwritten.

import java.nio.file.{Files, Path, Paths}
import ScalinoCli.*

object Init:
  final case class Template(name: String, description: String, files: List[(String, String)], next: List[String])

  private val gitignore = ".scalino-build/\n"

  private val app = Template("app", "a program and a test",
    List(
      "Main.scala" ->
        """|@main def hello(names: String*): Unit =
           |  println(greeting(names.headOption.getOrElse("world")))
           |
           |def greeting(name: String): String = s"Hello, $name!"
           |""".stripMargin,
      "test/MainTest.scala" ->
        """|//> using test.dep org.scalameta::munit::1.3.6
           |
           |class MainTest extends munit.FunSuite:
           |  test("greeting") {
           |    assertEquals(greeting("scalino"), "Hello, scalino!")
           |  }
           |""".stripMargin,
      ".gitignore" -> gitignore
    ),
    List("scalino run .", "scalino test", "scalino package . -o hello"))

  private val fullstack = Template("fullstack", "a Scala Native server with a Scala.js client in its binary",
    List(
      "server/Server.scala" ->
        """|// A Scala Native program that serves the Scala.js client built from ../client.
           |// `scalino package server -o app` links the client in release mode and embeds it in the binary.
           |//> using jsClient ../client
           |//> using shared ../shared
           |import java.net.ServerSocket
           |
           |object Server:
           |  private val page =
           |    '''<!doctype html><meta charset="utf-8"><title>scalino</title><div id="app"></div><script src="/client/main.js"></script>'''
           |
           |  private def resource(path: String): Option[Array[Byte]] =
           |    Option(getClass.getResourceAsStream(path)).map(_.readAllBytes())
           |
           |  def main(args: Array[String]): Unit =
           |    val port = args.headOption.map(_.toInt).getOrElse(8080)
           |    val server = new ServerSocket(port)
           |    println(s"${Greeting("Scala Native")} listening on http://localhost:$port")
           |    while true do
           |      val socket = server.accept()
           |      try
           |        val in = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream))
           |        val target = Option(in.readLine()).map(_.split(" ")).filter(_.length > 1).map(_(1)).getOrElse("/")
           |        Iterator.continually(in.readLine()).takeWhile(l => l != null && l.nonEmpty).foreach(_ => ())
           |        val (status, contentType, body) = target match
           |          case "/" => ("200 OK", "text/html", page.getBytes("UTF-8"))
           |          case p if p.startsWith("/client/") =>
           |            resource(p) match
           |              case Some(bytes) => ("200 OK", if p.endsWith(".map") then "application/json" else "text/javascript", bytes)
           |              case None => ("404 Not Found", "text/plain", "not found".getBytes("UTF-8"))
           |          case _ => ("404 Not Found", "text/plain", "not found".getBytes("UTF-8"))
           |        val out = socket.getOutputStream
           |        out.write(s"HTTP/1.1 $status\r\nContent-Type: $contentType\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n".getBytes("UTF-8"))
           |        out.write(body)
           |        out.flush()
           |      finally socket.close()
           |""".stripMargin.replace("'''", "\"\"\""),
      "client/Client.scala" ->
        """|// The browser side: a Scala.js project, served by the server as /client/main.js.
           |import scala.scalajs.js
           |
           |object Client:
           |  def main(args: Array[String]): Unit =
           |    val document = js.Dynamic.global.document
           |    document.getElementById("app").innerHTML = s"<h1>${Greeting("Scala.js")}</h1>"
           |""".stripMargin,
      "shared/Greeting.scala" ->
        """|// Compiled into both the server (Scala Native) and the client (Scala.js).
           |object Greeting:
           |  def apply(name: String): String = s"Hello, $name!"
           |""".stripMargin,
      ".gitignore" -> gitignore
    ),
    List("scalino run server         # then open http://localhost:8080", "scalino run -w server      # rebuild and restart on changes", "scalino package server -o app"))

  val templates: List[Template] = List(app, fullstack)

  def handle(args: Array[String]): Unit =
    var template = Option.empty[String]
    var yes = false
    var dir = Option.empty[String]
    var i = 0
    while i < args.length do
      args(i) match
        case "-t" | "--template" =>
          if i + 1 >= args.length then die(s"init: ${args(i)} needs a template: ${templates.map(_.name).mkString(", ")}")
          template = Some(args(i + 1)); i += 1
        case "-y" | "--yes" => yes = true
        case o if o.startsWith("-") => die(s"init: unknown option $o${Suggest.hint(o, List("--template", "--yes"))}")
        case d if dir.isEmpty => dir = Some(d)
        case d => die(s"init: unexpected argument '$d'")
      i += 1

    val chosen = template match
      case Some(name) =>
        templates.find(_.name == name).getOrElse(die(s"init: no template '$name'${Suggest.hint(name, templates.map(_.name))} -- there are: ${templates.map(_.name).mkString(", ")}"))
      case None if yes || !Prompt.interactive => templates.head
      case None => templates(Prompt.select("Which template?", templates.map(t => (t.name, t.description))))

    val root = Paths.get(dir.getOrElse("."))
    val (kept, written) = chosen.files.partition((path, _) => Files.exists(root.resolve(path)))
    for (path, content) <- written do
      val file = root.resolve(path)
      Option(file.getParent).foreach(Files.createDirectories(_))
      Files.write(file, content.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    if written.nonEmpty then println(s"created ${written.map(_._1).mkString(", ")}${dir.fold("")(d => s" in $d")}")
    if kept.nonEmpty then println(s"left alone, already there: ${kept.map(_._1).mkString(", ")}")
    println()
    dir.foreach(d => println(s"  cd $d"))
    chosen.next.foreach(c => println(s"  $c"))

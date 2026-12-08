// Sockets in a Cosmopolitan binary: posixlib lays out sockaddr, addrinfo and friends as on Linux, and Cosmopolitan
// translates them for each OS (macOS's sin_len, Windows's Winsock). Loopback only: CI runners may have no DNS.
// java.net links if_nameindex() and friends, which Cosmopolitan lacks: patches/scala-native-0028 builds them on
// getifaddrs() (net/if.c).
import java.io.{BufferedReader, InputStreamReader, PrintWriter}
import java.net.{DatagramPacket, DatagramSocket, InetAddress, InetSocketAddress, NetworkInterface, ServerSocket, Socket}
import scala.jdk.CollectionConverters.*

@main def net(): Unit =
  val localhost = InetAddress.getByName("localhost")
  assert(localhost.isLoopbackAddress, s"localhost resolved to $localhost")
  val loopback = InetAddress.getLoopbackAddress

  // TCP: an echo server on a free port, one line reversed
  val server = new ServerSocket(0, 50, loopback)
  val port = server.getLocalPort
  val echo = new Thread(() =>
    val s = server.accept()
    val in = new BufferedReader(new InputStreamReader(s.getInputStream, "UTF-8"))
    new PrintWriter(s.getOutputStream, true).println(in.readLine().reverse)
    s.close()
  )
  echo.start()
  val client = new Socket()
  client.connect(new InetSocketAddress(loopback, port), 10000)
  client.setSoTimeout(10000)
  new PrintWriter(client.getOutputStream, true).println("hello cosmo")
  val reply = new BufferedReader(new InputStreamReader(client.getInputStream, "UTF-8")).readLine()
  assert(reply == "omsoc olleh", s"tcp echo replied '$reply'")
  assert(client.getInetAddress == loopback && client.getPort == port, s"peer ${client.getRemoteSocketAddress}")
  client.close()
  echo.join()
  server.close()

  // UDP: one datagram to ourselves
  val udp = new DatagramSocket(0, loopback)
  udp.setSoTimeout(10000)
  val sent = "ping".getBytes("UTF-8")
  udp.send(new DatagramPacket(sent, sent.length, loopback, udp.getLocalPort))
  val buf = new Array[Byte](64)
  val got = new DatagramPacket(buf, buf.length)
  udp.receive(got)
  assert(new String(buf, 0, got.getLength, "UTF-8") == "ping", "udp datagram changed")
  udp.close()

  // what the OS reports differs (Windows, containers); each one must be found again by its name and index
  val interfaces = NetworkInterface.getNetworkInterfaces.asScala.toList
  for ni <- interfaces do
    assert(NetworkInterface.getByName(ni.getName) == ni, s"getByName(${ni.getName})")
    assert(NetworkInterface.getByIndex(ni.getIndex) == ni, s"getByIndex(${ni.getIndex}) for ${ni.getName}")
  println(s"interfaces: ${interfaces.map(ni => s"${ni.getName}#${ni.getIndex}").mkString(", ")}")
  println(s"net ok: localhost ${localhost.getHostAddress}, tcp port $port")

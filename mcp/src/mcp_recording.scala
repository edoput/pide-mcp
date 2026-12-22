/*  Title:      mcp/src/mcp_recording.scala

The JFR recording of a server process.  It is always on and has only the events of
the server.  Its file exists from the start, and is empty until the server ends: the
server writes it on a normal stop, and the JVM on SIGTERM and SIGINT.  A running
server gives a copy with

  jcmd PID JFR.dump name=mcp filename=FILE
*/

package isabelle.mcp

import isabelle._

import java.lang.management.ManagementFactory
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.management.ObjectName
import jdk.jfr.Recording


final class MCP_Recording private(recording: Recording, val file: Path, progress: Progress) {
  /** Write the recording to its file, and end it. */
  def save(): Unit =
    MCP_Recording.attempt("save", progress) {
      try {
        /* Without the destination, close does not write a second time.  That write
           would not report a failure, unlike dump. */
        recording.setDestination(null)
        recording.dump(file.java_path)
      }
      finally recording.close()
    }
}

object MCP_Recording {
  val name = "mcp"
  val max_size: Long = 20L * 1000 * 1000
  def directory: Path = Path.explode("$ISABELLE_HOME_USER/mcp/recordings")

  private def file_name(): Path =
    Path.basic("mcp-" + LocalDateTime.now().nn.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) +
      "-" + ProcessHandle.current().nn.pid()).ext("jfr")

  /* The server works without a recording. */
  private def attempt[A](what: String, progress: Progress)(body: => A): Option[A] =
    Exn.capture(body) match {
      case Exn.Res(result) => Some(result)
      case Exn.Exn(exn) if Exn.is_interrupt(exn) => throw exn
      case Exn.Exn(exn) =>
        progress.echo_warning("mcp_server: cannot " + what + " the JFR recording: " +
          Library.space_explode('\n', exn.toString).mkString(" "))
        None
    }

  /* The JVM writes warnings and errors, also those of JFR, to stdout by default.
     Here stdout belongs to the client. */
  private def log_to_stderr(): Unit = {
    def vm_log(args: String*): Unit =
      ManagementFactory.getPlatformMBeanServer.nn.invoke(
        new ObjectName("com.sun.management:type=DiagnosticCommand"), "vmLog",
        Array[AnyRef | Null](args.toArray), Array[String | Null](classOf[Array[String]].getName))
    vm_log("disable")
    vm_log("output=stderr", "what=all=warning")
  }

  def start(
    directory: Path,
    progress: Progress,
    max_size: Long = max_size
  ): Option[MCP_Recording] =
    attempt("start", progress) {
      log_to_stderr()
      val file = Isabelle_System.make_directory(directory) + file_name()
      val recording = new Recording()
      try {
        recording.setName(name)
        recording.setMaxSize(max_size)
        recording.enable(classOf[ServerStateEvent])
        recording.setDestination(file.java_path)
        recording.setDumpOnExit(true)
        recording.start()
      }
      catch { case exn: Throwable => recording.close(); throw exn }
      new MCP_Recording(recording, file, progress)
    }
}

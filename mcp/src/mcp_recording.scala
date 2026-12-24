/*  Title:      mcp/src/mcp_recording.scala

The JFR recording of a server process.  It is always on and has only the events of
the server, and a dump of all threads at its end.  Its file exists from the start, and
is empty until the server ends: the server writes it on a normal stop, and the JVM on
SIGTERM and SIGINT.  A running server gives a copy with

  jcmd PID JFR.dump name=mcp filename=FILE
*/

package isabelle.mcp

import isabelle._
import isabelle.mcp.events.{BridgeCallEvent, CheckEvent, ModelLockEvent, RequestEvent,
  ServerStateEvent, WorkerEvent}

import java.lang.management.ManagementFactory
import java.nio.channels.{FileChannel, OverlappingFileLockException}
import java.nio.file.{Files, LinkOption, NoSuchFileException, StandardOpenOption}
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import javax.management.ObjectName
import jdk.jfr.Recording


/** @param channel holds the lock on the file while the server runs */
final class MCP_Recording private(
  recording: Recording,
  val file: Path,
  channel: FileChannel,
  progress: Progress
) {
  /** Write the recording to its file, and end it. */
  def save(): Unit =
    MCP_Recording.attempt("save", progress) {
      try {
        /* Without the destination, close does not write a second time.  That write
           would not report a failure, unlike dump. */
        recording.setDestination(null)
        recording.dump(file.java_path)
      }
      finally { recording.close(); channel.close() }
    }
}

object MCP_Recording {
  val name = "mcp"
  val max_size: Long = 20L * 1000 * 1000
  val max_files = 20
  def directory: Path = Path.explode("$ISABELLE_HOME_USER/mcp/recordings")

  private def file_name(): Path =
    Path.basic("mcp-" + LocalDateTime.now().nn.format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS")) +
      "-" + ProcessHandle.current().nn.pid()).ext("jfr")

  private val file_pattern = """mcp-\d{8}-\d{6}-\d{3}-\d+\.jfr""".r

  /* A running server is known by its lock.  Its process number says nothing: servers
     in different sandboxes have the same one.  The system releases the lock when the
     process ends, in whatever way. */
  private def lock(file: Path): (FileChannel, Boolean) = {
    val channel = FileChannel.open(file.java_path, StandardOpenOption.WRITE).nn
    try {
      val locked =
        try channel.tryLock() != null
        catch { case _: OverlappingFileLockException => false }
      (channel, locked)
    }
    catch { case exn: Throwable => channel.close(); throw exn }
  }

  private def delete_unused(file: Path): Unit =
    try {
      val (channel, locked) = lock(file)
      try { if (locked) Files.delete(file.java_path) }
      finally channel.close()
    }
    catch { case _: NoSuchFileException => /* another server deleted it */ }

  /** Keep the newest files, and those of running servers. */
  def prune(directory: Path, progress: Progress, max_files: Int = max_files): Unit =
    attempt("delete an old file of", progress) {
      val files =
        for {
          name <- File.read_dir(directory).filter(file_pattern.matches).sorted.reverse
          file = directory + Path.basic(name)
          if Files.isRegularFile(file.java_path, LinkOption.NOFOLLOW_LINKS)
        } yield file
      val results = files.drop(max_files).map(file => Exn.capture(delete_unused(file)))
      results.foreach(Exn.release)
    }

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
        for (event <- List(classOf[ServerStateEvent], classOf[RequestEvent], classOf[WorkerEvent],
            classOf[BridgeCallEvent], classOf[ModelLockEvent], classOf[CheckEvent]))
          recording.enable(event)
        /* What each thread does at the end, also in a copy: it shows where a server hangs. */
        recording.enable("jdk.ThreadDump").nn.`with`("period", "endChunk")
        recording.setDestination(file.java_path)
        recording.setDumpOnExit(true)
        recording.start()
        /* The lock comes last: when JFR closes the file, it is lost. */
        val (channel, _) = lock(file)
        new MCP_Recording(recording, file, channel, progress)
      }
      catch { case exn: Throwable => recording.close(); throw exn }
    }
}

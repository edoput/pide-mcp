/*  Title:      mcp/src/mcp_connection_runtime.scala

One-shot composition root and serve loop for one logical MCP connection.
*/

package isabelle.mcp

import isabelle.{ERROR, Exn, Future, Isabelle_Thread, Mailbox, Path, Progress, Promise, Time,
  error, quote, split_lines}
import isabelle.mcp.application.McpApplication
import isabelle.mcp.connection._
import isabelle.mcp.control.{DeadlineScheduler, ScheduledDeadlineScheduler}
import isabelle.mcp.protocol.JsonRpc
import isabelle.mcp.transport.{BufferedDataPlane, DataPlane, StdioDataPlane}

import java.io.{BufferedReader, PrintStream}
import scala.annotation.tailrec


/** What the main thread of the server waits for.  It is the only receiver, and handles one
  * message at a time.  A sender never waits, except the reader for its own request. */
private[mcp] enum Server_Message {
  case Received(inbound: JsonRpc.Inbound, handled: Promise[Unit])
  case Input_Closed
  case Input_Failed(exn: Throwable)
  case Connection_Closed
  case Prover_Died(rc: Int)
}


private[mcp] final class ConnectionRuntime private (
  val connection: ConnectionKernel,
  progress: Progress,
  onQuit: Quit_Cause => Unit,
  onShutdown: () => Unit,
  messages: Mailbox[Server_Message],
  onProverDied: Int => Boolean
) {
  import Server_Message._

  private var serving = false

  private def claimConnection(): Unit = synchronized {
    if (serving) error("MCP connection runtime serves exactly one logical client")
    serving = true
  }

  /* The body of the reader thread.  It reads the next line after the main thread has
     handled the last one, so a client cannot fill the memory of the server. */
  @tailrec private def read(): Unit =
    Exn.capture { connection.dataPlane.receive() } match {
      case Exn.Res(Some(inbound)) =>
        val handled = Future.promise[Unit]
        messages.send(Received(inbound, handled))
        handled.join
        read()
      case Exn.Res(None) => messages.send(Input_Closed)
      case Exn.Exn(exn) => messages.send(Input_Failed(exn))
    }

  @tailrec private def process(waiting: List[Server_Message]): Quit_Cause =
    waiting match {
      case Nil => process(messages.receive())
      case Received(inbound, handled) :: rest =>
        connection.handle(connection.revisionRules.classify(inbound))
        handled.fulfill(())
        process(rest)
      case Input_Closed :: _ => Quit_Cause.Input_Closed
      case Input_Failed(exn) :: _ => throw exn
      case Connection_Closed :: _ => Quit_Cause.Connection_Closed
      case Prover_Died(rc) :: rest =>
        if (onProverDied(rc)) Quit_Cause.Prover_Died(rc) else process(rest)
    }

  def serve(): Unit = {
    claimConnection()
    var failure: Option[Throwable] = None
    var cause = Quit_Cause.Interrupted
    try {
      /* A read of stdin cannot be interrupted, so the thread may outlive the server. */
      Isabelle_Thread.fork(name = "mcp-reader", daemon = true) { read() }
      cause = process(Nil)
    }
    catch {
      case exn: Throwable if !Exn.is_interrupt(exn) =>
        cause = Quit_Cause.Connection_Failed
        progress.echo_error_message("mcp_server: connection failed: " + Exn.message(exn))
        failure = Some(exn)
    }
    finally {
      onQuit(cause)
      cause match {
        case Quit_Cause.Prover_Died(rc) =>
          connection.cancelAll(McpApplication.prover_died(rc))
          failure = Some(ERROR("mcp_server: " + cause.text))
        case _ =>
      }
      /* The kernel owns the one terminal deadline and response-write barrier.
         Backend teardown is deliberately sequenced afterward. */
      val policy = connection.policy
      val shutdownDrain =
        Time.seconds(ConnectionPolicy.ShutdownDrain.seconds(policy.timing.shutdownDrain))
      val drain = connection.drainAndClose()
      if (!drain.drained)
        progress.echo_warning(
          "mcp_server: shutting down with requests still in flight " +
          "(waited " + shutdownDrain.message + "; cancelled " + drain.cancelled.length +
          "; raise mcp_shutdown_drain to wait longer)")
      progress.echo("Shutting down ...")
      onShutdown()
    }
    failure.foreach(exn => throw exn)
  }
}


private[mcp] object ConnectionRuntime {
  type InvariantPolicyFactory = (() => Unit) => RequestRegistry.InvariantViolationPolicy

  def isabelleApplication(
    readiness: () => McpApplication.Readiness,
    sessionName: String,
    sessionDirs: List[Path],
    theory: String
  ): McpApplication =
    McpApplication.isabelle(readiness, sessionName, sessionDirs, theory)

  /* This is the only production selection of concrete protocol, scheduler,
     deadline, application, and invariant-policy adapters. */
  def stdio(
    readiness: () => McpApplication.Readiness,
    progress: Progress,
    sessionName: String,
    sessionDirs: List[Path],
    theory: String,
    installChangedSender: (String => Unit) => Unit,
    onQuit: Quit_Cause => Unit,
    onShutdown: () => Unit,
    policy: ConnectionPolicy,
    serverInfo: ConnectionKernel.ServerInfo,
    messages: Mailbox[Server_Message],
    onProverDied: Int => Boolean
  ): ConnectionRuntime =
    production(readiness, StdioDataPlane.standard(), progress, sessionName, sessionDirs,
      theory, installChangedSender, onQuit, onShutdown, policy, serverInfo,
      messages, onProverDied)

  def buffered(
    readiness: () => McpApplication.Readiness,
    input: BufferedReader,
    output: PrintStream,
    progress: Progress,
    sessionName: String,
    sessionDirs: List[Path],
    theory: String,
    installChangedSender: (String => Unit) => Unit,
    onQuit: Quit_Cause => Unit,
    onShutdown: () => Unit,
    policy: ConnectionPolicy,
    serverInfo: ConnectionKernel.ServerInfo
  ): ConnectionRuntime =
    production(readiness, new BufferedDataPlane(input, output), progress, sessionName,
      sessionDirs, theory, installChangedSender, onQuit, onShutdown, policy, serverInfo,
      Mailbox(), _ => true)

  private def production(
    readiness: () => McpApplication.Readiness,
    dataPlane: DataPlane,
    progress: Progress,
    sessionName: String,
    sessionDirs: List[Path],
    theory: String,
    installChangedSender: (String => Unit) => Unit,
    onQuit: Quit_Cause => Unit,
    onShutdown: () => Unit,
    policy: ConnectionPolicy,
    serverInfo: ConnectionKernel.ServerInfo,
    messages: Mailbox[Server_Message],
    onProverDied: Int => Boolean
  ): ConnectionRuntime = {
    val application = isabelleApplication(readiness, sessionName, sessionDirs, theory)
    val rules = new Mcp2025RevisionRules
    val scheduler = new BoundedConcurrentScheduler(
      ConnectionPolicy.MaxInFlight.value(policy.admission.maxInFlight), "mcp-worker")
    val deadlines = new ScheduledDeadlineScheduler("mcp-deadline")
    val invariantPolicy: InvariantPolicyFactory = close =>
      new RequestRegistry.InvariantViolationPolicy.LogAndClose(
        close = close,
        log = message => progress.echo_error_message("mcp_server: " + message))

    compose(policy, dataPlane, rules, scheduler, deadlines, application,
      invariantPolicy, progress, installChangedSender, onQuit, onShutdown, serverInfo,
      messages, onProverDied)
  }

  /* Package-visible test composition uses the same root with deterministic
     ports.  Callers supply ports as already-constructed narrow interfaces;
     the runtime does not branch on their concrete implementations. */
  def compose(
    policy: ConnectionPolicy,
    dataPlane: DataPlane,
    revisionRules: RevisionRules,
    scheduler: RequestScheduler,
    deadlineScheduler: DeadlineScheduler,
    application: McpApplication,
    invariantPolicy: InvariantPolicyFactory,
    progress: Progress,
    installChangedSender: (String => Unit) => Unit,
    onQuit: Quit_Cause => Unit,
    onShutdown: () => Unit,
    serverInfo: ConnectionKernel.ServerInfo,
    messages: Mailbox[Server_Message] = Mailbox(),
    onProverDied: Int => Boolean = _ => true
  ): ConnectionRuntime = {
    lazy val kernel: ConnectionKernel = {
      val registry = new RequestRegistry(invariantPolicy(() => kernel.close()))
      ConnectionKernel(
        policy = policy,
        dataPlane = dataPlane,
        revisionRules = revisionRules,
        scheduler = scheduler,
        deadlineScheduler = deadlineScheduler,
        registry = registry,
        application = application,
        serverInfo = serverInfo,
        internalError = (id, exn) =>
          progress.echo_error_message("mcp_server: internal error in request " + id.print + ": " +
            split_lines(Exn.message(exn)).mkString(" ")),
        onClose = () => messages.send(Server_Message.Connection_Closed))
    }
    val connection = kernel

    installChangedSender { what =>
      ConnectionKernel.ListChanged.fromBackend(what) match {
        case Some(change) => connection.listChanged(change)
        case None =>
          progress.echo_warning(
            "mcp_server: ignoring unknown list_changed kind " + quote(what))
      }
    }

    new ConnectionRuntime(connection, progress, onQuit, onShutdown, messages, onProverDied)
  }
}

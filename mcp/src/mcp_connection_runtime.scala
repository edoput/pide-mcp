/*  Title:      mcp/src/mcp_connection_runtime.scala

One-shot composition root and serve loop for one logical MCP connection.
*/

package isabelle.mcp

import isabelle.{Exn, Path, Progress, Time, error, quote, split_lines}
import isabelle.mcp.application.McpApplication
import isabelle.mcp.connection._
import isabelle.mcp.control.{DeadlineScheduler, ScheduledDeadlineScheduler}
import isabelle.mcp.transport.{BufferedDataPlane, DataPlane, StdioDataPlane}

import java.io.{BufferedReader, PrintStream}


private[mcp] final class ConnectionRuntime private (
  val connection: ConnectionKernel,
  progress: Progress,
  onQuit: Quit_Cause => Unit,
  onShutdown: () => Unit
) {
  private var serving = false

  private def claimConnection(): Unit = synchronized {
    if (serving) error("MCP connection runtime serves exactly one logical client")
    serving = true
  }

  def serve(): Unit = {
    claimConnection()
    var failure: Option[Throwable] = None
    var cause = Quit_Cause.Interrupted
    def closed: Boolean =
      connection.phase == ConnectionLifecycle.Closing ||
      connection.phase == ConnectionLifecycle.Closed
    try {
      while (!closed && connection.receiveAndExecute().isDefined) {}
      cause = if (closed) Quit_Cause.Connection_Closed else Quit_Cause.Input_Closed
    }
    catch {
      case exn: Throwable if !Exn.is_interrupt(exn) =>
        cause = Quit_Cause.Connection_Failed
        progress.echo_error_message("mcp_server: connection failed: " + Exn.message(exn))
        failure = Some(exn)
    }
    finally {
      onQuit(cause)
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
    serverInfo: ConnectionKernel.ServerInfo
  ): ConnectionRuntime =
    production(readiness, StdioDataPlane.standard(), progress, sessionName, sessionDirs,
      theory, installChangedSender, onQuit, onShutdown, policy, serverInfo)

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
      sessionDirs, theory, installChangedSender, onQuit, onShutdown, policy, serverInfo)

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
    serverInfo: ConnectionKernel.ServerInfo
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
      invariantPolicy, progress, installChangedSender, onQuit, onShutdown, serverInfo)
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
    serverInfo: ConnectionKernel.ServerInfo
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
            split_lines(Exn.message(exn)).mkString(" ")))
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

    new ConnectionRuntime(connection, progress, onQuit, onShutdown)
  }
}

/*  Title:      mcp/src/mcp_pide_session.scala

The server's own PIDE resources and session, and the delays that govern them.

Concurrent edits to one theory are the problem this ownership solves.  An edit
names a position and does not verify what it deletes, so two edits computed
against the same text and applied in either order do not commute: the second
lands on text the first has moved.  Correctness therefore requires that every
edit be computed against the text that results from all the edits before it.

One document-operation lock orders reconciliation, edits, and synchronous waits.
PIDE's manager and result callbacks do not acquire that lock. Physical-file tools
remain independent writers; the server detects revision conflicts but cannot
exclude a write after its final comparison. The agent harness owns that ordering.

It also requires exactly one owner per theory, which is why Headless does not
drive the document (plans/edit_theory INV1): it keeps a private copy of the text
and computes edits by diffing the file against that copy rather than against the
document, so it is a second owner whose edits are ordered against nothing.
*/

package isabelle.document

import isabelle._

import java.io.{File => JFile}


object MCP_Pide_Resources {
  def make(
    options: Options,
    session_name: String,
    session_dirs: List[Path] = Nil,
    progress: Progress = new Progress
  ): MCP_Pide_Resources = {
    val background =
      Sessions.background(options, session_name, dirs = session_dirs, progress = progress)
    /* What Isabelle itself has to report: failures of its own threads and messages
       it cannot place. The option system_log can send it to a file. */
    val log = Logger.make_system_log(progress, options, default = Logger.make_progress(progress))
    new MCP_Pide_Resources(options, background, log)
  }
}

class MCP_Pide_Resources(
  val options: Options,
  background: Sessions.Background,
  log: Logger
) extends Resources(background, background.check_errors, log) {
  /* A theory header can set Isabelle options for its own body, for example
     skip_proofs or condition, which leave proofs or the whole body unchecked.
     The server does not support them, by choice (plans/verify INV12). The error
     belongs to the header: the prover does not evaluate the body, and every check
     of the dependencies reports it, for an import as well. Options that a session
     sets are not in the header and stay allowed. */
  override def check_thy(
    node_name: Document.Node.Name,
    reader: scala.util.parsing.input.Reader[Char],
    more_options: Options.Update = Nil,
    initiators: List[Document.Node.Name] = Nil,
    command: Boolean = true,
    strict: Boolean = true
  ): Resources.Thy = {
    val thy = super.check_thy(node_name, reader, more_options = more_options,
      initiators = initiators, command = command, strict = strict)
    thy.options.dropRight(more_options.length) match {
      case Nil => thy
      case options =>
        thy.include_errors(List(
          "The server does not support options in a theory header: theory " +
            quote(node_name.theory) + " sets " + commas_quote(options.map(_.name)) +
            ". Remove them from the header" + Position.here(thy.pos)))
    }
  }

  /* Resources itself has no store; Session builds its own.  This one serves
     session_heaps at startup and the export database when a theory belongs to
     an image rather than to the document. */
  val store: Store = Store(options)

  /** Starts the prover and waits until it is up, at most for start_limit.
    *
    * @param prover_died called at most once, when a prover that was up ends although
    *   nobody stopped the session; it runs on the dispatcher of the session, so it must
    *   not wait
    */
  def start_session(
    print_mode: List[String] = Nil,
    progress: Progress = new Progress,
    start_limit: Time = Time.seconds(60),
    prover_died: Process_Result => Unit = _ => ()
  ): MCP_Pide_Session = {
    val session_name = current_background.session_name
    val session = new MCP_Pide_Session(session_name, options, this)
    val session_heaps = store.session_heaps(current_background, logic = session_name)
    progress.echo("Starting session " + session_name + " ...")

    /* Subscribed before the start, so no change is missed.  The first phase after
       Startup tells whether the prover is up: await_startup has no limit, and PIDE
       announces nothing when the prover dies while PIDE connects to it. */
    val started = Mailbox[Session.Phase]()
    var up = false
    session.phase_changed += Session.Consumer("MCP_Pide_Resources") {
      case Session.Ready => up = true; started.send(Session.Ready)
      case Session.Shutdown => up = false
      case Session.Terminated(result) if up => prover_died(result)
      case phase: Session.Terminated => started.send(phase)
      case _ =>
    }
    val process = Isabelle_Process.start(
      options, session, current_background, session_heaps, modes = print_mode)

    def failed(what: String): Nothing =
      error("The prover " + what + if_proper(session.syslog.content(), ":\n" + session.syslog.content()))
    started.receive(timeout = Some(start_limit)) match {
      case Session.Ready :: _ => session
      case Session.Terminated(result) :: _ =>
        session.stop()
        failed("ended during its start, return code " + result.rc)
      case _ =>
        /* session.stop would wait for the end of Startup, which may never come. */
        Exn.capture { process.terminate() }
        failed("did not start within " + start_limit.message)
    }
  }
}

class MCP_Pide_Session(
  session_name: String,
  _session_options: => Options,
  _resources: MCP_Pide_Resources
) extends isabelle.Session {
  override def session_options: Options = _session_options
  override def interactive: Boolean = true
  override def resources: MCP_Pide_Resources = _resources

  override def toString: String = session_name

  /* The delays that pace a request, under our own option names so that tuning
     them for an editing loop does not disturb Isabelle's own defaults, which are
     sized either for a batch run (headless_*) or for a GUI (editor_*).

     Where each sits in the life of a request -- an edit is pushed, the prover
     works, a verify waits for a verdict:

     mcp_output_delay (0.1s) is how long PIDE batches prover output before
     publishing it. The wait is woken by those publications, so it bounds how
     often the wait can notice anything, and it is the floor on the poll interval
     in MCP_Document_Models.await. Raising it makes every verify coarser-grained
     and adds up to that much latency to each; lowering it costs more messages
     and more wakeups for no earlier answer than the prover can give.

     mcp_consolidate_delay (1.0s) is how long the prover waits after a node's
     commands stop running before declaring it consolidated. A verify of a theory
     that checks cleanly cannot return sooner than this, so it is added to
     essentially every successful verify. Raising it makes every verify slower by
     that much; lowering it makes the prover attempt consolidation more often
     while an edit is still settling, which is wasted work during a run of edits.

     mcp_prune_delay (30s) and mcp_prune_size (0) govern how much superseded
     document history PIDE keeps: after the delay, versions beyond the retained
     size are discarded. They do not affect what a request returns, only memory
     held by a long-lived session. Raising the delay or the size holds more
     history; lowering them prunes sooner, at the cost of doing that work more
     often during an editing loop. */
  override def consolidate_delay: Time = session_options.seconds("mcp_consolidate_delay")
  override def output_delay: Time = session_options.seconds("mcp_output_delay")
  override def prune_delay: Time = session_options.seconds("mcp_prune_delay")
  override def prune_size: Int = session_options.int("mcp_prune_size")

  /* A theory named without a directory still has to resolve to a node.  Headless
     answered that with a private temporary directory; keep the same answer. */
  val tmp_dir: JFile = Isabelle_System.tmp_dir("mcp_session")
  val tmp_dir_name: String = File.path(tmp_dir).implode

  def master_directory(master_dir: String): String =
    proper_string(master_dir) getOrElse tmp_dir_name

  override def stop(): Process_Result = {
    try { super.stop() }
    finally { Isabelle_System.rm_tree(File.path(tmp_dir)) }
  }
}

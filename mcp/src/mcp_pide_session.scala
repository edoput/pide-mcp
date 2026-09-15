/*  Title:      mcp/src/mcp_pide_session.scala

The server's own PIDE resources and session, and the delays that govern them.

Concurrent edits to one theory are the problem this ownership solves.  An edit
names a position and does not verify what it deletes, so two edits computed
against the same text and applied in either order do not commute: the second
lands on text the first has moved.  Correctness therefore requires that every
edit be computed against the text that results from all the edits before it.

That holds here because the edits to a theory are totally ordered and the order
is fixed at the point the edit is computed, not at the point it is applied.
Requests that mutate a document are serialized against each other by a fair lock
(MCP_Session.serialized_theory_mutation), so they do not interleave; and
computing an edit and handing it to PIDE happen under one lock
(MCP_Document_Models.flush), so the order edits are pushed in is the order they
were computed in.  The file watcher is the one writer outside the request path,
and it reaches the document through that same lock.

It also requires exactly one owner per theory, which is why Headless does not
drive the document (plans/edit_theory INV1): it keeps a private copy of the text
and computes edits by diffing the file against that copy rather than against the
document, so it is a second owner whose edits are ordered against nothing.
*/

package isabelle.mcp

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
    new MCP_Pide_Resources(options, background)
  }
}

class MCP_Pide_Resources(
  val options: Options,
  background: Sessions.Background
) extends Resources(background.check_errors) {
  /* Resources itself has no store; Session builds its own.  This one serves
     session_heaps at startup and the export database when a theory belongs to
     an image rather than to the document. */
  val store: Store = Store(options)

  def start_session(
    print_mode: List[String] = Nil,
    progress: Progress = new Progress
  ): MCP_Pide_Session = {
    val session_name = session_background.session_name
    val session = new MCP_Pide_Session(session_name, options, this)
    val session_heaps = store.session_heaps(session_background, logic = session_name)
    progress.echo("Starting session " + session_name + " ...")
    Isabelle_Process.start(
      options, session, session_background, session_heaps, modes = print_mode).await_startup()
    session
  }
}

class MCP_Pide_Session(
  session_name: String,
  _session_options: => Options,
  _resources: MCP_Pide_Resources
) extends isabelle.Session {
  override def session_options: Options = _session_options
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

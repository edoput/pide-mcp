/*  Title:      mcp/src/mcp_pide_session.scala

The server's own PIDE resources and session.

Headless is not used as the document driver (plans/edit_theory INV1). It keeps a
private copy of each theory's text and computes its next edit by diffing the file
against that copy rather than against the document; because a text edit is applied
by position and does not verify what it deletes, a second writer makes the next
edit land on text that is no longer there.  Owning the text once removes that
failure instead of guarding against it.

Headless.Session also cannot be subclassed -- its constructor is private[Headless]
-- and every PIDE delay is a def on the session, so its batch-sized defaults could
not be retuned for an editing loop.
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

  /* PIDE delays under our own option names.  Isabelle's defaults are sized
     either for a batch run (headless_*) or for a GUI (editor_*); neither is an
     editing loop, and consolidate_delay is added to every verify. */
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

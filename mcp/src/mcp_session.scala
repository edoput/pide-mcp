/*  Title:      mcp/src/mcp_session.scala

PIDE session serving MCP tools registered in Isabelle/ML.

The ML side (mcp/Tools/mcp_bridge.ML) defines one versioned protocol command.
Typed operations select a context locator and complete promises by internal
string request id.
*/

package isabelle.mcp

import isabelle._
import isabelle.mcp.pide.{BridgeDrainOutcome, BridgeFailure, BridgeResult,
  PideBridge, PideBridgePolicy, PideBridgeV1, PideRootSelector, SessionPideTransport}
import isabelle.mcp.application.McpApplication
import isabelle.mcp.control.ScheduledDeadlineScheduler

import scala.util.control.NonFatal
import scala.concurrent.duration.FiniteDuration
import java.io.{File => JFile}
import java.util.Locale


/* what the JSON-RPC layer (MCP_Server.Handler) needs from the prover side:
   MCP_Session is the real implementation, tests substitute MCP_Test.Fake_Backend */
trait MCP_Backend {
  /* Scala-side builtins do not cross a protocol route, but they still run in
     an admitted connection worker.  The real backend makes their blocking
     work interruptible; test backends may retain the direct default. */
  def direct_cancellable[A](cancellation: McpApplication.Cancellation)(body: => A): A = body
  /* ML creates and canonicalizes context locators; Scala stores them as
     opaque strings. root_context obtains the locator selected by the
     connection's registry-root theory. */
  def root_context(ctx: Tool_Context): MCP_Session.Result
  /* Rows carry full internal names, form tags and declared params relative to
     the startup root catalogue. Exposed client names remain a Scala concern. */
  def ml_tools(ctx: Tool_Context, context: String): MCP_Session.Tools_Reply
  def ml_run(ctx: Tool_Context, name: String, args: List[(String, String)],
    context: String): MCP_Session.Result
  /* Validate and canonicalize a candidate locator without committing it. */
  def check_context(ctx: Tool_Context, context: String): MCP_Session.Result
  /* Declaration events trigger tools/list_changed notifications. */
  def set_changed_handler(handler: String => Unit): Unit = ()
  def unload_theory(file_path: String): MCP_Session.Result
  /* The theory-editing surface, taking the arguments of the agent's own
     Read/Edit/Write with one difference: they address the theory as the prover
     holds it, not the file. The two need not agree on line endings or on how a
     symbol is spelled, so old_string is matched against what read_theory
     returned -- which makes reading first required rather than advised.

     `file_path` is an absolute path to a .thy file, or a session-qualified
     theory name. Both resolve to a node without anything being remembered
     between calls. */
  def read_theory(ctx: Tool_Context, file_path: String, offset: String = "",
    limit: String = ""): MCP_Session.Result
  def edit_theory(ctx: Tool_Context, file_path: String, old_string: String,
    new_string: String, replace_all: Boolean = false, expected_revision: String = ""): MCP_Session.Result
  def write_theory(ctx: Tool_Context, file_path: String,
    content: String, expected_revision: String = ""): MCP_Session.Result
  /* One question -- is this theory, as it now stands on disk, verified? --
     so one tool. load_theory was a second name for this same body. */
  def verify(ctx: Tool_Context, file_path: String, expected_revision: String = ""): MCP_Session.Result
  def list_sessions_info(): MCP_Session.Result
  def list_theories_info(session: String): MCP_Session.Result
  /* grep: substring match over theory source text. */
  def search_sources(pattern: String): MCP_Session.Result
  /* find: locate theories by name pattern. */
  def find_theories(pattern: String): MCP_Session.Result
  /* doc_list (plans/doc_list, wave 5, spec "documentation for the agent"):
     the Doc.contents() catalog joined to doc sessions, computed once at
     startup (Doc_Catalog.make). */
  def doc_list(pattern: String): MCP_Session.Result
  /* doc_read (plans/doc_read, wave 5): resolves `name` through the same
     Doc_Catalog doc_list serves. section addresses manuals (toc without
     it, that section's source text with it); lines addresses plain
     entries (NEWS, examples); the two are mutually exclusive, enforced
     by the handler before any catalog lookup. */
  def doc_read(name: String, section: String, lines: String): MCP_Session.Result
  def stop(): Unit
}

object MCP_Session {
  private[mcp] def stopAndReportSessionTermination(
    stopSession: () => Unit,
    reportStopped: () => Unit
  ): Unit = {
    stopSession()
    reportStopped()
  }

  /* A bridge-local safety deadline is not a prover/tool error.  It crosses
     the application boundary as a typed signal so ConnectionKernel retains
     public JSON-RPC timeout ownership. */
  final case class BridgeTimedOut(delay: FiniteDuration)
    extends RuntimeException("PIDE bridge call timed out after " +
      (delay.toNanos.toDouble / 1000000000.0) + " seconds")

  private[mcp] object MCP_Root_Document {
    /** The caller resolves the configured import once. Every input gets a fresh
      * live wrapper; image and source inputs differ only in their import text.
      */
    def create(models: MCP_Document_Models, imported: Document.Node.Name): MCP_Root_Document = {
      val session = models.pide_session
      val directory = File.path(Isabelle_System.tmp_dir("mcp-root-"))
      try {
        val name = "MCP_Root_" + UUID.random().toString.replace("-", "")
        val source = directory + Path.basic(name + ".thy")
        val importText =
          if (session.resources.loaded_theory(imported.theory)) imported.theory
          else File.standard_path(imported.path.drop_ext)
        File.write(source, "theory " + name + "\nimports " + Outer_Syntax.quote_string(importText) +
          "\nbegin\nend\n")
        val master = File.standard_path(directory)
        val node = session.resources.import_name(Sessions.DRAFT, session.master_directory(master), name)
        new MCP_Root_Document(models, node, master, Some(directory))
      }
      catch {
        case exn: Throwable =>
          try Isabelle_System.rm_tree(directory)
          catch { case cleanup: Throwable => exn.addSuppressed(cleanup) }
          throw exn
      }
    }
  }

  /** Own one live document root for the server's lifetime.
    *
    * It is an ordinary model in the registry, held from boot to shutdown, and the
    * theory whose final `end` command supplies the bridge selector -- the point
    * in the document at which ML tool calls are evaluated.
    *
    * It therefore has to stay in the document, and so do the theories it imports:
    * remove one and the root no longer parses, so the selector has no command to
    * name and every ML call fails.  `owns` is what prevents that, and
    * `unload_theory` is the only thing that can remove a node.
    */
  private[mcp] final class MCP_Root_Document(
    val models: MCP_Document_Models,
    val node: Document.Node.Name,
    val masterDirectory: String,
    private val ownedDirectory: Option[Path] = None
  ) {
    def session: MCP_Pide_Session = models.pide_session
    private var released = false
    private var disposed = false
    @volatile private var available = false

    def selector(): BridgeResult[PideRootSelector] = {
      if (!available) Left(BridgeFailure.ProtocolError("MCP root document is not successfully loaded"))
      else try {
        val snapshot = models.snapshot(node)
        val command = snapshot.node.commands.iterator.filterNot(_.is_ignored).toList.lastOption
          .getOrElse(error("MCP root document has no final command"))
        if (command.span.name != "end") error("MCP root document has no final end command")
        val exec = snapshot.state.the_assignment(snapshot.version).check_finished.command_execs
          .getOrElse(command.id, Nil).headOption.getOrElse(error("MCP root end command has no evaluation"))
        if (command.id == 0L || exec == 0L) error("MCP root selector contains an unassigned identity")
        Right(PideRootSelector(node.theory, node.node, command.id, exec))
      }
      catch { case NonFatal(exn) => Left(BridgeFailure.ProtocolError(MCP_Server.plain_message(exn))) }
    }

    /** Pick up anything that changed on disk, register the model if it is not
      * registered yet, then wait for the document to settle -- which is what
      * makes the selector's command and exec identities assigned.
      *
      * This detached wait is for bootstrap. Client verification reconciles at
      * entry and has only its own request-bounded wait. */
    def load(progress: Progress): Unit = models.transaction { _ =>
      if (released) error("MCP root ownership has been released")
      available = false
      val resources = session.resources
      if (resources.loaded_theory(node.theory))
        error("The MCP root must be a live theory document, not an image theory: " +
          quote(node.theory))
      models.transaction { txn => txn.refresh(node); txn.register(node, progress = progress) }
      // The document is fixed while PIDE processes the submitted edits.
      val result = models.await(node, Tool_Context.detached, progress)
      val ok =
        result.nodes.forall({ case (_, status) => status.ok && status.consolidated })
      if (!ok) error("Failed to load MCP root theory " + quote(node.theory))
      available = true
    }

    /** Whether `candidate` is the root or one of the theories it imports,
      * transitively -- computed from the dependency graph rather than recorded,
      * so it follows the root's imports as they change.
      *
      * unload_theory consults this and refuses rather than removing. */
    def owns(candidate: Document.Node.Name): Boolean =
      session.resources.dependencies(List(node -> Position.none)).check_errors.theories.contains(candidate)

    def release(): Unit = models.transaction { _ =>
      if (!released) {
        available = false
        models.transaction(_.remove(node))
        released = true
      }
    }

    /** Release may precede session termination; disposal follows the stop attempt
      * and removes only the private wrapper, never an imported source file.
      */
    def dispose(): Unit = synchronized {
      if (!disposed) {
        try release()
        finally {
          ownedDirectory.foreach(Isabelle_System.rm_tree)
          disposed = true
        }
      }
    }
  }

  /** Release the document root before stopping the prover. */
  private[mcp] def stopRootSession(session: MCP_Pide_Session, models: MCP_Document_Models,
      root: Option[MCP_Root_Document], reportStopped: () => Unit): Unit =
    stopOwnedRoot(
      () => { root.foreach(_.release()) },
      () => { session.stop(); () },
      reportStopped, () => root.foreach(_.dispose()))

  private[mcp] def stopOwnedRoot(release: () => Unit, stop: () => Unit,
      reportStopped: () => Unit, dispose: () => Unit): Unit =
    try release()
    finally {
      try stopAndReportSessionTermination(stop, reportStopped)
      finally dispose()
    }

  /** Every offset at which `target` occurs in `text`.
    *
    * Overlapping occurrences count separately: the next search starts one
    * character on, not past the match, so the caller is told a target is
    * ambiguous in exactly the cases where applying it would be a guess.  An
    * empty target has no offsets rather than every offset. */
  private[mcp] def match_offsets(text: String, target: String): List[Text.Offset] =
    if (target.isEmpty) Nil
    else {
      def go(from: Int, acc: List[Int]): List[Int] = {
        val i = text.indexOf(target, from)
        if (i < 0) acc.reverse else go(i + 1, i :: acc)
      }
      go(0, Nil)
    }

  /** Prefix each line with its number, so that a prover message reading
    * "line 42" can be found in what read_theory returned, optionally windowed.
    *
    * `offset` is a line number to start at and `limit` a count, both as the
    * strings the protocol delivers; empty means the whole theory.  The numbers
    * stay absolute when a window is taken -- they exist to match diagnostics, so
    * restarting them at 1 would defeat the point of printing them.
    *
    * Locale.ROOT because the default locale decides what digits `%d` produces,
    * and a line number in Devanagari matches no diagnostic. */
  private[mcp] def window_lines(
    text: String, offset: String = "", limit: String = ""): String = {
    def count(arg: String, what: String): Option[Int] =
      if (arg.isEmpty) None
      else {
        arg.toIntOption match {
          case Some(n) if n >= 0 => Some(n)
          case _ =>
            error("Bad " + what + ": " + quote(arg) + "; expected a whole number")
        }
      }

    if (text.isEmpty) ""
    else {
      /* split_lines yields one element per newline plus a trailing remainder, so
         a text ending in a newline gets an extra empty line that is not in the
         theory. */
      val split = Library.split_lines(text)
      val lines = if (text.endsWith("\n")) split.dropRight(1) else split
      val width = lines.length.toString.length
      val from = count(offset, "offset").filter(_ > 0).getOrElse(1)
      val take = count(limit, "limit").filter(_ > 0).getOrElse(lines.length)
      lines.iterator.zipWithIndex.drop(from - 1).take(take)
        .map({ case (line, i) =>
          String.format(Locale.ROOT, "%" + width + "d", (i + 1): Integer) + "\t" + line })
        .mkString("\n")
    }
  }

  sealed abstract class Result { def ok: Boolean }
  case class Ok(text: String) extends Result { def ok = true }
  case class Error(message: String) extends Result { def ok = false }

  /* mirrors MCP_Tool.ptyp (MCP_Tools.thy) exactly -- the isar params
     clause's closed type universe (plans/param_schema_v2). Enum/List_Of
     are not reachable from isar until steps 3/4 land their parsers, but
     the ADT (like the ML datatype) carries them from this step on. */
  sealed abstract class Ptyp
  case object Ptyp_String extends Ptyp
  case object Ptyp_Source extends Ptyp
  case object Ptyp_Args extends Ptyp
  case object Ptyp_Nat extends Ptyp
  case object Ptyp_Int extends Ptyp
  case object Ptyp_Bool extends Ptyp
  case object Ptyp_Term extends Ptyp
  case object Ptyp_Typ extends Ptyp
  case object Ptyp_Fact extends Ptyp
  case class Ptyp_Enum(items: List[String]) extends Ptyp
  case class Ptyp_List_Of(elem: Ptyp) extends Ptyp

  /* TAG ORDER MUST MATCH MCP_Tools.thy's encode_ptyp EXACTLY: 0 String,
     1 Source, 2 Args, 3 Nat, 4 Int, 5 Bool, 6 Term, 7 Typ, 8 Fact,
     9 Enum, 10 List_Of. Every nullary scalar encodes to identical bytes
     (empty attributes, empty body), so a mis-ordered list here would
     decode e.g. Nat as Int SILENTLY -- no exception, just a wrong json
     type (plans/param_schema_v2, "THE HAZARD"). Recursive for List_Of,
     hence a `def`, not a `val`. */
  def decode_ptyp(body: XML.Body): Ptyp = {
    import XML.Decode._
    variant[Ptyp](List(
      { case _ => Ptyp_String },
      { case _ => Ptyp_Source },
      { case _ => Ptyp_Args },
      { case _ => Ptyp_Nat },
      { case _ => Ptyp_Int },
      { case _ => Ptyp_Bool },
      { case _ => Ptyp_Term },
      { case _ => Ptyp_Typ },
      { case _ => Ptyp_Fact },
      { case (_, ts) => Ptyp_Enum(list(string)(ts)) },
      { case (_, ts) => Ptyp_List_Of(decode_ptyp(ts)) }))(body)
  }

  case class Tool_Param(
    name: String,
    typ: Ptyp,
    required: Boolean,
    default: Option[String],
    description: String)

  /* mirrors MCP_Tool.annotations (MCP_Tools.thy) exactly -- the four MCP
     hint flags, each independently absent (no premise proven) or set
     (plans/param_schema_v2 step 5). No tag/variant hazard here (unlike
     Ptyp): every field is an independent option, so there is no
     positional ambiguity between two encoded values to get wrong. */
  case class Tool_Annotations(
    read_only: Option[Boolean],
    idempotent: Option[Boolean],
    destructive: Option[Boolean],
    open_world: Option[Boolean])

  object Tool_Annotations {
    /* MCP_Tool.default_annotations's mirror: a declaration whose form
       tag proves nothing about its behavior (plans/param_schema_v2). */
    val default: Tool_Annotations = Tool_Annotations(None, None, None, Some(false))
  }

  def decode_annotations(body: XML.Body): Tool_Annotations = {
    import XML.Decode._
    val (read_only, (idempotent, (destructive, open_world))) =
      pair(option(bool), pair(option(bool), pair(option(bool), option(bool))))(body)
    Tool_Annotations(read_only, idempotent, destructive, open_world)
  }

  case class Tool_Row(
    name: String,
    description: String,
    form: String,
    params: List[Tool_Param],
    annotations: Tool_Annotations)

  /* The tools operation payload (plans/builtin_activation): ML rows (active,
     non-builtin ML tools) plus a builtins section -- (base name, active)
     for EVERY registered Builtin-form mirror in MCP_Tools.thy, inactive
     included, so an empty section is distinguishable from "every mirror
     del'd" (the AVAILABILITY FLOOR guardrail: empty -> scala serves the
     full builtin table). */
  case class Tools_Reply(rows: List[Tool_Row], builtin_activation: List[(String, Boolean)])

  def decode_tools(body: XML.Body): List[Tool_Row] = {
    import XML.Decode._
    list(pair(string, pair(string, pair(string,
      pair(list(pair(string, pair(decode_ptyp _, pair(bool, pair(option(string), string))))),
        decode_annotations _)))))(body)
      .map({ case (name, (description, (form, (params, annotations)))) =>
        Tool_Row(name, description, form,
          params.map({ case (n, (t, (r, (d, ds)))) => Tool_Param(n, t, r, d, ds) }),
          annotations)
      })
  }

  def decode_tools_reply(body: XML.Body): Tools_Reply = {
    import XML.Decode._
    val (rows, activation) = pair(decode_tools, list(pair(string, bool)))(body)
    Tools_Reply(rows, activation)
  }

  /* Documentation catalogue entry-name glob matching. */
  def glob_to_regex(pattern: String): scala.util.matching.Regex = {
    val sb = new StringBuilder
    for (c <- pattern) {
      if (c == '*') sb.append(".*")
      else if ("\\.+()[]{}|^$?".contains(c)) { sb.append('\\'); sb.append(c) }
      else sb.append(c)
    }
    ("\\A" + sb.toString + "\\z").r
  }

  /* the build half (plans/readiness): runs on the background thread while
     the json-rpc loop is already serving stdin. Split out of start() so
     MCP_Server.run can publish a progress string between build and boot;
     start() below stays the synchronous build+boot convenience the test
     suites (MCP_Session_Suite) use directly. */
  def build(
    options: Options,
    session_name: String,
    session_dirs: List[Path],
    progress: Progress = new Progress
  ): Unit = {
    progress.echo("Checking session image " + session_name + " ...")
    /* Follow Isabelle Build.build_logic: no_build is the library's validity
       check, not a filesystem/database probe or a timing-based heuristic. */
    val checked = Build.build(options,
      selection = Sessions.Selection.session(session_name),
      build_heap = true, no_build = true, dirs = session_dirs)
    if (checked.ok) progress.echo("Session image " + session_name + ": reused")
    else {
      progress.echo("Session image " + session_name + ": build required")
      val built = Build.build(options,
        selection = Sessions.Selection.session(session_name),
        progress = progress, build_heap = true, dirs = session_dirs)
      if (!built.ok) {
        progress.echo("Session image " + session_name + ": build failed")
        error("Failed to build session " + quote(session_name) + ": " +
          Process_Result.RC.print(built.rc))
      }
      progress.echo("Session image " + session_name + ": build completed")
    }
  }

  private[mcp] def report_heap_inputs(
    resources: MCP_Pide_Resources, progress: Progress
  ): Unit = {
    if (progress.verbose) {
      val background = resources.session_background
      progress.echo("Isabelle installation: " + quote(Isabelle_System.getenv("ISABELLE_HOME")))
      progress.echo("Session: " + background.session_name)
      progress.echo("Session sources: " +
        quote(File.platform_path(resources.sessions_structure(background.session_name).dir)))
      /* Identical library resolver and resource Store used by start_session.
         These are resolved inputs, not a claim to observe OS file opens. */
      resources.store.session_heaps(background, logic = background.session_name).foreach { path =>
        progress.echo("Resolved heap input: " + quote(File.platform_path(path)))
      }
    }
  }

  /* the boot half (plans/readiness): assumes build() already produced a
     current heap. Validate derived configuration before starting the prover;
     after start_session returns, every failure path below owns exactly one
     raw-session or MCP_Session teardown. */
  def boot(
    options: Options,
    session_name: String,
    session_dirs: List[Path],
    theory: String,
    bridgeProfile: McpBridgeProfile,
    progress: Progress = new Progress
  ): MCP_Session = {
    val resources =
      MCP_Pide_Resources.make(options, session_name, session_dirs = session_dirs,
        progress = progress)

    /* Keep the session structure available, but defer full-library dependency
       analysis until a tool needs it. The constructor accepts it by name. */
    val structure = Sessions.load_structure(options, dirs = session_dirs)
    val store = Store(options)

    val bridgePolicy =
      PideBridgePolicy.checked(
        maxPending = options.int("mcp_max_in_flight"),
        callTimeoutSeconds = options.real("mcp_request_timeout"),
        drainTimeoutSeconds = options.real("mcp_shutdown_drain"),
        maxReplyBytes = options.int("mcp_bridge_max_reply_bytes").toLong)
        .fold(errors => error(errors.mkString("; ")), identity)

    report_heap_inputs(resources, progress)
    val session = resources.start_session(progress = progress)
    val models = new MCP_Document_Models(session)
    var ownedSession: Option[MCP_Session] = None
    var ownedRoot: Option[MCP_Root_Document] = None
    Exn.capture {
      val master = session_dirs.headOption.map(File.standard_path).getOrElse("")
      val exactImage =
        if (resources.loaded_theory(theory)) Some(theory)
        else if (!Long_Name.is_qualified(theory)) {
          val qualified = Long_Name.qualify(session_name, theory)
          if (resources.loaded_theory(qualified)) Some(qualified)
          else resources.session_base.loaded_theories.keys.filter(Long_Name.base_name(_) == theory) match {
            case List(unique) => Some(unique)
            case _ => None
          }
        }
        else None
      val imported = exactImage match {
        case Some(name) => Document.Node.Name.loaded_theory(name)
        case None => resources.import_name(Sessions.DRAFT, session.master_directory(master), theory)
      }
      progress.echo("Registry theory: " + imported.theory, verbose = true)
      val root = MCP_Root_Document.create(models, imported)
      ownedRoot = Some(root)
      root.load(progress)

      val mcpSession = new MCP_Session(session, models, session_name, session_dirs, theory,
        structure, Sessions.deps(structure, progress = progress), store,
        bridgePolicy, bridgeProfile, root)
      ownedSession = Some(mcpSession)

      mcpSession.await_bridge_ready(bridgePolicy.timing.callTimeout) match {
        case Right(()) => ()
        case Left(failure) =>
          error("PIDE bridge startup hello failed: " + failure.message)
      }

      mcpSession
    } match {
      case Exn.Res(mcpSession) => mcpSession
      case Exn.Exn(exn) =>
        val stopped = Exn.capture {
          ownedSession match {
            case Some(mcpSession) => mcpSession.stop()
            case None => stopRootSession(session, models, ownedRoot, () => ())
          }
        }
        stopped match {
          case Exn.Res(_) => ()
          case Exn.Exn(stopExn) =>
            Output.warning("Failed to stop abandoned Isabelle session: " + Exn.message(stopExn))
        }
        throw exn
    }
  }

  def start(
    options: Options,
    session_name: String,
    session_dirs: List[Path],
    theory: String,
    bridgeProfile: McpBridgeProfile,
    progress: Progress = new Progress
  ): MCP_Session = {
    build(options, session_name, session_dirs, progress)
    boot(options, session_name, session_dirs, theory, bridgeProfile, progress)
  }
}

class MCP_Session private(
  val session: MCP_Pide_Session,
  val models: MCP_Document_Models,
  val session_name: String,
  val session_dirs: List[Path],
  val theory: String,
  val structure: Sessions.Structure,
  deps_init: => Sessions.Deps,
  val store: Store,
  bridgePolicy: PideBridgePolicy,
  bridgeProfile: McpBridgeProfile,
  private val rootDocument: MCP_Session.MCP_Root_Document
) extends MCP_Backend {
  /* Successful initialization is shared by concurrent callers. A failed or
     interrupted initializer may be retried on the next access (Scala lazy val). */
  lazy val deps: Sessions.Deps = deps_init

  private final class DirectOperation {
    val id: String = UUID.random().toString
    val thread: Thread = Thread.currentThread()
    val done: Promise[Unit] = Future.promise[Unit]
    private var active = true
    private var signalled = false

    def interrupt(): Unit = synchronized {
      if (active && !signalled) {
        signalled = true
        thread.interrupt()
      }
    }

    def finish(): Unit = synchronized {
      active = false
      /* BoundedConcurrentScheduler reuses JVM workers.  Never leak one
         request's interrupt status into the next admitted request. */
      Thread.interrupted()
    }
  }

  private case class DirectState(
    closing: Boolean = false,
    operations: Map[String, DirectOperation] = Map.empty)

  private val direct_state = Synchronized(DirectState())

  override def direct_cancellable[A](
      cancellation: McpApplication.Cancellation)(body: => A): A = {
    val operation = new DirectOperation
    val admitted = direct_state.change_result { state =>
      if (state.closing) (false, state)
      else
        (true, state.copy(operations = state.operations + (operation.id -> operation)))
    }
    if (!admitted) throw Exn.Interrupt()
    cancellation.onCancel(() => operation.interrupt())
    try {
      if (cancellation.isCancelled) throw Exn.Interrupt()
      body
    }
    finally {
      operation.finish()
      direct_state.change(state =>
        state.copy(operations = state.operations - operation.id))
      operation.done.fulfill(())
    }
  }

  private def begin_direct_shutdown(): List[DirectOperation] =
    direct_state.change_result(state =>
      (state.operations.values.toList, state.copy(closing = true)))

  private val theory_mutation_probe = Synchronized[() => Unit](() => ())

  private[mcp] def set_theory_mutation_probe(probe: () => Unit): Unit =
    theory_mutation_probe.change(_ => probe)

  private def serialized_theory_mutation[A](body: => A): A =
    models.transaction { _ => theory_mutation_probe.value(); body }

  private val verification_session = java.util.UUID.randomUUID().toString

  private def revision_line(text: String): String =
    "revision: " + MCP_Document_Model.revision(text) + "\n"

  /* Derived maps must also be lazy: eager construction would force full-library
     dependency discovery during startup. Each map is retained after success. */
  private lazy val sessions_map: Map[String, (String, String, List[String])] = {
    structure.imports_graph.keys.foldLeft(Map.empty[String, (String, String, List[String])]) {
      case (acc, name) =>
        val info = structure(name)
        val theories = deps.get(name) match {
          case Some(base) =>
            base.known_theories.keys.map(Long_Name.base_name).toList.distinct.sorted
          case None => Nil
        }
        acc + (name -> (info.chapter, info.description, theories))
    }
  }

  private lazy val theory_map: Map[String, (String, Path)] = {
    structure.imports_graph.keys.foldLeft(Map.empty[String, (String, Path)]) {
      case (acc, sess_name) =>
        deps.get(sess_name) match {
          case Some(base) =>
            base.known_theories.foldLeft(acc) { case (acc2, (thy_long_name, entry)) =>
              acc2 + (thy_long_name -> (sess_name, entry.name.path))
            }
          case None => acc
        }
    }
  }

  private lazy val base_names: Map[String, List[String]] = {
    theory_map.keys.groupBy(Long_Name.base_name).view.mapValues(_.toList.sorted).toMap
  }

  /* Independent of dependency analysis: documentation discovery pays for this
     catalog on first use; reading a manual may additionally require deps. */
  private lazy val doc_catalog: List[Doc_Catalog.Section] = Doc_Catalog.make(structure)

  /* wave 5 (plans/doc_read): a manual's chapter toc, memoized per source
     session -- the sources are read-only distribution files, so scanning
     is done lazily (only manuals doc_read is actually asked about pay the
     cost) and cached forever once computed. */
  private val doc_toc_cache: Synchronized[Map[String, List[Doc_Catalog.Heading]]] =
    Synchronized(Map.empty)

  private def manual_files(session_name: String): List[Path] =
    deps.get(session_name) match {
      case Some(base) => base.proper_session_theories.map(_.path)
      case None => Nil
    }

  private def manual_toc(session_name: String): List[Doc_Catalog.Heading] =
    doc_toc_cache.change_result { cache =>
      cache.get(session_name) match {
        case Some(toc) => (toc, cache)
        case None =>
          val toc = Doc_Catalog.toc(manual_files(session_name))
          (toc, cache + (session_name -> toc))
      }
    }

  private val changed_handler: Synchronized[String => Unit] =
    Synchronized(_ => ())
  private object RegistryChange {
    final case class Entry(function: String, event: String)
    val Tools = Entry("MCP.tools_changed", "tools")
  }
  private object ChangeHandler extends Session.Protocol_Handler {
    private def changed(change: RegistryChange.Entry)(msg: Prover.Protocol_Output): Boolean = {
      changed_handler.value(change.event)
      true
    }

    private def tools_changed(msg: Prover.Protocol_Output): Boolean =
      changed(RegistryChange.Tools)(msg)

    override val functions: Session.Protocol_Functions =
      List(
        RegistryChange.Tools.function -> tools_changed)
  }

  session.init_protocol_handler(ChangeHandler)

  private val bridge =
    new PideBridge(
      new SessionPideTransport(session, PideBridgeV1.resultFunctions),
      bridgePolicy,
      new ScheduledDeadlineScheduler("mcp-pide-bridge-deadline"),
      () => current_root_selector(),
      McpBridgeOperations.operationNames,
      bridgeProfile,
      PideBridgeV1)

  private[mcp] def await_bridge_ready(timeout: PideBridgePolicy.PositiveDuration): BridgeResult[Unit] =
    bridge.awaitReady(timeout)

  private[mcp] def bridge_operation_names: Set[String] = bridge.advertisedOperationNames

  private def bridge_value[A](result: BridgeResult[A]): A =
    result match {
      case Right(value) => value
      case Left(BridgeFailure.Cancelled) => throw Exn.Interrupt()
      case Left(BridgeFailure.TimedOut(delay)) => throw MCP_Session.BridgeTimedOut(delay)
      case Left(failure) => error(failure.message)
    }

  private def bridge_result(result: BridgeResult[MCP_Session.Result]): MCP_Session.Result =
    result match {
      case Right(value) => value
      case Left(BridgeFailure.Cancelled) => MCP_Session.Error("Request cancelled")
      case Left(BridgeFailure.TimedOut(delay)) => throw MCP_Session.BridgeTimedOut(delay)
      case Left(failure) => MCP_Session.Error(failure.message)
    }

  override def set_changed_handler(handler: String => Unit): Unit =
    changed_handler.change(_ => handler)

  /* PideBridgeV1 serializes the entire typed envelope with Symbol.encode as
     the client-edge recoding step. Operation codecs therefore manipulate XML
     values and never recode an already assembled YXML string. */

  def root_context(ctx: Tool_Context): MCP_Session.Result =
    bridge_result(bridge.call(McpBridgeOperations.checkContext(None), ctx.cancellation))

  private def root_context_value(ctx: Tool_Context): String =
    root_context(ctx) match {
      case MCP_Session.Ok(context) => context
      case MCP_Session.Error(message) => error(message)
    }

  def ml_tools(ctx: Tool_Context): MCP_Session.Tools_Reply =
    ml_tools(ctx, root_context_value(ctx))

  def ml_tools(ctx: Tool_Context, context: String): MCP_Session.Tools_Reply =
    bridge_value(bridge.call(McpBridgeOperations.tools(context), ctx.cancellation))

  def ml_run(ctx: Tool_Context, name: String,
      args: List[(String, String)]): MCP_Session.Result =
    ml_run(ctx, name, args, root_context_value(ctx))

  def ml_run(ctx: Tool_Context, name: String, args: List[(String, String)],
      context: String): MCP_Session.Result =
    bridge_result(bridge.call(
      McpBridgeOperations.runTool(context, name, args), ctx.cancellation))

  /* Validate and canonicalize an opaque context locator in ML. */
  def check_context(ctx: Tool_Context, context: String): MCP_Session.Result =
    bridge_result(bridge.call(
      McpBridgeOperations.checkContext(Some(context)), ctx.cancellation))

  private[mcp] def current_root_selector(): BridgeResult[PideRootSelector] =
    rootDocument.selector()

  /* Resolving the address every theory tool takes.

     An address is an absolute path to a .thy file, or a session-qualified theory
     name.  Both end at the same place: a name is looked up to the file it names,
     and the file is resolved to a node.  Nothing is remembered between calls, so
     the same address always reaches the same node -- which is the point.  The
     directory used to be recorded per theory name, and a call that did not
     supply one recorded the empty string, after which every later call for that
     theory resolved somewhere else entirely. */

  private def is_theory_path(address: String): Boolean =
    address.endsWith(".thy") || address.contains('/') || address.contains('\\')

  private def theory_file(address: String): JFile =
    if (address.isEmpty) error("No theory given")
    else if (is_theory_path(address)) {
      val path = Path.explode(address)
      if (!path.is_absolute) {
        error("Not an absolute path: " + quote(address) +
          ". Give the full path to the theory file, or its session-qualified name.")
      }
      else path.absolute_file
    }
    else {
      /* A session-qualified name, or a base name that only one session offers.
         theory_map covers every session in the structure, image theories
         included -- their sources sit on disk beside the heap. */
      val found =
        theory_map.get(address).map(_._2) orElse {
          base_names.get(Long_Name.base_name(address)) match {
            case Some(List(unique)) => theory_map.get(unique).map(_._2)
            case _ => None
          }
        }
      found match {
        case Some(path) => path.absolute_file
        case None =>
          error("Unknown theory " + quote(address) +
            ". Give a session-qualified name (\"HOL-Library.Multiset\"), or the" +
            " full path to a theory file.")
      }
    }

  /** The node an address names.  A file inside a directory the session structure
    * knows resolves to its real session-qualified node, so diagnostics name it
    * properly; anything else becomes a draft node at that path. */
  private def theory_node(address: String): Document.Node.Name = {
    val file = theory_file(address)
    session.resources.find_theory(file) getOrElse {
      val path = File.path(file)
      session.resources.import_name(
        Sessions.DRAFT, File.standard_path(path.dir), path.drop_ext.file_name)
    }
  }

  /** Whether the prover already has this node baked into a heap image.  Asked of
    * the resolved node rather than of the address, so it does not matter which
    * form the caller used. */
  private def is_image_node(node: Document.Node.Name): Boolean =
    session.resources.loaded_theory(node)

  private def render_messages(messages: List[(XML.Elem, Position.T)]): List[String] =
    messages.map({ case (tree, pos) =>
      val line = Position.Line.get(pos)
      val kind = if (Protocol.is_error(tree)) "error" else "warning"
      "line " + line + " (" + kind + "): " + XML.content(List(tree))
    })

  /* A theory counts as verified only when nothing failed AND it consolidated.
     Nothing failed is also true of a theory that never ran, so that half alone
     would report an unchecked theory as verified.
     "incomplete" is kept distinct from "error": the first means we stopped
     waiting, the second means the prover rejected something. */
  private def node_verdict(status: Document_Status.Node_Status): String =
    if (!status.consolidated) "incomplete"
    else if (status.ok) "ok"
    else "error"

  private def node_verified(status: Document_Status.Node_Status): Boolean =
    status.ok && status.consolidated

  /* Render a per-node verdict report; isError only on genuine errors
     (server_commands.scala's Use_Theories reference idiom for messages and
     positions), never on warnings alone -- pinned as the warning policy
     (plans/verify step 1).

     Exn.capture alone is not enough: it deliberately rethrows interrupts so
     that Isabelle's own code propagates cancellation, and a cancelled wait
     raises exactly that. A tool has to answer its caller, so the interrupt is
     captured here and rendered as a cancellation. */
  private def verify_result(
    ctx: Tool_Context, address: String, node: Document.Node.Name,
      expected_revision: String): MCP_Session.Result = {
    val result =
      try {
        Exn.capture {
          /* Refresh before registering, not after: registration reads a theory
             it does not yet model straight from disk, so refreshing first leaves
             each file read once. */
          models.transaction { txn =>
            // Adopt root-tool source changes at entry, never after capturing a
            // verdict. PIDE evaluates the required root asynchronously; verifying
            // a different theory need not wait for that unrelated evaluation.
            txn.refresh(rootDocument.node)
            txn.register(rootDocument.node, ctx.progress)
            txn.refresh(node)
            txn.register(node, ctx.progress)
            if (expected_revision.nonEmpty) txn.require_revision(node, expected_revision)
          }
          // The enclosing document transaction remains held during the wait.
          models.await(node, ctx, ctx.progress)
        }
      }
      catch {
        case exn: Throwable if Exn.is_interrupt(exn) =>
          Exn.Exn[MCP_Document_Models.Await_Result](exn)
      }
    result match {
      case Exn.Res(awaited) =>
        val lines =
          for ((node_name, status) <- awaited.nodes) yield {
            val snapshot = awaited.snapshot(node_name)
            val msgs = render_messages(snapshot.messages)
            val header = node_name.theory + ": " + node_verdict(status)
            if (msgs.isEmpty) header else header + "\n" + msgs.map("  " + _).mkString("\n")
          }
        val verified = awaited.nodes.forall({ case (_, status) => node_verified(status) })
        val checked = awaited.snapshot(node).node.source
        val text = revision_line(checked) +
          "verification_revision: " + verification_session + ":" + awaited.version.id + "\n" +
          lines.mkString("\n")
        if (verified) MCP_Session.Ok(text) else MCP_Session.Error(text)
      case Exn.Exn(exn) if Exn.is_interrupt(exn) =>
        MCP_Session.Error("Cancelled while checking " + quote(address))
      case Exn.Exn(exn) =>
        MCP_Session.Error(
          "Failed to load theory " + quote(address) + ": " + MCP_Server.plain_message(exn))
    }
  }

  /* the editing surface (plans/edit_theory) */

  /** The one editability rule, as a refusal message when it applies.
    *
    * PIDE stops this case already, but only by discarding the edit and attaching
    * a diagnostic -- which reads to an agent like a successful edit
    * (plans/edit_theory INV5).  Editability is positional and not configurable:
    * what the deployment provides as an image is fixed, and what is on disk under
    * the server's own session is the agent's.
    *
    * Reading is not refused: the source of an image theory is on disk beside the
    * heap, and reading it is useful.  Only changing it is impossible. */
  private def image_refusal(
    verb: String, address: String, node: Document.Node.Name
  ): Option[String] =
    if (is_image_node(node)) {
      Some("Cannot " + verb + " " + quote(address) + ": " + quote(node.theory) +
        " is part of a heap image, so it is not a document the prover can be" +
        " asked to change. To work on those sources, start the server in their" +
        " directory, where they are theories rather than an image.")
    }
    else None

  private def theory_failure(verb: String, name: String, exn: Throwable): MCP_Session.Result =
    if (Exn.is_interrupt(exn)) MCP_Session.Error("Cancelled while " + verb + " " + quote(name))
    else MCP_Session.Error(
      "Cannot " + verb + " " + quote(name) + ": " + MCP_Server.plain_message(exn))

  private def capture_theory[A](verb: String, name: String)(
      body: => MCP_Session.Result): MCP_Session.Result =
    (try Exn.capture(body)
     catch { case exn: Throwable if Exn.is_interrupt(exn) => Exn.Exn[MCP_Session.Result](exn) }
    ) match {
      case Exn.Res(result) => result
      case Exn.Exn(exn) => theory_failure(verb, name, exn)
    }

  /** Return the theory as the prover holds it.
    *
    * Not the file: after an edit the document is what the prover is checking, and
    * it is also the only text an edit_theory offset means anything against
    * (plans/edit_theory INV7).
    *
    * The document is in the prover's form, with symbols spelled out; the client
    * edge decodes every content block to glyphs (MCP_Server.text_result), and
    * edit_theory normalizes old_string back, so the two agree either way. */
  def read_theory(ctx: Tool_Context, file_path: String, offset: String,
      limit: String): MCP_Session.Result =
    serialized_theory_mutation {
      capture_theory("read", file_path) {
        val node = theory_node(file_path)
        if (is_image_node(node)) {
          /* No document copy to read: the prover has this theory from the heap
             and holds no text for it. Its source is on disk, so read that and
             say which it was. */
          val text = MCP_Document_Model.normalize(File.read(theory_file(file_path)))
          MCP_Session.Ok(revision_line(text) + MCP_Session.window_lines(text, offset, limit))
        }
        else {
          models.transaction { txn =>
            txn.refresh(node)
            txn.register(node, ctx.progress)
            txn.get(node) match {
              case Some(model) =>
                MCP_Session.Ok(revision_line(model.text) + MCP_Session.window_lines(model.text, offset, limit))
              case None =>
                MCP_Session.Error("Cannot read " + quote(file_path) + ": it resolved to " +
                  quote(node.theory) + ", which the document does not hold")
            }
          }
        }
      }
    }

  /** Replace `old_string` with `new_string`.
    *
    * Exactly one occurrence unless `replace_all`, or nothing is applied
    * (plans/edit_theory INV6). The agent supplies the change, as it does to its
    * own Edit tool; there is no diff algorithm here. Uniqueness doubles as the
    * drift guard -- if what we hold no longer matches what the agent believes,
    * refusing is better than editing the wrong place.
    *
    * It returns as soon as the edit is taken, without waiting for the prover.
    * Pushing the edit is itself the instruction to check, so the prover starts
    * working while the agent is still editing, and the verify that follows often
    * collects a result that is already finished. */
  def edit_theory(ctx: Tool_Context, file_path: String, old_string: String,
      new_string: String, replace_all: Boolean, expected_revision: String): MCP_Session.Result =
    serialized_theory_mutation {
      if (old_string.isEmpty) {
        MCP_Session.Error("Cannot edit " + quote(file_path) + ": old_string is empty")
      }
      else capture_theory("edit", file_path) {
        val node = theory_node(file_path)
        image_refusal("edit", file_path, node) match {
          case Some(message) => MCP_Session.Error(message)
          case None =>
            /* One transaction over the read, the match and every application:
               an offset means something only against the text it was located in,
               and edit_at applies it by position without checking what it
               deletes. */
            models.transaction { txn =>
              if (txn.is_modelled(node)) txn.require_revision(node, expected_revision)
              txn.get(node) match {
                case None =>
                  MCP_Session.Error("Cannot edit " + quote(file_path) +
                    ": read it first. old_string is matched against the theory as the" +
                    " prover holds it, and read_theory is the only source of that.")
                case Some(model) =>
                  /* Bring old_string into the document's own form first: the
                     client edge decodes symbols on the way out, so what the
                     agent quotes back is not byte-identical to what we hold. */
                  val target = MCP_Document_Model.normalize(old_string)
                  MCP_Session.match_offsets(model.text, target) match {
                    case Nil =>
                      MCP_Session.Error("Cannot edit " + quote(file_path) +
                        ": old_string was not found. It is matched against the text" +
                        " read_theory returned, exactly, including whitespace.")
                    case offsets if offsets.length > 1 && !replace_all =>
                      MCP_Session.Error("Cannot edit " + quote(file_path) + ": old_string" +
                        " matches " + offsets.length + " times, so which one is meant" +
                        " is a guess. Include enough surrounding text to make it unique," +
                        " or pass replace_all to change every occurrence.")
                    case offsets =>
                      /* Right to left: an earlier replacement would move every
                         offset after it. */
                      if (offsets.sliding(2).exists(pair =>
                          pair.length == 2 && pair(1) < pair(0) + target.length))
                        error("Cannot replace overlapping matches")
                      txn.edit(node, offsets, target, new_string)
                      val where =
                        if (offsets.length == 1) {
                          " at line " +
                            (Library.count_newlines(model.text.substring(0, offsets.head)) + 1)
                        }
                        else " in " + offsets.length + " places"
                      MCP_Session.Ok(revision_line(txn.get(node).get.text) +
                        "Edited " + quote(node.theory) + where + ".")
                  }
              }
            }
        }
      }
    }

  /** Replace a theory's whole text, or create one that does not exist.
    *
    * Only what differs between the old text and the new reaches the prover, so
    * this is not the whole-file replace the old path performed -- but the agent
    * has to send the whole text, which is why edit_theory exists beside it.
    *
    * Overwriting a theory that was never read fails: the server cannot tell an
    * intended replacement from an agent that did not know the file was there. */
  def write_theory(ctx: Tool_Context, file_path: String,
      content: String, expected_revision: String): MCP_Session.Result =
    serialized_theory_mutation {
      capture_theory("write", file_path) {
        val node = theory_node(file_path)
        image_refusal("write", file_path, node) match {
          case Some(message) => MCP_Session.Error(message)
          case None =>
            /* One transaction over the question and the branch it chooses: which
               of the three this is depends on whether the document holds the
               node, and that must not change underneath the answer. */
            models.transaction { txn =>
              if (txn.is_modelled(node)) {
                txn.require_revision(node, expected_revision)
                txn.set_text(node, content)
                MCP_Session.Ok(revision_line(txn.get(node).get.text) + "Wrote " + quote(node.theory) + ".")
              }
              else if (node.path.is_file) {
                MCP_Session.Error("Cannot write " + quote(file_path) + ": the file exists" +
                  " but has not been read. read_theory first, so that replacing it is a" +
                  " decision rather than an accident.")
              }
              else {
                if (expected_revision.nonEmpty)
                  error("Revision conflict: theory no longer exists")
                Isabelle_System.make_directory(node.path.dir)
                // CREATE_NEW refuses a file created since the existence check.
                java.nio.file.Files.writeString(node.path.file.toPath,
                  MCP_Document_Model.normalize(content),
                  java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
                try {
                  txn.register(node, ctx.progress)
                  MCP_Session.Ok(revision_line(txn.get(node).get.text) + "Created " + quote(node.theory) + ".")
                }
                catch {
                  case exn: Throwable =>
                    /* The header is only read when the node is registered, which
                       is after the write -- so a text whose header names another
                       theory is refused only at this point. A tool that answers
                       "cannot write" must not have written, so the file goes away
                       with the refusal. */
                    // Best-effort rollback must not knowingly delete an external edit.
                    if (node.path.is_file &&
                        MCP_Document_Model.normalize(File.read(node.path)) ==
                          MCP_Document_Model.normalize(content)) node.path.file.delete()
                    throw exn
                }
              }
            }
        }
      }
    }

  /* Answer "is this theory, as it now stands on disk, verified?".

     The document model does the work: the theory and every source theory it
     imports become models, anything that changed on disk is pushed as an edit,
     and the wait returns once each node has consolidated or stopped running.
     PIDE reuses evaluations where their command and dependency state permit.
     The result identifies the captured text and document version, not live disk. */
  def verify(ctx: Tool_Context, file_path: String, expected_revision: String): MCP_Session.Result =
    serialized_theory_mutation {
      capture_theory("verify", file_path) {
        val node = theory_node(file_path)
        if (is_image_node(node)) {
          /* Nothing to check: the prover has it from the heap already. Say so,
             rather than reporting an empty node set as a clean result. */
          if (expected_revision.nonEmpty)
            error("Cannot verify a source revision of a heap image")
          MCP_Session.Ok(node.theory + ": image\n" +
            "  this theory is part of a heap image; it was checked when the image" +
            " was built and is not part of the document")
        }
        else verify_result(ctx, file_path, node, expected_revision)
      }
    }

  /* unlike verify, unload_theory needs an actual document-level removal.
     The registry computes it from the text it holds, which by construction is
     the text the document holds, so the removal covers exactly what is there --
     the property the old purge path could not offer, since it updated its own
     bookkeeping without pushing the edits and left the two to drift. */
  def unload_theory(file_path: String): MCP_Session.Result =
    serialized_theory_mutation {
      capture_theory("unload", file_path) {
        val node = theory_node(file_path)
        image_refusal("unload", file_path, node) match {
          case Some(message) => MCP_Session.Error(message)
          case None =>
            if (rootDocument.owns(node)) {
              MCP_Session.Error("Cannot unload " + quote(node.theory) +
                ": it is required by the MCP root")
            }
            else if (models.transaction(_.remove(node))) {
              MCP_Session.Ok("Unloaded " + quote(node.theory))
            }
            else {
              MCP_Session.Error("Cannot unload " + quote(file_path) +
                ": the document does not hold it")
            }
        }
      }
    }

  /* wave 3 library discovery tools: pure functions over structure/deps
     maps and store (no prover) */

  /* list_sessions: return all known sessions as text report with metadata. */
  def list_sessions_info(): MCP_Session.Result = {
    val sessions = sessions_map
      .map { case (name, (chapter, description, theories)) =>
        val heap_present = store.get_session(name).defined
        (name, chapter, description, heap_present, name == session_name, theories.length)
      }
      .toList
      .sortBy(_._1)
    val header = "   session       chapter  heap  theories"
    val rows = sessions.map { case (name, chapter, desc, heap, is_base, count) =>
      val heap_marker = if (heap) "✓" else " "
      val base_marker = if (is_base) " [BASE]" else ""
      "%-18s %-12s  %s      %3d%s".format(name, chapter, heap_marker, count, base_marker)
    }
    MCP_Session.Ok(if (rows.isEmpty) header else header + "\n" + rows.mkString("\n"))
  }

  /* list_theories: return theories in a given session with file paths. */
  def list_theories_info(sess: String): MCP_Session.Result = {
    sessions_map.get(sess) match {
      case None =>
        MCP_Session.Error("Unknown session " + quote(sess) + "; use list_sessions to discover")
      case Some((_, _, theories)) =>
        val header = "   theory name"
        val rows = theories.sorted
        MCP_Session.Ok(if (rows.isEmpty) header else header + "\n" + rows.map("   " + _).mkString("\n"))
    }
  }

  /* Both halves delegate to Source_Search, which is a pure function of the
     catalogue so the declared scala-unit obligations are actually reachable
     without a live session. */

  def find_theories(pattern: String): MCP_Session.Result =
    MCP_Session.Ok(Source_Search.find_theories(theory_map, pattern))

  def search_sources(pattern: String): MCP_Session.Result =
    MCP_Session.Ok(Source_Search.search_sources(theory_map, pattern))

  /* doc_list: the memoized catalog, glob-filtered and rendered -- see
     Doc_Catalog.render for the filtering/rendering rules. */
  def doc_list(pattern: String): MCP_Session.Result =
    MCP_Session.Ok(Doc_Catalog.render(doc_catalog, pattern))

  /* doc_read (plans/doc_read): resolve `name` through the catalog
     doc_list serves, then dispatch on entry kind -- manual (source
     session), plain (direct file), pdf only (no plain-text source). */
  def doc_read(name: String, section: String, lines: String): MCP_Session.Result = {
    if (section.nonEmpty && lines.nonEmpty)
      return MCP_Session.Error(
        "doc_read: \"section\" and \"lines\" are mutually exclusive -- section addresses " +
        "manuals, lines addresses plain-text entries")

    doc_catalog.flatMap(_.entries).find(_.name == name) match {
      case None =>
        MCP_Session.Ok(
          "no documentation entry " + quote(name) + "; call doc_list to see the catalog")

      case Some(entry) if entry.source == "pdf only" =>
        if (section.nonEmpty || lines.nonEmpty)
          MCP_Session.Error(
            "doc_read: " + quote(name) + " has no plain-text source in this distribution " +
            "(pdf only at " + entry.path.toString + "); section/lines do not apply")
        else
          MCP_Session.Ok(
            "pdf only at " + entry.path.toString + "; no plain-text source in this " +
            "distribution -- the host agent can read the pdf directly.")

      case Some(entry) if entry.source == "plain" =>
        if (section.nonEmpty)
          MCP_Session.Error(
            "doc_read: " + quote(name) + " is a plain-text entry -- it has no sections " +
            "(use \"lines\" to window it, or omit both for the first window)")
        else
          Doc_Catalog.plain_read(entry.path, lines) match {
            case Right(text) => MCP_Session.Ok(text)
            case Left(msg) => MCP_Session.Error("doc_read: " + msg)
          }

      case Some(entry) => // manual: entry.source names the doc session
        if (lines.nonEmpty)
          MCP_Session.Error(
            "doc_read: " + quote(name) + " is a manual -- \"lines\" addresses plain-text " +
            "entries; use \"section\" instead (omit both for the table of contents)")
        else {
          val toc = manual_toc(entry.source)
          if (section.isEmpty) MCP_Session.Ok(Doc_Catalog.render_toc(toc))
          else
            Doc_Catalog.find_section(toc, section) match {
              case Doc_Catalog.Unique(heading) =>
                val headings_in_file = toc.filter(_.file == heading.file)
                MCP_Session.Ok(Doc_Catalog.section_text(headings_in_file, heading))
              case Doc_Catalog.Ambiguous(candidates) =>
                MCP_Session.Ok(
                  "ambiguous section " + quote(section) + ", matches:\n" +
                  Doc_Catalog.render_toc(candidates))
              case Doc_Catalog.No_Match =>
                MCP_Session.Ok(
                  "no section matching " + quote(section) + " in " + quote(name) +
                  "; call doc_read without \"section\" for the table of contents")
            }
        }
    }
  }

  def stop(): Unit = {
    val direct_operations = begin_direct_shutdown()
    try {
      direct_operations.foreach(_.interrupt())
      try {
        bridge.beginStop() match {
          case BridgeDrainOutcome.Failed(failure) =>
            Output.warning("PIDE bridge drain failed: " + failure.message +
              "; forcing Isabelle session stop")
          case BridgeDrainOutcome.Acknowledged | BridgeDrainOutcome.SessionTerminated => ()
        }
      }
      catch {
        case NonFatal(exn) =>
          Output.warning("PIDE bridge drain raised " + Exn.message(exn) +
            "; forcing Isabelle session stop")
      }
      direct_operations.foreach(_.done.join)
    }
    finally {
      MCP_Session.stopRootSession(session, models, Some(rootDocument), () => bridge.sessionStopped())
    }
    ()
  }
}

/*  Title:      mcp/src/mcp_server.scala

MCP server over stdio: newline-delimited JSON-RPC 2.0 on stdin/stdout.

Nothing but protocol replies may be written to stdout; all logging goes
through the given progress (Console_Progress(stderr = true) in the tool).
*/

package isabelle.mcp

import isabelle._
import isabelle.document._
import isabelle.mcp.application.McpApplication
import isabelle.mcp.connection._
import isabelle.mcp.events.Server_State_Events
import isabelle.mcp.protocol.JsonRpc
import isabelle.mcp.tools

import java.io.{BufferedReader, PrintStream}

object MCP_Server {
  val server_name = "isabelle-mcp"
  val server_version = "0.1.0"
  val default_protocol_version = ProtocolRevision.V2025_03_26.value

  /* The prover options the server runs with.  The preferences source is named
     here, in one place.  The server ships its own preferences, and they win over
     the user's $ISABELLE_HOME_USER/etc/preferences.  The user's file still counts
     for the rest: the private state of a checkout sets system_heaps there. */
  val PREFS: Path = Path.explode("$ISABELLE_MCP_HOME/etc/preferences")

  def preferences(): String = Options.read_prefs() + "\n" + File.read(PREFS)

  def init_options(): Options = Options.init(prefs = preferences())

  def ml_tool_schema(schema: MCP_Session.Tool_Schema, progress: Progress = new Progress): JSON.Object.T = {
    def render(value: MCP_Session.Tool_Schema): JSON.Object.T = {
      progress.expose_interrupt()
      value match {
      case MCP_Session.Schema_String => JSON.Object("type" -> "string")
      case MCP_Session.Schema_Bool => JSON.Object("type" -> "boolean")
      case MCP_Session.Schema_Integer => JSON.Object("type" -> "integer")
      case MCP_Session.Schema_Array(item) =>
        JSON.Object("type" -> "array", "items" -> render(item))
      case MCP_Session.Schema_Object(fields) =>
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object(fields.map(field =>
            field.name -> (render(field.schema) ++ JSON.Object("description" -> field.description)))*),
          "required" -> fields.filter(_.required).map(_.name),
          "additionalProperties" -> false)
    }
    }
    render(schema)
  }

  /* renderer over the row's own declared MCP_Session.Tool_Annotations
     (plans/param_schema_v2 step 5) -- the hint set is a per-row property
     now (an isar (annotations <bucket>) clause, or ML's default), not
     inferred from the form tag: only Some hints render, so an all-absent
     record (no ML tool currently produces one, but the type allows it)
     yields no "annotations" key at all. */
  def ml_tool_annotations(annotations: MCP_Session.Tool_Annotations): Option[JSON.Object.T] = {
    val fields =
      annotations.read_only.toList.map("readOnlyHint" -> _) :::
      annotations.idempotent.toList.map("idempotentHint" -> _) :::
      annotations.destructive.toList.map("destructiveHint" -> _) :::
      annotations.open_world.toList.map("openWorldHint" -> _)
    if (fields.isEmpty) None else Some(JSON.Object(fields*))
  }


  /* exposed names for ML registry entries (plans/mcp_tool_registry).

     Rows cross the bridge under their full internal names ("MCP_Tools.
     shout"); clients see the base name when it is unambiguous within the
     served set and not reserved (builtins always win the bare name),
     otherwise the sanitized full name. MCP tool names must match
     ^[a-zA-Z0-9_-]{1,64}$: dots become "__", any other foreign character
     becomes "_". Entries whose exposed name is still taken (reserved, or
     a duplicate after sanitization) are DROPPED rather than shadowing.
     Pure function of the row set: tools/call resolves
     through the same map their listing used. */

  def sanitize_name(name: String): String = {
    val sanitized =
      name.replace(".", "__").nn.map(c =>
        if (c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' ||
            c == '_' || c == '-') c
        else '_')
    (if (sanitized.isEmpty) "_" else sanitized).take(64)
  }

  def exposure(names: List[String], reserved: Set[String] = Set.empty): Map[String, String] = {
    val bases = names.map(name => sanitize_name(Long_Name.base_name(name)))
    val counts = bases.groupBy(identity).view.mapValues(_.length).toMap
    val candidates =
      names.lazyZip(bases).map((name, base) =>
        (name, if (counts(base) == 1 && !reserved(base)) base else sanitize_name(name)))
    candidates.foldLeft((Map.empty[String, String], reserved)) {
      case ((map, taken), (name, exposed)) =>
        if (taken(exposed)) (map, taken)
        else (map + (name -> exposed), taken + exposed)
    }._1
  }


  /* Builtin tools run through explicit Scala backend handlers.
     tools/list merges these with
     the ML tool registry; builtins always keep their bare name -- ML
     rows carry full internal names and go through exposure() above, so
     a colliding ML tool falls back to its sanitized qualified name (or
     is dropped if even that is taken). */

  case class Builtin_Tool(
    name: String,
    description: String,
    input_schema: JSON.Object.T,
    annotations: JSON.Object.T,
    handler_fn: (MCP_Backend, List[(String, String)]) => Tool[MCP_Session.Result]) {
    def handler(backend: MCP_Backend, ctx: Tool_Context,
      args: List[(String, String)]): MCP_Session.Result =
      backend.direct_cancellable(ctx.cancellation) {
        handler_fn(backend, args).result(ctx)(identity)
      }
  }

  val read_only_annotations: JSON.Object.T =
    JSON.Object("readOnlyHint" -> true, "idempotentHint" -> true, "openWorldHint" -> false)

  val mutating_annotations: JSON.Object.T =
    JSON.Object("readOnlyHint" -> false, "idempotentHint" -> false, "openWorldHint" -> false)

  val idempotent_mutating_annotations: JSON.Object.T =
    JSON.Object("readOnlyHint" -> false, "idempotentHint" -> true, "openWorldHint" -> false)

  def pass_arg(args: List[(String, String)], key: String): String =
    args.collectFirst({ case (`key`, v) => v }).getOrElse("")

  /* json_args repeats the key for each element of a JSON array. */
  def pass_list(args: List[(String, String)], key: String): List[String] =
    args.collect({ case (`key`, v) => v })

  /* json_args stringifies every non-string value through JSON.Format, so a JSON
     boolean arrives as "true"/"false" and an absent one as "". */
  def pass_flag(args: List[(String, String)], key: String): Boolean =
    pass_arg(args, key) == "true"

  val builtins: List[Builtin_Tool] =
    List(tools.Verify.verify_tool,
      tools.ReadTheory.read_theory_tool, tools.EditTheory.edit_theory_tool,
      tools.WriteTheory.write_theory_tool, tools.ListSessions.list_sessions_tool,
      tools.ListTheories.list_theories_tool, tools.SearchSources.search_sources_tool,
      tools.FindTheories.find_theories_tool,
      tools.DocList.doc_list_tool, tools.DocRead.doc_read_tool)

  val all_builtin_names: List[String] = builtins.map(_.name)

  /* JSON arrays become repeated named arguments in array order. */
  def json_args(arguments: JSON.Object.T): List[(String, String)] =
    arguments.toList.flatMap({
      case (key, value: String) => List(key -> value)
      case (key, values: List[_]) =>
        values.map({
          case v: String => key -> v
          case v => key -> JSON.Format(v)
        })
      case (key, value) => List(key -> JSON.Format(value))
    })


  /* json-rpc 2.0 */

  object RPC {
    val PARSE_ERROR = JsonRpc.ErrorCode.ParseError
    val INVALID_REQUEST = JsonRpc.ErrorCode.InvalidRequest
    val METHOD_NOT_FOUND = JsonRpc.ErrorCode.MethodNotFound
    val INVALID_PARAMS = JsonRpc.ErrorCode.InvalidParams

    def response(id: JSON.T, result: JSON.T): JSON.Object.T =
      JSON.Object("jsonrpc" -> "2.0", "id" -> id, "result" -> result)

    def error(id: JSON.T, code: Int, message: String): JSON.Object.T =
      JSON.Object("jsonrpc" -> "2.0", "id" -> id,
        "error" -> JSON.Object("code" -> code, "message" -> message))
  }

  /* the outbound half of the client-edge recoding boundary (spec:
     "symbol recoding at the client edge"). Isabelle's convention is ML
     speaks symbol notation (\<Longrightarrow>) and Scala speaks unicode
     (==>); Isabelle/Scala enforces it in Pure/PIDE/prover.scala, but
     ONLY on the non-protocol channel -- message_output decodes ordinary
     output chunks and deliberately skips PROTOCOL ones. The mcp bridge
     rides the protocol channel exclusively (protocol_command_raw for the
     common MCP.bridge envelope), so nothing
     upstream ever decodes for us and the client would otherwise see raw
     \<open>...\<close>.

     Decoding here, at the single point where text becomes an mcp
     content block, rather than at each per-chunk parse site: it catches
     every string regardless of which channel produced it, and
     Symbol.decode is idempotent on already-unicode text (its recoder
     only rewrites \-initiated sequences, and its own output contains
     none), so text that DID come through the decoded channel --
     Verify_Report over command results -- is unharmed.

     Consequence, recorded with the decision: the client-edge property
     is identity up to symbol normalization, not byte identity. Text
     holding a literal \<foo> meant verbatim comes back as the glyph.
     Byte fidelity still holds below this point. */
  def text_result(text: String, is_error: Boolean = false): JSON.Object.T = {
    val result =
      JSON.Object("content" ->
        List(JSON.Object("type" -> "text", "text" -> Symbol.decode(text))))
    if (is_error) result + ("isError" -> true) else result
  }

  /* server startup and readiness (plans/readiness, spec "server startup
     and readiness"): MCP_Session.start (build_heap + start_session +
     use_theories) runs on a background thread instead of gating serve()'s
     first stdin read -- the prover genuinely cannot start without a built
     heap, so the only move is to stop making the CLIENT wait for it.
     Not_Ready carries a short human progress string ("building
     SESSION" / "starting session SESSION"); Ready carries the live
     backend once build+boot succeed; Failed is terminal for the process
     (no retry loop -- restarting the server is the recovery). */
  type Readiness = McpApplication.Readiness
  val Not_Ready = McpApplication.Not_Ready
  val Ready = McpApplication.Ready
  val Failed = McpApplication.Failed

  /* decode_message / plain_message: prover and build error text often
     carries YXML position markup (e.g. "Duplicate session ... \x05\x06
     position\x06line=1..."), which is literal 0x05/0x06 control bytes
     once serialized -- unreadable garbage to an MCP client, and exactly
     the text a client must act on when reported through Failed. Same
     idiom as MCP_Session.Handler.ir_result: YXML.parse_body on ordinary
     (non-YXML) text is a safe no-op, yielding a single Text leaf, so
     this is harmless to apply to messages that never had markup at all.
     Malformed/partial markup makes parse_body raise "Malformed YXML";
     Exn.capture guards that so a decode failure falls back to the raw
     string instead of losing the message entirely. */
  def decode_message(s: String): String =
    Exn.capture { XML.content(YXML.parse_body(YXML.Source(s))) } match {
      case Exn.Res(text) => text
      case Exn.Exn(_) => s
    }

  def plain_message(exn: Throwable): String = decode_message(Exn.message(exn))


  /* request handling: pure JSON in, JSON out — no I/O, no session,
     unit-testable against any MCP_Backend */

  class Handler(
    readiness: () => Readiness,
    session_name: String = "",
    session_dirs: List[Path] = Nil,
    theory: String = "",
    application: Option[McpApplication] = None
  ) {
    /* pre-readiness Handler(backend) construction (every existing test and
       serve() call site): the backend is live from the start, so this is
       just Ready(backend) with no session identity to report -- session
       identity only matters for the Not_Ready/Failed messages below,
       which this shape never produces. */
    def this(backend: MCP_Backend) = this(() => Ready(backend))

    private val mcp_application =
      application.getOrElse(
        ConnectionRuntime.isabelleApplication(readiness, session_name, session_dirs, theory))

    private def application_response(
      id: JSON.T, outcome: McpApplication.Outcome): Option[JSON.Object.T] =
      outcome match {
        case McpApplication.Outcome.Result(value) => Some(RPC.response(id, value))
        case McpApplication.Outcome.InvalidParams(message) =>
          Some(RPC.error(id, RPC.INVALID_PARAMS, message))
        case McpApplication.Outcome.TimedOut(_) =>
          Some(RPC.error(id, ConnectionKernel.RequestTimedOut, "Request timed out"))
        case McpApplication.Outcome.Failed(error) =>
          Some(JSON.Object("jsonrpc" -> "2.0", "id" -> id, "error" -> error))
      }

    private def execute(
      id: JSON.T, operation: McpApplication.Operation): Option[JSON.Object.T] =
      application_response(id, mcp_application.execute(operation, Tool_Context.detached))

    def handle(json: JSON.T): Option[JSON.Object.T] = {
      val id = JSON.value(json, "id").orNull
      val has_id = JSON.value(json, "id").isDefined

      JSON.string(json, "method") match {
        case None =>
          if (has_id) Some(RPC.error(id, RPC.INVALID_REQUEST, "Missing method")) else None

        case Some("initialize") =>
          val protocol_version =
            JSON.value(json, "params").flatMap(JSON.string(_, "protocolVersion"))
              .getOrElse(default_protocol_version)
          Some(RPC.response(id,
            JSON.Object(
              "protocolVersion" -> protocol_version,
              "capabilities" ->
                JSON.Object(
                  "tools" -> JSON.Object("listChanged" -> true)),
              "serverInfo" ->
                JSON.Object("name" -> server_name, "version" -> server_version))))

        case Some("notifications/initialized") => None

        case Some("ping") => Some(RPC.response(id, JSON.Object()))

        case Some("tools/list") =>
          execute(id, McpApplication.Operation.ToolsList)

        case Some("tools/call") =>
          val params = JSON.value(json, "params").getOrElse(JSON.Object())
          JSON.string(params, "name") match {
            case None => Some(RPC.error(id, RPC.INVALID_PARAMS, "Missing tool name"))
            case Some(name) =>
              val arguments =
                JSON.value(params, "arguments") match {
                  case Some(obj: JSON.Object.T @unchecked) => obj
                  case _ => JSON.Object()
                }
              execute(id, McpApplication.Operation.ToolsCall(name, arguments))
          }

        case Some(method) =>
          if (has_id) Some(RPC.error(id, RPC.METHOD_NOT_FOUND, "Method not found: " + method))
          else None
      }
    }

    def handle_line(line: String): Option[JSON.Object.T] =
      JSON.Format.unapply(line) match {
        case None => Some(RPC.error(null, RPC.PARSE_ERROR, "Parse error"))
        case Some(json) => handle(json)
      }
  }


  private def validatedConnectionPolicy(options: Options): ConnectionPolicy =
    ConnectionPolicy.fromOptions(options) match {
      case Right(policy) => policy
      case Left(message) => error("mcp_server: invalid connection policy: " + message)
    }

  /* Injectable stream seam: the composition root selects its buffered data
     plane, so tests exercise the same connection assembly rather than a
     Handler bypass. */
  def serve(
    readiness: () => Readiness,
    in: BufferedReader,
    out: PrintStream,
    progress: Progress,
    session_name: String,
    session_dirs: List[Path],
    theory: String,
    install_changed_sender: (String => Unit) => Unit,
    on_shutdown: () => Unit,
    policy: ConnectionPolicy
  ): Unit =
    ConnectionRuntime.buffered(
      readiness, in, out, progress, session_name, session_dirs, theory,
      install_changed_sender, _ => (), on_shutdown, policy,
      ConnectionKernel.ServerInfo(server_name, server_version)).serve()

  def serve(
    backend: MCP_Backend,
    in: BufferedReader,
    out: PrintStream,
    progress: Progress = new Progress,
    policy: ConnectionPolicy = validatedConnectionPolicy(init_options())
  ): Unit =
    serve(() => Ready(backend), in, out, progress,
      session_name = "", session_dirs = Nil, theory = "",
      install_changed_sender = backend.set_changed_handler,
      on_shutdown = () => backend.stop(),
      policy = policy)


  private[mcp] case class Startup_Error(
    stage: String,
    cause: Throwable,
    context: String = "",
    diagnostics: () => String = () => ""
  ) extends RuntimeException("Startup failed during " + stage, cause) {
    def diagnostic: String = plain_message(cause)
    def render: String =
      List(getMessage.nn, context, diagnostic, diagnostics()).filter(_.nonEmpty).mkString("\n")
  }

  private[mcp] def startup_step[A](stage: String, context: String)(body: => A): A =
    try body
    catch {
      case problem: Startup_Error => throw problem
      case exn: Throwable => throw Startup_Error(stage, exn, context)
    }

  /* The one state of the server process, see mcp_server_state.scala.  All changes of
     state take transition_lock, so the calls of transitions come in the order of the
     changes.  The state itself is in cell, whose lock is never held during such a call:
     requests read the state, and callbacks are installed, without waiting for it.
     Send catalogue invalidation only after publication, outside both locks. */
  private[mcp] final class Startup_Readiness(stage: String, context: String = "",
    transitions: Server_Transitions = Server_State_Events
  ) {
    private case class State(server: Server_State, sender: Option[String => Unit] = None)

    private val cell = Synchronized(State(Server_State.Starting(stage)))
    private val transition_lock = new AnyRef
    private var current: Server_Transitions.State = transitions.starting(stage)

    /* The change is visible before its transition is called. */
    private def move(server: Server_State)(transition: => Server_Transitions.State): Unit = {
      cell.change(_.copy(server = server))
      current = transition
    }

    def state: Server_State = cell.value.server
    def readiness: Readiness = state.serving.readiness

    def enter(next: String): Unit = transition_lock.synchronized {
      (state, current) match {
        case (Server_State.Starting(stage), starting: Server_Transitions.Starting)
          if stage != next => move(Server_State.Starting(next)) { starting.starting(next) }
        case _ =>
      }
    }

    def step[A](next: String)(body: => A): A = {
      enter(next)
      startup_step(next, context)(body)
    }

    def fail(exn: Throwable): Startup_Error = transition_lock.synchronized {
      val problem = (exn, state.serving) match {
        case (problem: Startup_Error, _) => problem
        case (_, Server_State.Starting(stage)) => Startup_Error(stage, exn, context)
        case _ => Startup_Error("startup", exn, context)
      }
      current match {
        case starting: Server_Transitions.Starting =>
          move(Server_State.Start_Failed(problem)) { starting.start_failed() }
        case _ =>
      }
      problem
    }

    def report_failure(exn: Throwable, progress: Progress): Startup_Error = {
      val (problem, first) = transition_lock.synchronized {
        val first = current.isInstanceOf[Server_Transitions.Starting]
        (fail(exn), first)
      }
      if (first) progress.echo_error_message(problem.render)
      problem
    }

    def publish_ready(backend: MCP_Backend): Boolean = {
      val (accepted, sender) = transition_lock.synchronized {
        current match {
          case starting: Server_Transitions.Starting =>
            val sender = cell.change_result { s =>
              s.sender.foreach(backend.set_changed_handler)
              (s.sender, s.copy(server = Server_State.Ready(backend)))
            }
            current = starting.ready()
            (true, sender)
          case _ => (false, None)
        }
      }
      if (accepted) sender.foreach(_("tools")) else backend.stop()
      accepted
    }

    def install_changed_sender(sender: String => Unit): Unit = {
      val ready = cell.change_result { s =>
        s.server match {
          case Server_State.Ready(backend) =>
            backend.set_changed_handler(sender)
            (true, s.copy(sender = Some(sender)))
          case _: Server_State.Serving => (false, s.copy(sender = Some(sender)))
          case _ => (false, s)
        }
      }
      if (ready) sender("tools")
    }

    /* The first cause counts. */
    def quit(cause: Quit_Cause): Unit = transition_lock.synchronized {
      current match {
        case serving: Server_Transitions.Serving =>
          move(Server_State.Quitting(cause, state.serving)) { serving.quitting(cause) }
        case _ =>
      }
    }

    /** From Ready to Quitting, from Starting to Start_Failed, otherwise no change.
      *
      * @return whether the server quits */
    def prover_died(rc: Int, progress: Progress): Boolean = {
      val cause = Quit_Cause.Prover_Died(rc)
      val (quits, problem) = transition_lock.synchronized {
        current match {
          case _: Server_Transitions.Ready => quit(cause); (true, None)
          case _: Server_Transitions.Starting => (false, Some(fail(ERROR(cause.text))))
          case _ => (false, None)
        }
      }
      problem.foreach(problem => progress.echo_error_message(problem.render))
      quits
    }

    /* After quit, no backend can become ready any more. */
    def stop_backend(): Unit =
      state match {
        case Server_State.Quitting(_, Server_State.Ready(backend)) => backend.stop()
        case _ =>
      }

    def stopped(exit_code: Int): Unit = transition_lock.synchronized {
      (state, current) match {
        case (Server_State.Quitting(_, serving), quitting: Server_Transitions.Quitting) =>
          cell.change(_.copy(server = Server_State.Stopped(exit_code, serving)))
          quitting.stopped(exit_code)
        case _ =>
      }
    }
  }

  private[mcp] def validate_target(options: Options, session_name: String,
    session_dirs: List[Path], theory: String, startup: Startup_Readiness,
    progress: Progress): Unit = {
    val target = "Session " + quote(session_name) + ", requested root " + quote(theory)
    val structure = startup.step("session structure") {
      startup_step("session structure", "Cannot construct Isabelle session structure") {
        Sessions.load_structure(options, dirs = session_dirs)
      }
    }
    startup.step("session selection") {
      startup_step("session selection", "Selected session " + quote(session_name) +
        " must exist in the configured session directories") {
        structure.check_sessions(List(session_name))
      }
    }
    val resources = startup.step("session source dependencies") {
      startup_step("session source dependencies", "Cannot prepare source dependencies. " + target) {
        MCP_Pide_Resources.make(options, session_name, session_dirs = session_dirs, progress = progress)
      }
    }
    startup.step("root resolution") {
      session_dirs.headOption match {
        case Some(dir) =>
          MCP_Session.resolve_root(resources, session_name, File.standard_path(dir), theory)
        case None =>
          // Match Headless's fresh temporary master when -d is absent.
          startup_step("root resolution", target) {
            Isabelle_System.with_tmp_dir("mcp_root_resolution") { dir =>
              MCP_Session.resolve_root(resources, session_name, dir.implode, theory)
            }
          }
      }
    }
  }

  def run(
    options: Options,
    session_name: String,
    session_dirs: List[Path],
    theory: String,
    progress: Progress = new Progress
  ): Unit = {
    /* Startup validates the target before serving stdin, then prepares the
       backend in the background. Preflight failures terminate startup; later
       failures retain their cause for stderr and tool-call rendering. EOF owns
       cleanup, including a backend that finishes starting after closure.
       1. Configuration: check session directories and existing connection policy.
       2. Session structure: construct Isabelle's session graph.
       3. Session selection: establish that the selected session exists.
       4. Source dependencies: check the selected session's native resource background.
       5. Root resolution: find an image theory or readable source, without processing it.
       6. Image preparation: reuse a valid heap or run the normal session build.
       7. Prover startup: prepare resources and start the Isabelle process.
       8. Root creation: write a fresh live tool-root wrapper.
       9. Root processing: load and pin its dependencies; require successful consolidation.
       10. Bridge verification: require the existing startup handshake to succeed.
       11. Readiness: publish the backend, then invalidate the catalogue outside the lock.

       The recording starts before the first state and is saved after the last one.
    */
    val recording = MCP_Recording.start(MCP_Recording.directory, progress)
    if (recording.isDefined) MCP_Recording.prune(MCP_Recording.directory, progress)
    val startup = new Startup_Readiness("configuration",
      "Session " + quote(session_name) + ", requested root " + quote(theory))
    val result = Exn.capture {
      val policy = preflight(options, session_name, session_dirs, theory, startup, progress)
      boot_and_serve(options, session_name, session_dirs, theory, startup, policy, progress)
    }
    startup.stopped(result match {
      case Exn.Res(()) => Process_Result.RC.ok
      case Exn.Exn(exn) => Exn.failure_rc(exn)
    })
    recording.foreach(_.save())
    Exn.release(result)
  }

  private def preflight(
    options: Options,
    session_name: String,
    session_dirs: List[Path],
    theory: String,
    startup: Startup_Readiness,
    progress: Progress
  ): ConnectionPolicy =
    try {
      val policy = startup.step("configuration") {
        val issues = MCP_Config.check(session_dirs)
        if (issues.nonEmpty) throw MCP_Config.failure(issues)
        validatedConnectionPolicy(options)
      }
      validate_target(options, session_name, session_dirs, theory, startup, progress)
      policy
    }
    catch {
      case problem: Startup_Error =>
        startup.fail(problem)
        startup.quit(Quit_Cause.Start_Failed)
        error(problem.render)
    }

  private def boot_and_serve(
    options: Options,
    session_name: String,
    session_dirs: List[Path],
    theory: String,
    startup: Startup_Readiness,
    policy: ConnectionPolicy,
    progress: Progress
  ): Unit = {
    val messages = Mailbox[Server_Message]()
    val boot = Future.fork {
      Exn.capture {
        startup.step("image preparation/build") {
          MCP_Session.build(options, session_name, session_dirs, progress)
        }
        MCP_Session.boot(options, session_name, session_dirs, theory,
          McpBridgeProfile.base, progress, on_stage = startup.enter,
          prover_died = { exit =>
            messages.send(Server_Message.Prover_Died(exit.rc))
            force_exit(exit.rc, startup, progress)
          })
      } match {
        case Exn.Res(session) =>
          if (startup.publish_ready(session)) progress.echo("MCP server ready")
        case Exn.Exn(exn) => startup.report_failure(exn, progress)
      }
    }

    def prover_died(rc: Int): Boolean = {
      val quits = startup.prover_died(rc, progress)
      if (!quits) boot.cancel()
      quits
    }

    progress.echo(
      "Serving stdin; session " + quote(session_name) + " checking session image in the background ...")
    ConnectionRuntime.stdio(
      () => startup.readiness, progress,
      sessionName = session_name, sessionDirs = session_dirs, theory = theory,
      installChangedSender = startup.install_changed_sender,
      onQuit = startup.quit, onShutdown = () => startup.stop_backend(), policy = policy,
      serverInfo = ConnectionKernel.ServerInfo(server_name, server_version),
      messages = messages, onProverDied = prover_died).serve()
  }

  /* The normal stop can wait for a client that does not read its replies, or for a tool
     that does not end.  The client may not read stderr either, so the exit waits at most
     1 s for its line.  After a failed start the server goes on. */
  private def force_exit(rc: Int, startup: Startup_Readiness, progress: Progress): Unit =
    Isabelle_Thread.fork(name = "mcp-force-exit", daemon = true) {
      Time.seconds(5).sleep()
      startup.state.serving match {
        case Server_State.Ready(_) =>
          Isabelle_Thread.fork(name = "mcp-force-exit-report", daemon = true) {
            progress.echo_error_message("mcp_server: " + Quit_Cause.Prover_Died(rc).text +
              "; the server did not stop within 5 s")
          }.join(1000)
          Runtime.getRuntime.nn.halt(Process_Result.RC.failure)
        case _ =>
      }
    }
}

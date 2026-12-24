/*  Title:      mcp_test/src/mcp_connection_runtime_tests.scala

Composition-root and independent-readiness contracts for one MCP connection.
*/

package isabelle.mcp

import isabelle._
import isabelle.mcp.application.McpApplication
import isabelle.mcp.connection._
import isabelle.mcp.control.ManualDeadlineScheduler
import isabelle.mcp.protocol.JsonRpc
import isabelle.mcp.transport.{DataPlane, ScriptedDataPlane, StdioDataPlane}

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger


class MCP_Connection_Runtime_Tests extends MCP_Suite {
  private def checked[A](value: Either[String, A]): A =
    value.fold(message => fail(message), identity)

  private def policy(maxInFlight: Int = 1): ConnectionPolicy =
    ConnectionPolicy(
      revision = ProtocolRevision.V2025_03_26,
      admission = ConnectionPolicy.AdmissionPolicy(
        checked(ConnectionPolicy.MaxInFlight.checked(maxInFlight))),
      timing = ConnectionPolicy.TimingPolicy(
        checked(ConnectionPolicy.RequestTimeout.checked(5.0)),
        checked(ConnectionPolicy.ShutdownDrain.checked(0.0))))

  private val serverInfo = ConnectionKernel.ServerInfo("runtime-test", "1")

  spec_test("composition root retains each injected port behind the shared kernel contract",
      verifies = List("connection_kernel#I1")) {
    val plane = new ScriptedDataPlane(Nil)
    val rules = new Mcp2025RevisionRules
    val scheduler = new DeterministicSequentialScheduler(2)
    val deadlines = new ManualDeadlineScheduler
    val application = new McpApplication {
      def execute(operation: McpApplication.Operation,
          ctx: Tool_Context) =
        McpApplication.Outcome.Result(JSON.Object())
    }
    val invariantPolicy = new RequestRegistry.InvariantViolationPolicy.MarkBroken
    val policySelections = new AtomicInteger(0)
    val senderInstallations = new AtomicInteger(0)
    val shutdowns = new AtomicInteger(0)

    val runtime = ConnectionRuntime.compose(
      policy = policy(maxInFlight = 2),
      dataPlane = plane,
      revisionRules = rules,
      scheduler = scheduler,
      deadlineScheduler = deadlines,
      application = application,
      invariantPolicy = _ => { policySelections.incrementAndGet(); invariantPolicy },
      progress = new Progress,
      installChangedSender = _ => senderInstallations.incrementAndGet(),
      onQuit = _ => (), onShutdown = () => shutdowns.incrementAndGet(),
      serverInfo = serverInfo)

    assert(runtime.connection.dataPlane eq plane)
    assert(runtime.connection.revisionRules eq rules)
    assert(runtime.connection.scheduler eq scheduler)
    assert(runtime.connection.deadlineScheduler eq deadlines)
    assert(runtime.connection.application eq application)
    assertEquals(policySelections.get(), 1)
    assertEquals(senderInstallations.get(), 1)

    runtime.serve()
    assertEquals(shutdowns.get(), 1)
    assert(scheduler.isShutdown)
    assert(deadlines.isShutdown)
  }

  spec_test("one-shot stdio runtime keeps one application instance for the full client lifetime",
      verifies = List("connection_kernel#A2")) {
    val messages = List(
      JSON.Object("jsonrpc" -> "2.0", "id" -> "init", "method" -> "initialize",
        "params" -> JSON.Object("protocolVersion" -> ProtocolRevision.V2025_03_26.value)),
      JSON.Object("jsonrpc" -> "2.0", "method" -> "notifications/initialized"),
      JSON.Object("jsonrpc" -> "2.0", "id" -> "first", "method" -> "tools/list"),
      JSON.Object("jsonrpc" -> "2.0", "id" -> "second", "method" -> "tools/list"))
    val bytes = messages.map(JSON.Format.apply).mkString("", "\n", "\n")
      .getBytes(StandardCharsets.UTF_8)
    val output = new ByteArrayOutputStream
    val plane = new StdioDataPlane(new ByteArrayInputStream(bytes), output)
    val executions = new AtomicInteger(0)
    val application = new McpApplication {
      def execute(operation: McpApplication.Operation,
          ctx: Tool_Context) =
        McpApplication.Outcome.Result(JSON.Object("sequence" -> executions.incrementAndGet()))
    }
    val shutdowns = new AtomicInteger(0)
    var causes = List.empty[Quit_Cause]
    val runtime = ConnectionRuntime.compose(
      policy = policy(),
      dataPlane = plane,
      revisionRules = new Mcp2025RevisionRules,
      scheduler = new DeterministicSequentialScheduler(1),
      deadlineScheduler = new ManualDeadlineScheduler,
      application = application,
      invariantPolicy = _ => RequestRegistry.InvariantViolationPolicy.FailFast,
      progress = new Progress,
      installChangedSender = _ => (),
      onQuit = cause => causes ::= cause, onShutdown = () => shutdowns.incrementAndGet(),
      serverInfo = serverInfo)

    runtime.serve()
    val replies = output.toString(StandardCharsets.UTF_8).linesIterator
      .filter(_.nonEmpty).flatMap(JSON.Format.unapply).toList
    val byId = replies.flatMap(reply => JSON.string(reply, "id").map(_ -> reply)).toMap
    assertEquals(get(byId("first"), "result", "sequence"), 1L)
    assertEquals(get(byId("second"), "result", "sequence"), 2L)
    assertEquals(executions.get(), 2)
    assertEquals(shutdowns.get(), 1)
    assertEquals(causes, List(Quit_Cause.Input_Closed))

    intercept[RuntimeException] { runtime.serve() }
    assertEquals(shutdowns.get(), 1, "a rejected second client reran backend teardown")
  }

  spec_test("the runtime names the cause when the connection fails or closes itself",
      covers = List("server_state#T5")) {
    def cause(next: ConnectionKernel => Option[JsonRpc.Inbound]): Quit_Cause = {
      var causes = List.empty[Quit_Cause]
      lazy val runtime: ConnectionRuntime = ConnectionRuntime.compose(
        policy = policy(),
        dataPlane = new DataPlane {
          def receive(): Option[JsonRpc.Inbound] = next(runtime.connection)
          def send(outbound: JsonRpc.Outbound): Unit = ()
        },
        revisionRules = new Mcp2025RevisionRules,
        scheduler = new DeterministicSequentialScheduler(1),
        deadlineScheduler = new ManualDeadlineScheduler,
        application = McpApplication.isabelle(
          () => McpApplication.Not_Ready("building"), "MCP-HOL", Nil, "MCP"),
        invariantPolicy = _ => RequestRegistry.InvariantViolationPolicy.FailFast,
        progress = new Progress,
        installChangedSender = _ => (),
        onQuit = cause => causes ::= cause, onShutdown = () => assertEquals(causes.length, 1),
        serverInfo = serverInfo)
      Exn.capture { runtime.serve() }
      causes.head
    }
    assertEquals(cause(_ => None), Quit_Cause.Input_Closed)
    assertEquals(cause(connection => { connection.close(); None }), Quit_Cause.Connection_Closed)
    assertEquals(cause(_ => throw new java.io.IOException("broken input")),
      Quit_Cause.Connection_Failed)
  }

  /** Gives its lines to the reader thread, which then waits like for a silent client. */
  private class Silent_Client(lines: List[JSON.T]) extends DataPlane {
    private val input = new ScriptedDataPlane(lines.map(JSON.Format.apply))
    private val end = Future.promise[Unit]
    def receive(): Option[JsonRpc.Inbound] = input.receive() orElse { end.join; None }
    def send(outbound: JsonRpc.Outbound): Unit = input.send(outbound)
    def close(): Unit = end.fulfill(())
    def replies: List[JSON.T] = input.written.flatMap(JSON.Format.unapply)
  }

  private val handshake: List[JSON.T] = List(
    JSON.Object("jsonrpc" -> "2.0", "id" -> "init", "method" -> "initialize",
      "params" -> JSON.Object("protocolVersion" -> ProtocolRevision.V2025_03_26.value)),
    JSON.Object("jsonrpc" -> "2.0", "method" -> "notifications/initialized"))

  private def tools_list(id: String): JSON.T =
    JSON.Object("jsonrpc" -> "2.0", "id" -> id, "method" -> "tools/list")

  spec_test("a failed output of a worker ends the main loop while the client is silent",
      covers = List("server_state#T9")) {
    val client = new Silent_Client(handshake ::: List(tools_list("lost"))) {
      override def send(outbound: JsonRpc.Outbound): Unit =
        if (JSON.value(JsonRpc.value(outbound), "id").contains("lost"))
          throw new java.io.IOException("closed output")
        else super.send(outbound)
    }
    var causes = List.empty[Quit_Cause]
    try {
      Exn.capture {
        ConnectionRuntime.compose(
          policy = policy(), dataPlane = client,
          revisionRules = new Mcp2025RevisionRules,
          scheduler = new BoundedConcurrentScheduler(1, "runtime-output-worker"),
          deadlineScheduler = new ManualDeadlineScheduler,
          application = new McpApplication {
            def execute(operation: McpApplication.Operation, ctx: Tool_Context) =
              McpApplication.Outcome.Result(JSON.Object())
          },
          invariantPolicy = _ => RequestRegistry.InvariantViolationPolicy.FailFast,
          progress = new Progress, installChangedSender = _ => (),
          onQuit = cause => causes ::= cause, onShutdown = () => (),
          serverInfo = serverInfo).serve()
      }
      assertEquals(causes, List(Quit_Cause.Connection_Closed))
    }
    finally client.close()
  }

  /** Serves the client until the server quits.
    * @param tool the tool; it can send the death of the prover
    * @return the causes, and the failure of the server */
  private def serve_until_death(client: Silent_Client, scheduler: RequestScheduler,
    onProverDied: Int => Boolean = _ => true)(
    tool: (Tool_Context, () => Unit) => Unit
  ): (List[Quit_Cause], Option[String]) = {
    val messages = Mailbox[Server_Message]()
    var causes = List.empty[Quit_Cause]
    val result = Exn.capture {
      ConnectionRuntime.compose(
        policy = policy(), dataPlane = client,
        revisionRules = new Mcp2025RevisionRules, scheduler = scheduler,
        deadlineScheduler = new ManualDeadlineScheduler,
        application = new McpApplication {
          def execute(operation: McpApplication.Operation, ctx: Tool_Context) = {
            tool(ctx, () => messages.send(Server_Message.Prover_Died(137)))
            McpApplication.Outcome.Result(JSON.Object())
          }
        },
        invariantPolicy = _ => RequestRegistry.InvariantViolationPolicy.FailFast,
        progress = new Progress, installChangedSender = _ => (),
        onQuit = cause => causes ::= cause, onShutdown = () => (),
        serverInfo = serverInfo, messages = messages, onProverDied = onProverDied).serve()
    }
    val problem = result match {
      case Exn.Res(()) => None
      case Exn.Exn(exn) => Some(Exn.message(exn))
    }
    (causes, problem)
  }

  private val died = Quit_Cause.Prover_Died(137)

  spec_test("the death of the prover ends the main loop while it waits, and the request in flight",
      covers = List("server_state#T9")) {
    val client = new Silent_Client(handshake ::: List(tools_list("slow")))
    try {
      val result = serve_until_death(client, new BoundedConcurrentScheduler(1, "runtime-death")) {
        (ctx, die) =>
          val cancelled = Future.promise[Unit]
          ctx.cancellation.onCancel(() => cancelled.fulfill(()))
          die()
          cancelled.join
      }
      assertEquals(result, (List(died), Some("mcp_server: " + died.text)))
      val replies = client.replies.filter(reply => JSON.value(reply, "id").contains("slow"))
      assertEquals(replies.map(get(_, "error")), List(JSON.Object(
        "code" -> -32003L, "message" -> "The prover died",
        "data" -> JSON.Object("reason" -> "proverDied", "returnCode" -> 137L))))
    }
    finally client.close()
  }

  spec_test("a death while the main thread handles a request comes after it",
      covers = List("server_state#T9")) {
    def ids(client: Silent_Client): List[JSON.T] = client.replies.flatMap(JSON.value(_, "id"))
    val lines = handshake ::: List(tools_list("first"), tools_list("second"))
    /* This scheduler runs the tool on the main thread. */
    def scheduler = new DeterministicSequentialScheduler(1)

    val client = new Silent_Client(lines)
    try {
      assertEquals(serve_until_death(client, scheduler)((_, die) => die()),
        (List(died), Some("mcp_server: " + died.text)))
      assertEquals(ids(client), List("init", "first"))
    }
    finally client.close()

    val start_failed = new Silent_Client(lines)
    start_failed.close()
    assertEquals(serve_until_death(start_failed, scheduler, _ => false)((_, die) => die()),
      (List(Quit_Cause.Input_Closed), None))
    assertEquals(ids(start_failed), List("init", "first", "second"))
  }

  test("an internal error is one line on stderr, and the client gets no details") {
    val plane = new ScriptedDataPlane(List(
      JSON.Object("jsonrpc" -> "2.0", "id" -> "init", "method" -> "initialize",
        "params" -> JSON.Object("protocolVersion" -> ProtocolRevision.V2025_03_26.value)),
      JSON.Object("jsonrpc" -> "2.0", "method" -> "notifications/initialized"),
      JSON.Object("jsonrpc" -> "2.0", "id" -> "broken", "method" -> "tools/list")
    ).map(JSON.Format.apply))
    var errors = List.empty[String]
    ConnectionRuntime.compose(
      policy = policy(),
      dataPlane = plane,
      revisionRules = new Mcp2025RevisionRules,
      scheduler = new DeterministicSequentialScheduler(1),
      deadlineScheduler = new ManualDeadlineScheduler,
      application = new McpApplication {
        def execute(operation: McpApplication.Operation, ctx: Tool_Context) =
          error("first line\nsecond line")
      },
      invariantPolicy = _ => RequestRegistry.InvariantViolationPolicy.FailFast,
      progress = new Progress {
        override def output(messages: Progress.Output): Unit =
          errors = errors ::: messages.map(_.message.text).filter(_.contains("internal error"))
      },
      installChangedSender = _ => (),
      onQuit = _ => (), onShutdown = () => (),
      serverInfo = serverInfo).serve()

    assertEquals(errors,
      List("mcp_server: internal error in request \"broken\": first line second line"))
    val reply = JSON.Format.unapply(plane.written.last).getOrElse(fail("no reply"))
    assertEquals(get(reply, "error", "message"), "Internal error")
  }

  spec_test("MCP Ready is independent from Isabelle backend readiness",
      covers = List("connection_kernel#T9")) {
    var readiness: McpApplication.Readiness = McpApplication.Not_Ready("building MCP-HOL")
    val application = McpApplication.isabelle(() => readiness, "MCP-HOL", Nil, "MCP")
    val plane = new ScriptedDataPlane(Nil)
    val connection = ConnectionKernel(
      policy = policy(),
      dataPlane = plane,
      revisionRules = new Mcp2025RevisionRules,
      scheduler = new DeterministicSequentialScheduler(1),
      deadlineScheduler = new ManualDeadlineScheduler,
      registry = new RequestRegistry(RequestRegistry.InvariantViolationPolicy.FailFast),
      application = application,
      serverInfo = serverInfo)

    connection.handle(RevisionRules.Initialize(
      RequestId.string("readiness-init"), ProtocolRevision.V2025_03_26.value))
    connection.handle(RevisionRules.Initialized)
    assertEquals(connection.phase, ConnectionLifecycle.Ready)

    def call(id: String): JSON.T = {
      connection.handle(RevisionRules.Application(
        McpApplication.Operation.ToolsCall("list_sessions", JSON.Object()), RequestId.string(id)))
      assertEquals(connection.phase, ConnectionLifecycle.Ready,
        "backend readiness changed MCP lifecycle acceptance")
      JSON.Format.unapply(plane.written.last).getOrElse(fail("missing readiness response"))
    }

    val notReady = assert_is_error(call("not-ready"))
    assert(notReady.contains("building MCP-HOL"), notReady)

    readiness = McpApplication.Ready(new Fake_Backend)
    assert_no_error(call("ready"))

    readiness = McpApplication.Failed("heap boot failed")
    val failed = assert_is_error(call("failed"))
    assert(failed.contains("failed") && failed.contains("heap boot failed"), failed)

    assert(connection.drainAndClose().drained)
  }
  test("startup catalogue invalidation follows publication for either sender ordering") {
    for (backendFirst <- List(false, true)) {
      val startup = new MCP_Server.Startup_Readiness("building")
      val backend = new Fake_Backend
      var changes = List.empty[String]
      val sender: String => Unit = what => {
        assertEquals(startup.readiness, McpApplication.Ready(backend))
        changes = changes :+ what
      }
      if (backendFirst) assert(startup.publish_ready(backend))
      startup.install_changed_sender(sender)
      if (!backendFirst) assert(startup.publish_ready(backend))
      assertEquals(changes, List("tools"))
      backend.changed_handler("tools")
      assertEquals(changes, List("tools", "tools"))
      startup.quit(Quit_Cause.Input_Closed)
      startup.stop_backend()
      assert(backend.stopped)
    }
  }

  test("shutdown before startup completion stops the late backend without notification") {
    val startup = new MCP_Server.Startup_Readiness("building")
    var changes = 0
    startup.install_changed_sender(_ => changes += 1)
    startup.quit(Quit_Cause.Input_Closed)
    startup.stop_backend()
    val backend = new Fake_Backend
    assert(!startup.publish_ready(backend))
    assert(backend.stopped)
    assertEquals(changes, 0)
  }

  test("startup refresh exposes root tools without checking a theory in either readiness order") {
    for (backendFirst <- List(false, true)) {
      val startup = new MCP_Server.Startup_Readiness("building")
      val backend = new Fake_Backend
      val plane = new ScriptedDataPlane(Nil)
      if (backendFirst) assert(startup.publish_ready(backend))
      val runtime = ConnectionRuntime.compose(
        policy = policy(), dataPlane = plane,
        revisionRules = new Mcp2025RevisionRules,
        scheduler = new DeterministicSequentialScheduler(1),
        deadlineScheduler = new ManualDeadlineScheduler,
        application = McpApplication.isabelle(() => startup.readiness, "MCP-HOL", Nil, "MCP"),
        invariantPolicy = _ => RequestRegistry.InvariantViolationPolicy.FailFast,
        progress = new Progress, installChangedSender = startup.install_changed_sender,
        onQuit = startup.quit, onShutdown = () => startup.stop_backend(),
        serverInfo = serverInfo)
      val connection = runtime.connection
      assertEquals(plane.written.size, 0, "no notifications before initialization")
      connection.handle(RevisionRules.Initialize(RequestId.string("init"),
        ProtocolRevision.V2025_03_26.value))
      connection.handle(RevisionRules.Initialized)
      def names(id: String): List[String] = {
        connection.handle(RevisionRules.Application(
          McpApplication.Operation.ToolsList, RequestId.string(id)))
        val reply = JSON.Format.unapply(plane.written.last).get
        get_list(reply, "result", "tools").map(tool => get_string(tool, "name"))
      }
      val initial = names("initial")
      if (!backendFirst) {
        assertEquals(initial.toSet, Set("verify", "read_theory",
          "edit_theory", "write_theory", "list_sessions", "list_theories",
          "search_sources", "find_theories", "doc_list", "doc_read"))
        assert(!initial.contains("shout"))
        assert(startup.publish_ready(backend))
        val notification = JSON.Format.unapply(plane.written.last).get
        assertEquals(get_string(notification, "method"), "notifications/tools/list_changed")
      }
      assert(names("refresh").contains("shout"))
      assertEquals(backend.loaded_theories, Set("Loaded"))
      assert(connection.drainAndClose().drained)
    }
  }

  test("startup stage diagnostic is shared by immediate reporting and later tool errors") {
    for (stage <- List("image preparation/build", "prover startup", "root processing", "bridge verification")) {
      val startup = new MCP_Server.Startup_Readiness("configuration")
      var logged = ""
      val progress = new Progress {
        override def output(messages: Progress.Output): Unit = {
          logged = messages.map(_.message.text).mkString("\n")
        }
      }
      startup.enter(stage)
      val problem = startup.report_failure(ERROR("original Isabelle diagnostic"), progress)
      assertEquals(problem.stage, stage)
      assertEquals(problem.diagnostic, "original Isabelle diagnostic")
      assertEquals(logged, problem.render)
      assertEquals(startup.readiness, McpApplication.Failed(problem))
      val handler = new MCP_Server.Handler(() => startup.readiness)
      val reply = handler.handle(request(Some(999), "tools/call", Some(JSON.Object(
        "name" -> "list_sessions", "arguments" -> JSON.Object())))).get
      val text = assert_is_error(reply)
      assert(text.contains(problem.render))
      assert(!text.contains("fixing the build"))
    }
  }

}

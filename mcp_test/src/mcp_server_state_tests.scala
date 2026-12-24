/*  Title:      mcp_test/src/mcp_server_state_tests.scala

The states of the server process, read back from a JFR recording.
*/

package isabelle.mcp

import isabelle._

import isabelle.mcp.events.{ServerStateEvent, Server_State_Events}

import java.nio.file.Files
import java.util.concurrent.{CyclicBarrier, LinkedBlockingQueue, TimeUnit}
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import scala.jdk.CollectionConverters._
import scala.language.unsafeNulls


class MCP_Server_State_Tests extends MCP_Suite {
  private case class Span(state: String, detail: String, next: String, exit_code: Int = -1)

  private def record(body: => Unit): List[Span] = {
    val file = Files.createTempFile("server-state", ".jfr")
    val recording = new Recording()
    try {
      recording.enable(classOf[ServerStateEvent])
      recording.start()
      body
      recording.dump(file)
      RecordingFile.readAllEvents(file).asScala.toList.sortBy(_.getStartTime).map { event =>
        Span(event.getString("state"), event.getString("detail"),
          event.getString("next"), event.getInt("exitCode"))
      }
    }
    finally { recording.close(); Files.delete(file) }
  }

  /** Puts each new state into a queue, after the production version has seen it. */
  private final class Transition_Queue extends Server_Transitions {
    private val states = new LinkedBlockingQueue[String]
    def await(): String =
      Option(states.poll(5, TimeUnit.SECONDS)).getOrElse(fail("no change of state"))

    private def tell[A](name: String, state: A): A = { states.put(name); state }

    private class Starting(base: Server_Transitions.Starting) extends Server_Transitions.Starting {
      def starting(stage: String) =
        tell("Starting: " + stage, new Starting(base.starting(stage)))
      def ready() = tell("Ready", new Ready(base.ready()))
      def start_failed() = tell("Start failed", new Start_Failed(base.start_failed()))
      def quitting(cause: Quit_Cause) = quit(base, cause)
    }
    private class Ready(base: Server_Transitions.Ready) extends Server_Transitions.Ready {
      def quitting(cause: Quit_Cause) = quit(base, cause)
    }
    private class Start_Failed(base: Server_Transitions.Start_Failed)
      extends Server_Transitions.Start_Failed {
      def quitting(cause: Quit_Cause) = quit(base, cause)
    }
    private def quit(base: Server_Transitions.Serving, cause: Quit_Cause) = {
      val quitting = base.quitting(cause)
      tell("Quitting: " + cause.text, new Server_Transitions.Quitting {
        def stopped(exit_code: Int): Unit = {
          quitting.stopped(exit_code)
          tell("Stopped", ())
        }
      })
    }

    def starting(stage: String): Server_Transitions.Starting =
      tell("Starting: " + stage, new Starting(Server_State_Events.starting(stage)))
  }

  private def warnings(body: Progress => Unit): List[String] = {
    var result = List.empty[String]
    body(new Progress {
      override def output(messages: Progress.Output): Unit =
        result = result ::: messages.map(_.message.text)
    })
    result
  }

  spec_test("a normal session records each stage once, then ready, quitting and stopped",
      covers = List("server_state#T1")) {
    val backend = new Fake_Backend
    val spans = record {
      val startup = new MCP_Server.Startup_Readiness("configuration")
      startup.step("configuration") { () }
      startup.enter("prover startup")
      assert(startup.publish_ready(backend))
      startup.enter("too late")
      startup.quit(Quit_Cause.Input_Closed)
      startup.quit(Quit_Cause.Interrupted)
      assertEquals(startup.readiness, MCP_Server.Ready(backend),
        "a request in flight lost its backend")
      startup.stop_backend()
      startup.stopped(0)
    }
    assert(backend.stopped)
    assertEquals(spans, List(
      Span("Starting", "configuration", "Starting: prover startup"),
      Span("Starting", "prover startup", "Ready"),
      Span("Ready", "", "Quitting: input closed"),
      Span("Quitting", "input closed", "Stopped", exit_code = 0)))
  }

  spec_test("a failed start stays visible until the server quits",
      covers = List("server_state#T2")) {
    val backend = new Fake_Backend
    val spans = record {
      val startup = new MCP_Server.Startup_Readiness("root processing")
      val problem = startup.fail(ERROR("bad root"))
      assertEquals(problem.stage, "root processing")
      startup.enter("too late")
      assert(!startup.publish_ready(backend))
      assertEquals(startup.readiness, MCP_Server.Failed(problem))
      startup.quit(Quit_Cause.Input_Closed)
      startup.stopped(0)
    }
    assert(backend.stopped)
    assertEquals(spans, List(
      Span("Starting", "root processing", "Start failed"),
      Span("Start failed", "", "Quitting: input closed"),
      Span("Quitting", "input closed", "Stopped", exit_code = 0)))
  }

  spec_test("a start that fails while the server quits still reports its stage",
      covers = List("server_state#T3")) {
    val spans = record {
      val startup = new MCP_Server.Startup_Readiness("prover startup")
      startup.quit(Quit_Cause.Input_Closed)
      assertEquals(startup.fail(ERROR("killed")).stage, "prover startup")
      startup.stopped(0)
    }
    assertEquals(spans, List(
      Span("Starting", "prover startup", "Quitting: input closed"),
      Span("Quitting", "input closed", "Stopped", exit_code = 0)))
  }

  spec_test("a test can wait for each state, and sees the server in it",
      covers = List("server_state#T7")) {
    val backend = new Fake_Backend
    val transitions = new Transition_Queue
    val startup = new MCP_Server.Startup_Readiness("configuration", transitions = transitions)
    assertEquals(transitions.await(), "Starting: configuration")
    val boot = Future.fork {
      startup.enter("prover startup")
      startup.publish_ready(backend)
    }
    assertEquals(transitions.await(), "Starting: prover startup")
    assertEquals(transitions.await(), "Ready")
    assertEquals(startup.readiness, MCP_Server.Ready(backend))
    startup.quit(Quit_Cause.Input_Closed)
    startup.stopped(0)
    assertEquals(transitions.await(), "Quitting: input closed")
    assertEquals(transitions.await(), "Stopped")
    assert(boot.join)
  }

  spec_test("the death of the prover quits a ready server, and fails a start",
      covers = List("server_state#T8")) {
    val died = Quit_Cause.Prover_Died(137)
    def after(prepare: MCP_Server.Startup_Readiness => Unit): (Boolean, List[String], Server_State) = {
      val startup = new MCP_Server.Startup_Readiness("root processing")
      prepare(startup)
      var quits = false
      val messages = warnings(progress => quits = startup.prover_died(137, progress))
      (quits, messages, startup.state)
    }
    def ready(startup: MCP_Server.Startup_Readiness): Unit =
      assert(startup.publish_ready(new Fake_Backend))

    after(_ => ()) match {
      case (false, List(message), Server_State.Start_Failed(problem: MCP_Server.Startup_Error)) =>
        assertEquals(problem.stage, "root processing")
        assertEquals(problem.diagnostic, died.text)
        assertEquals(message, problem.render)
      case other => fail("Starting: " + other)
    }
    after(ready) match {
      case (true, Nil, Server_State.Quitting(cause, Server_State.Ready(_))) =>
        assertEquals(cause, died)
      case other => fail("Ready: " + other)
    }
    after(_.fail(ERROR("bad root"))) match {
      case (false, Nil, Server_State.Start_Failed(problem: MCP_Server.Startup_Error)) =>
        assertEquals(problem.diagnostic, "bad root")
      case other => fail("Start failed: " + other)
    }
    after { startup => ready(startup); startup.quit(Quit_Cause.Input_Closed) } match {
      case (false, Nil, Server_State.Quitting(cause, _)) =>
        assertEquals(cause, Quit_Cause.Input_Closed)
      case other => fail("Quitting: " + other)
    }
  }

  spec_test("a prover that dies while the start ends gives one of the two states",
      covers = List("server_state#T8")) {
    /** Both at the same time, many times. */
    def race(ends: (MCP_Server.Startup_Readiness, Progress) => Unit)(
      check: (Boolean, List[String], Server_State) => Unit
    ): Unit =
      for (_ <- 1 to 200) {
        val startup = new MCP_Server.Startup_Readiness("root processing")
        val messages = Synchronized(List.empty[String])
        val progress = new Progress {
          override def output(out: Progress.Output): Unit =
            messages.change(out.map(_.message.text) ::: _)
        }
        val both = new CyclicBarrier(2)
        val start = Future.fork { both.await(); ends(startup, progress) }
        both.await()
        val quits = startup.prover_died(137, progress)
        start.join
        check(quits, messages.value, startup.state)
      }

    val backends = Synchronized(List.empty[Fake_Backend])
    race { (startup, _) =>
      val backend = new Fake_Backend
      backends.change(backend :: _)
      startup.publish_ready(backend)
    } {
      case (true, Nil, Server_State.Quitting(_, Server_State.Ready(_))) =>
        assert(!backends.value.head.stopped)
      case (false, List(_), Server_State.Start_Failed(_)) =>
        assert(backends.value.head.stopped, "nobody stopped the backend that came too late")
      case other => fail(other.toString)
    }
    race((startup, progress) => startup.report_failure(ERROR("bad root"), progress)) {
      case (false, List(message), Server_State.Start_Failed(problem: MCP_Server.Startup_Error)) =>
        assertEquals(message, problem.render)
      case other => fail(other.toString)
    }
  }

  spec_test("a recording that cannot start or be saved gives one warning and no exception",
      covers = List("server_state#T4")) {
    Isabelle_System.with_tmp_file("not-a-directory") { file =>
      val start = warnings(progress =>
        assertEquals(MCP_Recording.start(file + Path.basic("sub"), progress), None))
      assertEquals(start.length, 1, start.toString)
      assert(start.head.contains("cannot start the JFR recording"), start.head)
    }

    Isabelle_System.with_tmp_dir("recordings") { dir =>
      val gone = dir + Path.basic("gone")
      val save = warnings { progress =>
        val recording = MCP_Recording.start(gone, progress).getOrElse(fail("no recording"))
        Isabelle_System.rm_tree(gone)
        recording.save()
      }
      assertEquals(save.length, 1, save.toString)
      assert(save.head.contains("cannot save the JFR recording"), save.head)
    }
  }

  spec_test("a saved recording is one new file with the states and one dump of the threads",
      covers = List("server_state#T4")) {
    Isabelle_System.with_tmp_dir("recordings") { dir =>
      val messages = warnings { progress =>
        val recording = MCP_Recording.start(dir, progress).getOrElse(fail("no recording"))
        new MCP_Server.Startup_Readiness("configuration").enter("session structure")
        recording.save()
        assertEquals(File.read_dir(dir), List(recording.file.file_name))
        val events = RecordingFile.readAllEvents(recording.file.java_path).asScala.toList
        assertEquals(events.map(_.getEventType.getName).sorted,
          List("isabelle.mcp.ServerState", "jdk.ThreadDump"))
      }
      assertEquals(messages, Nil)
    }
  }

  spec_test("only old recordings that no server uses are deleted",
      covers = List("server_state#T6")) {
    def name(day: Int): String = "mcp-202001" + "%02d".format(day) + "-120000-000-149.jfr"
    Isabelle_System.with_tmp_dir("recordings") { dir =>
      def touch(name: String): Unit = File.write(dir + Path.basic(name), "")
      val others = List("notes.txt", "mcp-old.jfr", "x" + name(1), name(1) + ".bak")
      (others ::: (1 to 5).toList.map(name)).foreach(touch)
      Isabelle_System.make_directory(dir + Path.basic(name(6)))

      val messages = warnings { progress =>
        /* The clock of this server is later than the names of the other files. */
        val recording = MCP_Recording.start(dir, progress).getOrElse(fail("no recording"))
        val own = recording.file.file_name
        MCP_Recording.prune(dir, progress, max_files = 3)
        assertEquals(File.read_dir(dir).toSet, (own :: name(6) :: name(5) :: name(4) :: others).toSet)
        MCP_Recording.prune(dir, progress, max_files = 0)
        assertEquals(File.read_dir(dir).toSet, (own :: name(6) :: others).toSet,
          "the file of a running server was deleted")
        recording.save()
        MCP_Recording.prune(dir, progress, max_files = 0)
        assertEquals(File.read_dir(dir).toSet, (name(6) :: others).toSet)
      }
      assertEquals(messages, Nil)
    }
  }

  spec_test("a failed delete gives one warning and does not stop the others",
      covers = List("server_state#T6")) {
    Isabelle_System.with_tmp_dir("recordings") { dir =>
      val names = List(1, 2, 3).map(day => "mcp-2020010" + day + "-120000-000-149.jfr")
      names.foreach(name => File.write(dir + Path.basic(name), ""))
      names.drop(1).foreach(name => (dir + Path.basic(name)).file.setWritable(false))
      val messages = warnings(MCP_Recording.prune(dir, _, max_files = 0))
      assertEquals(File.read_dir(dir).sorted, names.drop(1))
      assertEquals(messages.length, 1, messages.toString)
      assert(messages.head.contains("cannot delete an old file of the JFR recording"), messages.head)
    }
  }
}

package isabelle.mcp

import isabelle._
import scala.language.unsafeNulls
import isabelle.mcp.application.McpApplication
import java.util.concurrent.{CountDownLatch, TimeUnit}

/** Exercises the advertised definitions, their Reader executor, and real PIDE.
  * Pure-loop tests complement these shared production entry/lock tests. */
class MCP_System_Cancellation_Tests extends MCP_Session_Suite(
  "MCP-Tools", "MCP_Tools", McpBridgeProfile.base) {

  private class Signal(trigger: () => Boolean) extends McpApplication.Cancellation {
    private var cancelled = false
    private var callbacks = List.empty[() => Unit]
    def onCancel(callback: () => Unit): Unit = {
      val now = synchronized {
        if (cancelled) true else { callbacks ::= callback; false }
      }
      if (now) callback()
    }
    def isCancelled: Boolean = {
      val run = synchronized {
        if (!cancelled && trigger()) {
          cancelled = true
          val cs = callbacks
          callbacks = Nil
          cs
        }
        else Nil
      }
      run.foreach(_())
      synchronized { cancelled }
    }
  }

  private def call(name: String, args: List[(String, String)],
      cancellation: McpApplication.Cancellation = McpApplication.Cancellation.Never,
      deadline: Double = 30): MCP_Session.Result =
    MCP_Server.builtins.find(_.name == name).get.handler(session,
      new Tool_Context("test", cancellation, Time.seconds(deadline)), args)

  /** The arguments of a verify that follows a read. */
  private def read_args(file: Path): List[(String, String)] = {
    val args = List("file_path" -> file.implode)
    args ::: List("expected_revision" -> revision(expect_ok(call("read_theory", args))))
  }

  test("production metadata-lock cancellation releases the waiter and later calls recover") {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val once = new java.util.concurrent.atomic.AtomicBoolean(true)
    val hold = new Progress {
      override def stopped: Boolean = {
        if (once.compareAndSet(true, false)) {
          entered.countDown()
          require(release.await(10, TimeUnit.SECONDS), "metadata fixture release timed out")
        }
        super.stopped
      }
    }
    val owner = Future.fork(session.list_sessions_info(hold))
    val cancellation = new Test_Cancellation
    try {
      assert(entered.await(5, TimeUnit.SECONDS))
      val waiter = Future.fork(call("list_sessions", Nil, cancellation))
      Thread.sleep(100)
      cancellation.cancel()
      eventually("cancelled metadata-lock waiter remained blocked", Time.seconds(2)) {
        waiter.is_finished
      }
      assert(!waiter.join.ok)
    }
    finally { release.countDown(); owner.join }
    assert(call("list_sessions", Nil).ok)
  }

  test("all production discovery and documentation programs cancel and recover") {
    val cases = List(
      "list_sessions" -> Nil,
      "list_theories" -> List("session" -> "MCP-Tools"),
      "find_theories" -> List("pattern" -> "MCP"),
      "search_sources" -> List("pattern" -> "theory"),
      "doc_list" -> Nil,
      "doc_read" -> List("name" -> "NEWS"))
    for ((name, args) <- cases) {
      var polls = 0
      val cancellation = new Signal(() => { polls += 1; polls >= 4 })
      val cancelled = call(name, args, cancellation)
      assert(cancellation.isCancelled, name)
      assert(!cancelled.ok, name + ": " + cancelled)
      assert(!Thread.currentThread().isInterrupted, name)
      assert(call(name, args).ok, name + " failed after cancellation")
    }
  }

  test("production document programs cancel before mutation without changing files or models") {
    Isabelle_System.with_tmp_dir("system-document-entry") { dir =>
      val file = dir + Path.basic("SystemEntry.thy")
      val fresh = dir + Path.basic("SystemNew.thy")
      val original = "theory SystemEntry imports \"MCP-Tools.MCP_Tools\" begin end\n"
      File.write(file, original)
      val args = List("file_path" -> file.implode)
      val rev = revision(expect_ok(call("read_theory", args)))
      val cases = List(
        "read_theory" -> args,
        "verify" -> (args ::: List("expected_revision" -> rev)),
        "edit_theory" -> (args ::: List("expected_revision" -> rev,
          "old_string" -> "begin end", "new_string" -> "begin\nend")),
        "write_theory" -> (args ::: List("expected_revision" -> rev, "content" -> original)),
        "write_theory" -> List("file_path" -> fresh.implode,
          "content" -> "theory SystemNew imports Pure begin end\n"))
      for ((name, input) <- cases) {
        val cancellation = new Test_Cancellation
        /* The request ends when it has the document lock, before it does anything. */
        val result =
          model_queue.during(state => if (state == "test lock: Holding") cancellation.cancel()) {
            call(name, input, cancellation)
          }
        assert(!result.ok, name)
        assert(cancellation.isCancelled, name)
        assertEquals(File.read(file), original, name)
        assert(!fresh.is_file, name)
        assertEquals(revision(expect_ok(call("read_theory", args))), rev, name)
      }
      assert(call("verify", read_args(file)).ok)
    }
  }

  test("production writes and edits keep committed text consistent after cancellation") {
    Isabelle_System.with_tmp_dir("system-document-commit") { dir =>
      val file = dir + Path.basic("SystemCommit.thy")
      def text(mark: String): String =
        "theory SystemCommit imports \"MCP-Tools.MCP_Tools\" begin\n" +
          "text \\<open>" + mark + "\\<close>\nend\n"
      File.write(file, text("before"))
      val args = List("file_path" -> file.implode)
      val before = revision(expect_ok(call("read_theory", args)))
      val writeSignal = new Signal(() => File.read(file).contains("written"))
      call("write_theory", args ::: List("expected_revision" -> before,
        "content" -> text("written")), writeSignal)
      assert(writeSignal.isCancelled)
      assertEquals(File.read(file), text("written"))
      val written = revision(expect_ok(call("read_theory", args)))
      assert(call("verify", read_args(file)).ok)
      val editSignal = new Signal(() => File.read(file).contains("edited"))
      call("edit_theory", args ::: List("expected_revision" -> written,
        "old_string" -> "written", "new_string" -> "edited"), editSignal)
      assert(editSignal.isCancelled)
      assertEquals(File.read(file), text("edited"))
      assert(expect_ok(call("read_theory", args)).contains("edited"))
      assert(call("verify", read_args(file)).ok)
    }
  }

  test("production root recovery rejects failed closure until corrected") {
    val selector = session.current_root_selector().fold(f => fail(f.message), identity)
    val file = Path.explode(selector.node)
    val node = session.session.resources.import_name(
      Sessions.DRAFT, File.standard_path(file.dir), file.drop_ext.file_name)
    val original = File.read(file)
    val handler = new MCP_Server.Handler(session)
    try {
      File.write(file, original.replace("\nend\n",
        "\nML \\<open>error \"failed recovery command\"\\<close>\nend\n"))
      session.models.transaction { _ => session.models.cancel_evaluation(node) }
      for (_ <- 1 to 2) {
        val listed = intercept[RuntimeException] { rpc_on(handler, "tools/list") }
        assert(listed.getMessage.contains("MCP root recovery is incomplete or failed"))
        val invoked = intercept[RuntimeException] {
          rpc_on(handler, "tools/call", JSON.Object("name" -> "shout",
            "arguments" -> JSON.Object("input" -> "blocked")))
        }
        assert(invoked.getMessage.contains("MCP root recovery is incomplete or failed"))
      }
      File.write(file, original)
      val recovered = rpc_on(handler, "tools/list")
      assert(JSON.value(recovered, "error").isEmpty, recovered.toString)
      assert(call("verify", read_args(file)).ok)
    }
    finally {
      File.write(file, original)
      expect_ok(session.root_context(Tool_Context.detached))
    }
  }

  test("production document refresh passes cancellation into dependency reconciliation and retries") {
    Isabelle_System.with_tmp_dir("system-refresh-cancel") { dir =>
      val file = dir + Path.basic("SystemRefreshCancel.thy")
      File.write(file, "theory SystemRefreshCancel imports \"MCP-Tools.MCP_Tools\" begin end\n")
      val args = List("file_path" -> file.implode)
      expect_ok(call("read_theory", args))
      val node = session.session.resources.import_name(
        Sessions.DRAFT, File.standard_path(dir), "SystemRefreshCancel")
      val entered = new CountDownLatch(1)
      val release = new CountDownLatch(1)
      val once = new java.util.concurrent.atomic.AtomicBoolean(true)
      val stack = new java.util.concurrent.atomic.AtomicReference[String]("")
      val progress = new Progress {
        override def stopped: Boolean = {
          if (once.compareAndSet(true, false)) {
            stack.set(Thread.currentThread().getStackTrace.mkString(" | "))
            entered.countDown()
            require(release.await(5, TimeUnit.SECONDS), "refresh fixture release timed out")
          }
          super.stopped
        }
      }
      val refreshing = Future.fork {
        try {
          session.models.transaction(_.refresh(node, progress))
          false
        }
        catch { case exn: Throwable if Exn.is_interrupt(exn) => true }
        finally Exn.Interrupt.dispose()
      }
      try {
        assert(entered.await(3, TimeUnit.SECONDS), "dependency refresh did not use request Progress")
        assert(stack.get.contains("Resources"), "Progress observation: " + stack.get)
        progress.stop()
        release.countDown()
        assert(refreshing.join, "dependency reconciliation ignored cancellation")
      }
      finally { release.countDown(); refreshing.join }
      assert(call("verify", read_args(file)).ok)
    }
  }

  test("production new-file cancellation after PIDE submission preserves recoverable text") {
    Isabelle_System.with_tmp_dir("system-create-cancel") { dir =>
      val file = dir + Path.basic("SystemCreateCancel.thy")
      val text = "theory SystemCreateCancel imports \"MCP-Tools.MCP_Tools\" begin end\n"
      val args = List("file_path" -> file.implode)
      val cancellation = new Test_Cancellation
      session.set_theory_registration_probe(() => {
        cancellation.cancel()
        throw Exn.Interrupt()
      })
      try assert(!call("write_theory", args ::: List("content" -> text), cancellation).ok)
      finally session.set_theory_registration_probe(() => ())
      assertEquals(File.read(file), text)
      assert(expect_ok(call("read_theory", args)).contains("SystemCreateCancel"))
      assert(call("verify", read_args(file)).ok)
    }
  }

  spec_test("production verify uses an absolute deadline shorter than the PIDE poll",
      covers = List("verify#T12")) {
    val backend = MCP_Session.start(MCP_Test_Config.options + "mcp_output_delay=0.5",
      "MCP-Tools", MCP_Test_Config.session_dirs, "MCP_Tools", McpBridgeProfile.base)
    try {
      Isabelle_System.with_tmp_dir("system-short-budget") { dir =>
        val file = dir + Path.basic("SystemShortBudget.thy")
        File.write(file, "theory SystemShortBudget imports \"MCP-Tools.MCP_Tools\" begin\n" +
          "ML \\<open>Time.sleep (Time.fromSeconds 2)\\<close>\nend\n")
        val rev = revision(expect_ok(backend.read_theory(Tool_Context.detached, file.implode, "", "")))
        val args = List("file_path" -> file.implode, "expected_revision" -> rev)
        val ctx = new Tool_Context("test", McpApplication.Cancellation.Never, Time.seconds(0.15))
        val started = Time.now()
        val result = MCP_Server.builtins.find(_.name == "verify").get.handler(backend, ctx, args)
        val elapsed = Time.now() - started
        assert(!result.ok, result.toString)
        assert(elapsed < Time.seconds(0.4),
          "sub-poll deadline waited for the 0.5s polling interval: " + elapsed.message)
        assert(backend.verify(Tool_Context.detached, file.implode, rev).ok)
      }
    }
    finally backend.stop()
  }

  spec_test("production verify interrupts native evaluation and recreates unchanged dependencies",
      covers = List("verify#T11")) {
    Isabelle_System.with_tmp_dir("system-native-cancel") { dir =>
      val marks = dir + Path.basic("marks")
      val base = dir + Path.basic("SystemCancelBase.thy")
      val top = dir + Path.basic("SystemCancelTop.thy")
      /* PIDE can interrupt the command at any time and more than once. Only the
         captured part is interruptible, so each interrupt after "started" is recorded. */
      val ml =
        "val _ = Thread_Attributes.uninterruptible_body (fn run => let " +
        "fun mark s = File.append (Path.explode " + quote(marks.implode) + ") (s ^ \"\\n\"); " +
        "val res = Exn.capture (run (fn () => " +
        "(mark \"started\"; Time.sleep (Time.fromSeconds 3)))) (); " +
        "val _ = mark (if Exn.is_interrupt_exn res then \"interrupted\" else \"completed\"); " +
        "in Exn.release res end)"
      File.write(base, "theory SystemCancelBase imports \"MCP-Tools.MCP_Tools\" begin\nML \\<open>" + ml + "\\<close>\nend\n")
      File.write(top, "theory SystemCancelTop imports SystemCancelBase begin end\n")
      val original = File.read(top)
      // Read once: after a cancelled call, verify itself sends the text again.
      val args = read_args(top)
      val cancellation = new Test_Cancellation
      val checking = Future.fork(call("verify", args, cancellation))
      try {
        eventually("PIDE command did not start", Time.seconds(10)) { marks.is_file }
        cancellation.cancel()
        assert(!checking.join.ok)
        eventually("cancellation stopped only the waiter", Time.seconds(2)) {
          File.read(marks).contains("interrupted")
        }
        assert(!File.read(marks).contains("completed"))
        val againCancellation = new Test_Cancellation
        val again = Future.fork(call("verify", args, againCancellation))
        try {
          eventually("unchanged recovery did not start fresh evaluation", Time.seconds(10)) {
            File.read(marks).linesIterator.count(_ == "started") == 2
          }
          againCancellation.cancel()
          assert(!again.join.ok)
          eventually("cancellation of recovery left native work running", Time.seconds(2)) {
            File.read(marks).linesIterator.count(_ == "interrupted") == 2
          }
        }
        finally { againCancellation.cancel(); again.join }
        val recovered = expect_ok(call("verify", args))
        assert(recovered.contains("SystemCancelBase: ok"), recovered)
        assert(recovered.contains("SystemCancelTop: ok"), recovered)
        assertEquals(File.read(top), original)
        assertEquals(revision(recovered), isabelle.document.MCP_Document_Model.revision(original))
        assert(File.read(marks).contains("completed"))
      }
      finally checking.join
    }
  }
}

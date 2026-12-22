/*  Title:      mcp_test/src/mcp_tool_context_tests.scala

The cancellable tool encoding: one signal observed by server and prover, a
prover bound derived from the request deadline, and cancellation checked at
binds.
*/

package isabelle.mcp

import isabelle._
import isabelle.mcp.application.McpApplication


/* a connection-style cancellation: push (onCancel) plus pull (isCancelled) */
private class Test_Cancellation extends McpApplication.Cancellation {
  private var cancelled = false
  private var callbacks: List[() => Unit] = Nil

  def isCancelled: Boolean = synchronized { cancelled }

  def onCancel(callback: () => Unit): Unit = synchronized {
    if (cancelled) callback() else callbacks = callbacks :+ callback
  }

  def cancel(): Unit = {
    val run = synchronized {
      cancelled = true
      val cs = callbacks
      callbacks = Nil
      cs
    }
    run.foreach(_())
  }
}


class MCP_Tool_Context_Tests extends MCP_Suite {

  /* One signal, seen by server and prover. BridgeCancellation is push+pull
     and Progress is pull; deriving the latter is what lets a client cancel
     reach a PIDE call, which takes a Progress and knows nothing about the
     server's cancellation type. */

  test("cancelling the request stops the derived Progress") {
    val cancellation = new Test_Cancellation
    val ctx = new Tool_Context("test", cancellation, Time.seconds(60))
    assert(!ctx.progress.stopped, "progress stopped before cancellation")
    cancellation.cancel()
    assert(ctx.progress.stopped, "progress did not observe the cancellation")
  }

  test("a Progress derived after cancellation is already stopped") {
    val cancellation = new Test_Cancellation
    cancellation.cancel()
    val ctx = new Tool_Context("test", cancellation, Time.seconds(60))
    assert(ctx.progress.stopped,
      "registration must be safe on either side of the cancellation race")
  }

  /* An escaping interrupt cannot be handed to munit: InterruptedException is
     fatal for NonFatal-based handling, and whoever catches it conventionally
     re-imposes the thread flag -- which the next test would then observe,
     because Progress.stopped consumes Thread.interrupted(). Catch it here and
     clear the flag. */
  test("expose_interrupt throws once the request is cancelled") {
    val cancellation = new Test_Cancellation
    val ctx = new Tool_Context("test", cancellation, Time.seconds(60))
    ctx.progress.expose_interrupt()
    cancellation.cancel()
    val outcome =
      try { ctx.progress.expose_interrupt(); "completed" }
      catch { case exn: Throwable if Exn.is_interrupt(exn) => "interrupted" }
      finally Exn.Interrupt.dispose()
    assertEquals(outcome, "interrupted")
  }

  /* Progress.stopped latches Thread.interrupted(), so a context is stopped by
     an interrupt on its own worker thread as well as by the client's cancel.
     Clear any ambient flag first so this asserts the cancellation face alone. */
  test("a detached context is never cancelled") {
    Exn.Interrupt.dispose()
    assert(!Tool_Context.detached.progress.stopped)
  }


  /* The prover bound is derived, never inherited. check_limit is a POLL
     COUNT: check_limit * check_delay is the wall-clock bound, and Isabelle's
     default of 0 means unlimited. */

  spec_test("check_limit is derived from the deadline, under it by the margin",
      covers = List("verify#T12")) {
    val ctx = new Tool_Context("test", McpApplication.Cancellation.Never, Time.seconds(60))
    val limit = ctx.check_limit(Time.seconds(0.5))
    assert(limit >= 95 && limit <= 96)  // Allow elapsed time before sampling the budget.
    assert(limit * 0.5 < 60.0, "derived bound must stay inside the request deadline")
  }

  spec_test("no deadline means Isabelle's unlimited, not a zero-poll bound",
      covers = List("verify#T12")) {
    val ctx = new Tool_Context("test", McpApplication.Cancellation.Never, Time.zero)
    assertEquals(ctx.check_limit(Time.seconds(0.5)), 0)
  }

  test("a sub-poll deadline retains an independent absolute wait budget") {
    val ctx = new Tool_Context("test", McpApplication.Cancellation.Never, Time.seconds(0.1))
    assertEquals(ctx.check_limit(Time.seconds(0.5)), 1)
    assert(ctx.wait_budget.get <= Time.seconds(0.08))
    assert(ctx.wait_budget.get > Time.zero)
  }

  test("a later prover wait uses the remaining request budget") {
    val ctx = new Tool_Context("test", McpApplication.Cancellation.Never, Time.seconds(2))
    val before = ctx.check_limit(Time.seconds(0.01))
    Thread.sleep(100)
    assert(ctx.check_limit(Time.seconds(0.01)) < before)
  }


  test("a stopped successful snapshot cannot complete recovery or admit the root") {
    val good = Document_Status.Node_Status(
      theory_status = Document_Status.Theory_Status.CONSOLIDATED)
    assert(good.ok && good.consolidated)
    def ready(stopped: Boolean, statuses: List[Document_Status.Node_Status]): Boolean =
      isabelle.document.MCP_Document_Models.recovery_ready(stopped, statuses)
    assert(ready(false, List(good)))
    // The deadline callback may capture precisely the same successful statuses,
    // but its stopped result also cancels/removes those native command texts.
    assert(!ready(true, List(good)))
    assert(!ready(false, List(good.copy(failed = 1))))
    assert(!ready(false, List(Document_Status.Node_Status())))
    assert(!ready(false, Nil))
  }

  /* Cancellation is checked at every bind, so a composed tool stops between
     steps without each step having to ask. */

  test("flatMap stops at the bind once cancelled") {
    val cancellation = new Test_Cancellation
    val ctx = new Tool_Context("test", cancellation, Time.seconds(60))
    var second_ran = false
    val tool =
      Tool.capture { _ => cancellation.cancel(); 1 }
        .flatMap(_ => Tool.capture { _ => second_ran = true; 2 })
    val result = tool.run(ctx)
    assert(!second_ran, "the second step ran after cancellation")
    assert(Exn.is_interrupt_exn(result), "expected an interrupt result, got " + result)
  }

  test("an uncancelled tool composes through binds") {
    Exn.Interrupt.dispose()
    val ctx = Tool_Context.detached
    val tool = Tool.pure(2).flatMap(a => Tool.pure(a * 3)).map(_ + 1)
    assertEquals(tool.run(ctx), Exn.Res(7))
  }

  /* Exn.capture deliberately rethrows interrupts so Isabelle's own code
     propagates them; a tool must answer its caller instead. */
  test("an interrupt raised inside prover work becomes a value, not a throw") {
    Exn.Interrupt.dispose()
    val result = Tool.pide(_ => throw Exn.Interrupt()).run(Tool_Context.detached)
    assert(Exn.is_interrupt_exn(result), "interrupt escaped instead of becoming a result")
  }

  test("an ordinary failure inside prover work becomes a value") {
    Exn.Interrupt.dispose()
    val result = Tool.pide(_ => error("boom")).run(Tool_Context.detached)
    result match {
      case Exn.Exn(exn) => assert(Exn.message(exn).contains("boom"))
      case other => fail("expected a captured failure, got " + other)
    }
  }

  test("the tool receives the context's derived Progress, not a fresh one") {
    val cancellation = new Test_Cancellation
    val ctx = new Tool_Context("test", cancellation, Time.seconds(60))
    val seen = Tool.pide { progress =>
      assert(progress eq ctx.progress)
      cancellation.cancel()
      progress.stopped
    }.run(ctx)
    assertEquals(seen, Exn.Res(true))
  }
}

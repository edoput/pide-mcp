/*  Title:      mcp/src/tools/mcp_tool_context.scala

The execution environment a built-in tool runs in, and the encoding that
threads it.

Tool_Context carries what a tool may observe about its request: the text of
its ID, the cancellation signal and the remaining time budget.  Tool[A] is a Reader over
Isabelle's Exn.Result that passes that context along and checks cancellation
between steps.
*/

package isabelle.mcp

import isabelle._
import isabelle.mcp.pide.BridgeCancellation
import isabelle.mcp.application.McpApplication


/** A request's cancellation signal in the shape PIDE accepts: the Progress
  * that use_theories, Resources.load_theories and Resources.dependencies all
  * take.  One signal, from the request through to the prover.
  */
final class Bridge_Progress(cancellation: BridgeCancellation) extends Progress {
  cancellation.onCancel(() => stop())
  /* A request also stops when its thread is interrupted, which is how shutdown
     ends direct operations.  Progress itself does not look at the thread.  The
     test clears the interrupt flag, so the answer is latched by stop(). */
  override def stopped: Boolean = {
    if (Thread.interrupted()) stop()
    super.stopped || cancellation.isCancelled
  }
}


object Tool_Context {
  /** Context for work that is not driven by a client request (bootstrap,
    * shutdown).  Nothing cancels it. */
  def detached: Tool_Context =
    new Tool_Context("server:detached", McpApplication.Cancellation.Never, Time.zero)

  /** Fraction of the remaining deadline a prover wait may consume, leaving the
    * rest for rendering the reply and for the control plane to observe its own
    * deadline. */
  val deadline_margin: Double = 0.8
}

/** Per-request execution environment.
  *
  * @param origin the ID of the request, as RequestId.print gives it, or a name
  *   such as server:detached for work without a request.  It says for whom work is
  *   done; nothing can be answered or cancelled with it.
  * @param cancellation the connection-owned signal; the single source of truth
  *   from which the Progress view is derived
  * @param deadline remaining time this request may spend; Time.zero means
  *   unbounded (detached work)
  */
final class Tool_Context(
  val origin: String,
  val cancellation: McpApplication.Cancellation,
  val deadline: Time
) {
  private val started = Time.now()
  def remaining: Time =
    if (deadline <= Time.zero) Time.zero else (deadline - (Time.now() - started)) max Time.zero
  /** Lazy so that a tool which never touches PIDE registers no callback. */
  lazy val progress: Progress = new Bridge_Progress(cancellation)

  def wait_budget: Option[Time] =
    if (deadline <= Time.zero) None
    else Some(Time.seconds(remaining.seconds * Tool_Context.deadline_margin))

  def stopped: Boolean = progress.stopped

  /** Bound a prover wait by this request's deadline.
    *
    * check_limit is a poll count, not a duration: headless.scala runs a timer
    * every check_delay and stops once check_count exceeds check_limit, so
    * check_limit * check_delay is the total wall-clock bound.  Isabelle's
    * default of 0 means unlimited, which is why this must be passed
    * explicitly rather than inherited.
    *
    * Returns 0 (Isabelle's "unlimited") when there is no deadline to derive
    * from, and never less than 1 poll when there is.
    */
  def check_limit(check_delay: Time): Int =
    if (deadline <= Time.zero || check_delay <= Time.zero) 0
    else {
      val budget = remaining.seconds * Tool_Context.deadline_margin
      math.max(1, math.floor(budget / check_delay.seconds).toInt)
    }
}


/** A cancellable operation over Tool_Context.
  *
  * Reader over Isabelle's Exn.Result.  Cancellation is checked at every bind,
  * so a composed tool stops between steps without each step having to ask.
  */
opaque type Tool[A] = Tool_Context => Exn.Result[A]

object Tool {
  /** Exn.capture deliberately rethrows interrupts, so that Isabelle's own code
    * propagates cancellation.  A tool must instead answer its caller, so an
    * interrupt becomes a value here and is rendered as "Cancelled" by `result`. */
  private def capture_all[A](body: => A): Exn.Result[A] =
    (try Exn.capture(body)
     catch { case exn: Throwable if Exn.is_interrupt(exn) => Exn.Exn[A](exn) }) match {
      case Exn.Exn(_: java.nio.channels.ClosedByInterruptException) =>
        Exn.Exn[A](Exn.Interrupt())
      case result => result
    }

  def apply[A](body: Tool_Context => Exn.Result[A]): Tool[A] = body

  def pure[A](a: A): Tool[A] = _ => Exn.Res(a)

  def fail[A](message: String): Tool[A] = _ => Exn.Exn[A](ERROR(message))

  /** Lift Scala-side prover work: it receives the derived Progress, which is
    * what PIDE entry points take. */
  def pide[A](body: Progress => A): Tool[A] =
    capture(ctx => body(ctx.progress))

  /** Lift work that needs the whole environment (e.g. to derive check_limit). */
  def capture[A](body: Tool_Context => A): Tool[A] =
    ctx => capture_all { ctx.progress.expose_interrupt(); body(ctx) }

  extension [A](tool: Tool[A]) {
    def run(ctx: Tool_Context): Exn.Result[A] =
      capture_all { ctx.progress.expose_interrupt(); Exn.release(tool(ctx)) }

    /** Run, turning a cancelled or failed operation into a tool reply.  The death of the
      * prover is no reply of a tool; McpApplication gives its error. */
    def result(ctx: Tool_Context)(render: A => MCP_Session.Result): MCP_Session.Result =
      tool.run(ctx) match {
        case Exn.Res(a) => render(a)
        case Exn.Exn(exn: MCP_Session.Prover_Died) => throw exn
        case Exn.Exn(exn) =>
          if (Exn.is_interrupt(exn)) MCP_Session.Error("Cancelled")
          else MCP_Session.Error(MCP_Server.plain_message(exn))
      }

    def map[B](f: A => B): Tool[B] =
      ctx =>
        tool.run(ctx) match {
          case Exn.Res(a) =>
            if (ctx.stopped) Exn.Exn[B](Exn.Interrupt()) else capture_all(f(a))
          case Exn.Exn(exn) => Exn.Exn[B](exn)
        }

    def flatMap[B](f: A => Tool[B]): Tool[B] =
      ctx =>
        tool.run(ctx) match {
          case Exn.Res(a) =>
            if (ctx.stopped) Exn.Exn[B](Exn.Interrupt()) else f(a).run(ctx)
          case Exn.Exn(exn) => Exn.Exn[B](exn)
        }
  }
}

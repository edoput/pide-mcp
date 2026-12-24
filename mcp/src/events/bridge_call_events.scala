/*  Title:      mcp/src/events/bridge_call_events.scala

The states of a call through the PIDE bridge as JFR events.  Each state is one event with
a duration, written when the state is left.
*/

package isabelle.mcp.events

import isabelle.mcp.pide.BridgeCallTransitions
import isabelle.mcp.pide.BridgeCallTransitions.{Dropped, Reply}

import jdk.jfr.{Category, Description, Event, Label, Name, StackTrace}
import scala.annotation.meta.field


@Name("isabelle.mcp.BridgeCall")
@Label("Bridge Call")
@Category(Array("Isabelle MCP"))
@Description("A call from Scala to ML was in this state")
@StackTrace(false)
final class BridgeCallEvent(
  @(RequestId @field) @(Label @field)("Request ID")
  @(Description @field)("The request, or a server name for a call without a request")
  val requestId: String,
  @(Label @field)("Call")
  @(Description @field)("The number at the end of the ID of the call")
  val call: Long,
  @(Label @field)("State")
  val state: String,
  @(Label @field)("Detail")
  @(Description @field)("The operation of the bridge")
  val detail: String
) extends Event {
  @(Label @field)("Next State")
  var next: String = ""
}


/** @param requestId the request that makes the calls, or a server name
  * @param prover_died the server cancels its requests when the prover dies, so the bridge
  *   sees a cancellation; the event names the cause */
final class Bridge_Call_Events(requestId: String, prover_died: () => Boolean = () => false)
  extends BridgeCallTransitions {
  private def reason(dropped: Dropped): String =
    dropped match {
      case Dropped.TimeLimit => "time limit"
      case Dropped.Stop => "stop"
      case Dropped.TransportEnd => "transport ended"
      case Dropped.NotSent => "not sent"
      case Dropped.Interrupted => "interrupted"
    }

  private def outcome(reply: Reply): String =
    reply match {
      case Reply.Success => "success"
      case Reply.Error => "error"
      case Reply.Refused => "refused"
    }

  private abstract class Active(number: Long, state: String, operation: String)
    extends BridgeCallTransitions.Active {
    private val event = new BridgeCallEvent(requestId, number, state, operation)
    event.begin()

    protected def leave(next: String): Unit = { event.next = next; event.commit() }

    private def leave_without_reply(next: String): Unit =
      leave(if (prover_died()) "Dropped: prover died" else next)

    def cancelled(): Unit = leave_without_reply("Cancelled")
    def dropped(why: Dropped): Unit = leave_without_reply("Dropped: " + reason(why))
  }

  private final class Preparing(number: Long, operation: String)
    extends Active(number, "Preparing", operation) with BridgeCallTransitions.Preparing {
    def sent(): BridgeCallTransitions.Sent = { leave("Sent"); new Sent(number, operation) }
  }

  private final class Sent(number: Long, operation: String)
    extends Active(number, "Sent", operation) with BridgeCallTransitions.Sent {
    def replied(reply: Reply): Unit = leave("Replied: " + outcome(reply))
  }

  def preparing(number: Long, operation: String): BridgeCallTransitions.Preparing =
    new Preparing(number, operation)
}

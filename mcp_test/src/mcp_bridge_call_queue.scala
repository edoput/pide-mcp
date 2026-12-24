/*  Title:      mcp_test/src/mcp_bridge_call_queue.scala

The test version of BridgeCallTransitions: a test waits for the states of its bridge
calls, without a sleep.
*/

package isabelle.mcp

import scala.language.unsafeNulls
import isabelle.mcp.events.Bridge_Call_Events
import isabelle.mcp.pide.BridgeCallTransitions
import isabelle.mcp.pide.BridgeCallTransitions.{Dropped, Reply}

import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}


/** Puts each new state into one queue, after the production version has seen it.
  *
  * @param check runs at each change of state, on the thread of the call */
class Bridge_Call_Queue(check: () => Unit = () => ()) extends BridgeCallTransitions {
  private val base = new Bridge_Call_Events("test")
  private val states = new LinkedBlockingQueue[String]

  private def tell(state: String): Unit = { check(); states.put(state) }

  /** The next state of the calls. */
  def next(): String =
    Option(states.poll(5, TimeUnit.SECONDS)).getOrElse(
      throw new AssertionError("no change of state of the bridge call"))

  def next(n: Int): List[String] = List.fill(n)(next())
  /** The states that no one has taken yet. */
  def drain(): List[String] = Iterator.continually(states.poll()).takeWhile(_ != null).toList

  private class Active(base: BridgeCallTransitions.Active) extends BridgeCallTransitions.Active {
    def cancelled(): Unit = { base.cancelled(); tell("Cancelled") }
    def dropped(reason: Dropped): Unit = { base.dropped(reason); tell("Dropped: " + reason) }
  }

  def preparing(number: Long, operation: String): BridgeCallTransitions.Preparing = {
    val preparing = base.preparing(number, operation)
    tell("Preparing")
    new Active(preparing) with BridgeCallTransitions.Preparing {
      def sent(): BridgeCallTransitions.Sent = {
        val sent = preparing.sent()
        tell("Sent")
        new Active(sent) with BridgeCallTransitions.Sent {
          def replied(reply: Reply): Unit = { sent.replied(reply); tell("Replied: " + reply) }
        }
      }
    }
  }
}

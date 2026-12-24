/*  Title:      mcp_test/src/mcp_model_queue.scala

The test version of Model_Transitions: a test waits for the states of the document lock
and of the checks, without a sleep.
*/

package isabelle.mcp

import scala.language.unsafeNulls
import isabelle.document.{Check_Transitions, Lock_Transitions}
import isabelle.document.Check_Transitions.{Commands, Stop}
import isabelle.mcp.events.{Model_Events, Model_Transitions}

import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}


/** Puts each new state into one queue, after the production version has seen it.  An
  * entry has the origin, "lock" or "check", and the state. */
class Model_Queue extends Model_Transitions {
  private val base = new Model_Events
  private val states = new LinkedBlockingQueue[String]
  @volatile private var action: String => Unit = _ => ()

  /** Run `action` at each new state during `body`, on the thread that changes the state.
    * At Holding, that thread has the lock. */
  def during[A](action: String => Unit)(body: => A): A = {
    this.action = action
    try body finally { this.action = _ => () }
  }

  /* Not put: it fails when the thread has an interrupt. */
  private def tell(state: String): Unit = { states.add(state); action(state) }

  def next(): String =
    Option(states.poll(10, TimeUnit.SECONDS)).getOrElse(
      throw new AssertionError("no change of state of the document"))

  /** Skip the states before this one. */
  def await(state: String): Unit = while (next() != state) ()

  /** The states that no one has taken yet. */
  def drain(): List[String] = Iterator.continually(states.poll()).takeWhile(_ != null).toList

  def lock(origin: String): Lock_Transitions = () => {
    def put(state: String): Unit = tell(origin + " lock: " + state)
    val waiting = base.lock(origin).waiting()
    put("Waiting")
    new Lock_Transitions.Waiting {
      def holding(): Lock_Transitions.Holding = {
        val holding = waiting.holding()
        put("Holding")
        () => { holding.released(); put("Released") }
      }
      def cancelled(): Unit = { waiting.cancelled(); put("Cancelled") }
    }
  }

  def check(origin: String, prover_died: () => Boolean): Check_Transitions = {
    def put(state: String): Unit = tell(origin + " check: " + state)

    final class Waiting(base: Check_Transitions.Waiting) extends Check_Transitions.Waiting {
      put("Waiting for revision")
      def checking(): Check_Transitions.Checking = new Checking(base.checking())
      def stopped(why: Stop): Unit = { base.stopped(why); put("Stopped: " + why) }
    }

    final class Checking(base: Check_Transitions.Checking) extends Check_Transitions.Checking {
      put("Checking")
      def waiting(commands: Commands): Check_Transitions.Waiting =
        new Waiting(base.waiting(commands))
      def settled(commands: Commands): Unit = { base.settled(commands); put("Settled") }
      def stopped(why: Stop, commands: Commands): Unit = {
        base.stopped(why, commands)
        put("Stopped: " + why)
      }
    }

    revision => {
      val sending = base.check(origin, prover_died).sending(revision)
      put("Sending edits")
      new Check_Transitions.Sending {
        def sent(edits: Int): Check_Transitions.Waiting = new Waiting(sending.sent(edits))
        def stopped(why: Stop): Unit = { sending.stopped(why); put("Stopped: " + why) }
      }
    }
  }
}

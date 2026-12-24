/*  Title:      mcp/src/events/model_events.scala

The states of the document lock and of a check as JFR events.  Each state is one event
with a duration, written when the state is left.
*/

package isabelle.mcp.events

import isabelle.document.{Check_Transitions, Lock_Transitions}
import isabelle.document.Check_Transitions.{Commands, Stop}

import java.util.concurrent.atomic.AtomicReference
import jdk.jfr.{Category, Description, Event, Label, Name, StackTrace}
import scala.annotation.meta.field


@Name("isabelle.mcp.ModelLock")
@Label("Document Lock")
@Category(Array("Isabelle MCP"))
@Description("A request waited for the document lock, or held it")
@StackTrace(false)
final class ModelLockEvent(
  @(RequestId @field) @(Label @field)("Request ID")
  @(Description @field)("The request, or a server name for work without a request")
  val requestId: String,
  @(Label @field)("State")
  val state: String,
  @(Label @field)("Detail")
  @(Description @field)("Waiting: who held the lock when the wait began")
  val detail: String
) extends Event {
  @(Label @field)("Next State")
  var next: String = ""
}

@Name("isabelle.mcp.Check")
@Label("Theory Check")
@Category(Array("Isabelle MCP"))
@Description("A check of a theory was in this state")
@StackTrace(false)
final class CheckEvent(
  @(RequestId @field) @(Label @field)("Request ID")
  @(Description @field)("The request, or a server name for work without a request")
  val requestId: String,
  @(Label @field)("State")
  val state: String
) extends Event {
  @(Label @field)("Detail")
  @(Description @field)(
    "Sending edits: revision of the text and number of PIDE edits. Checking: commands that ended")
  var detail: String = ""
  @(Label @field)("Next State")
  var next: String = ""
}


/** The transitions of the document for one session.
  *
  * The origin is the ID of a request, or a server name. */
trait Model_Transitions {
  def lock(origin: String): Lock_Transitions
  def check(origin: String, prover_died: () => Boolean): Check_Transitions
}

final class Model_Events extends Model_Transitions {
  private final class Lock_State(requestId: String, state: String, detail: String) {
    private val event = new ModelLockEvent(requestId, state, detail)
    event.begin()
    def leave(next: String): Unit = { event.next = next; event.commit() }
  }

  private final class Holding(val origin: String) extends Lock_Transitions.Holding {
    private val state = new Lock_State(origin, "Holding", "")
    /* The next thread can have the lock already. */
    def released(): Unit = { holder.compareAndSet(this, null); state.leave("Released") }
  }

  private val holder = new AtomicReference[Holding | Null]

  def lock(origin: String): Lock_Transitions = () => {
    val before = holder.get
    new Lock_Transitions.Waiting {
      private val state =
        new Lock_State(origin, "Waiting", if (before == null) "" else before.origin)
      def holding(): Lock_Transitions.Holding = {
        state.leave("Holding")
        val holding = new Holding(origin)
        holder.set(holding)
        holding
      }
      def cancelled(): Unit = state.leave("Cancelled")
    }
  }


  private def reason(why: Stop): String =
    why match {
      case Stop.Time_Limit => "time limit"
      case Stop.No_Progress => "no progress"
      case Stop.No_Revision => "no revision in time"
      case Stop.Cancelled => "cancelled"
      case Stop.Failed => "error"
    }

  def check(requestId: String, prover_died: () => Boolean): Check_Transitions = {
    final class State(name: String) {
      private val event = new CheckEvent(requestId, name)
      event.begin()
      def leave(next: String, detail: String = ""): Unit = {
        event.detail = detail
        event.next = next
        event.commit()
      }
      /* The server cancels its requests when the prover dies. */
      def stop(why: Stop, detail: String = ""): Unit =
        leave("Stopped: " + (if (prover_died()) "prover died" else reason(why)), detail)
    }

    def print(commands: Commands): String =
      commands.finished.toString + " of " + commands.total + " commands"

    final class Waiting extends Check_Transitions.Waiting {
      private val state = new State("Waiting for revision")
      def checking(): Check_Transitions.Checking = { state.leave("Checking"); new Checking }
      def stopped(why: Stop): Unit = state.stop(why)
    }

    final class Checking extends Check_Transitions.Checking {
      private val state = new State("Checking")
      def waiting(commands: Commands): Check_Transitions.Waiting = {
        state.leave("Waiting for revision", print(commands))
        new Waiting
      }
      def settled(commands: Commands): Unit = state.leave("Settled", print(commands))
      def stopped(why: Stop, commands: Commands): Unit = state.stop(why, print(commands))
    }

    revision =>
      new Check_Transitions.Sending {
        private val state = new State("Sending edits")
        def sent(edits: Int): Check_Transitions.Waiting = {
          state.leave("Waiting for revision", revision + ", " + edits + " edits")
          new Waiting
        }
        def stopped(why: Stop): Unit = state.stop(why, revision)
      }
  }
}

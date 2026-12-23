/*  Title:      mcp/src/mcp_request_transitions.scala

The states of a client request and of the worker that serves it.

  request: Admitted -> Running -> Answered | Cancelled | Timed out | Shut down
           Admitted -> Cancelled | Timed out | Shut down
  worker:  Busy -> Free

A request that is cancelled or timed out ends at once, while its worker stays busy
until the tool returns.  Only tools/list and tools/call are followed: the connection
answers initialize and ping itself, and a refused request has no state.
events/request_events.scala records the states.
*/

package isabelle.mcp.connection

import isabelle.mcp.application.McpApplication

import scala.collection.immutable.Queue


/** Follows the requests of one connection.  Each state is an object, and its methods are
  * the only ways out of it: exactly one is called, once.  The kernel holds none of its
  * locks during a call, so a call that blocks stops only its own thread and the later
  * transitions of the same request.  That thread is the one that reads the input for
  * admitted and cancelled.  A call must not throw. */
trait Request_Transitions {
  def admitted(id: RequestId, operation: McpApplication.Operation): Request_Transitions.Admitted
  def busy(id: RequestId, operation: McpApplication.Operation): Request_Transitions.Busy
}

object Request_Transitions {
  trait Active {
    def answered(disposition: RequestRegistry.WorkerDisposition): Unit
    def cancelled(): Unit
    def timed_out(): Unit
    def shut_down(): Unit
  }
  trait Admitted extends Active {
    def running(): Running
  }
  trait Running extends Active

  /** Both ends are on the thread of the worker. */
  trait Busy {
    def free(): Unit
  }
}


/** The transitions of one request, in the order in which the kernel decided them.  The
  * kernel adds a step under its lock, and calls deliver after it has released the lock.
  * A step that comes while another thread delivers is delivered by that thread. */
private[connection] final class Request_Steps(admitted: () => Request_Transitions.Admitted) {
  import Request_Transitions._

  /* only for the thread that delivers */
  private var current: Option[Active] = None

  private var steps = Queue[() => Unit](() => current = Some(admitted()))
  private var delivering = false

  private def add(step: Active => Option[Active]): Unit = synchronized {
    steps = steps.enqueue(() => current = current.flatMap(step))
  }

  def running(): Unit =
    add {
      case state: Admitted => Some(state.running())
      case state => Some(state)
    }

  /** Later steps have no effect. */
  def end(transition: Active => Unit): Unit = add { state => transition(state); None }

  def deliver(): Unit = {
    def next(): Option[() => Unit] = synchronized {
      steps.dequeueOption match {
        case Some((step, rest)) => steps = rest; Some(step)
        case None => delivering = false; None
      }
    }
    val free = synchronized { val free = !delivering; delivering = true; free }
    if (free) Iterator.continually(next()).takeWhile(_.isDefined).flatten.foreach(_())
  }
}

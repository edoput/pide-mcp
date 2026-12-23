/*  Title:      mcp_test/src/mcp_request_queue.scala

The test version of Request_Transitions: a test waits for the states of a request and
of its worker, without a sleep.
*/

package isabelle.mcp

import scala.language.unsafeNulls
import isabelle.mcp.application.McpApplication
import isabelle.mcp.connection.{RequestId, RequestRegistry, Request_Transitions}
import isabelle.mcp.events.Request_Events

import java.util.concurrent.{ConcurrentHashMap, LinkedBlockingQueue, TimeUnit}


/** Puts each new state into the queue of its request or worker, after the production
  * version has seen it. */
class Request_Queue extends Request_Transitions {
  private type States = LinkedBlockingQueue[String]
  private val requests = new ConcurrentHashMap[RequestId, States]
  private val workers = new ConcurrentHashMap[RequestId, States]

  private def states(map: ConcurrentHashMap[RequestId, States], id: RequestId): States =
    map.computeIfAbsent(id, _ => new States)

  private def await(states: States, what: String): String =
    Option(states.poll(5, TimeUnit.SECONDS)).getOrElse(
      throw new AssertionError("no change of state of the " + what))

  /** The next state of the request. */
  def request(id: RequestId): String = await(states(requests, id), "request " + id.print)
  /** The next state of the worker. */
  def worker(id: RequestId): String = await(states(workers, id), "worker of " + id.print)

  def request_states(id: RequestId, n: Int): List[String] = List.fill(n)(request(id))
  def no_request_state(id: RequestId): Boolean = states(requests, id).isEmpty

  /** Waits until the request has a worker and the worker is free again: the capacity is
    * given back, and the reply is written if the worker writes it.  The reply of a
    * timeout can come later. */
  def await_free(id: RequestId): Unit =
    for (state <- List("Busy", "Free")) {
      val found = worker(id)
      if (found != state) throw new AssertionError("expected " + state + ", found " + found)
    }

  private class Active(id: RequestId, base: Request_Transitions.Active)
    extends Request_Transitions.Active {
    protected def tell(state: String): Unit = states(requests, id).put(state)
    def answered(disposition: RequestRegistry.WorkerDisposition): Unit = {
      base.answered(disposition); tell("Answered: " + disposition)
    }
    def cancelled(): Unit = { base.cancelled(); tell("Cancelled") }
    def timed_out(): Unit = { base.timed_out(); tell("Timed out") }
    def shut_down(): Unit = { base.shut_down(); tell("Shut down") }
  }

  def admitted(id: RequestId, operation: McpApplication.Operation
  ): Request_Transitions.Admitted = {
    val base = Request_Events.admitted(id, operation)
    states(requests, id).put("Admitted")
    new Active(id, base) with Request_Transitions.Admitted {
      def running(): Request_Transitions.Running = {
        val next = base.running()
        tell("Running")
        new Active(id, next) with Request_Transitions.Running
      }
    }
  }

  def busy(id: RequestId, operation: McpApplication.Operation): Request_Transitions.Busy = {
    val base = Request_Events.busy(id, operation)
    states(workers, id).put("Busy")
    () => { base.free(); states(workers, id).put("Free") }
  }
}

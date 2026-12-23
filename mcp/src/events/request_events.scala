/*  Title:      mcp/src/events/request_events.scala

The states of a request and of its worker as JFR events.  Each state is one event with
a duration, written when the state is left.
*/

package isabelle.mcp.events

import isabelle.mcp.application.McpApplication
import isabelle.mcp.connection.{RequestRegistry, Request_Transitions}

import jdk.jfr.{Category, Contextual, Description, Event, Label, Name, StackTrace}
import scala.annotation.meta.field


@Name("isabelle.mcp.Request")
@Label("Request")
@Category(Array("Isabelle MCP"))
@Description("A client request was in this state")
@StackTrace(false)
final class RequestEvent(
  @(RequestId @field) @(Label @field)("Request ID")
  val requestId: String,
  @(Label @field)("State")
  val state: String,
  @(Label @field)("Detail")
  @(Description @field)("The tool, or tools/list")
  val detail: String
) extends Event {
  @(Label @field)("Next State")
  var next: String = ""
}


/** JFR shows the request ID with each event on the same thread in the meantime. */
@Name("isabelle.mcp.Worker")
@Label("Worker")
@Category(Array("Isabelle MCP"))
@Description("A worker thread was in this state")
@StackTrace(false)
final class WorkerEvent(
  @(RequestId @field) @(Contextual @field) @(Label @field)("Request ID")
  val requestId: String,
  @(Label @field)("State")
  val state: String,
  @(Label @field)("Detail")
  @(Description @field)("The tool, or tools/list")
  val detail: String
) extends Event {
  @(Label @field)("Next State")
  var next: String = ""
}


object Request_Events extends Request_Transitions {
  import RequestRegistry.WorkerDisposition

  private def detail(operation: McpApplication.Operation): String =
    operation match {
      case McpApplication.Operation.ToolsList => "tools/list"
      case McpApplication.Operation.ToolsCall(name, _) => name
    }

  private def outcome(disposition: WorkerDisposition): String =
    disposition match {
      case WorkerDisposition.Success => "success"
      case WorkerDisposition.ApplicationError => "invalid params"
      case WorkerDisposition.Exception => "internal error"
    }

  private sealed abstract class Active(id: String, state: String, detail: String)
    extends Request_Transitions.Active {
    private val event = new RequestEvent(id, state, detail)
    event.begin()

    protected def leave(next: String): Unit = { event.next = next; event.commit() }

    def answered(disposition: WorkerDisposition): Unit =
      leave("Answered: " + outcome(disposition))
    def cancelled(): Unit = leave("Cancelled")
    def timed_out(): Unit = leave("Timed out")
    def shut_down(): Unit = leave("Shut down")
  }

  private final class Admitted(id: String, detail: String)
    extends Active(id, "Admitted", detail) with Request_Transitions.Admitted {
    def running(): Request_Transitions.Running = { leave("Running"); new Running(id, detail) }
  }

  private final class Running(id: String, detail: String)
    extends Active(id, "Running", detail) with Request_Transitions.Running

  def admitted(id: isabelle.mcp.connection.RequestId,
      operation: McpApplication.Operation): Request_Transitions.Admitted =
    new Admitted(id.print, detail(operation))

  def busy(id: isabelle.mcp.connection.RequestId,
      operation: McpApplication.Operation): Request_Transitions.Busy = {
    val event = new WorkerEvent(id.print, "Busy", detail(operation))
    event.begin()
    () => { event.next = "Free"; event.commit() }
  }
}

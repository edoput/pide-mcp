/*  Title:      mcp/src/events/server_state_events.scala

The states of the server process as JFR events.  Each state is one event with a
duration, written when the state is left.  It names the next state, so the last event
of a recording also tells the state in which the server still is.
*/

package isabelle.mcp.events

import isabelle.mcp.{Quit_Cause, Server_Transitions}

import jdk.jfr.{Category, Description, Event, Label, Name, StackTrace}
import scala.annotation.meta.field


@Name("isabelle.mcp.ServerState")
@Label("Server State")
@Category(Array("Isabelle MCP"))
@Description("The server was in this state")
@StackTrace(false)
final class ServerStateEvent(
  @(Label @field)("State")
  val state: String,
  @(Label @field)("Detail")
  @(Description @field)("The stage of Starting or the cause of Quitting")
  val detail: String
) extends Event {
  @(Label @field)("Next State")
  @(Description @field)("With its stage or cause")
  var next: String = ""
  @(Label @field)("Exit Code")
  @(Description @field)("Only for Quitting, otherwise -1")
  var exitCode: Int = -1
}


object Server_State_Events extends Server_Transitions {
  private sealed abstract class Span(state: String, detail: String = "") {
    private val event = new ServerStateEvent(state, detail)
    event.begin()

    protected def leave(next: String, exit_code: Int = -1): Unit = {
      event.next = next
      event.exitCode = exit_code
      event.commit()
    }
  }

  private sealed abstract class Serving(state: String, detail: String = "")
    extends Span(state, detail) with Server_Transitions.Serving {
    def quitting(cause: Quit_Cause): Server_Transitions.Quitting = {
      leave("Quitting: " + cause.text)
      new Quitting(cause)
    }
  }

  private final class Starting(stage: String)
    extends Serving("Starting", stage) with Server_Transitions.Starting {
    def starting(stage: String): Server_Transitions.Starting = {
      leave("Starting: " + stage)
      new Starting(stage)
    }
    def ready(): Server_Transitions.Ready = { leave("Ready"); new Ready }
    def start_failed(): Server_Transitions.Start_Failed = {
      leave("Start failed")
      new Start_Failed
    }
  }

  private final class Ready extends Serving("Ready") with Server_Transitions.Ready
  private final class Start_Failed
    extends Serving("Start failed") with Server_Transitions.Start_Failed

  private final class Quitting(cause: Quit_Cause)
    extends Span("Quitting", cause.text) with Server_Transitions.Quitting {
    def stopped(exit_code: Int): Unit = leave("Stopped", exit_code)
  }

  def starting(stage: String): Server_Transitions.Starting = new Starting(stage)
}

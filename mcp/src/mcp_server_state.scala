/*  Title:      mcp/src/mcp_server_state.scala

The states of the server process, and the JFR event for a change of state.

  Starting(stage) -> Starting(next stage) | Ready | Start_Failed
  Starting | Ready | Start_Failed -> Quitting(cause) -> Stopped(exit code)

After a failed start the server still serves, until the client closes its input.
MCP_Server.Startup_Readiness holds the current state and makes the changes.
*/

package isabelle.mcp

import isabelle.mcp.application.McpApplication

import jdk.jfr.{Category, Description, Event, Label, Name, StackTrace, Timespan}
import scala.annotation.meta.field


/** Why the server stops serving. */
enum Quit_Cause(val text: String) {
  case Input_Closed extends Quit_Cause("input closed")
  case Connection_Closed extends Quit_Cause("connection closed")
  case Connection_Failed extends Quit_Cause("connection failed")
  case Start_Failed extends Quit_Cause("start failed")
  case Interrupted extends Quit_Cause("interrupted")
}


/** @param name   as the event shows it
  * @param detail the stage or the cause, or "" */
sealed abstract class Server_State(val name: String, val detail: String = "") {
  /** The state in which the server served, or still serves.  Requests that are in
    * flight when the server quits still need its backend. */
  def serving: Server_State.Serving
}

object Server_State {
  sealed abstract class Serving(name: String, val readiness: McpApplication.Readiness,
    detail: String = "") extends Server_State(name, detail) {
    def serving: Serving = this
  }

  final case class Starting(stage: String)
    extends Serving("Starting", McpApplication.Not_Ready(stage), stage)
  final case class Ready(backend: MCP_Backend)
    extends Serving("Ready", McpApplication.Ready(backend))
  final case class Start_Failed(problem: Throwable)
    extends Serving("Start failed", McpApplication.Failed(problem))

  final case class Quitting(cause: Quit_Cause, serving: Serving)
    extends Server_State("Quitting", cause.text)
  final case class Stopped(exit_code: Int, serving: Serving)
    extends Server_State("Stopped")
}


@Name("isabelle.mcp.ServerState")
@Label("Server State")
@Category(Array("Isabelle MCP"))
@Description("The server changed its state")
@StackTrace(false)
final class ServerStateEvent(
  @(Label @field)("Old State")
  @(Description @field)("Empty for the first state of the process")
  val oldState: String,
  @(Label @field)("New State")
  val newState: String,
  @(Label @field)("Detail")
  @(Description @field)("The stage of Starting or the cause of Quitting")
  val detail: String,
  @(Label @field)("Exit Code")
  @(Description @field)("Only for Stopped, otherwise -1")
  val exitCode: Int,
  @(Label @field)("Time in Old State")
  @(Timespan @field)(Timespan.NANOSECONDS)
  val timeInOldState: Long
) extends Event

object ServerStateEvent {
  def commit(old_state: Option[Server_State], new_state: Server_State, nanos: Long): Unit =
    new ServerStateEvent(
      oldState = old_state.map(_.name).getOrElse(""),
      newState = new_state.name,
      detail = new_state.detail,
      exitCode = new_state match {
        case Server_State.Stopped(exit_code, _) => exit_code
        case _ => -1
      },
      timeInOldState = nanos).commit()
}

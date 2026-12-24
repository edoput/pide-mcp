/*  Title:      mcp/src/mcp_server_state.scala

The states of the server process, and the ways out of each state.

  Starting(stage) -> Starting(next stage) | Ready | Start_Failed
  Starting | Ready | Start_Failed -> Quitting(cause) -> Stopped(exit code)

After a failed start the server still serves, until the client closes its input.
The death of the prover leads from Ready to Quitting, and from Starting to Start_Failed.
MCP_Server.Startup_Readiness holds the current state and makes the changes.
events/server_state_events.scala records the states.
*/

package isabelle.mcp

import isabelle.mcp.application.McpApplication


/** Why the server stops serving. */
enum Quit_Cause(val text: String) {
  case Input_Closed extends Quit_Cause("input closed")
  case Connection_Closed extends Quit_Cause("connection closed")
  case Connection_Failed extends Quit_Cause("connection failed")
  case Start_Failed extends Quit_Cause("start failed")
  case Interrupted extends Quit_Cause("interrupted")
  case Prover_Died(rc: Int) extends Quit_Cause("prover died, return code " + rc)
}


sealed abstract class Server_State {
  /** The state in which the server served, or still serves.  Requests that are in
    * flight when the server quits still need its backend. */
  def serving: Server_State.Serving
}

object Server_State {
  sealed abstract class Serving(val readiness: McpApplication.Readiness)
    extends Server_State {
    def serving: Serving = this
  }

  final case class Starting(stage: String)
    extends Serving(McpApplication.Not_Ready(stage))
  final case class Ready(backend: MCP_Backend)
    extends Serving(McpApplication.Ready(backend))
  final case class Start_Failed(problem: Throwable)
    extends Serving(McpApplication.Failed(problem))

  final case class Quitting(cause: Quit_Cause, serving: Serving)
    extends Server_State
  final case class Stopped(exit_code: Int, serving: Serving)
    extends Server_State
}


/** Follows the states of one server process.  Each state is an object, and its methods
  * are the only ways out of it: they are called once, when the state is left, and give
  * the next one.  The calls come one after the other, after the server has changed its
  * state.  They must not block or throw. */
trait Server_Transitions {
  def starting(stage: String): Server_Transitions.Starting
}

object Server_Transitions {
  sealed trait State

  trait Serving extends State {
    def quitting(cause: Quit_Cause): Quitting
  }
  trait Starting extends Serving {
    def starting(stage: String): Starting
    def ready(): Ready
    def start_failed(): Start_Failed
  }
  trait Ready extends Serving
  trait Start_Failed extends Serving

  trait Quitting extends State {
    def stopped(exit_code: Int): Unit
  }
}

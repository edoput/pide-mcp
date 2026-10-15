/*  Built-in MCP tool: list_theories. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object ListTheories {
  val list_theories_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "list_theories",
      description =
        "List the theories of one Isabelle session, named by the session " +
        "name. Each entry is a session-qualified long theory name.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("session" -> JSON.Object("type" -> "string")),
          "required" -> List("session")),
      annotations = JSON.Object("readOnlyHint" -> true, "idempotentHint" -> true, "openWorldHint" -> false),
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.list_theories_info(MCP_Server.pass_arg(args, "session"), ctx.progress)
      })


}

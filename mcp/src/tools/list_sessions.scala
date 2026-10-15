/*  Built-in MCP tool: list_sessions. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object ListSessions {
  val list_sessions_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "list_sessions",
      description =
        "List the Isabelle sessions known to the server, read from the ROOT " +
        "files of the configured session directories. Each entry gives the " +
        "session name, its chapter, whether a built heap exists and how many " +
        "theories it holds; the session this server runs on is marked as the " +
        "base image.",
      input_schema = JSON.Object("type" -> "object", "properties" -> JSON.Object.empty, "required" -> List()),
      annotations = JSON.Object("readOnlyHint" -> true, "idempotentHint" -> true, "openWorldHint" -> false),
      handler_fn = (backend, args) => Tool.capture { ctx => backend.list_sessions_info(ctx.progress)
      })


}

/*  Built-in MCP tool: find_theories.

    Name matching over the theory catalogue; no source file is opened.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object FindTheories {
  val find_theories_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "find_theories",
      description =
        "Find theories whose NAME contains a substring, like find. Returns " +
        "the matching session-qualified long names across all sessions, " +
        "sorted. Matching is literal, not a regular expression, and an empty " +
        "pattern returns no results.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("pattern" -> JSON.Object("type" -> "string")),
          "required" -> List("pattern")),
      annotations = MCP_Server.read_only_annotations,
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.find_theories(MCP_Server.pass_arg(args, "pattern"), ctx.progress)
      })
}

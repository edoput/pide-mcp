/*  Built-in MCP tool: find_theories -- the find half.

    Name matching over the theory catalogue.  This is what search_sources did
    before the split, under a name that promised source content.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object FindTheories {
  val find_theories_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "find_theories",
      description =
        "Find theories by NAME substring, like find. Scans all theories " +
        "across all sessions and returns session-qualified long names " +
        "containing the pattern. Empty pattern returns no results (use " +
        "list_theories for a full enumeration of one session). To search " +
        "inside theory sources, use search_sources.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("pattern" -> JSON.Object("type" -> "string")),
          "required" -> List("pattern")),
      annotations = MCP_Server.read_only_annotations,
      handler_fn = (backend, _, args) =>
        backend.find_theories(MCP_Server.pass_arg(args, "pattern")))
}

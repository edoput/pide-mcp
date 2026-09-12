/*  Built-in MCP tool: search_sources -- the grep half.

    Formerly this name matched theory NAMES and never read source text; that
    behaviour now lives in find_theories.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object SearchSources {
  val search_sources_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "search_sources",
      description =
        "Search theory source TEXT for a substring, like grep. Scans the " +
        "sources of all known theories and returns theory:line: matches. " +
        "Unicode notation is accepted: a term copied out of an earlier reply " +
        "(for example ∀) matches sources that store it as \\<forall>. " +
        "Empty pattern returns no results. To find theories by NAME rather " +
        "than by content, use find_theories.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("pattern" -> JSON.Object("type" -> "string")),
          "required" -> List("pattern")),
      annotations = MCP_Server.read_only_annotations,
      handler_fn = (backend, _, args) =>
        backend.search_sources(MCP_Server.pass_arg(args, "pattern")))
}

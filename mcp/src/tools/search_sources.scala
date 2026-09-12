/*  Built-in MCP tool: search_sources.

    Substring matching over theory source text.  Unindexed: every known source
    is read until the match cap is exceeded.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object SearchSources {
  val search_sources_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "search_sources",
      description =
        "Search the TEXT of theory sources for a substring, like grep. " +
        "Returns theory:line: matches. Matching is literal, not a regular " +
        "expression. Unicode notation is accepted: a term copied out of an " +
        "earlier reply (for example ∀) matches sources that store it as " +
        "\\<forall>. Output is capped and says so when it truncates. Empty " +
        "pattern returns no results.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("pattern" -> JSON.Object("type" -> "string")),
          "required" -> List("pattern")),
      annotations = MCP_Server.read_only_annotations,
      handler_fn = (backend, _, args) =>
        backend.search_sources(MCP_Server.pass_arg(args, "pattern")))
}

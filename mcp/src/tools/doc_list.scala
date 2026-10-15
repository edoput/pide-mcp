/*  Built-in MCP tool: doc_list. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object DocList {
  val doc_list_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "doc_list",
      description =
        "List the Isabelle documentation catalog: the manuals, release " +
        "notes and examples shipped with the distribution, as " +
        "`isabelle doc` shows them. Each entry gives its name, title and " +
        "catalog section; the glob `pattern` filters entry names.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("pattern" -> JSON.Object("type" -> "string")),
          "required" -> List()),
      annotations = MCP_Server.read_only_annotations,
      handler_fn = (backend, args) => Tool.capture { ctx => backend.doc_list(MCP_Server.pass_arg(args, "pattern"), ctx.progress)
      })

}

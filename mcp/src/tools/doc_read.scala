/*  Built-in MCP tool: doc_read. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object DocRead {
  val doc_read_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "doc_read",
      description =
        "Read Isabelle documentation as plain text. `name` " +
        "is a catalog entry (\"isar-ref\", \"system\", \"NEWS\"). A manual " +
        "without `section` returns its table of contents, and with " +
        "`section` that section's Isar source text. A plain-text entry " +
        "returns file content, windowed by `lines` (\"120-180\"). `section` " +
        "and `lines` are mutually exclusive, and long output is truncated " +
        "with a note.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "name" -> JSON.Object("type" -> "string"),
              "section" -> JSON.Object("type" -> "string"),
              "lines" -> JSON.Object("type" -> "string")),
          "required" -> List("name")),
      annotations = MCP_Server.read_only_annotations,
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.doc_read(
          MCP_Server.pass_arg(args, "name"), MCP_Server.pass_arg(args, "section"), MCP_Server.pass_arg(args, "lines"), ctx.progress)
      })

}

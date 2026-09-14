/*  Built-in MCP tool: write_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object WriteTheory {
  val write_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "write_theory",
      description =
        "Replace a theory's whole text in the prover, or create a theory that " +
        "does not exist yet. Overwriting a theory that has not been read fails; " +
        "use read_theory first. Only what differs from the current text is " +
        "re-checked. For a small change prefer edit_theory.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "name" -> JSON.Object("type" -> "string"),
              "text" -> JSON.Object("type" -> "string"),
              "master_dir" -> JSON.Object("type" -> "string")),
          "required" -> List("name", "text")),
      annotations = MCP_Server.mutating_annotations,
      handler_fn = (backend, ctx, args) =>
        backend.write_theory(ctx, MCP_Server.pass_arg(args, "name"),
          MCP_Server.pass_arg(args, "master_dir"),
          MCP_Server.pass_arg(args, "text")))
}

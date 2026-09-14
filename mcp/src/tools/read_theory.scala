/*  Built-in MCP tool: read_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object ReadTheory {
  val read_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "read_theory",
      description =
        "Read a theory as the prover holds it, with line numbers. This is not " +
        "the file: after an edit_theory the prover's copy is what is being " +
        "checked, and edit_theory matches old_string against exactly this text. " +
        "Read here before editing rather than reading the file, whose line " +
        "endings and symbol spelling need not agree.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "name" -> JSON.Object("type" -> "string"),
              "master_dir" -> JSON.Object("type" -> "string")),
          "required" -> List("name")),
      annotations = MCP_Server.idempotent_mutating_annotations,
      handler_fn = (backend, ctx, args) =>
        backend.read_theory(ctx, MCP_Server.pass_arg(args, "name"),
          MCP_Server.pass_arg(args, "master_dir")))
}

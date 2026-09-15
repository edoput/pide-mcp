/*  Built-in MCP tool: read_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object ReadTheory {
  val read_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "read_theory",
      description =
        "Reads a theory from the prover. Results are returned in cat -n " +
        "format, with line numbers starting at 1, so that a diagnostic " +
        "reported against a line can be found here.\n\n" +
        "Usage:\n" +
        "- This reads the prover's copy, not the file. After an edit_theory " +
        "the prover's copy is what is being checked.\n" +
        "- edit_theory matches old_string against exactly this text, so read " +
        "here before editing rather than reading the file with another tool.",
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

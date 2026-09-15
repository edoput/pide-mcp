/*  Built-in MCP tool: write_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object WriteTheory {
  val write_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "write_theory",
      description =
        "Writes a theory to the prover, replacing its whole text, and creates " +
        "the theory if it does not exist yet.\n\n" +
        "Usage:\n" +
        "- ALWAYS prefer edit_theory for changing an existing theory. Use this " +
        "tool to create a theory, or when replacing substantially all of one.\n" +
        "- Overwriting a theory you have not read will FAIL. Use read_theory " +
        "first, so that replacing it is a decision rather than an accident.\n" +
        "- Only what differs from the current text reaches the prover, so a " +
        "write that changes one line costs one line of re-checking.",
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

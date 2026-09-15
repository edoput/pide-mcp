/*  Built-in MCP tool: write_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object WriteTheory {
  val write_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "write_theory",
      description =
        "Writes a theory to the prover, overwriting if one exists.\n\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name.\n" +
        "- When to use: creating a new theory, or fully replacing one you have " +
        "already read. Overwriting a theory you have not read will fail. For " +
        "partial changes, use edit_theory instead.\n" +
        "- Only what differs from the current text reaches the prover, so a " +
        "write that changes one line costs one line of re-checking.\n" +
        "- A theory that is part of a heap image cannot be written.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "file_path" -> JSON.Object("type" -> "string"),
              "content" -> JSON.Object("type" -> "string")),
          "required" -> List("file_path", "content")),
      annotations = MCP_Server.mutating_annotations,
      handler_fn = (backend, ctx, args) =>
        backend.write_theory(ctx, MCP_Server.pass_arg(args, "file_path"),
          MCP_Server.pass_arg(args, "content")))
}

/*  Built-in MCP tool: write_theory.

    ASSUMPTION: this tool is developed for one agent at a time.  Concurrent
    edits from other agents are not supported.  Concurrent edits from
    external tools (for example git checkout) are supported: they show up as
    a new text revision, and a stale expected_revision is rejected.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object WriteTheory {
  val write_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "write_theory",
      description =
        "Returns a text revision. Pass expected_revision from read_theory or a previous write; " +
        "a mismatch is a conflict, not an implicit overwrite. " +
        "It is required for existing theories; omit it only when creating a new theory. \n\n" +
        "Writes a theory to the prover, overwriting if one exists.\n\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name.\n" +
        "- When to use: creating a new theory, or fully replacing one you have " +
        "already read. Overwriting a theory you have not read will fail. For " +
        "partial changes, use edit_theory instead.\n" +
        "- Only what differs from the current text reaches the prover, so a " +
        "write preserves PIDE reuse where dependencies permit.\n" +
        "- A theory that is part of a heap image cannot be written.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "expected_revision" -> JSON.Object("type" -> "string"),
              "file_path" -> JSON.Object("type" -> "string"),
              "content" -> JSON.Object("type" -> "string")),
          "required" -> List("file_path", "content")),
      annotations = MCP_Server.mutating_annotations,
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.write_theory(ctx, MCP_Server.pass_arg(args, "file_path"),
          MCP_Server.pass_arg(args, "content"), MCP_Server.pass_arg(args, "expected_revision"))
      })
}

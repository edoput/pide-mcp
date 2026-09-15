/*  Built-in MCP tool: edit_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object EditTheory {
  val edit_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "edit_theory",
      description =
        "Performs exact string replacement in a theory the prover is " +
        "checking.\n\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name.\n" +
        "- You must use read_theory on the theory before editing it, or the " +
        "call will fail.\n" +
        "- `old_string` must match the prover's text exactly, including " +
        "indentation, and be unique -- the edit fails otherwise. Strip the " +
        "read_theory line prefix (line number + tab) before matching.\n" +
        "- `replace_all: true` replaces every occurrence instead.\n" +
        "- The change is written through to the file. This returns once the " +
        "change is taken, not once it is checked: the prover begins immediately, " +
        "so a run of edits overlaps with checking. Call verify to collect the " +
        "outcome.\n" +
        "- A theory that is part of a heap image cannot be edited.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "file_path" -> JSON.Object("type" -> "string"),
              "old_string" -> JSON.Object("type" -> "string"),
              "new_string" -> JSON.Object("type" -> "string"),
              "replace_all" -> JSON.Object("type" -> "boolean")),
          "required" -> List("file_path", "old_string", "new_string")),
      annotations = MCP_Server.mutating_annotations,
      handler_fn = (backend, ctx, args) =>
        backend.edit_theory(ctx, MCP_Server.pass_arg(args, "file_path"),
          MCP_Server.pass_arg(args, "old_string"),
          MCP_Server.pass_arg(args, "new_string"),
          MCP_Server.pass_flag(args, "replace_all")))
}

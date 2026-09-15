/*  Built-in MCP tool: read_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object ReadTheory {
  val read_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "read_theory",
      description =
        "Reads a theory from the prover.\n\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name (\"HOL-Library.Multiset\").\n" +
        "- Results are returned using cat -n format, with line numbers starting " +
        "at 1. Use `offset` and `limit` to read part of a long theory; the line " +
        "numbers stay absolute so they still match reported diagnostics.\n" +
        "- This reads the prover's copy, not the file. After an edit_theory the " +
        "prover's copy is what is being checked, and edit_theory matches " +
        "old_string against exactly this text, so read here rather than reading " +
        "the file with another tool.\n" +
        "- A theory that is part of a heap image has no prover copy; its source " +
        "is read from disk instead.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "file_path" -> JSON.Object("type" -> "string"),
              "offset" -> JSON.Object("type" -> "number"),
              "limit" -> JSON.Object("type" -> "number")),
          "required" -> List("file_path")),
      annotations = MCP_Server.idempotent_mutating_annotations,
      handler_fn = (backend, ctx, args) =>
        backend.read_theory(ctx, MCP_Server.pass_arg(args, "file_path"),
          MCP_Server.pass_arg(args, "offset"),
          MCP_Server.pass_arg(args, "limit")))
}

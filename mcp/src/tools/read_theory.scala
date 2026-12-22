/*  Built-in MCP tool: read_theory.

    ASSUMPTION: this tool is developed for one agent at a time.  Concurrent
    edits from other agents are not supported.  Concurrent edits from
    external tools (for example git checkout) are supported: they show up as
    a new text revision, and a stale expected_revision is rejected.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object ReadTheory {
  val read_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "read_theory",
      description =
        "Reconciles a theory from disk and returns its normalized text and revision.\n\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name (\"HOL-Library.Multiset\").\n" +
        "- Results are returned using cat -n format, with line numbers starting " +
        "at 1. Use `offset` and `limit` to read part of a long theory; the line " +
        "numbers stay absolute so they still match reported diagnostics.\n" +
        "- The revision identifies the full normalized text, including when reading " +
        "a line window. Pass it as expected_revision to edit_theory, write_theory " +
        "or verify. External changes are adopted at request boundaries.\n" +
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
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.read_theory(ctx, MCP_Server.pass_arg(args, "file_path"),
          MCP_Server.pass_arg(args, "offset"),
          MCP_Server.pass_arg(args, "limit"))
      })
}

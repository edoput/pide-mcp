/*  Built-in MCP tool: unload_theory.

    ASSUMPTION: this tool is developed for one agent at a time.  Concurrent
    edits from other agents are not supported.  Concurrent edits from
    external tools (for example git checkout) are supported: they show up as
    a new text revision, and a stale expected_revision is rejected.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object UnloadTheory {
  val unload_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "unload_theory",
      description =
        "Remove a theory from the prover, discarding its document and " +
        "snapshot.\n\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name.\n" +
        "- A theory that is part of a heap image cannot be removed.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("file_path" -> JSON.Object("type" -> "string")),
          "required" -> List("file_path")),
      annotations = MCP_Server.mutating_annotations,
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.unload_theory(MCP_Server.pass_arg(args, "file_path"), ctx.progress)
      })
}

/*  Built-in MCP tool: verify. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object Verify {
  val verify_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "verify",
      description =
        "Check a theory in the prover and report diagnostics about its " +
        "proofs.\n\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name (\"HOL-Library.Multiset\").\n" +
        "- Each theory in the closure reports ok, error, or incomplete. " +
        "Incomplete means checking did not finish, so it is not verified.\n" +
        "- Only what changed since the last check is re-checked.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("file_path" -> JSON.Object("type" -> "string")),
          "required" -> List("file_path")),
      annotations = MCP_Server.idempotent_mutating_annotations,
      handler_fn = (backend, ctx, args) =>
        backend.verify(ctx, MCP_Server.pass_arg(args, "file_path")))
}

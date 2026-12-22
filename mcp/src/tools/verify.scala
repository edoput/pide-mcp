/*  Built-in MCP tool: verify.

    ASSUMPTION: this tool is developed for one agent at a time.  Concurrent
    edits from other agents are not supported.  Concurrent edits from
    external tools (for example git checkout) are supported: they show up as
    a new text revision, and a stale expected_revision is rejected.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context}

object Verify {
  val verify_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "verify",
      description =
        "Returns a text revision. Pass expected_revision from read_theory or a previous write; " +
        "a mismatch is a conflict, not an implicit overwrite. " +
        "It is optional when checking the current disk contents. Verification also returns a session-scoped PIDE verification_revision. \n\n" +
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
          "properties" -> JSON.Object("expected_revision" -> JSON.Object("type" -> "string"),
              "file_path" -> JSON.Object("type" -> "string")),
          "required" -> List("file_path")),
      annotations = MCP_Server.idempotent_mutating_annotations,
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.verify(ctx, MCP_Server.pass_arg(args, "file_path"), MCP_Server.pass_arg(args, "expected_revision"))
      })
}

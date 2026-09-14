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
        "proofs. Name it by session-qualified long name " +
        "(\"HOL-Library.Multiset\"), or by plain name with master_dir for a " +
        "file on disk. Each theory reports ok, error, or incomplete; " +
        "incomplete means checking did not finish, so it is not verified. " +
        "Only what changed since the last check is re-checked.",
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
        backend.verify(ctx, MCP_Server.pass_arg(args, "name"),
          MCP_Server.pass_arg(args, "master_dir")))
}

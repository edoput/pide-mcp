/*  Built-in MCP tool: check_theory.

    One tool, not two.  load_theory and check_theory used to be separate public
    names with byte-identical bodies: use_theories loads what is not loaded and
    re-reads what is, so both answered the same question.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object CheckTheory {
  val check_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "check_theory",
      description =
        "Check a theory as it now stands on disk, loading it and its " +
        "transitive dependencies if needed, by session-qualified long name " +
        "(\"HOL-Library.Multiset\") or by path via master_dir. Reports one " +
        "verdict per theory: ok (checked, nothing failed), error (the prover " +
        "rejected something) or incomplete (checking stopped before " +
        "finishing -- NOT verified). Diagnostics carry line positions. " +
        "First check of a deep import chain outside the base image can take " +
        "minutes; see list_theories for what is already available.",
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
        backend.check_theory(ctx, MCP_Server.pass_arg(args, "name"),
          MCP_Server.pass_arg(args, "master_dir")))
}

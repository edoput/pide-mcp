/*  Built-in MCP tool: edit_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object EditTheory {
  val edit_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "edit_theory",
      description =
        "Replace one occurrence of old_string with new_string in a theory the " +
        "prover is checking. old_string must occur exactly once and must match " +
        "what read_theory returned, including whitespace; otherwise nothing is " +
        "applied and the number of matches is reported. Returns as soon as the " +
        "change is taken -- the prover starts checking it immediately, and " +
        "verify collects the result.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" ->
            JSON.Object(
              "name" -> JSON.Object("type" -> "string"),
              "old_string" -> JSON.Object("type" -> "string"),
              "new_string" -> JSON.Object("type" -> "string")),
          "required" -> List("name", "old_string", "new_string")),
      annotations = MCP_Server.mutating_annotations,
      handler_fn = (backend, ctx, args) =>
        backend.edit_theory(ctx, MCP_Server.pass_arg(args, "name"),
          MCP_Server.pass_arg(args, "old_string"),
          MCP_Server.pass_arg(args, "new_string")))
}

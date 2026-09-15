/*  Built-in MCP tool: edit_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object EditTheory {
  val edit_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "edit_theory",
      description =
        "Performs exact string replacements in a theory the prover is " +
        "checking.\n\n" +
        "Usage:\n" +
        "- You must use read_theory at least once before editing a theory. " +
        "This tool will error if you attempt an edit without reading it " +
        "first. old_string is matched against the theory as the prover holds " +
        "it, which the file on disk need not match character for character.\n" +
        "- The edit will FAIL if old_string is not unique in the theory. " +
        "Provide a larger string with more surrounding context to make it " +
        "unique. The number of matches found is reported.\n" +
        "- The edit is applied to the prover's copy and written through to the " +
        "file.\n" +
        "- This tool returns once the change is taken, not once it is checked. " +
        "The prover begins checking immediately, so a run of edits overlaps " +
        "with checking; call verify to collect the outcome.",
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

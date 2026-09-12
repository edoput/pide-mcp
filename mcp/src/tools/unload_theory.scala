/*  Built-in MCP tool: unload_theory. */

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool_Context}

object UnloadTheory {
  val unload_theory_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "unload_theory",
      description =
        "Remove a loaded theory from the prover, discarding its document " +
        "and snapshot. Theories baked into the base image cannot be " +
        "removed.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("name" -> JSON.Object("type" -> "string")),
          "required" -> List("name")),
      annotations = MCP_Server.mutating_annotations,
      handler_fn = (backend, _, args) => backend.unload_theory(MCP_Server.pass_arg(args, "name")))


}

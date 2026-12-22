/*  Built-in MCP tool: verify.

    ASSUMPTION: this tool is developed for one agent at a time.  Concurrent
    edits from other agents are not supported.  Concurrent edits from
    external tools (for example git checkout) are supported: they show up as
    a new text revision, and a stale expected_revision is rejected.
*/

package isabelle.mcp.tools

import isabelle.JSON
import isabelle.mcp.{MCP_Backend, MCP_Server, MCP_Session, Tool, Tool_Context, Verify_Report}

object Verify {
  val verify_tool: MCP_Server.Builtin_Tool =
    MCP_Server.Builtin_Tool(
      name = "verify",
      description =
        "Check a theory in the prover and report what is wrong or unfinished " +
        "in it.\n\n" +
        "- It checks the text the prover holds and never loads a file. Call " +
        "read_theory first, and again when the theory or one of its imports " +
        "changed on disk.\n" +
        "- `expected_revision` is the revision that read_theory, edit_theory or " +
        "write_theory returned last. It is required, except for a theory that is " +
        "part of a heap image, where it must be left out.\n" +
        "- `file_path` must be an absolute path to a .thy file, or a " +
        "session-qualified theory name (\"HOL-Library.Multiset\").\n" +
        "- Each theory in the closure reports ok, error, or incomplete. " +
        "Incomplete means checking did not finish, so it is not verified. The " +
        "prover continues, so calling again can finish it.\n" +
        "- Below the verdict, each command gives at most one entry with all its " +
        "text: `line N (command, problem): text`. Always listed: error, canceled, " +
        "unfinished (still running), placeholder (a skipped proof, such as " +
        "sorry) and hint (an automatic tool found something about the goal, for " +
        "example a counterexample). The last two do not change the verdict. A " +
        "hint can be missing until a later call.\n" +
        "- `show` lists more: \"warnings\" (theory and proof commands with a " +
        "warning), \"diagnostics\" (the output of commands such as value, term " +
        "and thm), \"output\" (the output of theory and proof commands without a " +
        "problem). The default is none of them.\n" +
        "- Only what changed since the last check is re-checked.",
      input_schema =
        JSON.Object(
          "type" -> "object",
          "properties" -> JSON.Object("expected_revision" -> JSON.Object("type" -> "string"),
              "file_path" -> JSON.Object("type" -> "string"),
              "show" -> JSON.Object("type" -> "array",
                "items" -> JSON.Object("type" -> "string", "enum" -> Verify_Report.show_words))),
          "required" -> List("file_path")),
      annotations = MCP_Server.idempotent_mutating_annotations,
      handler_fn = (backend, args) => Tool.capture { ctx =>
        backend.verify(ctx, MCP_Server.pass_arg(args, "file_path"),
          MCP_Server.pass_arg(args, "expected_revision"),
          Verify_Report.parse_show(MCP_Server.pass_list(args, "show")))
      })
}

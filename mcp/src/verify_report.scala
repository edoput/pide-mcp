/*  Title:      mcp/src/verify_report.scala

The reply text of the verify tool.  Everything here is a pure function of the
await result: nothing waits, touches the document or talks to the prover, so
the report can be read and changed apart from the verification that feeds it.
*/

package isabelle.mcp

import isabelle._
import isabelle.document._


object Verify_Report {
  private def render_messages(messages: List[(XML.Elem, Position.T)]): List[String] =
    messages.map({ case (tree, pos) =>
      val line = Position.Line.get(pos)
      val kind = if (Protocol.is_error(tree)) "error" else "warning"
      "line " + line + " (" + kind + "): " + XML.content(List(tree))
    })

  /* A theory counts as verified only when nothing failed AND it consolidated.
     Nothing failed is also true of a theory that never ran, so that half alone
     would report an unchecked theory as verified.
     "incomplete" is kept distinct from "error": the first means we stopped
     waiting, the second means the prover rejected something. */
  private def node_verdict(status: Document_Status.Node_Status): String =
    if (!status.consolidated) "incomplete"
    else if (status.ok) "ok"
    else "error"

  private def node_verified(status: Document_Status.Node_Status): Boolean =
    status.ok && status.consolidated

  def verified(awaited: MCP_Document_Models.Await_Result): Boolean =
    awaited.nodes.forall({ case (_, status) => node_verified(status) })

  /** The full reply: the revision line of the text that was checked, the
    * verification identity, then one verdict with its messages per node. */
  def text(
    awaited: MCP_Document_Models.Await_Result,
    revision_line: String,
    verification_session: String
  ): String = {
    val lines =
      for ((node_name, status) <- awaited.nodes) yield {
        val snapshot = awaited.snapshot(node_name)
        val msgs = render_messages(snapshot.messages)
        val header = node_name.theory + ": " + node_verdict(status)
        if (msgs.isEmpty) header else header + "\n" + msgs.map("  " + _).mkString("\n")
      }
    revision_line +
      "verification_revision: " + verification_session + ":" + awaited.version.id + "\n" +
      lines.mkString("\n")
  }
}

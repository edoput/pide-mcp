/*  Title:      mcp_test/src/mcp_verify_report_tests.scala

The report of single commands, from constructed prover messages.  What the prover
really sends is the business of the bridge suites.
*/

package isabelle.mcp

import isabelle._
import isabelle.mcp.Verify_Report.{Group, Show, State}


class MCP_Verify_Report_Tests extends MCP_Suite {
  private def status(names: String*): XML.Elem =
    XML.Elem(Markup(Markup.STATUS, Nil), names.toList.map(XML.elem(_)))

  private def message(serial: Long, kind: String, text: String): XML.Elem =
    XML.Elem(Markup(kind, Markup.Serial(serial)), List(XML.Text(text)))

  private val ended = status(Markup.RUNNING, Markup.FINISHED)
  private val failed = status(Markup.RUNNING, Markup.FAILED, Markup.FINISHED)

  /** The outcome of one command on line 1 and what it wrote. */
  private def report(name: String, kind: String, output: List[XML.Elem],
      show: Set[Show] = Set.empty): (Option[Verify_Report.Entry], String) = {
    val span =
      Command_Span.Span(Command_Span.Command_Span(Some(kind), name, Position.none),
        List(Token(Token.Kind.COMMAND, name)))
    val command =
      Command(Document_ID.make(), Document.Node.Name("T"), Command.Blobs_Info.empty, span)
    val state =
      output.foldLeft(Command.State(command))((st, msg) =>
        st.accumulate(Logger.none, Date.now(), _ == command.id, (_, _) => None, msg, XML.Cache.none))
    val buffer = new java.lang.StringBuilder
    val entry =
      Verify_Report.command(buffer, command, Token.Pos.file("T.thy"), List(state), show)
    (entry, buffer.toString)
  }

  spec_test("information on a goal is a hint and is always shown",
      covers = List("verify#T26")) {
    val found = message(1, Markup.INFORMATION, "found\nx = 1")
    assertEquals(report("lemma", Keyword.THY_GOAL_STMT, List(ended, found))._2,
      "  line 1 (lemma, hint): found\n    x = 1")
    assertEquals(
      report("lemma", Keyword.THY_GOAL_STMT,
        List(ended, found, message(2, Markup.WARNING, "careful")))._2,
      "  line 1 (lemma, hint, warning): found\n    x = 1\n    careful")
    assertEquals(
      report("lemma", Keyword.THY_GOAL_STMT,
        List(failed, found, message(2, Markup.ERROR, "wrong")))._2,
      "  line 1 (lemma, hint, error): found\n    x = 1\n    wrong")
  }

  spec_test("information on another command is output", covers = List("verify#T26")) {
    val outline = message(1, Markup.INFORMATION, "Proof outline")
    assertEquals(report("proof", Keyword.PRF_BLOCK, List(ended, outline))._2, "")
    assertEquals(
      report("proof", Keyword.PRF_BLOCK, List(ended, outline), Set(Show.output))._2,
      "  line 1 (proof): Proof outline")
  }

  spec_test("a canceled command without an error is canceled", covers = List("verify#T21")) {
    val canceled =
      status(Markup.RUNNING, Markup.FAILED, Markup.FINISHED, Markup.CANCELED)
    assertEquals(report("by", Keyword.QED, List(canceled))._2, "  line 1 (by, canceled)")
    assertEquals(
      report("by", Keyword.QED, List(canceled, message(1, Markup.ERROR, "wrong")))._2,
      "  line 1 (by, error): wrong")
  }

  spec_test("a command outside the groups counts as theory", covers = List("verify#T28")) {
    val warned = List(ended, message(1, Markup.WARNING, "careful"))
    val finished = List(ended, message(1, Markup.WRITELN, "done"))
    for (kind <- List(Keyword.DOCUMENT_HEADING, Keyword.DOCUMENT_BODY, "unknown")) {
      assertEquals(report("section", kind, warned)._2, "")
      assertEquals(report("section", kind, warned, Set(Show.warnings))._2,
        "  line 1 (section, warning): careful")
      assertEquals(report("section", kind, finished, Set(Show.warnings, Show.diagnostics))._2, "")
      assertEquals(report("section", kind, finished, Set(Show.output))._2,
        "  line 1 (section): done")
    }
  }

  spec_test("a command that is not shown is still accounted for",
      covers = List("verify#T27")) {
    val (entry, text) =
      report("definition", Keyword.THY_DEFN, List(ended, message(1, Markup.WARNING, "careful")))
    assertEquals(text, "")
    assertEquals(entry,
      Some(Verify_Report.Entry(1, "definition", Group.theory, State.warned,
        List("warning"), shown = false)))
    assertEquals(report("definition", Keyword.THY_DEFN, Nil)._1, None)
  }
}

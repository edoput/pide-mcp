/*  Title:      mcp_test/src/mcp_document_model_tests.scala

The document model's text handling, without a prover.

These are the three properties the editing loop rests on, each testable as a
pure function: text brought in reaches one form, a change becomes a minimal
edit, and a target either has one location or is refused.
*/

package isabelle.mcp

import isabelle._
import scala.language.unsafeNulls
import isabelle.document._


class MCP_Document_Model_Tests extends MCP_Suite {

  spec_test("text revisions normalize symbols and line endings but distinguish changes",
      covers = List("edit_theory#T14")) {
    assertEquals(MCP_Document_Model.revision("∀x\r\n"),
      MCP_Document_Model.revision("\\<forall>x\n"))
    assert(MCP_Document_Model.revision("A") != MCP_Document_Model.revision("B"))
  }

  /* one form */

  private val glyphs = "theory T imports Main begin\nlemma ∀x. P x\nend\n"

  spec_test("bringing text in is idempotent, so re-reading what we wrote yields what we hold",
      covers = List("edit_theory#T1")) {
    val once = MCP_Document_Model.normalize(glyphs)
    assertEquals(MCP_Document_Model.normalize(once), once,
      "normalize is not idempotent, so every self-write would look external")
    assert(once.contains("\\<forall>"), "glyph was not brought into symbol form: " + once)
    assert(!once.contains("∀"), "glyph survived normalization: " + once)
  }

  /* A CR-free fixture cannot fail the property above: Line.normalize rewrites
     "\r\n" in one non-overlapping pass, so it is exactly a run of carriage
     returns that survives it and makes a second pass differ. */
  spec_test("a run of carriage returns is brought in fully, not one pass' worth",
      covers = List("edit_theory#T1")) {
    for (text <- List("a\r\r\nb", "a\r\r\r\nb", "a\rb", "\r\n\r\n", "a\r\nb")) {
      val once = MCP_Document_Model.normalize(text)
      assertEquals(MCP_Document_Model.normalize(once), once,
        "normalize is not idempotent on " + quote(text) +
          ", so every self-write of it would look external")
      assert(!once.contains('\r'),
        "a carriage return survived normalization of " + quote(text) + ": " + quote(once))
    }
  }

  spec_test("CRLF text reaches the same held form as the LF text it matches",
      covers = List("edit_theory#T1")) {
    assertEquals(
      MCP_Document_Model.normalize(glyphs.replace("\n", "\r\n")),
      MCP_Document_Model.normalize(glyphs))
  }

  /* An offset is a position in the held text, so it is only meaningful once the
     text is in one form.  This is the arithmetic edit_at performs. */
  spec_test("an edit offset computed against symbol-form text lands at the intended position",
      covers = List("edit_theory#T1")) {
    val text = MCP_Document_Model.normalize(glyphs)
    val target = MCP_Document_Model.normalize("P x")
    val List(offset) = MCP_Session.match_offsets(text, target): @unchecked
    val edited = text.substring(0, offset) + "Q x" + text.substring(offset + target.length)
    assertEquals(edited, MCP_Document_Model.normalize(
      "theory T imports Main begin\nlemma ∀x. Q x\nend\n"))
    /* The glyph is three UTF-16 units shorter than its symbol name, so an offset
       taken against the glyph form would land inside "\\<forall>". */
    assert(offset != glyphs.indexOf("P x"),
      "the two forms happened to agree, so this fixture no longer tests anything")
  }

  /* a minimal edit */

  spec_test("an unchanged text produces no edit at all",
      covers = List("edit_theory#T10")) {
    assertEquals(MCP_Document_Model.diff_edits(glyphs, glyphs), Nil)
  }

  /* Text.Edit.replace over whole texts is a delete of everything followed by an
     insert of everything, which is what makes a whole-file replace re-create
     every command.  Trimming the common prefix and suffix is what keeps the edit
     to the region that changed (plans/edit_theory INV2). */
  spec_test("a change at the end of a theory produces an edit at the end of it",
      covers = List("edit_theory#T1")) {
    val old_text = (1 to 200).map(i => "lemma l" + i + ": True by simp").mkString("\n")
    val new_text = old_text.replace("lemma l200: True by simp", "lemma l200: True by blast")
    val edits = MCP_Document_Model.diff_edits(old_text, new_text)
    assert(edits.nonEmpty, "a changed text produced no edit")
    val start = edits.map(_.start).min
    assert(start > old_text.length - 40,
      "the edit starts at " + start + " of " + old_text.length +
        ", so it covers far more than the line that changed")
    assert(edits.map(_.text.length).sum < 40,
      "the edit carries " + edits.map(_.text.length).sum + " characters for a one-word change")
  }

  /* one location, or none */

  spec_test("an old_string that matches no text yields no offset to apply it at",
      covers = List("edit_theory#T2")) {
    assertEquals(MCP_Session.match_offsets(glyphs, "no such text"), Nil)
  }

  spec_test("an old_string matching more than once yields every offset, so the count can be reported",
      covers = List("edit_theory#T3")) {
    val text = "a x b x c x"
    assertEquals(MCP_Session.match_offsets(text, "x"), List(2, 6, 10))
    assertEquals(MCP_Session.match_offsets(text, "x").length, 3)
  }

  /* Overlaps count separately: "aa" occurs twice in "aaa", and applying either
     one silently would be a guess. */
  spec_test("overlapping occurrences are counted separately",
      covers = List("edit_theory#T3")) {
    assertEquals(MCP_Session.match_offsets("aaa", "aa"), List(0, 1))
  }

  spec_test("an empty old_string has no offsets rather than every offset",
      covers = List("edit_theory#T2")) {
    assertEquals(MCP_Session.match_offsets(glyphs, ""), Nil)
  }

  /* reading back */

  test("read_theory's line numbers start at one and are right-aligned") {
    assertEquals(MCP_Session.window_lines("a\nb\nc"), "1\ta\n2\tb\n3\tc")
    val ten = MCP_Session.window_lines((1 to 10).map(_ => "x").mkString("\n"))
    assert(ten.startsWith(" 1\tx"), "line numbers are not right-aligned: " + ten.take(10))
    assert(ten.endsWith("10\tx"), ten.takeRight(10))
  }

  /* split_lines yields one element per newline plus a remainder, so a theory
     file -- which ends in one -- gains a line that is not in it. */
  test("a trailing newline does not add a line that is not there") {
    assertEquals(MCP_Session.window_lines("a\nb\n"), "1\ta\n2\tb")
    assertEquals(MCP_Session.window_lines(""), "")
  }

  /* The numbers exist to match diagnostics, so a window keeps them absolute
     rather than restarting at 1. */
  test("a window keeps absolute line numbers") {
    val text = (1 to 20).map(i => "line" + i).mkString("\n")
    assertEquals(MCP_Session.window_lines(text, "3", "2"), " 3\tline3\n 4\tline4")
    assertEquals(MCP_Session.window_lines(text, "19", ""), "19\tline19\n20\tline20")
    assertEquals(MCP_Session.window_lines(text, "", "1"), " 1\tline1")
    intercept[Throwable] { MCP_Session.window_lines(text, "not a number", "") }
  }
}

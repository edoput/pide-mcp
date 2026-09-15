/*  Title:      mcp/src/mcp_document_model.scala

One theory as the server holds it: its text, the edits not yet pushed, and the
perspective it was last pushed with.

The point of a Document.Model is that a change reaches the prover as a text edit
against the current document, so PIDE can keep the command identities that did not
change and re-check only the ones that did.  A whole-file replace cannot do that:
it deletes every command and inserts one unparsed blob, which matches no freshly
parsed span, so every command is re-created and the prover re-executes the theory
from the top (plans/edit_theory INV2).
*/

package isabelle.mcp

import isabelle._


object MCP_Document_Model {
  /** The prover's form for a theory's text: symbols spelled out, line endings LF.
    *
    * Every route text takes into a model goes through this, so that the text a
    * model holds is the text a file read back yields.  Without that the watcher
    * cannot do its job: it tells our writes from external ones by comparing the
    * file against the held text (plans/edit_theory INV4), so a held text in a
    * form `read_file` never produces makes every one of our own writes look
    * external, and each self-write pushes an edit that provokes the next event.
    *
    * It also keeps one offset space.  An edit carries a character offset into the
    * document, and the document is in this form, so text located in any other
    * form would be located at the wrong place.
    *
    * The round trip only holds if this is idempotent, and Line.normalize is not:
    * it rewrites "\r\n" in one non-overlapping pass, so a run of carriage returns
    * keeps one of them ("a\r\r\nb" becomes "a\r\nb", and only a second pass gives
    * "a\nb").  A text that still holds a carriage return after normalizing is one
    * `read_file` can never produce, so every self-write would read back different
    * and push an edit, forever.  Every carriage return is therefore turned into a
    * line break here rather than only the ones followed by one -- which is also
    * the faithful reading, since a lone carriage return is itself a line ending.
    */
  def normalize(text: String): String =
    Symbol.encode(
      if (text.contains('\r')) text.replace("\r\n", "\n").replace('\r', '\n') else text)

  /** Minimal edits turning `old_text` into `new_text`.
    *
    * Trim the common prefix and suffix so the replacement covers only the region
    * that actually differs.  Text.Edit.replace on whole texts is not a diff -- it
    * is a delete of everything followed by an insert of everything -- so the
    * trimming is what makes the result incremental.
    */
  def diff_edits(old_text: String, new_text: String): List[Text.Edit] =
    if (old_text == new_text) Nil
    else {
      val prefix =
        old_text.iterator.zip(new_text.iterator).takeWhile({ case (a, b) => a == b }).length
      val old_rest = old_text.substring(prefix)
      val new_rest = new_text.substring(prefix)
      val suffix =
        old_rest.reverseIterator.zip(new_rest.reverseIterator)
          .takeWhile({ case (a, b) => a == b }).length
      Text.Edit.replace(prefix, old_rest.dropRight(suffix), new_rest.dropRight(suffix))
    }

  /** A model for a node the document does not hold yet.
    *
    * It starts empty and takes its text as a pending insert, rather than being
    * constructed with the text already in place.  The document's node starts
    * empty too, and a text edit is applied against what the node holds: an edit
    * that is not an insert at offset 0 has nothing to apply to and PIDE rejects
    * it ("bad text edit", thy_syntax.scala:144).  Handing the text over as the
    * first edit is what puts the two in step, and it is what VSCode's model does
    * for the same reason. */
  def init(
    pide_session: MCP_Pide_Session,
    node_name: Document.Node.Name,
    text: String
  ): MCP_Document_Model = {
    val empty = MCP_Document_Model(pide_session, node_name, "")
    empty.set_text(text) getOrElse empty
  }
}

sealed case class MCP_Document_Model(
  pide_session: MCP_Pide_Session,
  node_name: Document.Node.Name,
  text: String,
  pending_edits: List[Text.Edit] = Nil,
  last_perspective: Document.Node.Perspective_Text.T = Document.Node.Perspective_Text.empty
) extends Document.Model {
  def session: Document.Session = pide_session

  /* The server has no viewport, so the perspective is constant: required, full
     range, no overlays.  It is not a simplification -- a perspective change is
     itself an edit and makes the prover evaluate whatever has newly become
     visible, so a moving perspective causes work on an unmodified theory
     (plans/edit_theory INV3). */
  def node_required: Boolean = true

  def node_perspective: Document.Node.Perspective_Text.T =
    Document.Node.Perspective(node_required, Text.Perspective.full, Document.Node.Overlays.empty)

  def is_stable: Boolean = pending_edits.isEmpty

  def get_text(range: Text.Range): Option[String] = range.try_substring(text)

  /* Theories carry no blob; auxiliary files do, and they are not modelled here. */
  def get_blob: Option[Document.Blobs.Item] = None

  def untyped_data: AnyRef = File_Format.registry.parse_data(node_name, text)

  /* check_thy never throws: a malformed header comes back as a header carrying
     its errors, which is what lets an agent edit a theory into and out of a
     broken state without the call failing. */
  def node_header: Document.Node.Header =
    pide_session.resources.special_header(node_name) getOrElse
      pide_session.resources.check_thy(node_name, Scan.char_reader(text))


  /* edits */

  /** Replace `old_string` at `offset` with `new_string`.  The caller has already
    * located the match, so this is exact rather than a diff. */
  def edit_at(offset: Text.Offset, old_string: String, new_string: String): MCP_Document_Model = {
    val insert = MCP_Document_Model.normalize(new_string)
    copy(
      text = text.substring(0, offset) + insert + text.substring(offset + old_string.length),
      pending_edits =
        pending_edits ::: Text.Edit.remove(offset, old_string) :: Text.Edit.inserts(offset, insert))
  }

  /** Adopt `new_text` wholesale, pushing only what differs.  Used by write_theory
    * and by the watcher when a file changed underneath us. */
  def set_text(new_text: String): Option[MCP_Document_Model] = {
    val text1 = MCP_Document_Model.normalize(new_text)
    MCP_Document_Model.diff_edits(text, text1) match {
      case Nil => None
      case edits => Some(copy(text = text1, pending_edits = pending_edits ::: edits))
    }
  }

  /** Edits to hand to the session, plus the model that has forgotten them.
    * `None` when there is nothing to push -- which is the case a self-write must
    * reach, so that our own file writes produce no document version at all. */
  def flush_edits: Option[(List[Document.Edit_Text], MCP_Document_Model)] = {
    val perspective = node_perspective
    if (pending_edits.isEmpty && last_perspective == perspective) None
    else {
      val edits = node_edits(node_header, pending_edits, perspective)
      Some((edits, copy(pending_edits = Nil, last_perspective = perspective)))
    }
  }

  /** Edits that remove this node's content and give up its perspective.  Computed
    * from our own text, which by construction is what the document holds. */
  def removal_edits: List[Document.Edit_Text] =
    node_edits(node_header, Text.Edit.removes(0, text), Document.Node.Perspective_Text.empty)
}

/*  Title:      mcp/src/mcp_document_model.scala

A document model for one theory, through which it is read and written so that
checking it can be incremental.  It holds the theory's text, the edits not yet
pushed to the prover, and the perspective it was last pushed with.

A theory is a sequence of commands, and the document is edited by adding and
removing them.  A change is expressed as a text edit against the current
document; PIDE re-parses the affected span, keeps the identity of every command
whose source did not move, and gives new identities only to the rest.  The prover
re-executes a command when its identity is new and reuses its previous evaluation
otherwise, so the cost of a change is the size of the change rather than the size
of the theory.

Hence what this file may not do.  A whole-file replace deletes every command and
inserts one unparsed blob, which matches no freshly parsed span, so every command
is re-created and the theory is checked again from the top (plans/edit_theory
INV2).  Edits are therefore kept to the region that differs, and text arrives as
an edit even the first time.
*/

package isabelle.mcp

import isabelle._


object MCP_Document_Model {
  /* INVARIANT: the commands this model implies and the commands the prover holds
     for the node are the same.  A command is in one exactly when it is in the
     other.

     Nothing checks this; it holds because every change to the text is also
     published as the edit that makes it, and because the two start equal -- both
     empty, with the initial text delivered as an edit like any other (see
     `init`).  Every operation below is written to preserve it, and the ways to
     break it are all the same shape: changing `text` without recording the
     matching edit, or handing the prover an edit that does not describe the
     change made here. */

  /** An in-memory representation of a theory's text.
    *
    * Symbols are spelled out and line endings are LF.
    *
    * INVARIANT: a model's text is always in this form.  Every route text takes
    * into a model passes through here, so reading back a file we wrote yields the
    * text we hold.
    *
    * Two things depend on it.  The watcher decides whether a change was ours by
    * comparing the bytes on disk against the bytes in memory, which is only a
    * decision if both are in the same form (plans/edit_theory INV4).  And an edit
    * carries a character offset into this text, so text located in any other form
    * would be located at the wrong place.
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
    * This is where the commands-agree invariant is established.  The prover's
    * node starts with no commands, so the model must start with none either: it
    * is built empty and its text delivered as a pending insert, rather than
    * constructed with the text already in place and the prover left to catch up.
    *
    * The invariant is not merely tidy here, it is enforced.  A text edit applies
    * against what the node already holds, so an edit that is not an insert at
    * offset 0 has nothing to apply to and PIDE rejects it outright ("bad text
    * edit", thy_syntax.scala:144).  VSCode's model starts empty for the same
    * reason. */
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

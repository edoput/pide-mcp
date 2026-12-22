/*  Title:      mcp_test/src/mcp_edit_theory_tests.scala

The editing loop against a live prover.

Reconciliation, revision conflicts, and command reuse against a live prover.
*/

package isabelle.mcp

import isabelle._
import scala.language.unsafeNulls
import isabelle.document._
import isabelle.mcp.application.McpApplication


class MCP_Edit_Theory_Tests extends MCP_Session_Suite(
  "MCP-HOL", "MCP", McpBridgeProfile.base) {

  private def theory_text(name: String, body: String): String =
    "theory " + name + "\n  imports Main\nbegin\n\n" + body + "\n\nend\n"

  /* The second argument is the theory's absolute path -- the address every tool
     now takes. */
  private def with_fixture(name: String, body: String)(test: (Path, String) => Unit): Unit =
    Isabelle_System.with_tmp_dir("edit-theory") { dir =>
      val thy = dir + Path.basic(name + ".thy")
      File.write(thy, theory_text(name, body))
      test(dir, File.standard_path(thy))
    }

  private def ctx: Tool_Context = Tool_Context.detached

  private def held_revision(thy: String): String =
    session.models.transaction(_.get(node_of(thy)).map(_.revision).getOrElse(""))

  // Existing editing scenarios use the currently held revision. Conflict tests
  // below retain the revision returned by a real read and send it explicitly.
  private def edit(thy: String, old_text: String, new_text: String,
      replace_all: Boolean = false): MCP_Session.Result =
    session.edit_theory(ctx, thy, old_text, new_text, replace_all, held_revision(thy))

  private def write(thy: String, text: String): MCP_Session.Result =
    session.write_theory(ctx, thy, text, held_revision(thy))

  /* After an edit or a write, without reading again. */
  private def verify(thy: String): MCP_Session.Result =
    session.verify(ctx, thy, held_revision(thy))

  private def node_of(file_path: String): Document.Node.Name = {
    val path = Path.explode(file_path)
    session.session.resources.find_theory(path.absolute_file) getOrElse
      session.session.resources.import_name(
        Sessions.DRAFT, File.standard_path(path.dir), path.drop_ext.file_name)
  }

  /** The document version the prover is currently working against.  It moves if
    * and only if edits were pushed, which is what makes it the right witness for
    * "nothing was pushed". */
  private def version_id: Document_ID.Version =
    session.session.get_state().stable_tip_version.map(_.id).getOrElse(Document_ID.none)

  /** The evaluation identity of each command, in order.  A command PIDE kept and
    * the prover did not re-run keeps its exec id across an edit; one that was
    * re-created or re-executed gets a new one. */
  private def command_execs(node: Document.Node.Name): List[(String, Document_ID.Exec)] = {
    val snapshot = session.models.snapshot(node)
    val assignment = snapshot.state.the_assignment(snapshot.version).check_finished
    for {
      command <- snapshot.node.commands.iterator.filterNot(_.is_ignored).toList
      exec <- assignment.get(command.id).headOption.toList
    } yield (command.span.name + " " + command.source.trim.take(30), exec)
  }


  /* reading */

  spec_test("read_theory returns the text the prover holds, not the file's",
      covers = List("edit_theory#T5")) {
    with_fixture("EditRead", "lemma edit_read: \"True\" by simp") { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      val before = expect_ok(session.read_theory(ctx, thy))
      assert(before.contains("lemma edit_read"), before)
      assert(before.linesIterator.exists(_.startsWith("1\t")) || before.linesIterator.exists(_.startsWith(" 1\t")),
        "read_theory did not number its lines: " + before.take(20))

      expect_ok(edit(thy, "by simp", "by blast"))
      val after = expect_ok(session.read_theory(ctx, thy))
      assert(after.contains("by blast"), "the document did not take the edit: " + after)
      assert(!after.contains("by simp"), after)
    }
  }

  /* Symbols are the reason reading first is required rather than advised: the
     prover's text spells them out, so a paste from the file would not match. */
  spec_test("read_theory returns symbols in the form edit_theory matches against",
      covers = List("edit_theory#T5")) {
    with_fixture("EditSymbol", "lemma edit_symbol: \"∀x. x = x\" by simp") { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      val text = expect_ok(session.read_theory(ctx, thy))
      assert(text.contains("\\<forall>"), "symbol was not in written form: " + text)
      expect_ok(edit(thy, "\\<forall>x. x = x", "True"),
        "an old_string taken from read_theory did not match")
    }
  }

  /* editing */

  spec_test("an edit lands and the theory re-checks clean",
      covers = List("edit_theory#T6")) {
    with_fixture("EditGood", "lemma edit_good: \"True\" by simp") { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      expect_ok(session.read_theory(ctx, thy))
      expect_ok(edit(thy, "\"True\" by simp", "\"1 = 1\" by simp"))
      val text = expect_ok(verify(thy),
        "the edited theory did not check")
      assert(text.contains("EditGood: ok"), text)
      /* write-through: the file carries the edit too */
      assert(File.read(dir + Path.basic("EditGood.thy")).contains("1 = 1"),
        "the edit was not written through to the file")
    }
  }

  spec_test("an edit that introduces an error reports it with a position",
      covers = List("edit_theory#T7")) {
    with_fixture("EditBad", "lemma edit_bad: \"True\" by simp") { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      expect_ok(session.read_theory(ctx, thy))
      expect_ok(edit(thy, "\"True\" by simp", "\"False\" by simp"))
      val err = expect_error(verify(thy))
      assert(err.contains("line"), "the error carries no line position: " + err)
      /* and the session recovers */
      expect_ok(edit(thy, "\"False\" by simp", "\"True\" by simp"))
      assert(expect_ok(verify(thy)).contains("EditBad: ok"))
    }
  }

  spec_test("an old_string that matches nothing refuses without applying anything",
      covers = List("edit_theory#T2")) {
    with_fixture("EditMiss", "lemma edit_miss: \"True\" by simp") { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      val before = expect_ok(session.read_theory(ctx, thy))
      expect_error(edit(thy, "no such text", "x"),
        containing = "not found")
      assertEquals(expect_ok(session.read_theory(ctx, thy)), before,
        "a refused edit changed the document")
    }
  }

  spec_test("an old_string matching more than once refuses and reports the count",
      covers = List("edit_theory#T3")) {
    with_fixture("EditDup",
      "lemma edit_dup1: \"True\" by simp\n\nlemma edit_dup2: \"True\" by simp") {
      (dir, thy) =>
        expect_ok(read_and_verify(session, thy))
        val before = expect_ok(session.read_theory(ctx, thy))
        val err = expect_error(edit(thy, "\"True\" by simp", "\"1=1\" by simp"))
        assert(err.contains("2 times"), "the refusal does not report the count: " + err)
        assertEquals(expect_ok(session.read_theory(ctx, thy)), before,
          "a refused edit changed the document")
    }
  }

  spec_test("editing a theory that was never read is refused",
      covers = List("edit_theory#T5")) {
    with_fixture("EditUnread", "lemma edit_unread: \"True\" by simp") { (dir, thy) =>
      expect_error(edit(thy, "True", "1 = 1"),
        containing = "read it first")
    }
  }

  /* the image guard */

  spec_test("a theory belonging to a heap image is refused before any edit is pushed",
      covers = List("edit_theory#T4")) {
    val before = version_id
    expect_error(session.edit_theory(ctx, "HOL.Main", "theory", "theorem"),
      containing = "heap image")
    /* read is allowed on an image theory -- its source is on disk beside the
       heap -- but every way of changing it is refused. */
    assert(expect_ok(session.read_theory(ctx, "HOL.Main", "", ""))
      .contains("theory Main"), "an image theory's source did not come back")
    expect_error(session.write_theory(ctx, "HOL.Main", "theory Main end"),
      containing = "heap image")
    assertEquals(version_id, before,
      "a refused edit on an image theory still moved the document")
  }

  /* addressing */

  /* The defect this interface replaced: a theory read without a directory
     recorded the empty string, and every later call for it resolved under the
     session's private temp directory instead.  An address that carries the
     directory cannot lose it, so read-then-edit holds with nothing passed but
     the address itself. */
  spec_test("read then edit, passing nothing but the address",
      covers = List("edit_theory#T5")) {
    with_fixture("AddrRoundTrip", "lemma addr_round: \"True\" by simp") { (dir, thy) =>
      expect_ok(session.read_theory(ctx, thy))
      expect_ok(edit(thy, "by simp", "by blast"),
        "the address did not survive from read_theory to edit_theory")
      assert(expect_ok(session.read_theory(ctx, thy)).contains("by blast"))
    }
  }

  spec_test("a relative path is refused rather than resolved against a hidden directory",
      covers = List("edit_theory#T5")) {
    val err = expect_error(session.read_theory(ctx, "Relative/Thing.thy"))
    assert(err.contains("absolute"), "the refusal does not say what is wrong: " + err)
  }

  spec_test("an empty address is refused rather than resolving to nothing",
      covers = List("edit_theory#T5")) {
    expect_error(session.verify(ctx, "", ""))
    expect_error(session.read_theory(ctx, ""))
  }

  /* A name and the path of the file it names are two spellings of one theory. */
  spec_test("a session-qualified name and its path reach the same theory",
      covers = List("edit_theory#T5")) {
    val by_name = expect_ok(session.read_theory(ctx, "HOL.Main"))
    val path =
      File.standard_path(
        session.session.resources.find_theory_node("HOL.Main")
          .getOrElse(fail("HOL.Main has no source node")).path)
    assertEquals(expect_ok(session.read_theory(ctx, path)), by_name,
      "the same theory read two ways gave two answers")
  }

  /* writing */

  spec_test("write_theory creates a new theory and that theory checks",
      covers = List("edit_theory#T11")) {
    Isabelle_System.with_tmp_dir("write-theory") { dir =>
      val thy = File.standard_path(dir + Path.basic("WriteNew.thy"))
      expect_ok(write(thy,
        theory_text("WriteNew", "lemma write_new: \"True\" by simp")))
      assert((dir + Path.basic("WriteNew.thy")).is_file, "write_theory created no file")
      assert(expect_ok(verify(thy)).contains("WriteNew: ok"))
      /* a whole-text replace of a theory already held */
      expect_ok(write(thy,
        theory_text("WriteNew", "lemma write_new: \"1 = 1\" by simp")))
      assert(expect_ok(session.read_theory(ctx, thy)).contains("1 = 1"))
    }
  }

  spec_test("a new theory with a wrong header is accepted, and verify reports it",
      covers = List("edit_theory#T11")) {
    Isabelle_System.with_tmp_dir("write-bad-header") { dir =>
      val thy = File.standard_path(dir + Path.basic("WriteMismatch.thy"))
      expect_ok(write(thy,
        theory_text("WriteOther", "lemma write_mismatch: \"True\" by simp")))
      expect_error(verify(thy), containing = "WriteOther")
      expect_ok(write(thy,
        theory_text("WriteMismatch", "lemma write_mismatch: \"True\" by simp")))
      assert(expect_ok(verify(thy)).contains("WriteMismatch: ok"))
    }
  }

  /* options in the header can leave proofs or the whole body unchecked */

  private def with_header_options(text: String, options: String): String =
    text.replace("\nbegin", "\n  options [" + options + "]\nbegin")

  spec_test("a theory that sets options in its header is refused, also as an import",
      covers = List("verify#T29")) {
    Isabelle_System.with_tmp_dir("header-options") { dir =>
      def path(name: String): String = File.standard_path(dir + Path.basic(name + ".thy"))
      val base = path("OptionsBase")
      val top = path("OptionsTop")
      val good = theory_text("OptionsBase", "lemma options_base: \"True\" by simp")
      val wrong = theory_text("OptionsBase", "lemma options_base: \"False\" by simp")
      for (options <- List("skip_proofs = true", "condition = false", "condition_proofs = false")) {
        expect_ok(write(base, with_header_options(wrong, options)))
        expect_error(verify(base), containing = options.takeWhile(_ != ' '))
      }
      expect_ok(write(top,
        theory_text("OptionsTop", "").replace("imports Main", "imports Main OptionsBase")))
      expect_error(verify(top), containing = "OptionsBase")
      expect_error(verify(top), containing = "does not support options in a theory header")
      /* the prover evaluated nothing of it, and it recovers without the options */
      assertEquals(command_execs(node_of(base)), Nil)
      expect_ok(write(base, good))
      assert(expect_ok(verify(top)).contains("OptionsTop: ok"))
    }
  }

  /* implicit loading: the agent never reads an import it only names */

  spec_test("an edit and a write load the imports they add",
      covers = List("edit_theory#T16")) {
    Isabelle_System.with_tmp_dir("implicit-load") { dir =>
      for (name <- List("ImplicitA", "ImplicitB"))
        File.write(dir + Path.basic(name + ".thy"),
          theory_text(name, "lemma " + name + ": \"True\" by simp"))
      val top = dir + Path.basic("ImplicitTop.thy")
      File.write(top, theory_text("ImplicitTop", ""))
      val thy = File.standard_path(top)
      def modelled(name: String): Boolean =
        session.models.transaction(
          _.is_modelled(node_of(File.standard_path(dir + Path.basic(name + ".thy")))))

      expect_ok(session.read_theory(ctx, thy))
      assert(!modelled("ImplicitA") && !modelled("ImplicitB"))
      expect_ok(edit(thy, "imports Main", "imports Main ImplicitA"))
      assert(modelled("ImplicitA"), "the edit did not load the import it added")
      val b = revision(expect_ok(write(thy,
        theory_text("ImplicitTop", "").replace("imports Main", "imports ImplicitA ImplicitB"))))
      assert(modelled("ImplicitB"), "the write did not load the import it added")
      assert(expect_ok(session.verify(ctx, thy, b)).contains("ImplicitTop: ok"))
    }
  }

  spec_test("a new theory may name an import that does not exist yet",
      covers = List("edit_theory#T17")) {
    Isabelle_System.with_tmp_dir("missing-import") { dir =>
      val top = File.standard_path(dir + Path.basic("MissingTop.thy"))
      val base = File.standard_path(dir + Path.basic("MissingBase.thy"))
      val text = theory_text("MissingTop", "lemma missing_top: \"True\" by simp")
        .replace("imports Main", "imports Main MissingBase")
      val a = revision(expect_ok(write(top, text)))
      assertEquals(revision(expect_ok(session.read_theory(ctx, top))), a)
      expect_error(session.verify(ctx, top, a), containing = "MissingBase")
      expect_ok(write(base, theory_text("MissingBase", "")))
      assert(expect_ok(session.verify(ctx, top, a)).contains("MissingTop: ok"))
    }
  }

  spec_test("a change refused because of the disk leaves the text in memory unchanged",
      covers = List("edit_theory#T18")) {
    with_fixture("DiskConflict", "lemma r: \"True\" by simp") { (_, thy) =>
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      val external = theory_text("DiskConflict", "lemma r: \"True\" by blast")
      File.write(Path.explode(thy), external)
      expect_error(session.edit_theory(ctx, thy, "simp", "auto", false, a),
        containing = "changed on disk")
      expect_error(session.write_theory(ctx, thy, external + "\n", a),
        containing = "changed on disk")
      assertEquals(held_revision(thy), a)
      assertEquals(File.read(Path.explode(thy)), external)
    }
  }

  spec_test("overwriting a theory that was never read is refused",
      covers = List("edit_theory#T11")) {
    with_fixture("WriteUnread", "lemma write_unread: \"True\" by simp") { (dir, thy) =>
      expect_error(write(thy,
        theory_text("WriteUnread", "lemma write_unread: \"False\" by simp")),
        containing = "has not been read")
      assert(File.read(dir + Path.basic("WriteUnread.thy")).contains("True"),
        "a refused write changed the file")
    }
  }

  /* our writes versus external ones */

  spec_test("the server's own write produces no document edit",
      covers = List("edit_theory#T10")) {
    with_fixture("EditSelf", "lemma edit_self: \"True\" by simp") { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      expect_ok(session.read_theory(ctx, thy))
      expect_ok(edit(thy, "by simp", "by auto"))
      expect_ok(verify(thy))
      val settled = version_id
      expect_ok(verify(thy))
      assertEquals(version_id, settled,
        "re-verifying an unchanged theory pushed an edit")
    }
  }

  spec_test("an external write to a modelled theory is picked up and re-checked",
      covers = List("edit_theory#T9")) {
    with_fixture("EditExternal", "lemma edit_external: \"True\" by simp") { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      expect_ok(session.read_theory(ctx, thy))
      val settled = version_id

      /* what an ML refactoring tool can do: write the file, nothing else */
      File.write(dir + Path.basic("EditExternal.thy"),
        theory_text("EditExternal", "lemma edit_external: \"1 = 1\" by simp"))

      assertEquals(version_id, settled, "an external write moved PIDE before reconciliation")
      assert(expect_ok(session.read_theory(ctx, thy)).contains("1 = 1"),
        "the document did not take the external write")
      assert(expect_ok(verify(thy))
        .contains("EditExternal: ok"))
    }
  }

  spec_test("stale edits and writes preserve external content",
      covers = List("edit_theory#T14")) {
    with_fixture("RevisionConflict", "lemma r: \"True\" by simp") { (dir, thy) =>
      val original = revision(expect_ok(session.read_theory(ctx, thy)))
      val external = theory_text("RevisionConflict", "lemma r: \"True\" by blast")
      File.write(Path.explode(thy), external)
      expect_error(session.edit_theory(ctx, thy, "True", "False", false, original),
        containing = "Revision conflict")
      assertEquals(File.read(Path.explode(thy)), external)
      expect_error(session.write_theory(ctx, thy, external + "\n", original),
        containing = "Revision conflict")
      assertEquals(File.read(Path.explode(thy)), external)
      expect_error(session.verify(ctx, thy, original), containing = "Revision conflict")
      val current = revision(expect_ok(session.read_theory(ctx, thy)))
      assert(current != original)
      val checked = expect_ok(session.verify(ctx, thy, current))
      assertEquals(revision(checked), current)
      assertEquals(checked.linesIterator.drop(1).toList, List("Draft.RevisionConflict: ok"))
    }
  }

  spec_test("a successful edit returns the revision read and verified afterward",
      covers = List("edit_theory#T14")) {
    with_fixture("RevisionRoundtrip", "lemma r: \"True\" by simp") { (_, thy) =>
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      expect_error(session.edit_theory(ctx, thy, "simp", "blast"),
        containing = "expected_revision is required")
      expect_error(session.write_theory(ctx, thy, theory_text("RevisionRoundtrip", "")),
        containing = "expected_revision is required")
      val b = revision(expect_ok(session.edit_theory(ctx, thy, "simp", "blast", false, a)))
      assert(a != b)
      assertEquals(revision(expect_ok(session.read_theory(ctx, thy))), b)
      assertEquals(revision(expect_ok(session.verify(ctx, thy, b))), b)
      expect_error(session.edit_theory(ctx, thy, "blast", "simp", false, a),
        containing = "Revision conflict")
    }
  }

  spec_test("a file changed inside a transaction is refused before write-through",
      covers = List("edit_theory#T14")) {
    with_fixture("LateConflict", "lemma r: \"True\" by simp") { (_, thy) =>
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      val external = theory_text("LateConflict", "lemma r: \"True\" by blast")
      session.models.transaction { txn =>
        val node = node_of(thy)
        txn.require_revision(node, a)
        File.write(Path.explode(thy), external)
        val ex = intercept[Throwable] { txn.set_text(node, external + "\n") }
        assert(Exn.message(ex).contains("Revision conflict"))
        assertEquals(txn.get(node).get.revision, a)
        assertEquals(File.read(Path.explode(thy)), external)
      }
    }
  }

  spec_test("concurrent writes with one expected revision admit only one writer",
      covers = List("edit_theory#T14")) {
    with_fixture("ConcurrentRevision", "lemma r: \"True\" by simp") { (_, thy) =>
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      val gate = Future.promise[Unit]
      val calls = List("blast", "auto").map(method => Future.fork {
        gate.join
        session.edit_theory(ctx, thy, "simp", method, false, a)
      })
      gate.fulfill(())
      val results = calls.map(_.join)
      assertEquals(results.count(_.isInstanceOf[MCP_Session.Ok]), 1)
      assertEquals(results.count(_.isInstanceOf[MCP_Session.Error]), 1)
      val failure = results.collect { case MCP_Session.Error(text) => text }.head
      assert(failure.contains("Revision conflict"), failure)
    }
  }

  spec_test("a changed import is checked again when the target text is the same",
      covers = List("edit_theory#T15")) {
    Isabelle_System.with_tmp_dir("revision-imports") { dir =>
      val base = dir + Path.basic("RevisionBase.thy")
      val top = dir + Path.basic("RevisionTop.thy")
      File.write(base, theory_text("RevisionBase", "lemma base: \"True\" by simp"))
      File.write(top, "theory RevisionTop imports RevisionBase begin\nend\n")
      val thy = File.standard_path(top)
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      expect_ok(session.verify(ctx, thy, a))
      File.write(base, theory_text("RevisionBase", "lemma base: \"False\" by blast"))
      expect_error(session.verify(ctx, thy, a), containing = "RevisionBase")
      assertEquals(revision(expect_ok(session.read_theory(ctx, thy))), a)
      val after =
        expect_error(session.verify(ctx, thy, a), containing = "RevisionBase: error")
      assertEquals(revision(after), a)
    }
  }

  spec_test("replace_all batches nonoverlapping edits and refuses overlapping matches",
      covers = List("edit_theory#T14")) {
    with_fixture("BatchRevision", "lemma a: \"True\" by simp\nlemma b: \"True\" by simp\n(* aaa *)") { (_, thy) =>
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      assertEquals(revision(expect_ok(session.read_theory(ctx, thy, "2", "1"))), a)
      expect_error(session.edit_theory(ctx, thy, "aa", "z", true, a),
        containing = "overlapping")
      assertEquals(held_revision(thy), a)
      val changed = expect_ok(session.edit_theory(ctx, thy, "simp", "blast", true, a))
      assert(changed.contains("2 places"), changed)
      val text = File.read(Path.explode(thy))
      assertEquals(MCP_Session.match_offsets(text, "blast").size, 2)
      assert(!text.contains("simp"))
      assertEquals(revision(expect_ok(verify(thy))), revision(changed))
    }
  }

  spec_test("a disk edit during verification belongs to the next request",
      covers = List("edit_theory#T15")) {
    with_fixture("CapturedRevision",
        "ML \\<open>Time.sleep (Time.fromSeconds 3)\\<close>") { (_, thy) =>
      val original = File.read(Path.explode(thy))
      val expected = revision(expect_ok(session.read_theory(ctx, thy)))
      val checking = Future.fork(session.verify(ctx, thy, expected))
      try {
        eventually("verification never started its captured document", Time.seconds(20)) {
          val state = session.session.get_state()
          state.stable_tip_version.exists(v =>
            Document_Status.Node_Status.make(Date.now(), state, v, node_of(thy)).running > 0)
        }
        val external = theory_text("CapturedRevision", "lemma changed: \"False\" by simp")
        File.write(Path.explode(thy), external)
        val result = expect_ok(checking.join)
        assertEquals(revision(result), expected)
        assertEquals(File.read(Path.explode(thy)), external)
        expect_error(session.verify(ctx, thy, expected), containing = "Revision conflict")
      }
      finally { checking.join }
    }
  }

  spec_test("a root edit during verification does not replace the captured root verdict",
      covers = List("edit_theory#T15")) {
    val path = session.current_root_selector().fold(f => fail(f.message), _.node)
    val source = Path.explode(path)
    val original = File.read(source)
    val slow = original.replace("\nend\n",
      "\nML \\<open>Time.sleep (Time.fromSeconds 3)\\<close>\nend\n")
    File.write(source, slow)
    val expected = MCP_Document_Model.revision(slow)
    assertEquals(revision(expect_ok(session.read_theory(ctx, path))), expected)
    val checking = Future.fork(session.verify(ctx, path, expected))
    try {
      eventually("root verification never started", Time.seconds(20)) {
        val state = session.session.get_state()
        state.stable_tip_version.exists(v =>
          Document_Status.Node_Status.make(Date.now(), state, v, node_of(path)).running > 0)
      }
      File.write(source, original.replace("\nend\n",
        "\nML \\<open>error \"later root edit\"\\<close>\nend\n"))
      assertEquals(revision(expect_ok(checking.join)), expected)
      expect_error(session.verify(ctx, path, expected), containing = "Revision conflict")
    }
    finally {
      checking.join
      File.write(source, original)
      expect_ok(read_and_verify(session, path))
    }
  }

  spec_test("verification of a slow root has no detached second wait",
      covers = List("verify#T10", "edit_theory#T15")) {
    val path = session.current_root_selector().fold(f => fail(f.message), _.node)
    val source = Path.explode(path)
    val original = File.read(source)
    File.write(source, original.replace("\nend\n",
      "\nML \\<open>Time.sleep (Time.fromSeconds 5)\\<close>\nend\n"))
    try {
      val slow = revision(expect_ok(session.read_theory(ctx, path)))
      val started = Time.now()
      val result = session.verify(new Tool_Context("test",
        McpApplication.Cancellation.Never, Time.seconds(0.5)), path, slow)
      val elapsed = Time.now() - started
      expect_error(result, containing = "incomplete")
      assert(elapsed < Time.seconds(2), "root verification exceeded its budget: " + elapsed)
    }
    finally {
      File.write(source, original)
      expect_ok(read_and_verify(session, path))
    }
  }

  /* the preconditions of verify (semantics/README.md, P0 to P5) */

  spec_test("verify refuses a missing or an old revision",
      covers = List("verify#T17")) {
    with_fixture("VerifyRevision", "lemma r: \"True\" by simp") { (_, thy) =>
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      expect_error(session.verify(ctx, thy, ""), containing = "expected_revision is required")
      val b = revision(expect_ok(session.edit_theory(ctx, thy, "simp", "blast", false, a)))
      expect_error(session.verify(ctx, thy, a), containing = "current " + b)
      expect_ok(session.verify(ctx, thy, b))
    }
  }

  spec_test("verify refuses a file changed on disk, and one read repairs the theory and its import",
      covers = List("verify#T18")) {
    Isabelle_System.with_tmp_dir("verify-disk") { dir =>
      val base = dir + Path.basic("DiskBase.thy")
      val top = dir + Path.basic("DiskTop.thy")
      def write_base(proof: String): Unit =
        File.write(base, theory_text("DiskBase", "lemma base: \"True\" by " + proof))
      def write_top(proof: String): Unit =
        File.write(top, theory_text("DiskTop", "lemma top: \"True\" by " + proof)
          .replace("imports Main", "imports DiskBase"))
      write_base("simp")
      write_top("simp")
      val thy = File.standard_path(top)
      val base_thy = File.standard_path(base)
      expect_ok(read_and_verify(session, thy))
      val a = held_revision(thy)
      val base_a = held_revision(base_thy)
      val settled = version_id

      write_base("blast")
      expect_error(session.verify(ctx, thy, a), containing = "DiskBase\" changed on disk")
      write_top("blast")
      expect_error(session.verify(ctx, thy, a), containing = "changed on disk")
      base.file.delete()
      expect_error(session.verify(ctx, thy, a), containing = "changed on disk")
      assertEquals(held_revision(thy), a)
      assertEquals(held_revision(base_thy), base_a)
      assertEquals(version_id, settled, "a refused verify sent an edit to the prover")

      write_base("blast")
      val b = revision(expect_ok(session.read_theory(ctx, thy)))
      assert(b != a && held_revision(base_thy) != base_a, "one read did not repair both theories")
      expect_ok(session.verify(ctx, thy, b))
    }
  }

  spec_test("verify refuses an import that is missing or not in memory",
      covers = List("verify#T19")) {
    Isabelle_System.with_tmp_dir("verify-import") { dir =>
      val base = dir + Path.basic("LateBase.thy")
      val top = File.standard_path(dir + Path.basic("LateTop.thy"))
      val a = revision(expect_ok(write(top,
        theory_text("LateTop", "").replace("imports Main", "imports Main LateBase"))))
      expect_error(session.verify(ctx, top, a), containing = "LateBase")
      // Another program creates the import: it is on disk, but not in memory.
      File.write(base, theory_text("LateBase", ""))
      val err = expect_error(session.verify(ctx, top, a), containing = "Not in memory")
      assert(err.contains("LateBase"), err)
      assert(!session.models.transaction(_.is_modelled(node_of(File.standard_path(base)))),
        "verify loaded an import")
      assertEquals(revision(expect_ok(session.read_theory(ctx, top))), a)
      expect_ok(session.verify(ctx, top, a))
    }
  }

  /* incrementality -- the acceptance evidence */

  /* Wall clock would prove nothing: it is noisy, and a full re-check of a small
     theory is fast.  Exec ids are exact.  A command the prover re-executed has a
     new one; a command whose evaluation was reused has the one it had. */
  spec_test("editing late in a theory does not re-execute the commands before it",
      covers = List("edit_theory#T8")) {
    val body =
      (1 to 12).map(i => "lemma incr_" + i + ": \"(" + i + "::nat) = " + i + "\" by simp")
        .mkString("\n\n")
    with_fixture("EditIncremental", body) { (dir, thy) =>
      expect_ok(read_and_verify(session, thy))
      expect_ok(session.read_theory(ctx, thy))
      val before = command_execs(node_of(thy))
      assert(before.length > 12, "fixture produced too few commands: " + before.length)

      /* the last lemma in the file */
      expect_ok(edit(thy,
        "lemma incr_12: \"(12::nat) = 12\" by simp",
        "lemma incr_12: \"(12::nat) = 12\" by auto"))
      expect_ok(verify(thy))
      val after = command_execs(node_of(thy))

      val reused = before.toSet intersect after.toSet
      val rerun = before.filterNot(reused)
      assert(rerun.nonEmpty, "nothing was re-executed, so the edit did not reach the prover")
      assert(rerun.length <= 3,
        "an edit to the last lemma re-executed " + rerun.length + " of " + before.length +
          " commands, so command-level reuse is not happening: " +
          rerun.map(_._1).mkString(", "))
      /* the early lemmas specifically */
      val early = before.filter(_._1.contains("incr_1:")) :::
        before.filter(_._1.contains("incr_2:"))
      assert(early.nonEmpty && early.forall(reused),
        "the first lemmas were re-executed by an edit at the end of the theory")
    }
  }

  /* stopping the wait */

  /* A theory being written top-down has no final end, so Toplevel.end_theory
     fails and it can never consolidate.  Waiting for consolidation would spend
     the whole deadline on every intermediate edit -- the common case in an
     editing loop (plans/verify INV6). */
  spec_test("a theory with no end reports incomplete promptly rather than consuming the deadline",
      covers = List("verify#T14")) {
    Isabelle_System.with_tmp_dir("no-end") { dir =>
      val thy = File.standard_path(dir + Path.basic("NoEnd.thy"))
      File.write(dir + Path.basic("NoEnd.thy"),
        "theory NoEnd\n  imports Main\nbegin\n\nlemma no_end: \"True\" by simp\n")
      val a = revision(expect_ok(session.read_theory(ctx, thy)))
      val deadline = Time.seconds(120.0)
      val start = Time.now()
      val result = session.verify(new Tool_Context("test",
        McpApplication.Cancellation.Never, deadline), thy, a)
      val elapsed = Time.now() - start
      val text = result match {
        case MCP_Session.Ok(t) => t
        case MCP_Session.Error(t) => t
      }
      assert(text.contains("NoEnd: incomplete"),
        "a theory with no end should be incomplete, not verified: " + text)
      assert(elapsed.seconds < deadline.seconds * 0.5,
        "the wait took " + elapsed.message + " of a " + deadline.message +
          " deadline, so it waited for a consolidation that cannot arrive")
    }
  }
}

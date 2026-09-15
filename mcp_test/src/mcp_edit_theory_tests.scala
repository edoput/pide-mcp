/*  Title:      mcp_test/src/mcp_edit_theory_tests.scala

The editing loop against a live prover.

Two of these tests assert on things that regress silently.  "The server's own
write produces no edit" is true of a watcher that registers nothing at all, so
it is asserted against a document version that must not move.  "A small change
costs a small re-check" is true of any implementation if wall clock is the
measure, so it is asserted against the identities the prover executes under:
a command whose evaluation was reused keeps its exec id, and one that was run
again does not.
*/

package isabelle.mcp

import isabelle._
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

  /** The watcher's own debounce, so a test waiting for it cannot silently pass by
    * waiting less than the delay it was configured with. */
  private def watcher_delay: Time =
    session.session.session_options.seconds("editor_load_delay")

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
      exec <- assignment.command_execs.getOrElse(command.id, Nil).headOption.toList
    } yield (command.span.name + " " + command.source.trim.take(30), exec)
  }


  /* reading */

  spec_test("read_theory returns the text the prover holds, not the file's",
      covers = List("edit_theory#T5")) {
    with_fixture("EditRead", "lemma edit_read: \"True\" by simp") { (dir, thy) =>
      expect_ok(session.verify(ctx, thy))
      val before = expect_ok(session.read_theory(ctx, thy))
      assert(before.contains("lemma edit_read"), before)
      assert(before.startsWith("1\t") || before.startsWith(" 1\t"),
        "read_theory did not number its lines: " + before.take(20))

      expect_ok(session.edit_theory(ctx, thy, "by simp", "by blast"))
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
      expect_ok(session.verify(ctx, thy))
      val text = expect_ok(session.read_theory(ctx, thy))
      assert(text.contains("\\<forall>"), "symbol was not in written form: " + text)
      expect_ok(session.edit_theory(ctx, thy, "\\<forall>x. x = x", "True"),
        "an old_string taken from read_theory did not match")
    }
  }

  /* editing */

  spec_test("an edit lands and the theory re-checks clean",
      covers = List("edit_theory#T6")) {
    with_fixture("EditGood", "lemma edit_good: \"True\" by simp") { (dir, thy) =>
      expect_ok(session.verify(ctx, thy))
      expect_ok(session.read_theory(ctx, thy))
      expect_ok(session.edit_theory(ctx, thy, "\"True\" by simp", "\"1 = 1\" by simp"))
      val text = expect_ok(session.verify(ctx, thy),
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
      expect_ok(session.verify(ctx, thy))
      expect_ok(session.read_theory(ctx, thy))
      expect_ok(session.edit_theory(ctx, thy, "\"True\" by simp", "\"False\" by simp"))
      val err = expect_error(session.verify(ctx, thy))
      assert(err.contains("line"), "the error carries no line position: " + err)
      /* and the session recovers */
      expect_ok(session.edit_theory(ctx, thy, "\"False\" by simp", "\"True\" by simp"))
      assert(expect_ok(session.verify(ctx, thy)).contains("EditBad: ok"))
    }
  }

  spec_test("an old_string that matches nothing refuses without applying anything",
      covers = List("edit_theory#T2")) {
    with_fixture("EditMiss", "lemma edit_miss: \"True\" by simp") { (dir, thy) =>
      expect_ok(session.verify(ctx, thy))
      val before = expect_ok(session.read_theory(ctx, thy))
      expect_error(session.edit_theory(ctx, thy, "no such text", "x"),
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
        expect_ok(session.verify(ctx, thy))
        val before = expect_ok(session.read_theory(ctx, thy))
        val err = expect_error(session.edit_theory(ctx, thy, "\"True\" by simp", "\"1=1\" by simp"))
        assert(err.contains("2 times"), "the refusal does not report the count: " + err)
        assertEquals(expect_ok(session.read_theory(ctx, thy)), before,
          "a refused edit changed the document")
    }
  }

  spec_test("editing a theory that was never read is refused",
      covers = List("edit_theory#T5")) {
    with_fixture("EditUnread", "lemma edit_unread: \"True\" by simp") { (dir, thy) =>
      expect_error(session.edit_theory(ctx, thy, "True", "1 = 1"),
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
    expect_error(session.unload_theory("HOL.Main"), containing = "heap image")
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
      expect_ok(session.edit_theory(ctx, thy, "by simp", "by blast"),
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
    expect_error(session.verify(ctx, ""))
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
      expect_ok(session.write_theory(ctx, thy,
        theory_text("WriteNew", "lemma write_new: \"True\" by simp")))
      assert((dir + Path.basic("WriteNew.thy")).is_file, "write_theory created no file")
      assert(expect_ok(session.verify(ctx, thy)).contains("WriteNew: ok"))
      /* a whole-text replace of a theory already held */
      expect_ok(session.write_theory(ctx, thy,
        theory_text("WriteNew", "lemma write_new: \"1 = 1\" by simp")))
      assert(expect_ok(session.read_theory(ctx, thy)).contains("1 = 1"))
    }
  }

  /* The header is only read when the node is registered, which happens after
     the file is written, so this refusal arrives with an artefact already on
     disk unless it is undone. */
  spec_test("a rejected new theory leaves no file behind",
      covers = List("edit_theory#T11")) {
    Isabelle_System.with_tmp_dir("write-bad-header") { dir =>
      val thy = File.standard_path(dir + Path.basic("WriteMismatch.thy"))
      val err = expect_error(session.write_theory(ctx, thy,
        theory_text("WriteOther", "lemma write_mismatch: \"True\" by simp")))
      assert(err.contains("WriteOther"), "the refusal does not name the bad header: " + err)
      assert(!(dir + Path.basic("WriteMismatch.thy")).is_file,
        "a refused write left its file on disk")
    }
  }

  spec_test("overwriting a theory that was never read is refused",
      covers = List("edit_theory#T11")) {
    with_fixture("WriteUnread", "lemma write_unread: \"True\" by simp") { (dir, thy) =>
      expect_error(session.write_theory(ctx, thy,
        theory_text("WriteUnread", "lemma write_unread: \"False\" by simp")),
        containing = "has not been read")
      assert(File.read(dir + Path.basic("WriteUnread.thy")).contains("True"),
        "a refused write changed the file")
    }
  }

  /* our writes versus external ones */

  /* This is the half that regresses silently: a watcher that registers nothing
     passes it perfectly, so it is paired with the external-write test below and
     neither is evidence on its own. */
  spec_test("the server's own write produces no document edit",
      covers = List("edit_theory#T10")) {
    with_fixture("EditSelf", "lemma edit_self: \"True\" by simp") { (dir, thy) =>
      expect_ok(session.verify(ctx, thy))
      expect_ok(session.read_theory(ctx, thy))
      expect_ok(session.edit_theory(ctx, thy, "by simp", "by auto"))
      expect_ok(session.verify(ctx, thy))
      val settled = version_id
      /* Past the watcher's delay, the event for our own write has been handled. */
      Thread.sleep(2000)
      assertEquals(version_id, settled,
        "the server's own file write came back as an external change")
      /* and an explicit re-verify finds nothing to push either */
      expect_ok(session.verify(ctx, thy))
      assertEquals(version_id, settled,
        "re-verifying an unchanged theory pushed an edit")
    }
  }

  spec_test("an external write to a modelled theory is picked up and re-checked",
      covers = List("edit_theory#T9")) {
    with_fixture("EditExternal", "lemma edit_external: \"True\" by simp") { (dir, thy) =>
      expect_ok(session.verify(ctx, thy))
      expect_ok(session.read_theory(ctx, thy))
      val settled = version_id

      /* what an ML refactoring tool can do: write the file, nothing else */
      File.write(dir + Path.basic("EditExternal.thy"),
        theory_text("EditExternal", "lemma edit_external: \"1 = 1\" by simp"))

      eventually("the watcher did not bring the external write into the document",
          Time.seconds(30.0)) {
        version_id != settled
      }
      assert(expect_ok(session.read_theory(ctx, thy)).contains("1 = 1"),
        "the document did not take the external write")
      assert(expect_ok(session.verify(ctx, thy))
        .contains("EditExternal: ok"))
    }
  }

  /* what the watcher gives up to stay off the timer thread */

  /* The watcher syncs under the same lock every request takes, so that a tool's
     edit cannot land between its read and the change it decides.  It takes that
     lock with tryLock and skips when the document is busy -- blocking would stall
     the timer this Delay shares with the rest of the JVM.  Skipping is only safe
     because refresh re-reads the closure at the start of the next request, so
     this pins both halves: nothing while held, picked up straight after. */
  spec_test("a watcher event during a transaction is skipped, then picked up by the next request",
      covers = List("edit_theory#T9")) {
    with_fixture("SkipPath", "lemma skip_path: \"True\" by simp") { (dir, thy) =>
      expect_ok(session.verify(ctx, thy))
      expect_ok(session.read_theory(ctx, thy))
      val settled = version_id

      val holding = Future.promise[Unit]
      val release = Future.promise[Unit]
      val holder = Future.fork {
        session.models.transaction { _ => holding.fulfill(()); release.join }
      }
      try {
        holding.join
        File.write(dir + Path.basic("SkipPath.thy"),
          theory_text("SkipPath", "lemma skip_path: \"1 = 1\" by simp"))
        /* Past the watcher's delay, so the event has been handled -- by being
           skipped, since the document is held. */
        Thread.sleep(watcher_delay.scale(4).ms max 2000L)
        assertEquals(version_id, settled,
          "the watcher changed the document while a transaction held it")
      }
      finally { release.fulfill(()); holder.join }

      assert(expect_ok(session.read_theory(ctx, thy)).contains("1 = 1"),
        "the skipped change was never picked up by the next request")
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
      expect_ok(session.verify(ctx, thy))
      expect_ok(session.read_theory(ctx, thy))
      val before = command_execs(node_of(thy))
      assert(before.length > 12, "fixture produced too few commands: " + before.length)

      /* the last lemma in the file */
      expect_ok(session.edit_theory(ctx, thy,
        "lemma incr_12: \"(12::nat) = 12\" by simp",
        "lemma incr_12: \"(12::nat) = 12\" by auto"))
      expect_ok(session.verify(ctx, thy))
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
      val deadline = Time.seconds(120.0)
      val start = Time.now()
      val result = session.verify(new Tool_Context(
        McpApplication.Cancellation.Never, deadline), thy)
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

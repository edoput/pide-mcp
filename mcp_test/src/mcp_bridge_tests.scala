/*  Title:      mcp_test/src/mcp_bridge_tests.scala

Bridge suites against real headless PIDE sessions (isabelle mcp_test
-L bridge): typed operations over Pure and HOL registration foundations -- the layer
Fake_Backend cannot cover.
*/

package isabelle.mcp

import isabelle._
import scala.language.unsafeNulls
import isabelle.document._
import isabelle.mcp.connection._
import isabelle.mcp.control.ManualDeadlineScheduler
import isabelle.mcp.Verify_Report.Show
import isabelle.mcp.application.McpApplication
import isabelle.mcp.protocol.JsonRpc
import isabelle.mcp.pide.{PideBridgeV1, PideTransport}
import isabelle.mcp.transport.ScriptedDataPlane
import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.{Duration, DurationInt}


class MCP_Boot_Failure_Tests extends MCP_Suite {
  override def munitTimeout: Duration = 10.minutes

  test("a cancelled cold catalogue does not poison subsequent discovery") {
    val startupProgress = new Progress
    val backend = MCP_Session.boot(MCP_Test_Config.options, "MCP-Tools",
      MCP_Test_Config.session_dirs, "MCP_Tools", McpBridgeProfile.base, startupProgress)
    try {
      val cancellation = new Test_Cancellation
      val interrupted =
        try Exn.capture {
          backend.direct_cancellable(cancellation) {
            cancellation.cancel()
            backend.list_sessions_info()
          }
        }
        catch { case exn: Throwable if Exn.is_interrupt(exn) =>
          Exn.Exn[MCP_Session.Result](exn)
        }
      assert(Exn.is_interrupt_exn(interrupted))
      assert(!Thread.currentThread().isInterrupted)
      assert(!startupProgress.stopped)
      assert(backend.direct_cancellable(McpApplication.Cancellation.Never) {
        backend.list_sessions_info()
      }.ok)
      assert(backend.direct_cancellable(McpApplication.Cancellation.Never) {
        backend.find_theories("Pure")
      }.ok)
    }
    finally backend.stop()
  }

  spec_test("failed registry-root loading cleans up before a later boot",
      covers = List("pide_bridge#T10")) {
    val options = MCP_Test_Config.options
    val sessionDirs = MCP_Test_Config.session_dirs
    MCP_Session.build(options, "MCP-Tools", sessionDirs, MCP_Test_Config.progress)

    val failure = intercept[MCP_Server.Startup_Error] {
      MCP_Session.boot(options, "MCP-Tools", sessionDirs,
        "MCP_Missing_Registry_Root_For_Boot_Test", McpBridgeProfile.base,
        MCP_Test_Config.progress)
    }
    assertEquals(failure.stage, "root resolution")
    assert(failure.getCause != null)
    assert(failure.render.contains("MCP_Missing_Registry_Root_For_Boot_Test"), failure.render)

    val recovered = MCP_Session.boot(options, "MCP-Tools", sessionDirs,
      "MCP_Tools", McpBridgeProfile.base, MCP_Test_Config.progress)
    try assertEquals(recovered.bridge_operation_names, McpBridgeOperations.baseOperationNames)
    finally recovered.stop()
  }
  spec_test("reprocessed ancestor declarations reach the freshly resolved startup root",
      verifies = List("context_locator#A3"), covers = List("context_locator#T6")) {
    val options = MCP_Test_Config.options
    val repositoryDirs = MCP_Test_Config.session_dirs
    MCP_Session.build(options, "MCP-Tools", repositoryDirs, MCP_Test_Config.progress)
    Isabelle_System.with_tmp_dir("mcp-root-reload") { dir =>
      File.write(dir + Path.basic("ROOT"),
        "session CarveReloadFixtures = \"MCP-Tools\" +\n  theories CarveRoot\n")
      def ancestor(version: String): String =
        Symbol.encode(s"""theory CarveAncestor imports "MCP-Tools.MCP_Tools" begin
mcp_tool inherited_probe (description ‹$version›)
  for input ‹ignored input› :: "string"
  = run ‹fn _ => fn {input = _} => "$version"›
end
""")
      val root = "theory CarveRoot imports CarveAncestor begin\nend\n"
      File.write(dir + Path.basic("CarveAncestor.thy"), ancestor("version-one"))
      File.write(dir + Path.basic("CarveRoot.thy"), root)
      val backend = MCP_Session.boot(options, "MCP-Tools", dir :: repositoryDirs,
        "CarveRoot", McpBridgeProfile.base, MCP_Test_Config.progress)
      try {
        def inherited = backend.ml_tools(Tool_Context.detached).rows.find(_.name.endsWith(".inherited_probe"))
          .getOrElse(fail("root catalogue lost the ancestor tool"))
        val before = inherited
        assertEquals(before.description, "version-one")
        assertEquals(backend.ml_run(Tool_Context.detached, before.name, JSON.Object("input" -> "ignored")),
          MCP_Session.Ok("version-one"))
        File.write(dir + Path.basic("CarveAncestor.thy"), ancestor("version-two"))
        assert(read_and_verify(backend, thy_path(dir, "CarveAncestor")).ok)
        val after = inherited
        assertEquals(after.description, "version-two")
        assertEquals(backend.ml_run(Tool_Context.detached, after.name, JSON.Object("input" -> "ignored")),
          MCP_Session.Ok("version-two"))
      }
      finally backend.stop()
    }
  }

}


class MCP_Root_Ownership_Tests extends MCP_Suite {
  override def munitTimeout: Duration = 10.minutes

  /* The wrapper is an ordinary model held for the server's lifetime.  There is
     no pinning and no purge to defend it against: those existed to survive
     Headless's use_theories, which is not called any more (plans/edit_theory
     INV1).  No tool removes a theory, and `release` removes the node from the
     document explicitly. */

  private def root_session(): (MCP_Pide_Resources, MCP_Document_Models) = {
    val resources = MCP_Pide_Resources.make(MCP_Test_Config.options, "MCP-Tools",
      session_dirs = MCP_Test_Config.session_dirs, progress = MCP_Test_Config.progress)
    val session = resources.start_session(progress = MCP_Test_Config.progress)
    (resources, new MCP_Document_Models(session))
  }

  spec_test("generated root wrapper imports an image theory and owns its temporary files",
      covers = List("edit_theory#T12")) {
    val (resources, models) = root_session()
    val session = models.pide_session
    val imported = Document.Node.Name.loaded_theory("MCP-Tools.MCP_Tools")
    val root = MCP_Session.MCP_Root_Document.create(models, imported)
    val other = MCP_Session.MCP_Root_Document.create(models, imported)
    val directory = root.node.path.dir
    try {
      assert(root.node.path.is_file)
      assert(root.node.theory != other.node.theory)
      assert(Long_Name.base_name(root.node.theory).matches("MCP_Root_[0-9a-f]{32}"))
      assert(File.read(root.node.path).contains("imports \"MCP-Tools.MCP_Tools\""))
      root.load(MCP_Test_Config.progress)
      assert(models.transaction(_.is_modelled(root.node)), "a loaded root is not held as a model")
      assert(root.selector().isRight, "a loaded root has no selector")
      other.load(MCP_Test_Config.progress)
      root.release()
      assert(!models.transaction(_.is_modelled(root.node)), "release left the node in the document")
      assert(models.transaction(_.is_modelled(other.node)), "release removed an unrelated root")
      assert(root.node.path.is_file, "release removed files before session termination")
      other.release()
    }
    finally {
      try { root.release(); other.release() }
      finally {
        try session.stop()
        finally { root.dispose(); other.dispose() }
      }
    }
    assert(!directory.is_dir)
    root.dispose()
  }

  test("generated root wrapper imports an exact source path and reprocesses its ancestors") {
    Isabelle_System.with_tmp_dir("mcp-root-source") { dir =>
      val source = dir + Path.basic("WrapperAncestor.thy")
      def text(body: String): String =
        "theory WrapperAncestor imports \"MCP-Tools.MCP_Tools\" begin\n" + body + "\nend\n"
      File.write(source, text(""))
      val (resources, models) = root_session()
      val session = models.pide_session
      val imported = resources.import_name(Sessions.DRAFT, File.standard_path(dir), "WrapperAncestor")
      val root = MCP_Session.MCP_Root_Document.create(models, imported)
      val directory = root.node.path.dir
      try {
        assert(File.read(root.node.path).contains(Outer_Syntax.quote_string(File.standard_path(source.drop_ext))))
        root.load(MCP_Test_Config.progress)
        assert(models.transaction(_.is_modelled(imported)), "root does not load its source ancestor")
        assert(models.transaction(_.is_modelled(imported)), "the source ancestor is not held as a model")
        /* An edit to the ancestor on disk must reach the root: load refreshes the
           closure before waiting, which is the path an external writer takes. */
        File.write(source, text("ML \\<open>error \"reprocessed ancestor\"\\<close>"))
        intercept[Throwable] { root.load(MCP_Test_Config.progress) }
        assert(root.selector().isLeft, "failed root refresh retained an available selector")
        File.write(source, text(""))
        root.load(MCP_Test_Config.progress)
        assert(root.selector().isRight, "repaired root did not regain a live selector")
      }
      finally {
        try { root.release() }
        finally {
          try session.stop()
          finally root.dispose()
        }
      }
      assert(!directory.is_dir)
      assert(source.is_file, "wrapper disposal deleted user source")
      root.dispose()
    }
  }

  spec_test("a root loads its imports and leaves the document only on release",
      covers = List("edit_theory#T12")) {
    Isabelle_System.with_tmp_dir("mcp-root-owner") { dir =>
      File.write(dir + Path.basic("OwnerAncestor.thy"),
        "theory OwnerAncestor imports \"MCP-Tools.MCP_Tools\" begin end")
      File.write(dir + Path.basic("OwnerRoot.thy"),
        "theory OwnerRoot imports OwnerAncestor begin end")
      val (resources, models) = root_session()
      val session = models.pide_session
      val master = File.standard_path(dir)
      val node = resources.import_name(Sessions.DRAFT, session.master_directory(master), "OwnerRoot")
      val ancestor = resources.import_name(Sessions.DRAFT, session.master_directory(master), "OwnerAncestor")
      val root = new MCP_Session.MCP_Root_Document(models, node, master)
      try {
        root.load(MCP_Test_Config.progress)
        assert(models.transaction(txn => txn.is_modelled(node) && txn.is_modelled(ancestor)))
        /* Removing an unrelated node leaves the root's closure alone. */
        assert(!models.transaction(_.remove(resources.import_name(
          Sessions.DRAFT, session.master_directory(master), "No_Such_Theory"))))
        assert(models.transaction(txn => txn.is_modelled(node) && txn.is_modelled(ancestor)))
        root.release()
        root.release()
        assert(!models.transaction(_.is_modelled(node)), "release left the root in the document")
      }
      finally {
        try { root.release() } finally session.stop()
      }
    }
  }
}


/* Common protocol bridge: typed tool operations over MCP-Tools. */

class MCP_Bridge_Tests extends MCP_Session_Suite(
  "MCP-Tools", "MCP_Tools", McpBridgeProfile.base) {
  spec_test("startup hello advertises precisely MCP-Tools base bridge operations",
      covers = List("pide_bridge#T10")) {
    assertEquals(session.bridge_operation_names, McpBridgeOperations.baseOperationNames)
  }

  /* the bridge carries FULL INTERNAL names + the form tag; exposed
     (shortened) names exist only in the scala layer above
     (MCP_Server.exposure, unit-tested in mcp_handler_tests.scala) */
  spec_test("bridge layer executes against a live PIDE session",
      verifies = List("pide_bridge#I1"),
      covers = List("planning_gate#T8", "pide_bridge#T9")) {
    val root = expect_ok(session.root_context(Tool_Context.detached))
    assertEquals(session.check_context(Tool_Context.detached, root), MCP_Session.Ok(root))
    assertEquals(session.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> "base"), root), MCP_Session.Ok("BASE"))
    val tools = session.ml_tools(Tool_Context.detached).rows
    val shout = tools.find(_.name == "MCP_Tools.shout")
      .getOrElse(fail("MCP_Tools.shout not in " + tools.toString))
    assertEquals(shout.description, "uppercase the input")
    assertEquals(shout.form, "run")
    assertEquals(shout.schema, MCP_Session.Schema_Object(List(
      MCP_Session.Schema_Field("input", MCP_Session.Schema_String, "tool input", true),
      MCP_Session.Schema_Field("context", MCP_Session.Schema_String,
        "Optional target context URL; defaults to the startup root", false))))
  }

  spec_test("every bridge call of one tools/call carries the id of the request through ML",
      verifies = List("pide_bridge#A1")) {
    val origin = RequestId.string("call \\<forall> \u2200 \n \u0005 =\"").print
    val replies = Synchronized(List.empty[String])
    val replied = Session.Consumer[Prover.Message]("request id test") {
      case message: Prover.Protocol_Output =>
        if (Properties.get(message.properties, Markup.FUNCTION).contains(PideBridgeV1.ResultFunction))
          replies.change(_ ++ Properties.get(message.properties, "id"))
      case _ =>
    }
    val application = McpApplication.isabelle(() => McpApplication.Ready(session),
      "MCP-Tools", Nil, "MCP_Tools")
    session.session.all_messages += replied
    try {
      val outcome = application.execute(
        McpApplication.Operation.ToolsCall("shout", JSON.Object("input" -> "id")),
        new Tool_Context(origin, McpApplication.Cancellation.Never, Time.seconds(60)))
      assertEquals(outcome, McpApplication.Outcome.Result(MCP_Server.text_result("ID")))
      /* root context, catalogue, tool */
      val ids = replies.guarded_access(ids => if (ids.length >= 3) Some((ids, ids)) else None)
      assertEquals(ids.length, 3)
      assertEquals(ids.distinct.length, 3)
      assert(ids.forall(_.startsWith(origin + ":")), ids.toString)
    }
    finally session.session.all_messages -= replied
  }

  spec_test("base bridge accepts an exact reply limit, reports correlated TooLarge, and recovers",
      covers = List("pide_bridge#T12")) {
    val options = MCP_Test_Config.options + "mcp_bridge_max_reply_bytes=1024"
    val bounded = MCP_Session.boot(options, "MCP-Tools", MCP_Test_Config.session_dirs,
      "MCP_Tools", McpBridgeProfile.base, MCP_Test_Config.progress)
    try {
      val limit = 1024L
      // Hello is :0; the first two ordinary calls have equally sized :1/:2 ids.
      val id = Tool_Context.detached.origin + ":1"
      def status(text: String): XML.Body =
        XML.Encode.pair(XML.Encode.string, XML.Encode.self)(("ok", List(XML.Text(text))))
      val empty = PideBridgeV1.result(id, "run_tool", "ok", status(""))
      val exactText = "x" * (limit - empty.body.size).toInt
      assertEquals(PideBridgeV1.result(id, "run_tool", "ok", status(exactText)).body.size.toLong, limit)
      val root = "isabelle://context/theory/MCP_Tools"
      assertEquals(bounded.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> exactText), root),
        MCP_Session.Ok(exactText.toUpperCase))
      val message = expect_error(bounded.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> (exactText + "x")), root))
      assert(message.contains("reply bridge envelope has " + (limit + 1L)), message)
      assert(message.contains("limit is " + limit), message)
      assertEquals(bounded.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> "ok"), root), MCP_Session.Ok("OK"))
    }
    finally bounded.stop()
  }

  spec_test("tool declarations notify independently while a document load is pending",
      covers = List("pide_bridge#T9")) {
    val changed = new CountDownLatch(1)
    session.set_changed_handler(event => if (event == "tools") changed.countDown())
    try {
      Isabelle_System.with_tmp_dir("bridge-declaration") { dir =>
        val name = "BridgeDeclaration"
        File.write(dir + Path.basic(name + ".thy"),
          "theory " + name + "\nimports \"MCP-Tools.MCP_Tools\"\nbegin\n" +
          "mcp_tool document_probe (description \\<open>document fixture\\<close>) " +
          "for input \\<open>input\\<close> :: \\<open>string\\<close> " +
          "= run \\<open>fn _ => fn {input} => input\\<close>\n" +
          "ML \\<open>Time.sleep (Time.fromReal 2.0)\\<close>\nend\n")
        val loading = Future.fork(read_and_verify(session, thy_path(dir, name)))
        try {
          assert(changed.await(5, TimeUnit.SECONDS), "declaration notification was not delivered")
          assert(!loading.is_finished, "declaration notification waited for document load completion")
          assertEquals(session.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> "pending")), MCP_Session.Ok("PENDING"))
          assert(session.ml_tools(Tool_Context.detached).rows.exists(_.name == "MCP_Tools.shout"))
          expect_ok(loading.join)
        }
        finally loading.join_result
      }
    }
    finally session.set_changed_handler(_ => ())
  }

  /* The live bridge reads a real recursively encoded schema and the
     fixture's non-default annotations from MCP_Tools.thy. */
  test("bridge: structured edit schema crosses the live encoder recursively") {
    val tools = session.ml_tools(Tool_Context.detached).rows
    val fixture = tools.find(_.name == "MCP_Tools.edit_summary")
      .getOrElse(fail("MCP_Tools.edit_summary not in " + tools.toString))
    assertEquals(fixture.schema, MCP_Session.Schema_Object(List(
      MCP_Session.Schema_Field("path", MCP_Session.Schema_String, "file path", true),
      MCP_Session.Schema_Field("edits", MCP_Session.Schema_Array(
        MCP_Session.Schema_Object(List(
          MCP_Session.Schema_Field("old_text", MCP_Session.Schema_String, "text to replace", true),
          MCP_Session.Schema_Field("new_text", MCP_Session.Schema_String, "replacement text", true)))),
        "ordered edits", true),
      MCP_Session.Schema_Field("context", MCP_Session.Schema_String,
        "Optional target context URL; defaults to the startup root", false))))
    assertEquals(fixture.annotations,
      MCP_Session.Tool_Annotations(Some(true), Some(true), None, Some(false)))
    assertEquals(session.ml_run(Tool_Context.detached, "MCP_Tools.edit_summary", JSON.Object(
      "path" -> "Demo.thy",
      "edits" -> List(JSON.Object("old_text" -> "old", "new_text" -> "new")))),
      MCP_Session.Ok("Demo.thy:1"))
    expect_error(session.ml_run(Tool_Context.detached, "MCP_Tools.edit_summary", JSON.Object(
      "path" -> "Demo.thy",
      "edits" -> List(JSON.Object("old_text" -> 1.5, "new_text" -> "new")))),
      containing = "integer JSON numbers only")
    assertEquals(session.ml_run(Tool_Context.detached, "MCP_Tools.edit_summary", JSON.Object(
      "path" -> "After.thy", "edits" -> List.empty[JSON.T])), MCP_Session.Ok("After.thy:0"))
  }

  test("bridge: ml_run round trip") {
    assertEquals(session.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> "isabelle")),
      MCP_Session.Ok("ISABELLE"))
  }

  test("bridge: ml_run unknown tool is an error") {
    expect_error(session.ml_run(Tool_Context.detached, "no_such_tool", JSON.Object("input" -> "x")),
      containing = "no_such_tool")
  }

  spec_test("bridge: canonical root context equals an explicitly validated locator",
      verifies = List("context_locator#A2", "context_locator#I1")) {
    /* Theory name keying mixes qualified and unqualified names, so take the
       canonical spelling from the session itself */
    val locator = expect_ok(session.root_context(Tool_Context.detached))
    assertEquals(session.check_context(Tool_Context.detached, locator), MCP_Session.Ok(locator))
    assertEquals(session.ml_tools(Tool_Context.detached, locator), session.ml_tools(Tool_Context.detached))
  }

  spec_test("bridge: unknown context is a typed error, not an exception",
      covers = List("context_locator#T3", "context_locator#T4")) {
    expect_error(
      session.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> "x",
        "context" -> "isabelle://context/theory/No_Such_Theory")),
      containing = "No_Such_Theory")
    for (target <- List("bad-url", "isabelle://context/unknown_kind/x")) {
      expect_error(session.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> "x", "context" -> target)))
    }
  }

  spec_test("bridge: target input does not change the root catalogue",
      covers = List("context_locator#T5")) {
    assertEquals(session.ml_tools(Tool_Context.detached, "isabelle://context/theory/No_Such_Theory"), session.ml_tools(Tool_Context.detached))
  }

  /* DRIFT GATE (plans/builtin_activation, A4): the ML mirror name set
     (MCP_Tools.thy's "Builtin tool mirrors" section) must equal the
     scala builtin table's name set (MCP_Server.all_builtin_names), both
     directions -- a builtin added scala-side without a mirror, or a
     mirror outliving a removed builtin, fails this over the live
     bridge (a Fake_Backend cannot catch either half, since it never
     round-trips the real MCP_Tools.thy). */
  test("bridge: builtin mirror name set matches the scala builtin table, both directions") {
    val mirrors = session.ml_tools(Tool_Context.detached).builtin_activation.map(_._1).toSet
    assertEquals(mirrors, MCP_Server.all_builtin_names.toSet)
  }


  /* T5 (plans/doc_list): the full chain over a live server -- tools/list
     advertises doc_list, tools/call reaches the real Doc_Catalog built
     from this session's own Sessions.Structure at startup. */
  test("bridge: tools/list advertises doc_list, tools/call names the source session") {
    val handler = new MCP_Server.Handler(session)
    val tools = get_list(rpc_on(handler, "tools/list"), "result", "tools")
    assert(tools.exists(t => get_string(t, "name") == "doc_list"),
      "doc_list missing from tools/list: " + tools.toString)

    val reply = call_tool_on(handler, "doc_list", JSON.Object())
    assert_no_error(reply)
    val text = result_text(reply)
    assert(text.contains("isar-ref"), "doc_list should list the isar-ref manual: " + text)
    assert(text.contains("source: Isar_Ref"),
      "doc_list should name Isar_Ref as isar-ref's source session: " + text)
  }

  /* T7 (plans/doc_read): the full lookup workflow -- doc_list names the
     source session, doc_read without `section` gives the toc, doc_read
     with `section` gives that section's text. */
  test("bridge: doc_list -> doc_read (toc) -> doc_read (section) over a live server") {
    val handler = new MCP_Server.Handler(session)

    val toc_reply = call_tool_on(handler, "doc_read", JSON.Object("name" -> "isar-ref"))
    assert_no_error(toc_reply)
    val toc_text = result_text(toc_reply)
    assert(toc_text.contains("Defining theories"),
      "isar-ref toc should list the \"Defining theories\" section: " + toc_text)

    val section_reply =
      call_tool_on(handler, "doc_read",
        JSON.Object("name" -> "isar-ref", "section" -> "Defining theories"))
    assert_no_error(section_reply)
    val section_text = result_text(section_reply)
    assert(section_text.contains("definition--statement--proof elements"),
      "isar-ref section read should return Spec.thy's body text: " + section_text.take(200))
  }
}



class MCP_Theory_Bridge_Tests extends MCP_Session_Suite(
  "MCP-HOL", "MCP", McpBridgeProfile.base) {

  test("discovery works on the image session") {
    assert(expect_ok(session.list_sessions_info()).contains("MCP-HOL"))
    assert(expect_ok(session.list_theories_info("MCP-HOL")).contains("MCP"))
    assert(expect_ok(session.search_sources("MCP")).contains("MCP"))
  }

  private def wave2_theory(name: String, body: String): String =
    "theory " + name + "\n  imports Main\nbegin\n\n" + body + "\n\nend\n"

  private val wave2_good = "lemma wave2_good: \"True\" by simp"
  private val wave2_bad = "lemma wave2_bad: \"False\"\n  by simp"
  private val wave2_warn = "ML \\<open>val _ = warning \"wave2 warning\"\\<close>"

  private def with_fixture_dir(files: (String, String)*)(body: Path => Unit): Unit =
    Isabelle_System.with_tmp_dir("wave2") { dir =>
      for ((name, content) <- files) File.write(dir + Path.basic(name + ".thy"), content)
      body(dir)
    }

  spec_test("wave 2: a well-formed fixture addressed by path loads and reports ok",
      covers = List("verify#T5")) {
    with_fixture_dir("Wave2Good1" -> wave2_theory("Wave2Good1", wave2_good)) { dir =>
      val text = expect_ok(read_and_verify(session, thy_path(dir, "Wave2Good1")))
      assert(text.contains("Wave2Good1: ok"), "unexpected verify reply: " + text)
    }
  }

  spec_test("wave 2: a broken fixture is a line-positioned isError, and the session survives",
      covers = List("verify#T6")) {
    with_fixture_dir(
      "Wave2Bad1" -> wave2_theory("Wave2Bad1", wave2_bad),
      "Wave2Good2" -> wave2_theory("Wave2Good2", wave2_good)
    ) { dir =>
      val err = expect_error(read_and_verify(session, thy_path(dir, "Wave2Bad1")))
      assert(err.contains("line"), "verify error missing a line position: " + err)
      expect_ok(read_and_verify(session, thy_path(dir, "Wave2Good2")),
        "the session did not survive a prior verify error")
    }
  }

  spec_test("wave 2: re-loading an unchanged theory is ok both times",
      covers = List("verify#T7")) {
    with_fixture_dir("Wave2Good3" -> wave2_theory("Wave2Good3", wave2_good)) { dir =>
      expect_ok(read_and_verify(session, thy_path(dir, "Wave2Good3")), "first load")
      expect_ok(read_and_verify(session, thy_path(dir, "Wave2Good3")), "second load")
    }
  }

  /* Resolution through the startup session structure, with no path to
     fall back on. The positive half alone would be vacuous -- an image theory
     contributes no node to check, so an empty node list is trivially ok -- so
     the negative half proves the name is really being resolved. */
  spec_test("a session-qualified name resolves through the session structure",
      covers = List("verify#T8")) {
    expect_ok(session.verify(Tool_Context.detached, "MCP-Tools.MCP_Tools", ""),
      "a session-qualified image theory did not resolve from its name alone")
    val result = session.verify(Tool_Context.detached, "MCP-Tools.No_Such_Theory", "")
    assert(!result.ok,
      "an unknown qualified name must not resolve to a vacuous success: " + result)
  }

  /* A theory whose processing reliably outlasts the wait bound. An ML sleep is
     deterministic where a "slow proof" would be fragile.  The system message
     is for await_ml_started. */
  private def slow_started(name: String): String = name + " started"
  private def slow_theory(name: String, seconds: Int): String =
    "theory " + name + "\nimports \"MCP-Tools.MCP_Tools\"\nbegin\n" +
      "ML \\<open>Output.system_message " + quote(slow_started(name)) + "; " +
      "Time.sleep (Time.fromSeconds " + seconds + ")\\<close>\nend\n"

  /* The soundness obligation. Use_Theories_Result.ok is `failed == 0`, and
     Headless returns every node when it stops early -- so a theory that never
     finished has failed == 0 and the OLD code reported it as verified. */
  spec_test("a check that stops before consolidating reports incomplete, not ok",
      covers = List("verify#T10")) {
    with_fixture_dir("SlowIncomplete" -> slow_theory("SlowIncomplete", 20)) { dir =>
      /* The absolute remaining budget expires before a full polling interval,
         long before the theory consolidates. */
      val ctx = new Tool_Context("test", McpApplication.Cancellation.Never, Time.seconds(0.001))
      val result = read_and_verify(session, thy_path(dir, "SlowIncomplete"), ctx)
      assert(!result.ok,
        "an unconsolidated theory must not be reported as verified: " + result)
      val text = expect_error(result, containing = "incomplete")
      assert(text.contains("incomplete"),
        "an unfinished node must report incomplete, distinct from error: " + text)
    }
  }

  spec_test("a theory slower than one call is verified by calling again",
      covers = List("verify#T16")) {
    Isabelle_System.with_tmp_dir("slow-continued") { dir =>
      val marks = dir + Path.basic("marks")
      val command =
        "ML \\<open>File.append (Path.explode " + quote(marks.implode) + ") \"started\\n\"; " +
          "Time.sleep (Time.fromSeconds 3)\\<close>\n"
      File.write(dir + Path.basic("SlowContinued.thy"),
        "theory SlowContinued\nimports \"MCP-Tools.MCP_Tools\"\nbegin\n" + command * 4 + "end\n")
      val a = revision(
        expect_ok(session.read_theory(Tool_Context.detached, thy_path(dir, "SlowContinued"))))
      def check(): MCP_Session.Result =
        session.verify(new Tool_Context("test", McpApplication.Cancellation.Never, Time.seconds(6)),
          thy_path(dir, "SlowContinued"), a)

      expect_error(check(), containing = "incomplete")
      val replies = LazyList.continually(check()).take(5)
      assert(replies.exists(_.ok), "calling again never verified the theory")
      assertEquals(File.read(marks).linesIterator.length, 4, "a command ran twice")
    }
  }

  /* Progress derived from the request cancellation is what reaches the prover:
     headless polls progress.stopped every check_delay and converts it into an
     interrupt, so this returns promptly instead of after the full sleep. */
  spec_test("cancelling an in-flight check stops the prover work",
      covers = List("verify#T11")) {
    with_fixture_dir("SlowCancel" -> slow_theory("SlowCancel", 30)) { dir =>
      /* Test_Cancellation (mcp_tool_context_tests.scala) is the same
         connection-shaped signal: push via onCancel, pull via isCancelled. */
      val cancellation = new Test_Cancellation
      val ctx = new Tool_Context("test", cancellation, Time.seconds(60))
      val started = Time.now()
      val checking = await_ml_started(slow_started("SlowCancel")) {
        Future.fork(read_and_verify(session, thy_path(dir, "SlowCancel"), ctx))
      }
      assert(!checking.is_finished, "the slow fixture finished before cancellation")
      cancellation.cancel()
      val result = checking.join
      val elapsed = Time.now() - started
      assert(elapsed < Time.seconds(25),
        "cancellation did not stop the prover work; took " + elapsed.message)
      assert(!result.ok, "a cancelled check must not report success: " + result)
    }
  }

  spec_test("a check goes from state to state while its request holds the document lock",
      covers = List("verify#T31")) {
    with_fixture_dir("Check_States" -> slow_theory("Check_States", 3)) { dir =>
      val path = thy_path(dir, "Check_States")
      val a = revision(expect_ok(session.read_theory(Tool_Context.detached, path)))
      def states(origin: String, deadline: Double, end: String,
          cancellation: Test_Cancellation = new Test_Cancellation): Unit = {
        model_queue.drain()
        val ok =
          session.verify(new Tool_Context(origin, cancellation, Time.seconds(deadline)), path, a).ok
        assertEquals(ok, end == "Settled")
        assertEquals(model_queue.drain(),
          List("lock: Waiting", "lock: Holding", "check: Sending edits",
            "check: Waiting for revision", "check: Checking", "check: " + end,
            "lock: Released").map(origin + " " + _))
      }
      states("limited", 1, "Stopped: Time_Limit")
      states("settled", 60, "Settled")

      val file = Path.explode(path)
      File.write(file, File.read(file).replace("begin", "begin\n"))
      val b = revision(expect_ok(session.read_theory(Tool_Context.detached, path)))
      val cancellation = new Test_Cancellation
      model_queue.drain()
      val checking = Future.fork(session.verify(
        new Tool_Context("cancelled", cancellation, Time.seconds(60)), path, b))
      model_queue.await("cancelled check: Checking")
      cancellation.cancel()
      assert(!checking.join.ok)
      assertEquals(model_queue.drain(),
        List("cancelled check: Stopped: Cancelled", "cancelled lock: Released"))
    }
  }

  spec_test("composed direct builtins serialize theory mutation and cancel a lock waiter",
      covers = List("connection_kernel#T12")) {
    with_fixture_dir("SerializedMutation" -> wave2_theory("SerializedMutation", wave2_good)) {
      dir =>
        def checked[A](value: Either[String, A]): A = value.fold(error, identity)
        val file_path = thy_path(dir, "SerializedMutation")
        val arguments = JSON.Object("file_path" -> file_path, "expected_revision" ->
          revision(expect_ok(session.read_theory(Tool_Context.detached, file_path))))
        val policy = ConnectionPolicy(
          revision = ProtocolRevision.V2025_03_26,
          admission = ConnectionPolicy.AdmissionPolicy(
            checked(ConnectionPolicy.MaxInFlight.checked(2))),
          timing = ConnectionPolicy.TimingPolicy(
            checked(ConnectionPolicy.RequestTimeout.checked(10.0)),
            checked(ConnectionPolicy.ShutdownDrain.checked(2.0))))
        val plane = new ScriptedDataPlane(Nil)
        val rules = new Mcp2025RevisionRules
        val registry = new RequestRegistry(RequestRegistry.InvariantViolationPolicy.FailFast)
        val application = McpApplication.isabelle(
          () => McpApplication.Ready(session), "MCP-HOL", Nil, "MCP")
        val kernel = ConnectionKernel(
          policy = policy,
          dataPlane = plane,
          revisionRules = rules,
          scheduler = new BoundedConcurrentScheduler(2, "theory-mutation-kernel"),
          deadlineScheduler = new ManualDeadlineScheduler,
          registry = registry,
          application = application,
          serverInfo = ConnectionKernel.ServerInfo("test", "test"))

        def request(id: Option[String], method: String,
            params: Option[JSON.Object.T] = None): RevisionRules.Message = {
          var json = JSON.Object("jsonrpc" -> "2.0", "method" -> method)
          id.foreach(value => json += ("id" -> value))
          params.foreach(value => json += ("params" -> value))
          rules.classify(JsonRpc.Inbound.Decoded(JsonRpc.Envelope.Single(json)))
        }
        def call(id: String, name: String, arguments: JSON.Object.T): Unit =
          kernel.handle(request(Some(id), "tools/call",
            Some(JSON.Object("name" -> name, "arguments" -> arguments))))
        def response(id: String): Option[JSON.T] =
          plane.written.iterator.flatMap(JSON.Format.unapply).find(json =>
            JSON.string(json, "id").contains(id))
        def successful(id: String): Boolean =
          response(id).exists(json =>
            JSON.value(json, "result").flatMap(JSON.bool(_, "isError")) != Some(true) &&
              JSON.value(json, "error").isEmpty)

        val release = new CountDownLatch(1)
        def hold_lock(state: String): Unit =
          if (state == "\"first\" lock: Holding" && !release.await(5, TimeUnit.SECONDS))
            error("theory mutation fixture release timed out")

        try model_queue.during(hold_lock) {
          kernel.handle(request(Some("init"), "initialize",
            Some(JSON.Object("protocolVersion" -> ProtocolRevision.V2025_03_26.value))))
          kernel.handle(request(None, "notifications/initialized"))
          /* Two mutating requests, distinguished by request id rather than by
             tool name: load_theory was a second name for this same body. */
          call("first", "verify", arguments)
          model_queue.await("\"first\" lock: Holding")

          call("cancelled-check", "verify", arguments)
          model_queue.await("\"cancelled-check\" lock: Waiting")
          kernel.handle(request(None, "notifications/cancelled",
            Some(JSON.Object("requestId" -> "cancelled-check", "reason" -> "gate fixture"))))
          model_queue.await("\"cancelled-check\" lock: Cancelled")
          eventually("cancelled lock waiter retained connection capacity", Time.seconds(2.0)) {
            !registry.snapshot.activeIds.contains(RequestId.string("cancelled-check"))
          }
          release.countDown()

          eventually("the first verify did not complete after releasing the gate",
              Time.seconds(5.0)) { successful("first") }
          call("check", "verify", arguments)
          eventually("verify did not run after cancelled waiter", Time.seconds(5.0)) {
            successful("check")
          }
          assert(response("cancelled-check").isEmpty,
            "client-cancelled verify emitted a response")
        }
        finally {
          release.countDown()
          kernel.drainAndClose()
        }
    }
  }

  spec_test("reading again picks up a change on disk, and verify checks the new text",
      covers = List("verify#T1")) {
    with_fixture_dir("Wave2Stale" -> wave2_theory("Wave2Stale", wave2_good)) { dir =>
      val file = dir + Path.basic("Wave2Stale.thy")
      expect_ok(read_and_verify(session, thy_path(dir, "Wave2Stale")), "initial load")

      File.write(file, wave2_theory("Wave2Stale", wave2_bad))
      val err = expect_error(read_and_verify(session, thy_path(dir, "Wave2Stale")))
      assert(err.contains("line"),
        "verify did not check the text that was read again: " + err)

      File.write(file, wave2_theory("Wave2Stale", wave2_good))
      expect_ok(read_and_verify(session, thy_path(dir, "Wave2Stale")),
        "verify did not recover once the fixture was fixed")
    }
  }

  spec_test("a theory that was never read is refused and not loaded",
      covers = List("verify#T2")) {
    with_fixture_dir("Wave2Fresh" -> wave2_theory("Wave2Fresh", wave2_good)) { dir =>
      val thy = thy_path(dir, "Wave2Fresh")
      val a = MCP_Document_Model.revision(File.read(Path.explode(thy)))
      for (_ <- 1 to 2)
        expect_error(session.verify(Tool_Context.detached, thy, a),
          containing = "not in memory; read_theory first")
      expect_ok(read_and_verify(session, thy))
    }
  }

  spec_test("wave 2: warnings are ok, errors are isError (the pinned warning policy)",
      covers = List("verify#T3")) {
    with_fixture_dir(
      "Wave2Warn" -> wave2_theory("Wave2Warn", wave2_warn),
      "Wave2Err" -> wave2_theory("Wave2Err", wave2_bad)
    ) { dir =>
      val warn_text = expect_ok(
        read_and_verify(session, thy_path(dir, "Wave2Warn"), show = Set(Show.warnings)),
        "a theory with only a warning must be ok, not isError")
      assert(warn_text.endsWith("\n  line 5 (ML, warning): wave2 warning"), warn_text)
      expect_error(read_and_verify(session, thy_path(dir, "Wave2Err")))
    }
  }


  /* the entries of the report */

  /** Bound to _, so that ML does not print a value of its own. */
  private def ml(command: String, source: String): String =
    command + " \\<open>val _ = (" + source + ")\\<close>\n"

  /* True, but not an instance of one theorem: the automatic tools find nothing, so
     no hint can appear in these replies. */
  private val no_hint = "length (rev xs @ ys) = length ys + length xs"

  /** The reply below the verdict of the theory. */
  private def entries(reply: String): String =
    reply.linesIterator.drop(2).mkString("\n")

  spec_test("a skipped proof is a placeholder, without a request and next to a warning",
      covers = List("verify#T20")) {
    val stated = "length (rev ?xs @ ?ys) = length ?ys + length ?xs"
    val skipped = "Output.report [Markup.markup (Markup.bad ()) \"Skipped proof\"]"
    with_fixture_dir("Placeholders" -> wave2_theory("Placeholders",
      "lemma a: \"" + no_hint + "\"\n  sorry\n" +
      "lemma b: \"" + no_hint + "\"\n  \\<proof>\n" +
      ml("ML", skipped + "; warning \"careful\"") +
      ml("ML", "Output.report [Markup.markup (Markup.bad ()) \"Other text\"]"))) { dir =>
      val reply = expect_ok(read_and_verify(session, thy_path(dir, "Placeholders")))
      assertEquals(entries(reply),
        "  line 6 (sorry, placeholder): theorem a: " + stated + "\n" +
        "  line 8 (" + Symbol.decode("\\<proof>") + ", placeholder): theorem b: " + stated + "\n" +
        "  line 9 (ML, placeholder, warning): careful")
    }
  }

  spec_test("a failed command of every group is reported in one entry",
      covers = List("verify#T21")) {
    with_fixture_dir("Failures" -> wave2_theory("Failures",
      "lemma \"" + no_hint + "\"\n  by (rule refl)\n" +
      "term \"True + (1::nat)\"\n" +
      ml("ML", "warning \"first\\nsecond\"; error \"third\"") +
      "section \\<open>@{term \"True + (1::nat)\"}\\<close>")) { dir =>
      val text = entries(expect_error(read_and_verify(session, thy_path(dir, "Failures"))))
      val heads = text.linesIterator.filter(_.startsWith("  line ")).toList
      assertEquals(heads.map(_.takeWhile(_ != ':')),
        List("  line 6 (by, error)", "  line 7 (term, error)", "  line 8 (ML, error)",
          "  line 9 (section, error)"))
      assert(text.contains("  line 8 (ML, error): first\n    second\n    third"), text)
    }
  }

  spec_test("each word of show adds its own commands", covers = List("verify#T22")) {
    val texts =
      List("theory output", "theory warning", "diagnostic output", "diagnostic warning",
        "proof output", "proof warning")
    with_fixture_dir("Shown" -> wave2_theory("Shown",
      ml("ML", "writeln \"theory output\"") +
      ml("ML", "warning \"theory warning\"") +
      ml("ML_val", "writeln \"diagnostic output\"") +
      ml("ML_val", "warning \"diagnostic warning\"") +
      "lemma \"" + no_hint + "\"\n" +
      ml("ML_prf", "writeln \"proof output\"") +
      ml("ML_prf", "warning \"proof warning\"") +
      "  by (simp add: add.commute)")) { dir =>
      def reply(show: Show*): String =
        expect_ok(read_and_verify(session, thy_path(dir, "Shown"), show = show.toSet))
      def shown(show: Show*): List[String] = texts.filter(reply(show*).contains(_))

      assertEquals(entries(reply()), "")
      assertEquals(shown(Show.warnings), List("theory warning", "proof warning"))
      assertEquals(shown(Show.output), List("theory output", "proof output"))
      assertEquals(entries(reply(Show.diagnostics)),
        "  line 7 (ML_val): diagnostic output\n" +
        "  line 8 (ML_val, warning): diagnostic warning")
      assertEquals(shown(Show.values*), texts)
    }
  }

  spec_test("the text of one reply does not appear in the next",
      covers = List("verify#T24")) {
    with_fixture_dir(
      "ReplyShort" -> wave2_theory("ReplyShort", ml("ML_val", "writeln \"short\"")),
      "ReplyLong" -> wave2_theory("ReplyLong",
        ml("ML_val", "writeln (implode (replicate 400000 \"x\"))"))
    ) { dir =>
      def reply(name: String): String =
        expect_ok(read_and_verify(session, thy_path(dir, name), show = Set(Show.diagnostics)))
      val short = reply("ReplyShort")
      assertEquals(entries(short), "  line 5 (ML_val): short")
      assert(reply("ReplyLong").length > 400000)
      assertEquals(reply("ReplyShort"), short)
    }
  }

  spec_test("a command that still runs is unfinished, and its error is not lost",
      covers = List("verify#T25")) {
    with_fixture_dir("StillRunning" -> wave2_theory("StillRunning",
      ml("ML", "Output.error_message \"early error\"; Time.sleep (Time.fromSeconds 15)")
    )) { dir =>
      val ctx = new Tool_Context("test", McpApplication.Cancellation.Never, Time.seconds(6))
      val reply = expect_error(read_and_verify(session, thy_path(dir, "StillRunning"), ctx),
        containing = "StillRunning: incomplete")
      assertEquals(entries(reply), "  line 5 (ML, unfinished): early error")
    }
  }

}

class MCP_Run_Tool_Async_Tests
  extends MCP_Session_Suite(
    "MCP-Tools-Tests", "MCP_Tools_Tests", McpBridgeProfile.base) {


  spec_test("base bridge deadline interrupts a started ML tool and recovers",
      covers = List("pide_bridge#T4")) {
    Isabelle_System.with_tmp_dir("bridge-deadline") { dir =>
      val theory = "BridgeDeadlineFixture"
      val sessionName = "MCP-Bridge-Deadline-Fixture"
      File.write(dir + Path.basic("ROOT"),
        "session \"" + sessionName + "\" = \"MCP-Tools\" +\n  theories " + theory + "\n")
      File.write(dir + Path.basic(theory + ".thy"),
        "theory " + theory + "\nimports \"MCP-Tools.MCP_Tools\"\nbegin\n" +
        "ML \\<open>val lifecycle = Synchronized.var \"deadline lifecycle\" \"idle\";\\<close>\n" +
        "mcp_tool slow (description \\<open>slow fixture\\<close>) :: \\<open>unit\\<close> = run \\<open>fn _ => fn () => let " +
        "val _ = Synchronized.change lifecycle (K \"started\"); " +
        "val result = Exn.capture_body (fn () => (Time.sleep (Time.fromReal 5.0); \"done\")); " +
        "val _ = Thread_Attributes.uninterruptible_body (fn _ => Synchronized.change lifecycle " +
        "(K (if (case result of Exn.Exn exn => Exn.is_interrupt exn | Exn.Res _ => false) then \"interrupted\" else \"finished\"))); " +
        "in Exn.release result end\\<close> (annotations mutating)\n" +
        "mcp_tool state (description \\<open>lifecycle fixture\\<close>) :: \\<open>unit\\<close> " +
        "= run \\<open>fn _ => fn () => Synchronized.value lifecycle\\<close> " +
        "(annotations read_only)\nend\n")
      val timed = MCP_Session.start(MCP_Test_Config.options + "mcp_request_timeout=1.0",
        sessionName, MCP_Test_Config.session_dirs :+ dir, theory, McpBridgeProfile.base,
        MCP_Test_Config.progress)
      val root = "isabelle://context/theory/" + sessionName + "." + theory
      def state(): MCP_Session.Result = timed.ml_run(Tool_Context.detached, theory + ".state", JSON.Object.empty, root)
      try {
        val slow = Future.fork(timed.ml_run(Tool_Context.detached, theory + ".slow", JSON.Object.empty, root))
        eventually("deadline fixture did not start", Time.seconds(0.8)) {
          state() == MCP_Session.Ok("started")
        }
        val timeout = intercept[MCP_Session.BridgeTimedOut] { slow.join }
        assertEquals(timeout.delay, 1.seconds)
        eventually("deadline did not interrupt admitted ML work", Time.seconds(3.0)) {
          state() == MCP_Session.Ok("interrupted")
        }
        assertEquals(timed.ml_run(Tool_Context.detached, "MCP_Tools.shout", JSON.Object("input" -> "after"), root), MCP_Session.Ok("AFTER"))
      }
      finally timed.stop()
    }
  }

  lazy val test_theory: String = expect_ok(session.root_context(Tool_Context.detached))

  spec_test("framework context executes a root-only tool in an ancestor target",
      covers = List("context_locator#T4", "context_locator#T5")) {
    val target = expect_ok(session.check_context(Tool_Context.detached, "isabelle://context/theory/MCP_Tools"))
    val rootResult = expect_ok(run("target_probe"))
    assert(rootResult.split('.').last.startsWith("MCP_Root_"), rootResult)
    val targetResult = expect_ok(run("target_probe", JSON.Object("context" -> target)))
    assert(targetResult.endsWith("MCP_Tools") && !targetResult.endsWith("MCP_Tools_Tests"))
    assertEquals(session.ml_tools(Tool_Context.detached, target), session.ml_tools(Tool_Context.detached))
  }

  spec_test("direct Scala backend work is interrupted without poisoning the reused worker",
      covers = List("connection_kernel#T4")) {
    val registry = new RequestRegistry(RequestRegistry.InvariantViolationPolicy.FailFast)
    val requestId = RequestId.string("live-direct-cancel")
    val admitted = registry.admit(requestId, RequestRegistry.AdmissionKind.Ordinary) match {
      case value: RequestRegistry.Admitted => value
      case other => fail("could not admit direct cancellation fixture: " + other)
    }
    val started = new CountDownLatch(1)
    val slow = Future.fork(session.direct_cancellable(admitted.cancellation) {
      started.countDown()
      Thread.sleep(5000)
      "unexpected completion"
    })
    assert(started.await(10, TimeUnit.SECONDS), "slow direct fixture did not start")
    assert(!slow.is_finished, "slow direct fixture completed before cancellation")

    val before = Time.now()
    assert(registry.cancel(requestId, Some("direct fixture"))
      .isInstanceOf[RequestRegistry.Cancelled])
    assert(Exn.is_exn(slow.join_result), "cancelled direct work returned normally")
    assert(Time.now() - before < Time.seconds(1.0),
      "direct Scala work did not return promptly after cancellation")
    assertEquals(
      session.direct_cancellable(McpApplication.Cancellation.Never) { "usable" },
      "usable",
      "direct cancellation poisoned later worker work")
  }

  spec_test("live connection kernel cancels an ML tool and remains usable",
      covers = List("connection_kernel#T4", "connection_kernel#T11")) {
    def checked[A](value: Either[String, A]): A = value.fold(error, identity)
    val policy = ConnectionPolicy(
      revision = ProtocolRevision.V2025_03_26,
      admission = ConnectionPolicy.AdmissionPolicy(
        checked(ConnectionPolicy.MaxInFlight.checked(1))),
      timing = ConnectionPolicy.TimingPolicy(
        checked(ConnectionPolicy.RequestTimeout.checked(10.0)),
        checked(ConnectionPolicy.ShutdownDrain.checked(1.0))))
    val plane = new ScriptedDataPlane(Nil)
    val rules = new Mcp2025RevisionRules
    val registry = new RequestRegistry(RequestRegistry.InvariantViolationPolicy.FailFast)
    val testTheory = test_theory
    val application = McpApplication.isabelle(
      () => McpApplication.Ready(session), "MCP-Tools-Tests", Nil, "MCP_Tools_Tests")
    val kernel = ConnectionKernel(
      policy = policy,
      dataPlane = plane,
      revisionRules = rules,
      scheduler = new BoundedConcurrentScheduler(1, "live-tool-kernel"),
      deadlineScheduler = new ManualDeadlineScheduler,
      registry = registry,
      application = application,
      serverInfo = ConnectionKernel.ServerInfo("test", "test"))

    def request(id: Option[String], method: String,
        params: Option[JSON.Object.T] = None): RevisionRules.Message = {
      var json = JSON.Object("jsonrpc" -> "2.0", "method" -> method)
      id.foreach(value => json += ("id" -> value))
      params.foreach(value => json += ("params" -> value))
      rules.classify(JsonRpc.Inbound.Decoded(JsonRpc.Envelope.Single(json)))
    }

    try {
      kernel.handle(request(Some("init"), "initialize",
        Some(JSON.Object("protocolVersion" -> ProtocolRevision.V2025_03_26.value))))
      kernel.handle(request(None, "notifications/initialized"))
      val started = "live kernel cancellation started"
      await_ml_started(started) {
        kernel.handle(request(Some("slow"), "tools/call",
          Some(JSON.Object("name" -> "capture_slow_signal",
            "arguments" -> JSON.Object("started" -> started)))))
      }
      assert(!plane.written.exists(line =>
        JSON.Format.unapply(line).flatMap(JSON.string(_, "id")).contains("slow")),
        "slow tool completed before cancellation")
      kernel.handle(request(None, "notifications/cancelled",
        Some(JSON.Object("requestId" -> "slow", "reason" -> "bridge fixture"))))
      eventually("cancelled tool worker retained connection capacity", Time.seconds(2.0)) {
        registry.snapshot.activeIds.isEmpty
      }

      kernel.handle(request(Some("fast"), "tools/call",
        Some(JSON.Object("name" -> "capture_ok", "arguments" -> JSON.Object("x" -> "after-cancel")))))
      eventually("connection did not answer after tool cancellation", Time.seconds(2.0)) {
        plane.written.exists(line =>
          JSON.Format.unapply(line).flatMap(JSON.string(_, "id")).contains("fast"))
      }
      assert(!plane.written.exists(line =>
        JSON.Format.unapply(line).flatMap(JSON.string(_, "id")).contains("slow")),
        "client-cancelled tool call emitted a response: " + plane.written.mkString(" | "))
    }
    finally kernel.drainAndClose()
  }

  def run(name: String, args: JSON.Object.T = JSON.Object.empty): MCP_Session.Result =
    session.ml_run(Tool_Context.detached, "MCP_Tools_Tests." + name, args, test_theory)

  spec_test("run-tool bridge cancellation unblocks Scala and leaves later calls usable",
      covers = List("connection_kernel#T4", "pide_bridge#T3")) {
    val registry = new RequestRegistry(RequestRegistry.InvariantViolationPolicy.FailFast)
    val requestId = RequestId.string("live-run-tool-cancel")
    val admitted = registry.admit(requestId, RequestRegistry.AdmissionKind.Ordinary) match {
      case value: RequestRegistry.Admitted => value
      case other => fail("could not admit live run-tool cancellation fixture: " + other)
    }
    val slow = Future.fork(session.ml_run(
      new Tool_Context("test", admitted.cancellation, Time.seconds(60)),
      "MCP_Tools_Tests.capture_slow", JSON.Object.empty, test_theory))
    assertEquals(run("capture_ok", JSON.Object("x" -> "before-cancel")),
      MCP_Session.Ok("got:before-cancel"))
    assert(!slow.is_finished, "slow run-tool fixture completed before cancellation")

    val before = Time.now()
    assert(registry.cancel(requestId, Some("bridge fixture"))
      .isInstanceOf[RequestRegistry.Cancelled])
    expect_error(slow.join, containing = "cancelled")
    assert(Time.now() - before < Time.seconds(1.0),
      "Scala run-tool bridge promise did not return promptly after cancellation")
    assertEquals(run("capture_ok", JSON.Object("x" -> "after-cancel")),
      MCP_Session.Ok("got:after-cancel"))
  }

  spec_test("bridge: run_tool async -- a slow capture tool does not block a concurrent fast one",
      covers = List("pide_bridge#T1", "pide_bridge#T8")) {
    val slow = Future.fork(run("capture_slow"))
    val fast = run("capture_ok", JSON.Object("x" -> "hi"))

    assertEquals(fast, MCP_Session.Ok("got:hi"))
    assert(!slow.is_finished, "the slow capture tool finished before the fast reply arrived")

    val slow_result = slow.join
    assertEquals(slow_result, MCP_Session.Ok("slow done"))
  }

  spec_test("bridge: run_tool async -- concurrent capture tools do not cross outputs",
      covers = List("pide_bridge#T1")) {
    val slow = Future.fork(run("capture_slow"))
    val fast = run("capture_ok", JSON.Object("x" -> "hi"))
    val slow_result = slow.join

    (fast, slow_result) match {
      case (MCP_Session.Ok(fast_text), MCP_Session.Ok(slow_text)) =>
        assert(!fast_text.contains("slow done"), "fast result leaked the slow tool's output")
        assert(!slow_text.contains("got:hi"), "slow result leaked the fast tool's output")
      case other => fail("expected both calls to succeed: " + other.toString)
    }
  }

  test("bridge: run_tool async -- an erroring slow call still resolves its promise") {
    val slow = Future.fork(run("capture_err_only"))
    val fast = run("capture_ok", JSON.Object("x" -> "hi"))

    assertEquals(fast, MCP_Session.Ok("got:hi"))
    expect_error(slow.join, containing = "silent boom")
  }
}


/* The calls that ML runs, seen from the messages of the bridge.  The test writes the
   envelopes itself, so that it decides their order and their IDs.  A drain closes
   the bridge of the prover for good, so this suite has a session of its own. */
class MCP_Bridge_Routes_Tests
  extends MCP_Session_Suite(
    "MCP-Tools-Tests", "MCP_Tools_Tests", McpBridgeProfile.base) {
  spec_test("ML runs no cancelled call and acknowledges a drain after the last reply",
      covers = List("pide_bridge#T3", "pide_bridge#T6", "connection_kernel#T4")) {
    val pide = session.session
    val context = expect_ok(session.root_context(Tool_Context.detached))
    val root = session.current_root_selector().fold(failure => fail(failure.message), identity)

    /* replies of the bridge in the order of arrival: id, status and payload */
    val replies = Synchronized(List.empty[(String, String, String)])
    val announced = Synchronized(List.empty[String])
    val consumer = Session.Consumer[Prover.Message]("bridge routes test") {
      case message: Prover.Protocol_Output
          if Properties.get(message.properties, Markup.FUNCTION)
            .contains(PideBridgeV1.ResultFunction) =>
        YXML.parse_body(message.chunk) match {
          case List(XML.Elem(Markup(_, props), payload)) =>
            replies.change(_ :+ (Properties.get(props, "id").getOrElse(""),
              Properties.get(props, "status").getOrElse(""), XML.content(payload)))
          case _ =>
        }
      case message: Prover.Output if message.is_system =>
        announced.change(_ :+ XML.content(message.message))
      case _ =>
    }
    def send(outbound: PideTransport.Outbound): Unit =
      pide.protocol_command_raw(outbound.command, outbound.arguments)
    def call(id: String, tool: String, args: JSON.Object.T = JSON.Object.empty): Unit = {
      val operation = McpBridgeOperations.runTool(context, "MCP_Tools_Tests." + tool, args)
      send(PideBridgeV1.call(id, root, operation.name, operation.requestPayload))
    }
    def await_reply(id: String): (String, String) =
      replies.timed_access(_ => Some(Time.now() + Time.seconds(30)), all =>
        all.collectFirst({ case (`id`, status, text) => ((status, text), all) }))
      .getOrElse(fail("no reply for " + id + " in " + replies.value))

    pide.all_messages += consumer
    try {
      call("normal", "capture_announced", JSON.Object("x" -> "normal"))
      assertEquals(await_reply("normal")._1, "ok")
      assert(announced.value.exists(_.contains("announced normal")), announced.value.toString)

      /* the slow calls keep every worker busy, so the next call has to wait */
      val slow = List.tabulate(32)(i => "slow" + i)
      slow.foreach(call(_, "capture_slow"))
      call("cancelled", "capture_announced", JSON.Object("x" -> "cancelled"))
      send(PideBridgeV1.cancel("cancelled"))
      send(PideBridgeV1.cancel("cancelled"))
      slow.foreach(id => send(PideBridgeV1.cancel(id)))

      call("last", "capture_slow")
      send(PideBridgeV1.drain("drain1"))
      send(PideBridgeV1.drain("drain2"))
      call("late", "capture_announced", JSON.Object("x" -> "late"))
      await_reply("drain2")
      send(PideBridgeV1.drain("drain3"))
      await_reply("drain3")

      val (late, others) = replies.value.partition(_._1 == "late")
      assertEquals(others.map(reply => (reply._1, reply._2)),
        List("normal", "last", "drain1", "drain2", "drain3").map(id => (id, "ok")))
      assertEquals(late.map(_._2), List("protocol_error"))
      assert(late.head._3.contains("admission is closed"), late.toString)
      assert(!announced.value.exists(text =>
        text.contains("announced cancelled") || text.contains("announced late")),
        announced.value.toString)
    }
    finally pide.all_messages -= consumer
  }
}


class MCP_Bridge_Shutdown_Tests
  extends MCP_Session_Suite(
    "MCP-Tools-Tests", "MCP_Tools_Tests", McpBridgeProfile.base) {
  private var stopped = false

  override def afterAll(): Unit = if (!stopped) super.afterAll()

  spec_test("backend stop cancels every pending bridge and joins direct Scala work",
      covers = List("pide_bridge#T6", "connection_kernel#T4", "connection_kernel#T11", "connection_kernel#T12")) {
    val testTheory = expect_ok(session.root_context(Tool_Context.detached))
    val directStarted = new CountDownLatch(1)
    val direct = Future.fork(session.direct_cancellable(McpApplication.Cancellation.Never) {
      directStarted.countDown()
      Thread.sleep(5000)
      "unexpected completion"
    })
    assert(directStarted.await(10, TimeUnit.SECONDS), "direct fixture did not start")
    val started = "backend stop started"
    val pending = await_ml_started(started) {
      Future.fork(session.ml_run(Tool_Context.detached, "MCP_Tools_Tests.capture_slow_signal",
        JSON.Object("started" -> started), testTheory))
    }
    assert(!pending.is_finished && !direct.is_finished,
      "shutdown fixtures completed before backend stop")

    session.stop()
    stopped = true
    assert(pending.is_finished && direct.is_finished,
      "backend stop returned before pending work terminated")
    expect_error(pending.join, containing = "session stopped")
    assert(Exn.is_exn(direct.join_result), "direct work escaped backend stop")
  }
}

package isabelle.mcp

import isabelle._
import scala.language.unsafeNulls

import java.util.concurrent.{CountDownLatch, TimeUnit}
import scala.concurrent.duration.{Duration, DurationInt}
import scala.jdk.CollectionConverters._

import org.junit.runner.{Description, JUnitCore, Request}
import org.junit.runner.manipulation.Filter
import org.junit.runner.notification.{Failure => JUnit_Failure, RunListener}


/* configuration handed from the isabelle tool to the suites (the JUnit
   runner instantiates suites via their no-arg constructor, so a global
   is the only channel) */

object MCP_Test_Config {
  var options: Options = null
  var session_dirs: List[Path] = Nil
  var progress: Progress = new Progress
}


/* fake backend */

class Fake_Backend extends MCP_Backend {
  val fake_root_context = "isabelle://context/theory/MCP_Tools"
  def root_context(ctx: Tool_Context): MCP_Session.Result = MCP_Session.Ok(fake_root_context)
  var stopped = false
  var extra_ml_tools: List[MCP_Session.Tool_Row] = Nil
  /* (plans/builtin_activation) settable builtin activation section --
     empty by default, matching the AVAILABILITY FLOOR (no mirror
     registered -> scala serves the full builtin table); tests set this
     to (name, false) pairs to simulate a del'd mirror. */
  var builtin_activation: List[(String, Boolean)] = Nil
  var changed_handler: String => Unit = _ => ()
  override def set_changed_handler(handler: String => Unit): Unit =
    changed_handler = handler
  /* rows carry full internal names + schemas like the real bridge; the
     Handler's exposure() shortens "MCP_Tools.shout" to "shout" and
     resolves tools/call back to the internal name; the schemas expand
     into the mvp {input :: string} schema */
  def ml_tools(ctx: Tool_Context, context: String): MCP_Session.Tools_Reply = {
    val rows = MCP_Session.Tool_Row(
      "MCP_Tools.shout", "uppercase the input", "run",
      MCP_Session.Schema_Object(List(
        MCP_Session.Schema_Field("input", MCP_Session.Schema_String, "tool input", true))),
      MCP_Session.Tool_Annotations.default) :: extra_ml_tools
    val context_field = MCP_Session.Schema_Field(
      "context", MCP_Session.Schema_String,
      "Optional context URL; defaults to the startup root", false)
    MCP_Session.Tools_Reply(
      rows.map(row => row.copy(schema = row.schema match {
        case MCP_Session.Schema_Object(fields) => MCP_Session.Schema_Object(fields :+ context_field)
        case schema => schema
      })), builtin_activation)
  }
  def ml_run(ctx: Tool_Context, name: String, args: JSON.Object.T,
      context: String): MCP_Session.Result =
    if (name == "MCP_Tools.shout") {
      args.get("input") match {
        case Some(input: String) => MCP_Session.Ok(input.toUpperCase)
        case None => MCP_Session.Error("Missing required argument: input")
        case Some(_) => MCP_Session.Error("Argument input must be a string")
      }
    }
    else MCP_Session.Error("Unknown MCP tool " + quote(name))
  def check_context(ctx: Tool_Context, context: String): MCP_Session.Result =
    if (context.startsWith("isabelle://context/theory/")) MCP_Session.Ok(context)
    else MCP_Session.Error("Malformed MCP context locator " + quote(context))

  /* Addresses are opaque keys here: the fake resolves nothing, which is the
     point -- it stands in for the backend at the handler boundary, where the
     address is still just the string the client sent. */
  var loaded_theories: Set[String] = Set("Loaded")
  def verify(ctx: Tool_Context, file_path: String, expected_revision: String,
      show: Set[Verify_Report.Show]): MCP_Session.Result = {
    loaded_theories += file_path
    MCP_Session.Ok(file_path + ": ok")
  }

  /* The editing tools in miniature: one text per theory, held in memory, with
     the refusals that the real backend owes its caller -- the image tier, the
     read-before-edit rule, and the single-match rule. */
  var theory_texts: Map[String, String] =
    Map("Loaded" -> "theory Loaded\nimports Main\nbegin\nend\n")
  private def held(name: String): Option[String] = theory_texts.get(name)
  private def image_refusal(verb: String, name: String): Option[MCP_Session.Result] =
    if (name == "Image")
      Some(MCP_Session.Error("Cannot " + verb + " " + quote(name) +
        ": it is part of a heap image"))
    else None

  def read_theory(ctx: Tool_Context, file_path: String, offset: String,
      limit: String): MCP_Session.Result =
    image_refusal("read", file_path) getOrElse {
      held(file_path) match {
        case Some(text) => MCP_Session.Ok(MCP_Session.window_lines(text, offset, limit))
        case None => MCP_Session.Error("Cannot read " + quote(file_path) + ": no such theory")
      }
    }

  def edit_theory(ctx: Tool_Context, file_path: String, old_string: String,
      new_string: String, replace_all: Boolean, expected_revision: String): MCP_Session.Result =
    image_refusal("edit", file_path) getOrElse {
      if (old_string.isEmpty)
        MCP_Session.Error("Cannot edit " + quote(file_path) + ": old_string is empty")
      else held(file_path) match {
        case None => MCP_Session.Error("Cannot edit " + quote(file_path) + ": read it first")
        case Some(text) =>
          MCP_Session.match_offsets(text, old_string) match {
            case Nil =>
              MCP_Session.Error("Cannot edit " + quote(file_path) + ": old_string was not found")
            case offsets if offsets.length > 1 && !replace_all =>
              MCP_Session.Error("Cannot edit " + quote(file_path) + ": old_string matches " +
                offsets.length + " times")
            case offsets =>
              val edited =
                offsets.reverse.foldLeft(text) { case (acc, offset) =>
                  acc.substring(0, offset) + new_string +
                    acc.substring(offset + old_string.length)
                }
              theory_texts += (file_path -> edited)
              MCP_Session.Ok("Edited " + quote(file_path))
          }
      }
    }

  def write_theory(ctx: Tool_Context, file_path: String,
      content: String, expected_revision: String): MCP_Session.Result =
    image_refusal("write", file_path) getOrElse {
      val created = held(file_path).isEmpty
      theory_texts += (file_path -> content)
      loaded_theories += file_path
      MCP_Session.Ok((if (created) "Created " else "Wrote ") + quote(file_path))
    }
  def list_sessions_info(progress: Progress): MCP_Session.Result =
    MCP_Session.Ok("   session       chapter  heap  theories\n   HOL           main     ✓      42\n   HOL-Library   main     ✓      18")
  def list_theories_info(session: String, progress: Progress): MCP_Session.Result =
    MCP_Session.Ok("   theory name\n   HOL.Main\n   HOL.Nat")
  def search_sources(pattern: String, progress: Progress): MCP_Session.Result =
    MCP_Session.Ok("   matching source lines\n   HOL.Main:1: theory Main")
  def find_theories(pattern: String, progress: Progress): MCP_Session.Result =
    MCP_Session.Ok("   matching theories\n   HOL.Main")
  private val fake_doc_catalog: List[Doc_Catalog.Section] =
    List(Doc_Catalog.Section("Isabelle Reference Manuals",
      List(
        Doc_Catalog.Entry(
          "isar-ref", "The Isabelle/Isar Reference Manual", "Isar_Ref", Path.current),
        Doc_Catalog.Entry("NEWS", "NEWS", "plain", Path.current))))
  def doc_list(pattern: String, progress: Progress): MCP_Session.Result =
    MCP_Session.Ok(Doc_Catalog.render(fake_doc_catalog, pattern))

  def doc_read(name: String, section: String, lines: String, progress: Progress): MCP_Session.Result =
    MCP_Session.Ok("doc_read is not backed by " + getClass.getSimpleName)
  def stop(): Unit = stopped = true
}


/* plans/readiness A1: the strongest available form of "this code path
   does not depend on the backend" -- every method throws, so a test
   that drives Handler through it and still succeeds proves the claim
   by actually exercising the failure mode, not just by inspecting that
   Not_Ready/Failed carry no backend field. */
class Throwing_Backend extends MCP_Backend {
  private def boom: Nothing = throw new RuntimeException("backend touched unexpectedly")
  def root_context(ctx: Tool_Context): MCP_Session.Result = boom
  def ml_tools(ctx: Tool_Context, context: String): MCP_Session.Tools_Reply = boom
  def ml_run(ctx: Tool_Context, name: String, args: JSON.Object.T,
      context: String): MCP_Session.Result = boom
  def check_context(ctx: Tool_Context, context: String): MCP_Session.Result = boom
  def verify(ctx: Tool_Context, file_path: String, expected_revision: String,
    show: Set[Verify_Report.Show]): MCP_Session.Result = boom
  def read_theory(ctx: Tool_Context, file_path: String, offset: String,
    limit: String): MCP_Session.Result = boom
  def edit_theory(ctx: Tool_Context, file_path: String, old_string: String,
    new_string: String, replace_all: Boolean, expected_revision: String): MCP_Session.Result = boom
  def write_theory(ctx: Tool_Context, file_path: String,
    content: String, expected_revision: String): MCP_Session.Result = boom
  def list_sessions_info(progress: Progress): MCP_Session.Result = boom
  def list_theories_info(session: String, progress: Progress): MCP_Session.Result = boom
  def search_sources(pattern: String, progress: Progress): MCP_Session.Result = boom
  def find_theories(pattern: String, progress: Progress): MCP_Session.Result = boom
  def doc_list(pattern: String, progress: Progress): MCP_Session.Result = boom
  def doc_read(name: String, section: String, lines: String, progress: Progress): MCP_Session.Result = boom
  def stop(): Unit = boom
}


/* base suite: json access and jsonrpc/handler helpers over Fake_Backend */

abstract class MCP_Suite extends munit.FunSuite with MCP_Spec_Tests {

  /** The address every theory tool takes: the absolute path of a theory file
    * inside a fixture directory. */
  def thy_path(dir: Path, name: String): String =
    File.standard_path(dir + Path.basic(name + ".thy"))

  /** The revision in the reply of a theory tool. */
  def revision(reply: String): String =
    reply.linesIterator.find(_.startsWith("revision: "))
      .getOrElse(fail("no revision in " + reply)).stripPrefix("revision: ")

  /** Verify never loads: read the theory, then verify the revision it returned.
    * The context is only for verify, the read has no deadline. */
  def read_and_verify(backend: MCP_Backend, file_path: String,
      ctx: Tool_Context = Tool_Context.detached,
      show: Set[Verify_Report.Show] = Set.empty): MCP_Session.Result =
    backend.read_theory(Tool_Context.detached, file_path, "", "") match {
      case MCP_Session.Ok(text) => backend.verify(ctx, file_path, revision(text), show)
      case error => error
    }


  /* json access */

  def get(json: JSON.T, path: String*)(implicit loc: munit.Location): JSON.T =
    path.foldLeft(json)((j, field) =>
      JSON.value(j, field).getOrElse(
        fail("missing field " + quote(field) + " in " + JSON.Format(j))))

  def get_string(json: JSON.T, path: String*)(implicit loc: munit.Location): String =
    get(json, path*) match {
      case s: String => s
      case other => fail("not a string: " + JSON.Format(other))
    }

  def get_list(json: JSON.T, path: String*)(implicit loc: munit.Location): List[JSON.T] =
    get(json, path*) match {
      case l: List[_] => l
      case other => fail("not a list: " + JSON.Format(other))
    }


  /* jsonrpc requests against a fresh handler */

  def request(id: Option[Long], method: String, params: Option[JSON.Object.T]): JSON.T = {
    var obj = JSON.Object("jsonrpc" -> "2.0", "method" -> method)
    for (i <- id) obj += ("id" -> i)
    for (p <- params) obj += ("params" -> p)
    obj
  }

  private var next_id: Long = 0

  def rpc(method: String, params: JSON.Object.T = null,
      backend: MCP_Backend = new Fake_Backend)(implicit loc: munit.Location): JSON.T = {
    next_id += 1
    new MCP_Server.Handler(backend)
      .handle(request(Some(next_id), method, Option(params)))
      .getOrElse(fail("expected a reply to " + method))
  }

  def notification(method: String, params: JSON.Object.T = null,
      backend: MCP_Backend = new Fake_Backend): Option[JSON.T] =
    new MCP_Server.Handler(backend).handle(request(None, method, Option(params)))

  /* Like rpc(), but against a handler the caller owns. Context-locator
     selection is per-connection state, so its tests must reuse one handler. */
  def rpc_on(handler: MCP_Server.Handler, method: String, params: JSON.Object.T = null)
      (implicit loc: munit.Location): JSON.T = {
    next_id += 1
    handler.handle(request(Some(next_id), method, Option(params)))
      .getOrElse(fail("expected a reply to " + method))
  }

  def call_tool_on(handler: MCP_Server.Handler, name: String, args: JSON.Object.T)
      (implicit loc: munit.Location): JSON.T =
    rpc_on(handler, "tools/call", JSON.Object("name" -> name, "arguments" -> args))


  /* tools/list rows */

  def tool_row(name: String, backend: MCP_Backend = new Fake_Backend)
      (implicit loc: munit.Location): JSON.T = {
    val tools = get_list(rpc("tools/list", backend = backend), "result", "tools")
    tools.find(t => get_string(t, "name") == name)
      .getOrElse(fail(name + " missing from tools/list: " + tools.toString))
  }

  def required_args(row: JSON.T)(implicit loc: munit.Location): List[JSON.T] =
    get_list(row, "inputSchema", "required")

  def annotation(row: JSON.T, name: String)(implicit loc: munit.Location): JSON.T =
    get(row, "annotations", name)

  def property_type(row: JSON.T, prop: String)(implicit loc: munit.Location): String =
    get_string(row, "inputSchema", "properties", prop, "type")


  /* tools/call */

  def call_tool(name: String, args: JSON.Object.T,
      backend: MCP_Backend = new Fake_Backend)(implicit loc: munit.Location): JSON.T =
    rpc("tools/call", JSON.Object("name" -> name, "arguments" -> args), backend)

  def result_text(reply: JSON.T)(implicit loc: munit.Location): String =
    get_string(get_list(reply, "result", "content").head, "text")

  def assert_no_error(reply: JSON.T)(implicit loc: munit.Location): Unit =
    assert(JSON.value(get(reply, "result"), "isError").isEmpty,
      "unexpected isError: " + JSON.Format(reply))

  def assert_is_error(reply: JSON.T)(implicit loc: munit.Location): String = {
    assertEquals(JSON.value(get(reply, "result"), "isError"), Some(true),
      "expected isError: " + JSON.Format(reply))
    result_text(reply)
  }

}


abstract class MCP_Session_Suite(session_name: String, theory: String,
  bridgeProfile: McpBridgeProfile) extends MCP_Suite {
  override def munitTimeout: Duration = 10.minutes

  /** The states of the document lock and of the checks in the session. */
  protected val model_queue = new Model_Queue

  private var session0: MCP_Session = null
  def session: MCP_Session =
    if (session0 == null) fail("no PIDE session (beforeAll failed?)")
    else session0

  override def beforeAll(): Unit = {
    MCP_Test_Config.progress.echo(
      "Starting PIDE session " + session_name + " for " + getClass.getSimpleName + " ...")
    session0 =
      MCP_Session.start(MCP_Test_Config.options, session_name,
        MCP_Test_Config.session_dirs, theory, bridgeProfile,
        progress = MCP_Test_Config.progress, transitions = model_queue)
  }

  override def afterAll(): Unit = if (session0 != null) session0.stop()


  /* results */

  def expect_ok(result: MCP_Session.Result, clue: => String = "expected Ok")
      (implicit loc: munit.Location): String =
    result match {
      case MCP_Session.Ok(text) => text
      case MCP_Session.Error(msg) => fail(clue + " -- got error: " + msg)
    }

  def expect_error(result: MCP_Session.Result, containing: String = "")
      (implicit loc: munit.Location): String =
    result match {
      case MCP_Session.Error(msg) =>
        assert(msg.contains(containing),
          "error does not mention " + quote(containing) + ": " + msg)
        msg
      case MCP_Session.Ok(text) => fail("expected an error, got Ok: " + text)
    }


  /* Start ML work and wait until it runs: its first action must be
     Output.system_message with this text.  The text must be unique within the
     session, or the message of other work ends the wait. */
  def await_ml_started[A](text: String)(start: => A)(implicit loc: munit.Location): A = {
    val started = new CountDownLatch(1)
    val consumer = Session.Consumer[Prover.Output](text) { output =>
      if (output.is_system && XML.content(output.message) == text) started.countDown()
    }
    session.session.syslog_messages += consumer
    try {
      val result = start
      assert(started.await(10, TimeUnit.SECONDS), "ML work did not start: no message " + quote(text))
      result
    }
    finally session.session.syslog_messages -= consumer
  }


  /* poll until cond or deadline */
  def eventually(msg: => String, timeout: Time = Time.seconds(1.5))(cond: => Boolean)
      (implicit loc: munit.Location): Unit = {
    val deadline = Time.now() + timeout
    var ok = cond
    while (!ok && Time.now() < deadline) ok = cond
    assert(ok, msg)
  }

}


/* base suite for heap tests: raw ML evaluated by a fresh
   `isabelle ML_process` against a saved heap. fresh-process semantics
   are the point -- this is exactly the state a live mcp_server
   inherits from the heap, and the one environment build-time
   \<^assert> theories can never exercise (those run inside the
   building process). No Scala context:
   \<^scala>, protocol commands and PIDE snapshots need
   MCP_Session_Suite instead. a heap load costs seconds, so batch
   related assertions into one ml() call rather than one process per
   micro-check. */

abstract class MCP_Heap_Suite(logic: String) extends munit.FunSuite with MCP_Spec_Tests {
  override def munitTimeout: Duration = 10.minutes

  /* one-shot evaluation: result.ok iff source evaluates without
     exception (an ML error exits nonzero and prints "Exception- ...");
     stderr is merged into out */
  def ml(source: String): Process_Result =
    Isabelle_System.bash(
      "\"$ISABELLE_TOOL\" ML_process -r" +
        MCP_Test_Config.session_dirs.map(d => " -d " + File.bash_path(d)).mkString +
        " -l " + Bash.string(logic) +
        " -e " + Bash.string(source) +
        " -e " + Bash.string(Command_Line.ML_tool(Nil)))

  def ml_check(source: String, clue: => String = "ML evaluation failed")
      (implicit loc: munit.Location): String = {
    val result = ml(source)
    assert(result.ok, clue + "\n" + result.out)
    result.out
  }

  /* the common shape: one test = one ML snippet that must evaluate
     cleanly (use error/\<^assert> in the snippet for the checks) */
  def ml_test(name: String)(source: String): Unit =
    test(name) { ml_check(source) }
}


/* runner: munit suites through the JUnit4 core. Completion output is quiet;
   focused diagnosis can request each passing test explicitly. */

object MCP_Test_Runner {
  private def test_name(desc: Description): String =
    desc.getMethodName match {
      case null => desc.getDisplayName
      case name => name
    }

  def run(suites: List[Class[? <: munit.Suite]], name_filter: Option[String],
      progress: Progress, verbose: Boolean = false): Int = {
    val test_classes =
      suites.flatMap { cls =>
        cls.getDeclaredConstructor().newInstance().munitTests().map { test =>
          (cls.getName, test.name) -> MCP_Spec_Metadata.test_class(test)
        }
      }.toMap

    def classified_name(desc: Description): String = {
      val name = test_name(desc)
      val test_class = test_classes.getOrElse((desc.getClassName, name),
        MCP_Spec_Metadata.Functional)
      "[" + test_class + "] " + name
    }

    /* drop suites with no matching test up front: filtering a runner
       down to zero tests is a JUnit error, not an empty run */
    var selected_test_keys = Set.empty[(String, String)]
    val selected =
      name_filter match {
        case None => suites
        case Some(pattern) =>
          suites.filter { cls =>
            val matches =
              cls.getDeclaredConstructor().newInstance().munitTests()
                .filter(MCP_Spec_Metadata.matches(_, pattern))
            selected_test_keys ++= matches.map(test => (cls.getName, test.name))
            matches.nonEmpty
          }
      }
    if (selected.isEmpty) { progress.echo("no tests match"); return 0 }

    val core = new JUnitCore
    core.addListener(new RunListener {
      private var failed = Set.empty[String]
      override def testFailure(failure: JUnit_Failure): Unit = {
        failed += failure.getDescription.getDisplayName
        progress.echo_error_message(
          "FAIL " + classified_name(failure.getDescription) + "\n" + failure.getMessage)
      }
      override def testFinished(desc: Description): Unit =
        if (verbose && !failed(desc.getDisplayName))
          progress.echo("PASS " + classified_name(desc))
    })

    var req = Request.classes(selected*)
    for (pattern <- name_filter) {
      req = req.filterWith(new Filter {
        override def shouldRun(desc: Description): Boolean =
          (desc.isTest && selected_test_keys((desc.getClassName, test_name(desc)))) ||
            desc.getChildren.asScala.exists(shouldRun)
        override def describe(): String = "name or plan link contains " + quote(pattern)
      })
    }
    core.run(req).getFailureCount
  }
}

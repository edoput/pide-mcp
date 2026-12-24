/*  Title:      mcp_test/src/mcp_prover_death_tests.scala

The start of a real prover, and its end when nobody stopped it.
*/

package isabelle.mcp

import isabelle._
import isabelle.document.MCP_Pide_Resources
import isabelle.mcp.application.McpApplication

import scala.concurrent.duration.{Duration, DurationInt}


class MCP_Prover_Death_Tests extends MCP_Suite {
  override def munitTimeout: Duration = 10.minutes

  private val rc = 42

  /** The prover ends as if it died: PIDE did not ask for it. */
  private def end_prover(session: Session): Unit =
    session.protocol_command("Prover.stop", XML.Encode.int(rc))

  private def resources(): MCP_Pide_Resources =
    MCP_Pide_Resources.make(MCP_Test_Config.options, "MCP-Tools",
      session_dirs = MCP_Test_Config.session_dirs, progress = MCP_Test_Config.progress)

  override def beforeAll(): Unit =
    MCP_Session.build(MCP_Test_Config.options, "MCP-Tools", MCP_Test_Config.session_dirs,
      MCP_Test_Config.progress)

  spec_test("the death of the prover is reported once, and a normal stop is not",
      covers = List("server_state#T10")) {
    for (dies <- List(true, false)) {
      val first = Future.promise[Unit]
      val reported = Synchronized(List.empty[Int])
      val session = resources().start_session(progress = MCP_Test_Config.progress,
        prover_died = { exit =>
          reported.change(exit.rc :: _)
          if (!first.is_finished) first.fulfill(())
        })
      if (dies) { end_prover(session); first.join }
      /* The stop returns after the consumers have seen every phase. */
      session.stop()
      assertEquals(reported.value, if (dies) List(rc) else Nil)
    }
  }

  spec_test("after the death verify gives its error, and the stop does not wait",
      covers = List("server_state#T10")) {
    val exit = Future.promise[Int]
    val session = MCP_Session.boot(MCP_Test_Config.options, "MCP-Tools",
      MCP_Test_Config.session_dirs, "MCP_Tools", McpBridgeProfile.base,
      MCP_Test_Config.progress, prover_died = result => exit.fulfill(result.rc))
    try {
      Isabelle_System.with_tmp_dir("prover-death") { dir =>
        val file = dir + Path.basic("After_Death.thy")
        File.write(file, "theory After_Death imports Pure begin end\n")
        val application =
          McpApplication.isabelle(() => McpApplication.Ready(session), "MCP-Tools", Nil, "MCP_Tools")
        def call(name: String, args: (String, String)*): McpApplication.Outcome =
          application.execute(McpApplication.Operation.ToolsCall(name,
            JSON.Object((("file_path" -> file.implode) :: args.toList)*)), Tool_Context.detached)
        val read = call("read_theory") match {
          case McpApplication.Outcome.Result(value) => get(value, "content").toString
          case other => fail(other.toString)
        }
        val revision = "sha256:[0-9a-f]{64}".r.findFirstIn(read).getOrElse(fail(read))

        end_prover(session.session)
        assertEquals(exit.join, rc)
        /* PIDE announces the phase just before it stores it. */
        while (!session.session.phase.isInstanceOf[Session.Terminated]) Thread.onSpinWait()

        assertEquals(call("verify", "expected_revision" -> revision),
          McpApplication.Outcome.Failed(McpApplication.prover_died(rc)))
      }
    }
    finally {
      val start = Time.now()
      session.stop()
      val time = Time.now() - start
      assert(time < Time.seconds(8), "the stop took " + time.message)
    }
  }

  spec_test("a prover that is not up within the limit is a failed start",
      covers = List("server_state#T10")) {
    val reported = Synchronized(List.empty[Int])
    val problem = intercept[RuntimeException] {
      resources().start_session(progress = MCP_Test_Config.progress,
        start_limit = Time.ms(1), prover_died = exit => reported.change(exit.rc :: _))
    }
    assert(Exn.message(problem).contains("did not start within 0.001s"), Exn.message(problem))
    assertEquals(reported.value, Nil)
  }
}

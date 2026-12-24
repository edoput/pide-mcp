/*  Title:      mcp_test/src/mcp_prover_death_tests.scala

The start of a real prover, and its end when nobody stopped it.
*/

package isabelle.mcp

import isabelle._
import isabelle.document.MCP_Pide_Resources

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

/*  Title:      mcp_test/src/mcp_server_state_tests.scala

The states of the server process, read back from a JFR recording of the changes.
*/

package isabelle.mcp

import isabelle._

import java.nio.file.Files
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import scala.jdk.CollectionConverters._
import scala.language.unsafeNulls


class MCP_Server_State_Tests extends MCP_Suite {
  private case class Change(old_state: String, new_state: String, detail: String, exit_code: Int)

  private def record(body: => Unit): List[Change] = {
    val file = Files.createTempFile("server-state", ".jfr")
    val recording = new Recording()
    try {
      recording.enable(classOf[ServerStateEvent])
      recording.start()
      body
      recording.dump(file)
      RecordingFile.readAllEvents(file).asScala.toList.sortBy(_.getStartTime).map { event =>
        assert(!event.getDuration("timeInOldState").isNegative)
        Change(event.getString("oldState"), event.getString("newState"),
          event.getString("detail"), event.getInt("exitCode"))
      }
    }
    finally { recording.close(); Files.delete(file) }
  }

  private def warnings(body: Progress => Unit): List[String] = {
    var result = List.empty[String]
    body(new Progress {
      override def output(messages: Progress.Output): Unit =
        result = result ::: messages.map(_.message.text)
    })
    result
  }

  spec_test("a normal session records each stage once, then ready, quitting and stopped",
      covers = List("server_state#T1")) {
    val backend = new Fake_Backend
    val changes = record {
      val startup = new MCP_Server.Startup_Readiness("configuration")
      startup.step("configuration") { () }
      startup.enter("prover startup")
      assert(startup.publish_ready(backend))
      startup.enter("too late")
      startup.quit(Quit_Cause.Input_Closed)
      startup.quit(Quit_Cause.Interrupted)
      assertEquals(startup.readiness, MCP_Server.Ready(backend),
        "a request in flight lost its backend")
      startup.stop_backend()
      startup.stopped(0)
    }
    assert(backend.stopped)
    assertEquals(changes, List(
      Change("", "Starting", "configuration", -1),
      Change("Starting", "Starting", "prover startup", -1),
      Change("Starting", "Ready", "", -1),
      Change("Ready", "Quitting", "input closed", -1),
      Change("Quitting", "Stopped", "", 0)))
  }

  spec_test("a failed start stays visible until the server quits",
      covers = List("server_state#T2")) {
    val backend = new Fake_Backend
    val changes = record {
      val startup = new MCP_Server.Startup_Readiness("root processing")
      val problem = startup.fail(ERROR("bad root"))
      assertEquals(problem.stage, "root processing")
      startup.enter("too late")
      assert(!startup.publish_ready(backend))
      assertEquals(startup.readiness, MCP_Server.Failed(problem))
      startup.quit(Quit_Cause.Input_Closed)
      startup.stopped(0)
    }
    assert(backend.stopped)
    assertEquals(changes, List(
      Change("", "Starting", "root processing", -1),
      Change("Starting", "Start failed", "", -1),
      Change("Start failed", "Quitting", "input closed", -1),
      Change("Quitting", "Stopped", "", 0)))
  }

  spec_test("a start that fails while the server quits still reports its stage",
      covers = List("server_state#T3")) {
    val changes = record {
      val startup = new MCP_Server.Startup_Readiness("prover startup")
      startup.quit(Quit_Cause.Input_Closed)
      assertEquals(startup.fail(ERROR("killed")).stage, "prover startup")
      startup.stopped(0)
    }
    assertEquals(changes.map(_.new_state), List("Starting", "Quitting", "Stopped"))
  }

  spec_test("a recording that cannot start or be saved gives one warning and no exception",
      covers = List("server_state#T4")) {
    Isabelle_System.with_tmp_file("not-a-directory") { file =>
      val start = warnings(progress =>
        assertEquals(MCP_Recording.start(file + Path.basic("sub"), progress), None))
      assertEquals(start.length, 1, start.toString)
      assert(start.head.contains("cannot start the JFR recording"), start.head)
    }

    Isabelle_System.with_tmp_dir("recordings") { dir =>
      val gone = dir + Path.basic("gone")
      val save = warnings { progress =>
        val recording = MCP_Recording.start(gone, progress).getOrElse(fail("no recording"))
        Isabelle_System.rm_tree(gone)
        recording.save()
      }
      assertEquals(save.length, 1, save.toString)
      assert(save.head.contains("cannot save the JFR recording"), save.head)
    }
  }

  spec_test("a saved recording is one new file with the changes",
      covers = List("server_state#T4")) {
    Isabelle_System.with_tmp_dir("recordings") { dir =>
      val messages = warnings { progress =>
        val recording = MCP_Recording.start(dir, progress).getOrElse(fail("no recording"))
        new MCP_Server.Startup_Readiness("configuration")
        recording.save()
        assertEquals(File.read_dir(dir), List(recording.file.file_name))
        val events = RecordingFile.readAllEvents(recording.file.java_path).asScala.toList
        assertEquals(events.map(_.getEventType.getName), List("isabelle.mcp.ServerState"))
      }
      assertEquals(messages, Nil)
    }
  }

  spec_test("only old recordings that no server uses are deleted",
      covers = List("server_state#T6")) {
    def name(day: Int): String = "mcp-202001" + "%02d".format(day) + "-120000-000-149.jfr"
    Isabelle_System.with_tmp_dir("recordings") { dir =>
      def touch(name: String): Unit = File.write(dir + Path.basic(name), "")
      val others = List("notes.txt", "mcp-old.jfr", "x" + name(1), name(1) + ".bak")
      (others ::: (1 to 5).toList.map(name)).foreach(touch)
      Isabelle_System.make_directory(dir + Path.basic(name(6)))

      val messages = warnings { progress =>
        /* The clock of this server is later than the names of the other files. */
        val recording = MCP_Recording.start(dir, progress).getOrElse(fail("no recording"))
        val own = recording.file.file_name
        MCP_Recording.prune(dir, progress, max_files = 3)
        assertEquals(File.read_dir(dir).toSet, (own :: name(6) :: name(5) :: name(4) :: others).toSet)
        MCP_Recording.prune(dir, progress, max_files = 0)
        assertEquals(File.read_dir(dir).toSet, (own :: name(6) :: others).toSet,
          "the file of a running server was deleted")
        recording.save()
        MCP_Recording.prune(dir, progress, max_files = 0)
        assertEquals(File.read_dir(dir).toSet, (name(6) :: others).toSet)
      }
      assertEquals(messages, Nil)
    }
  }

  spec_test("a failed delete gives one warning and does not stop the others",
      covers = List("server_state#T6")) {
    Isabelle_System.with_tmp_dir("recordings") { dir =>
      val names = List(1, 2, 3).map(day => "mcp-2020010" + day + "-120000-000-149.jfr")
      names.foreach(name => File.write(dir + Path.basic(name), ""))
      names.drop(1).foreach(name => (dir + Path.basic(name)).file.setWritable(false))
      val messages = warnings(MCP_Recording.prune(dir, _, max_files = 0))
      assertEquals(File.read_dir(dir).sorted, names.drop(1))
      assertEquals(messages.length, 1, messages.toString)
      assert(messages.head.contains("cannot delete an old file of the JFR recording"), messages.head)
    }
  }
}

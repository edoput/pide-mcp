/*  Title:      mcp_test/src/mcp_source_search_tests.scala

The grep/find split: search_sources matches source TEXT, find_theories matches
NAMES. Each test proves the tool is not the other one.
*/

package isabelle.mcp

import isabelle._
import scala.language.unsafeNulls


class MCP_Source_Search_Tests extends MCP_Suite {

  private val catalogue: Source_Search.Catalogue =
    Map(
      "HOL.Nat" -> ("HOL", Path.explode("~~/src/HOL/Nat.thy")),
      "HOL.List" -> ("HOL", Path.explode("~~/src/HOL/List.thy")),
      "Draft.Forall_Fixture" -> ("Draft", Path.explode("~~/Draft/Forall_Fixture.thy")))

  private val sources: Map[String, String] =
    Map(
      "Nat.thy" -> "theory Nat\nimports Main\nbegin\nlemma succ_pos: True\nend\n",
      "List.thy" -> "theory List\nimports Nat\nbegin\nlemma append_Nil: True\nend\n",
      "Forall_Fixture.thy" ->
        "theory Forall_Fixture\nbegin\nlemma all_intro: \"\\<forall>x. P x\"\nend\n")

  private def read(path: Path): String =
    sources.getOrElse(path.base.implode, error("no fixture source for " + path))

  private def grep(pattern: String): String =
    Source_Search.search_sources(catalogue, pattern, read)

  private def find(pattern: String): String =
    Source_Search.find_theories(catalogue, pattern)


  /* find_theories -- the name half */

  spec_test("find_theories reports sorted session-qualified names",
      covers = List("find_theories#T1")) {
    val out = find("HOL.")
    val names = split_lines(out).drop(1).map(_.trim)
    assertEquals(names, List("HOL.List", "HOL.Nat"))
  }

  spec_test("find_theories with no matching name is a successful no-matches report",
      covers = List("find_theories#T2")) {
    assert(find("Nonexistent").contains("no matches"))
  }

  spec_test("find_theories sees every catalogue entry",
      covers = List("find_theories#T3")) {
    val out = find(".")
    for (name <- catalogue.keys) assert(out.contains(name), "missing " + name)
  }

  spec_test("find_theories matches literal substrings, not regexes",
      covers = List("find_theories#T4")) {
    assert(find("HOL.N").contains("HOL.Nat"))
    /* "." is literal here; as a regex "H.L" would match "HOL" */
    assert(find("H.L").contains("no matches"))
  }

  spec_test("find_theories with an empty pattern reports no matches",
      covers = List("find_theories#T5")) {
    assert(find("").contains("no matches"))
  }

  spec_test("find_theories ignores source content: it is not search_sources",
      covers = List("find_theories#T7")) {
    /* "append_Nil" appears in HOL.List's SOURCE and in no theory NAME. The two
       tools must disagree about it, in opposite directions. */
    assert(grep("append_Nil").contains("HOL.List"),
      "search_sources should match the source token")
    assert(find("append_Nil").contains("no matches"),
      "find_theories must not match a token that exists only in a source")
  }


  /* search_sources -- the content half */

  spec_test("search_sources reports theory, line number and the matching line",
      covers = List("search_sources#T1")) {
    val hits = split_lines(grep("append_Nil")).drop(1).map(_.trim)
    assertEquals(hits, List("HOL.List:4: lemma append_Nil: True"))
  }

  spec_test("search_sources with no matching content is a successful no-matches report",
      covers = List("search_sources#T2")) {
    assert(grep("no_such_token").contains("no matches"))
  }

  /* Assert the READS, not the hits: a pattern that matches everything would
     pass while proving only that output appeared. A non-matching pattern also
     prevents the lazy iterator from short-circuiting. */
  spec_test("search_sources reads every catalogue entry's source",
      covers = List("search_sources#T3")) {
    var read_paths = Set.empty[String]
    Source_Search.search_sources(catalogue, "no_such_token",
      { p => read_paths += p.base.implode; read(p) })
    assertEquals(read_paths, catalogue.values.map(_._2.base.implode).toSet)
  }

  spec_test("search_sources matches literal substrings, not regexes",
      covers = List("search_sources#T4")) {
    assert(grep("succ_pos").contains("HOL.Nat"))
    assert(grep("succ.pos").contains("no matches"))
  }

  spec_test("search_sources with an empty pattern reads no source at all",
      covers = List("search_sources#T5")) {
    var reads = 0
    val out = Source_Search.search_sources(catalogue, "", { p => reads += 1; read(p) })
    assert(out.contains("no matches"))
    assertEquals(reads, 0)
  }

  /* The server decodes symbols on output, so a term the agent copies out of an
     earlier reply comes back in Unicode while the source holds \<forall>. */
  spec_test("a Unicode pattern matches the \\<symbol> form stored in sources",
      covers = List("search_sources#T7")) {
    assert(grep("∀x. P x").contains("Draft.Forall_Fixture"),
      "Unicode pattern did not reach the encoded source form")
    assert(grep("\\<forall>x. P x").contains("Draft.Forall_Fixture"),
      "encoding must be idempotent for input already in symbol form")
  }

  spec_test("search_sources ignores theory names: it is not find_theories",
      covers = List("search_sources#T8")) {
    /* "Draft" is the session qualifier in the theory NAME and appears in no
       source. The two tools must disagree about it, in opposite directions. */
    assert(find("Draft").contains("Draft.Forall_Fixture"),
      "find_theories should match the name qualifier")
    assert(grep("Draft").contains("no matches"),
      "search_sources must not match a token that exists only in the name")
  }

  spec_test("search_sources bounds its output and says it truncated",
      covers = List("search_sources#T9")) {
    val many = (1 to Source_Search.match_limit + 50).map(i => s"lemma l$i: True").mkString("\n")
    val big: Source_Search.Catalogue =
      Map("Draft.Big" -> ("Draft", Path.explode("~~/Draft/Big.thy")))
    val out = Source_Search.search_sources(big, "lemma", _ => many)
    val body = split_lines(out).drop(1)
    assertEquals(body.count(_.contains("Draft.Big:")), Source_Search.match_limit)
    assert(out.contains("truncated"), "bounded output must say it truncated")
  }

  test("an unreadable source is skipped rather than failing the whole search") {
    val out = Source_Search.search_sources(catalogue, "append_Nil",
      { p => if (p.base.implode == "Nat.thy") error("unreadable") else read(p) })
    assert(out.contains("HOL.List"), "one bad path hid the remaining matches")
  }

  test("source search stops before reading another file after interruption") {
    var reads = 0
    try {
      val result =
        try Exn.capture {
          Source_Search.search_sources(catalogue, "absent", _ => {
            reads += 1
            Thread.currentThread().interrupt()
            "no matching text"
          }, progress = Tool_Context.detached.progress)
        }
        catch { case exn: Throwable if Exn.is_interrupt(exn) => Exn.Exn[String](exn) }
      assert(Exn.is_interrupt_exn(result))
      assertEquals(reads, 1)
    }
    finally { Thread.interrupted() }
  }

  test("source search propagates interrupted file IO instead of skipping it") {
    var reads = 0
    val result =
      try Exn.capture {
        Source_Search.search_sources(catalogue, "absent", _ => {
          reads += 1
          throw new java.nio.channels.ClosedByInterruptException
        })
      }
      catch { case exn: Throwable if Exn.is_interrupt(exn) => Exn.Exn[String](exn) }
    assert(Exn.is_interrupt_exn(result))
    assertEquals(reads, 1)
  }
}

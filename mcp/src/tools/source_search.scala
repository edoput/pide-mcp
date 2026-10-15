/*  Title:      mcp/src/tools/source_search.scala

Implementations of search_sources (grep over theory source text) and
find_theories (find over theory names).

Both are pure functions of the theory catalogue, with file reading injected, so
they are exercised deterministically at the scala-unit layer rather than only
through a live session.
*/

package isabelle.mcp

import isabelle._

import scala.util.control.NonFatal


object Source_Search {
  /* theory long name -> (session name, source path), as MCP_Session.theory_map
     supplies it */
  type Catalogue = Map[String, (String, Path)]

  val match_limit: Int = 200

  /* find: locate theories by NAME substring. */
  def find_theories(catalogue: Catalogue, pattern: String, progress: Progress = new Progress): String = {
    progress.expose_interrupt()
    val matches =
      if (pattern.isEmpty) Nil
      else catalogue.keys.filter(name => { progress.expose_interrupt(); name.contains(pattern) }).toList.sorted
    val header = "   matching theories"
    if (matches.isEmpty) header + " (no matches)"
    else header + "\n" + matches.map("   " + _).mkString("\n")
  }

  /* grep: substring match over theory source TEXT.

     The pattern is Symbol.encode'd first. The server decodes symbols on output
     (MCP_Server), so a term read out of an earlier reply reaches the agent as
     Unicode while sources on disk hold the \<forall> form; without encoding, a
     term copied straight from a reply would silently match nothing. Encoding is
     idempotent for input already in symbol form.

     Reading is lazy: once match_limit+1 hits are in hand no further file is
     opened. A pattern with few or no matches still reads every known source,
     which is the honest cost of grep without an index. An unreadable file is
     skipped rather than failing the search, so one bad path in a large
     catalogue cannot hide every other match. */
  def search_sources(
    catalogue: Catalogue,
    pattern: String,
    read: Path => String = path => File.read(path),
    progress: Progress = new Progress
  ): String = {
    progress.expose_interrupt()
    val encoded = Symbol.encode(pattern)
    val hits =
      if (encoded.isEmpty) Nil
      else {
        catalogue.toList.sortBy(_._1).iterator.flatMap({ case (theory, (_, path)) =>
          progress.expose_interrupt()
          val lines =
            try split_lines(read(path))
            catch {
              case _: java.nio.channels.ClosedByInterruptException => throw Exn.Interrupt()
              case NonFatal(_) => Nil
            }
          for {
            (line, i) <- lines.iterator.zipWithIndex
            if { progress.expose_interrupt(); line.contains(encoded) }
          } yield theory + ":" + (i + 1) + ": " + line.trim
        }).take(match_limit + 1).toList
      }
    val header = "   matching source lines"
    if (hits.isEmpty) header + " (no matches)"
    else {
      val shown = hits.take(match_limit)
      val more =
        if (hits.length > match_limit)
          List("   ... (truncated at " + match_limit + " matches)")
        else Nil
      (header :: shown.map("   " + _) ::: more).mkString("\n")
    }
  }
}

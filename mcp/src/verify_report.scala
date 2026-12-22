/*  Title:      mcp/src/verify_report.scala

The reply text of the verify tool.  Everything here is a function of the await
result and of what the caller asked for: nothing waits, touches the document or
talks to the prover, so the report can be read and changed apart from the
verification that feeds it.

Each command gives at most one entry.  Its end state decides how the entry
reads, and its group together with the request decides if there is one.  Both
decisions are the fixed tables below.
*/

package isabelle.mcp

import isabelle._
import isabelle.document._


object Verify_Report {
  /* what the caller can ask for, in addition to the problems */

  enum Show { case warnings, diagnostics, output }

  val show_words: List[String] = Show.values.toList.map(_.toString)

  def parse_show(words: List[String]): Set[Show] =
    words.map(word =>
      Show.values.find(_.toString == word).getOrElse(
        error("Bad argument show: unknown word " + quote(word) +
          ", expected " + commas_quote(show_words)))).toSet


  /* the end state of a command: semantics/command.scxml */

  enum State { case unprocessed, running, failed, warned, finished }

  /** The first state that holds, in the order of Document_Status.Node_Status. */
  private def end_state(status: Document_Status.Command_Status): State =
    if (status.is_running) State.running
    else if (status.is_failed) State.failed
    else if (status.is_warned) State.warned
    else if (status.is_finished) State.finished
    else State.unprocessed

  private val problems: Map[State, String] =
    Map(
      State.running -> "unfinished",
      State.failed -> "error",
      State.warned -> "warning")


  /* the group of a command: what it can do to a theory */

  enum Group { case theory, proof, diagnostic }

  private val groups: Map[String, Group] =
    (Keyword.theory.toList.map(_ -> Group.theory) :::
      Keyword.proof.toList.map(_ -> Group.proof) :::
      Keyword.diag.toList.map(_ -> Group.diagnostic)).toMap

  /** Whatever is neither proof nor diagnostic counts as theory, for example a
    * section heading or text that is not a command: no warning is unreachable. */
  private def group_of(command: Command): Group =
    command.span.kind.keyword_kind.flatMap(groups.get).getOrElse(Group.theory)


  /* which commands are shown */

  private val always_shown: Set[State] = Set(State.running, State.failed)

  /** The word that asks for the ended commands of a group.  A rule for one single
    * command goes before this table. */
  private val shown_by: Map[(Group, State), Show] =
    Map(
      (Group.theory, State.warned) -> Show.warnings,
      (Group.proof, State.warned) -> Show.warnings,
      (Group.diagnostic, State.warned) -> Show.diagnostics,
      (Group.diagnostic, State.finished) -> Show.diagnostics,
      (Group.theory, State.finished) -> Show.output,
      (Group.proof, State.finished) -> Show.output)

  /** Skip_Proof.report leaves this markup and no message.  Other "bad" markup,
    * for example of a failed proof, has another text or none. */
  private def is_placeholder(command: Command, states: List[Command.State]): Boolean =
    states.exists(st =>
      st.markup(Command.Markup_Index.markup).cumulate[Boolean](
        command.range, false, Markup.Elements(Markup.BAD),
        { case (_, Text.Info(_, elem)) =>
            if (XML.content(elem.body) == "Skipped proof") Some(true) else None
        }).exists(_.info))

  /** The automatic tools (src/Tools/try.ML) attach what they find to the command
    * that states the goal.  Other commands use this kind for ordinary output. */
  private def is_hint(command: Command, states: List[Command.State]): Boolean =
    command.span.is_keyword_kind(Keyword.theory_goal) &&
      states.exists(_.results.iterator.exists({ case (_, msg) => Protocol.is_information(msg) }))


  /* writing */

  private val indent = "    "

  private def at_line_start(buffer: java.lang.StringBuilder): Boolean =
    buffer.length == 0 || buffer.charAt(buffer.length - 1) == '\n'

  private def new_line(buffer: java.lang.StringBuilder): Unit =
    if (!at_line_start(buffer)) buffer.append('\n')

  /** The text as the prover wrote it, with its further lines indented. */
  private def write_messages(
    buffer: java.lang.StringBuilder, results: Command.Results
  ): Unit = {
    val start = buffer.length
    for ((_, message) <- results.iterator) {
      var separate = buffer.length > start
      XML.traverse_text[Unit](List(message), (), (_, text) =>
        for (c <- text) {
          if (separate) { new_line(buffer); separate = false }
          if (c != '\n' && at_line_start(buffer)) buffer.append(indent)
          buffer.append(c)
        })
    }
  }

  /** The words alone when there is no text, and nothing when there are no words. */
  private def write_entry(
    buffer: java.lang.StringBuilder, entry: Entry, results: Command.Results
  ): Unit = {
    val begin = buffer.length
    new_line(buffer)
    buffer.append("  line ").append(entry.line).append(" (").append(entry.name)
    for (problem <- entry.problems) buffer.append(", ").append(problem)
    buffer.append(")")
    val head = buffer.length
    buffer.append(": ")
    val text = buffer.length
    write_messages(buffer, results)
    if (buffer.length == text) buffer.setLength(if (entry.problems.isEmpty) begin else head)
  }


  /* commands */

  /** What was decided about a command that ended or is running, shown or not. */
  sealed case class Entry(
    line: Int,
    name: String,
    group: Group,
    state: State,
    problems: List[String],
    shown: Boolean)

  /** Decide about one command, and write its entry when it is shown.  No text is
    * built for a command that is not.  None: the prover has not started it. */
  def command(
    buffer: java.lang.StringBuilder,
    command: Command,
    start: Token.Pos,
    states: List[Command.State],
    show: Set[Show]
  ): Option[Entry] = {
    val status =
      Document_Status.Command_Status.merge(states.iterator.map(_.document_status))
    val state = end_state(status)
    if (state == State.unprocessed) None
    else {
      val group = group_of(command)
      val placeholder = state != State.running && is_placeholder(command, states)
      val hint = is_hint(command, states)
      val problem =
        if (state == State.failed && status.is_canceled && !states.exists(_.results.failed))
          Some("canceled")
        else problems.get(state)
      val shown =
        always_shown(state) || placeholder || hint ||
          shown_by.get((group, state)).exists(show)

      val entry =
        Entry(
          line = command.span.keyword_pos(start).line,
          name = command.span.kind.toString,
          group = group,
          state = state,
          problems =
            (if (placeholder) List("placeholder") else Nil) :::
            (if (hint) List("hint") else Nil) ::: problem.toList,
          shown = shown)
      if (shown) write_entry(buffer, entry, Command.State.merge_results(states))
      Some(entry)
    }
  }

  /** The entries of the given commands of one theory. */
  def commands(
    buffer: java.lang.StringBuilder,
    awaited: MCP_Document_Models.Await_Result,
    commands: Iterator[(Command, Token.Pos)],
    show: Set[Show]
  ): List[Entry] =
    commands.flatMap({ case (cmd, start) =>
      command(buffer, cmd, start, awaited.state.command_states(awaited.version, cmd), show)
    }).toList


  /* verdicts */

  /* A theory counts as verified only when nothing failed AND it consolidated.
     Nothing failed is also true of a theory that never ran, so that half alone
     would report an unchecked theory as verified.
     "incomplete" is kept distinct from "error": the first means we stopped
     waiting, the second means the prover rejected something. */
  private def node_verdict(status: Document_Status.Node_Status): String =
    if (!status.consolidated) "incomplete"
    else if (status.ok) "ok"
    else "error"

  private def node_verified(status: Document_Status.Node_Status): Boolean =
    status.ok && status.consolidated

  def verified(awaited: MCP_Document_Models.Await_Result): Boolean =
    awaited.nodes.forall({ case (_, status) => node_verified(status) })


  /* reply */

  /* The buffer keeps at most this many characters between two calls. */
  private val max_retained = 256 * 1024

  /** The full reply: the revision line of the text that was checked, then one
    * verdict with its entries per node.
    *
    * The buffer belongs to the caller, who holds the document lock.  Only its
    * memory outlives the call. */
  def text(
    buffer: java.lang.StringBuilder,
    awaited: MCP_Document_Models.Await_Result,
    revision_line: String,
    show: Set[Show]
  ): String = {
    buffer.setLength(0)
    buffer.append(revision_line)
    for ((node_name, status) <- awaited.nodes) {
      new_line(buffer)
      buffer.append(node_name.theory).append(": ").append(node_verdict(status))
      commands(buffer, awaited,
        Document.Node.Commands.starts_pos(
          awaited.version.nodes(node_name).commands.iterator,
          Token.Pos.file(node_name.node)),
        show)
    }
    val reply = buffer.toString
    if (buffer.capacity > max_retained) {
      buffer.setLength(0)
      buffer.trimToSize()
    }
    reply
  }
}

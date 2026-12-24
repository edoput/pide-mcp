/*  Title:      mcp/src/mcp_document_models.scala

The collection of document models the server owns.

A theory the agent addresses is modelled along with every source theory it
imports, transitively, stopping where the heap image takes over -- so editing a
base theory is incremental for the theories above it too.  Image theories are not
modelled: they belong to the prover, not to the document.

The server owns every source theory it models: it holds the text, it is the only
writer of the document, and the file is kept in step with what it holds.  Sole
ownership is what the incremental path requires, since an edit is applied by
position and does not verify what it deletes, so a second owner computing edits
against its own copy would make them land on text that had moved
(plans/edit_theory INV1).

This file also carries the two things that ownership brings with it: pushing the
accumulated edits, and waiting for the prover to say what it made of them.
*/

package isabelle.document

import isabelle._
import isabelle.document.Check_Transitions.{Commands, Stop}

import scala.annotation.tailrec


object MCP_Document_Models {
  private[isabelle] def recovery_ready(stopped: Boolean,
      statuses: List[Document_Status.Node_Status]): Boolean =
    !stopped && statuses.nonEmpty && statuses.forall(status => status.ok && status.consolidated)

  /** A node's status once the wait has stopped, per node in the closure. */
  final class Await_Result private[MCP_Document_Models](
    val state: Document.State,
    val version: Document.Version,
    val nodes: List[(Document.Node.Name, Document_Status.Node_Status)],
    val stopped: Boolean
  ) {
    def snapshot(name: Document.Node.Name): Document.Snapshot = state.snapshot(name)
    def ready_for_recovery: Boolean = recovery_ready(stopped, nodes.map(_._2))
  }

  /** Done for the purpose of answering: either the node consolidated, or every
    * command stopped running and it can never consolidate.
    *
    * The second half is not a relaxation.  A theory being written top-down has no
    * final end, so Toplevel.end_theory fails and the prover never reports it
    * consolidated; waiting only for consolidation would spend the whole request
    * deadline on every intermediate edit (plans/verify INV6).  The verdict is
    * computed elsewhere and is unaffected: such a node stays incomplete.
    */
  def node_settled(
    node: Document.Node,
    status: Document_Status.Node_Status
  ): Boolean = {
    /* A node with no commands is one whose edits have not been assigned yet, not
       one that finished.  Node_Status.make starts terminated = true and only
       clears it per command, so without this guard an ancestor that has not been
       processed reports quasi_consolidated and the wait returns a status for a
       theory nothing has checked. */
    node.commands.nonEmpty && (status.consolidated || status.quasi_consolidated)
  }

  private[isabelle] final case class Await_State(
    targets: List[Document.Node.Name],
    watchdog_timeout: Time,
    last_update: Date = Date.now(),
    assigned: Boolean = false,
    commands: Commands = Commands(0, 0),
    stop: Option[Stop] = None,
    result: Option[Exn.Result[Await_Result]] = None
  ) {
    def touch: Await_State = copy(last_update = Date.now())

    def watchdog: Boolean =
      watchdog_timeout > Time.zero && Date.now() - last_update > watchdog_timeout

    def cancel: Await_State =
      if (result.isDefined) this
      else copy(stop = Some(Stop.Cancelled), result = Some(Exn.Exn(Exn.Interrupt())))

    /** PIDE has no assigned version of the current text. */
    def unassigned(beyond_limit: Boolean): Await_State =
      if (result.isDefined) this
      else if (beyond_limit || watchdog)
        copy(assigned = false, stop = Some(Stop.No_Revision), result = Some(Exn.Exn(ERROR(
          "Checking incomplete: no assigned document version before the wait expired"))))
      else copy(assigned = false)

    def check(
      resources: Resources,
      state: Document.State,
      version: Document.Version,
      beyond_limit: Boolean
    ): Await_State = {
      if (result.isDefined) this
      else {
        val now = Date.now()
        // Resolve imports from this PIDE version, never from files that may have
        // changed since submission. The result and its closure name one version.
        def closure(todo: List[Document.Node.Name], seen: Set[Document.Node.Name])
            : Set[Document.Node.Name] = todo match {
          case Nil => seen
          case name :: rest if seen(name) || resources.loaded_theory(name) => closure(rest, seen)
          case name :: rest => closure(version.nodes(name).thy.imports_no_pos ::: rest, seen + name)
        }
        val statuses =
          for (name <- closure(targets, Set.empty).toList.sortBy(_.node))
            yield name -> Document_Status.Node_Status.make(now, state, version, name)
        val stop =
          if (beyond_limit) Some(Stop.Time_Limit)
          else if (watchdog) Some(Stop.No_Progress)
          else None
        val settled =
          statuses.forall({ case (name, st) => node_settled(version.nodes(name), st) })
        val now_assigned =
          copy(assigned = true, commands = Commands(
            finished = statuses.map({ case (_, st) => st.finished + st.warned + st.failed }).sum,
            total = statuses.map(_._2.total).sum))
        if (stop.isDefined || settled)
          now_assigned.copy(stop = stop,
            result = Some(Exn.Res(new Await_Result(state, version, statuses, stop.isDefined))))
        else now_assigned
      }
    }
  }

  private def stop(exn: Throwable): Stop =
    if (Exn.is_interrupt(exn)) Stop.Cancelled else Stop.Failed

  /** Wait for the result.  Other threads change `state`; only this one reports the states
    * of the check, outside the monitor.  It does not see a change that is undone before it
    * wakes up. */
  private[isabelle] def follow(
    state: Synchronized[Await_State],
    sent: Check_Transitions.Waiting
  ): Exn.Result[Await_Result] = {
    def next(assigned: Boolean, leave: Stop => Unit): Await_State =
      try {
        state.guarded_access(st =>
          if (st.result.isDefined || st.assigned != assigned) Some((st, st)) else None)
      }
      catch { case exn: Throwable => leave(stop(exn)); throw exn }

    @tailrec def loop(waiting: Check_Transitions.Waiting): Exn.Result[Await_Result] = {
      val st = next(false, waiting.stopped)
      if (st.assigned) {
        val checking = waiting.checking()
        val st1 = next(true, why => checking.stopped(why, state.value.commands))
        if (st1.assigned) {
          st1.stop match {
            case None => checking.settled(st1.commands)
            case Some(why) => checking.stopped(why, st1.commands)
          }
          st1.result.get
        }
        else loop(checking.waiting(st1.commands))
      }
      else {
        waiting.stopped(st.stop.getOrElse(Stop.Failed))
        st.result.get
      }
    }
    loop(sent)
  }
}

class MCP_Document_Models(val pide_session: MCP_Pide_Session) {
  private val resources: MCP_Pide_Resources = pide_session.resources

  private val state = Synchronized(Map.empty[Document.Node.Name, MCP_Document_Model])
  private val recovery = Synchronized(Set.empty[Document.Node.Name])

  def needs_recovery(name: Document.Node.Name): Boolean = recovery.value(name)

  /** Stop the submitted source closure and its modelled dependants. Removal
    * gives PIDE its normal invalidation/cancellation operation. Retain text as
    * pending inserts so a subsequent operation recreates native executions,
    * including for unchanged files, rather than reusing interrupted lazies.
    * The caller holds the document transaction; callbacks never take it. */
  def cancel_evaluation(name: Document.Node.Name): Unit = {
    val models = state.value
    def parents(todo: List[Document.Node.Name], seen: Set[Document.Node.Name])
        : Set[Document.Node.Name] = todo match {
      case Nil => seen
      case n :: rest if seen(n) || !models.contains(n) => parents(rest, seen)
      case n :: rest => parents(models(n).node_header.imports_no_pos ::: rest, seen + n)
    }
    val ancestors = parents(List(name), Set.empty)
    def dependants(affected: Set[Document.Node.Name]): Set[Document.Node.Name] = {
      val more = models.valuesIterator.filter(m =>
        m.node_header.imports_no_pos.exists(affected)).map(_.node_name).toSet
      val next = affected ++ more
      if (next == affected) affected else dependants(next)
    }
    val affected = dependants(ancestors).filter(n =>
      !recovery.value(n) || models(n).last_perspective != Document.Node.Perspective_Text.empty)
    if (affected.nonEmpty) {
      val interrupted = Thread.interrupted()
      try {
        val doc = pide_session.get_state()
        for {
          version <- doc.stable_tip_version
          node <- affected
          command <- version.nodes(node).commands.iterator
          exec <- doc.the_assignment(version).check_finished.get(command.id)
        } pide_session.cancel_exec(exec)
        val edits = affected.toList.flatMap(n => models(n).cancellation_edits)
        // Keep the queue operation and the mirror transition together. An
        // interrupted acknowledgement does not retract the queued update.
        try pide_session.update(Document.Blobs.empty, edits)
        finally {
          state.change(ms => affected.foldLeft(ms) { (acc, n) =>
            acc.updated(n, MCP_Document_Model.init(pide_session, n, models(n).text))
          })
          recovery.change(_ ++ affected)
        }
      }
      finally { if (interrupted) Thread.currentThread().nn.interrupt() }
    }
  }


  /* transactions */

  /* One user, potentially concurrent tool calls. A document operation holds
     this lock through reconciliation, submission and any prover wait. PIDE's
     manager and result callbacks never take it. External filesystem tools do
     not take it either: conflict detection is best effort, not exclusion. */
  private val lock = new Model_Lock

  /** Model access belongs to a transaction. Do not retain this handle outside
    * its callback; it is an API convention, not a type-level lifetime proof. */
  final class Txn private[MCP_Document_Models] () {
    def get(name: Document.Node.Name): Option[MCP_Document_Model] =
      MCP_Document_Models.this.get(name)
    def is_modelled(name: Document.Node.Name): Boolean =
      MCP_Document_Models.this.is_modelled(name)
    def register(name: Document.Node.Name, progress: Progress = new Progress): Unit =
      MCP_Document_Models.this.register(name, progress)
    def refresh(name: Document.Node.Name, progress: Progress = new Progress): Unit =
      MCP_Document_Models.this.refresh(name, progress)
    def edit(name: Document.Node.Name, offsets: List[Text.Offset], old_string: String,
        new_string: String): Unit =
      MCP_Document_Models.this.edit(name, offsets, old_string, new_string)

    /* Preconditions shared by the tools (semantics/README.md). Each one raises
       an error that says what to do, and changes nothing. */

    def require_modelled(name: Document.Node.Name): MCP_Document_Model =
      get(name).getOrElse(
        error(quote(name.theory) + " is not in memory; read_theory first"))

    def require_revision(name: Document.Node.Name, expected: String): Unit = {
      val current = require_modelled(name)
      if (expected.isEmpty) error("expected_revision is required; read_theory first")
      if (expected != current.revision)
        error("Revision conflict: expected " + expected + ", current " + current.revision)
    }

    def require_same_on_disk(name: Document.Node.Name): Unit =
      if (!name.path.is_file || read_file(name) != require_modelled(name).text)
        error("Revision conflict: " + quote(name.theory) + " changed on disk; read_theory again")

    /** Every import can be found and every header is right. */
    def require_imports(name: Document.Node.Name, progress: Progress = new Progress): Unit = {
      val dependencies = resources.dependencies(pide_session.conditions, List(name -> Position.none), progress = progress)
      // Resources records thrown interrupts as bad headers; restore cancellation
      // before interpreting dependency diagnostics as ordinary source errors.
      progress.expose_interrupt()
      dependencies.check_errors
    }

    /** `name` and each modelled ancestor have the same text on disk, and every
      * ancestor is modelled or in the heap image.  The disk comes first: after it,
      * the headers on disk are the headers in memory. */
    def require_ancestors(name: Document.Node.Name, progress: Progress = new Progress): Unit = {
      def closure(todo: List[Document.Node.Name], seen: List[Document.Node.Name])
          : List[Document.Node.Name] = todo match {
        case Nil => seen
        case node :: rest if seen.contains(node) || resources.loaded_theory(node) => closure(rest, seen)
        case node :: rest =>
          closure(get(node).toList.flatMap(_.node_header.imports_no_pos) ::: rest, node :: seen)
      }
      val (modelled, missing) = closure(List(name), Nil).partition(is_modelled)
      for (node <- modelled) {
        progress.expose_interrupt()
        require_same_on_disk(node)
      }
      require_imports(name, progress)
      if (missing.nonEmpty)
        error("Not in memory: " + commas_quote(missing.map(_.theory)) + "; read_theory " +
          quote(name.theory) + " again to load its imports")
    }

    def set_text(name: Document.Node.Name, text: String): Unit =
      MCP_Document_Models.this.set_text(name, text)
    def remove(name: Document.Node.Name): Boolean =
      MCP_Document_Models.this.remove(name)
  }

  private lazy val txn = new Txn()

  /** Run `body` with the document held. */
  def transaction[A](body: Txn => A,
      transitions: Lock_Transitions = Lock_Transitions.Ignore): A =
    lock.hold(transitions) { body(txn) }

  /** Read-only PIDE snapshot. It may be outdated during an operation; callers
    * must use PIDE's snapshot/version semantics rather than infer completion. */
  def snapshot(name: Document.Node.Name): Document.Snapshot =
    pide_session.snapshot(name, Document.Pending_Edits.make(state.value.values))


  /* model access -- reachable only through Txn */

  private def get(name: Document.Node.Name): Option[MCP_Document_Model] =
    state.value.get(name)
  private def is_modelled(name: Document.Node.Name): Boolean =
    state.value.isDefinedAt(name)


  /* text on disk */

  /** Read a theory in the prover's form. */
  private def read_file(name: Document.Node.Name): String =
    MCP_Document_Model.normalize(File.read(name.path))

  /** Write a model's text out.  This is the exact inverse of `read_file`: a model
    * holds normalized text and nothing else, so reading back what we wrote yields
    * the text we hold and reconciliation sees no change (plans/edit_theory INV4). */
  private def write_file(name: Document.Node.Name, text: String): Unit =
    File.write(name.path, text)


  /* pushing edits */

  /** Hand every model's pending edits to the session.  Returns their number, 0 when
    * there was nothing to push, which is the case a self-write has to reach: no edits
    * means no new document version and so no re-checking at all. */
  private def flush(): Int = {
    val edits =
      state.change_result { models =>
        val flushed =
          for {
            (name, model) <- models.toList
            (edits, model1) <- model.flush_edits
          } yield (edits, name -> model1)
        (flushed.flatMap(_._1), models ++ flushed.map(_._2))
      }
    if (edits.nonEmpty) pide_session.update(Document.Blobs.empty, edits)
    edits.length
  }

  private def change_model(
    name: Document.Node.Name
  )(f: MCP_Document_Model => Option[MCP_Document_Model]): Boolean =
    state.change_result { models =>
      models.get(name).flatMap(f) match {
        case None => (false, models)
        case Some(model1) => (true, models + (name -> model1))
      }
    }

  /** Compare the file with the adopted text before writing the computed change.
    * This excludes other server operations, not independent filesystem writers. */
  private def change_and_write(
    name: Document.Node.Name
  )(f: MCP_Document_Model => Option[MCP_Document_Model]): Boolean =
    state.change_result { models =>
      models.get(name).flatMap(f) match {
        case None => (false, models)
        case Some(model1) =>
          /* A physical writer may have changed the file since reconciliation.
             Compare immediately before writing. There is still a race after
             this comparison: the agent harness owns exclusion of external writes. */
          if (read_file(name) != models(name).text)
            error("Revision conflict: file changed before write; read_theory again")
          write_file(name, model1.text)
          (true, models + (name -> model1))
      }
    }


  /* registration */

  /** The source theories that `name` depends on, itself first.
    *
    * Image theories are skipped: they belong to the prover, not to the document
    * (separation), and PIDE discards edits to them anyway.  A wrong header or a
    * missing import is no error here: loading is not verification
    * (plans/edit_theory INV8). */
  private def source_closure(
    name: Document.Node.Name, progress: Progress): List[Document.Node.Name] = {
    val dependencies = resources.dependencies(pide_session.conditions, List(name -> Position.none), progress = progress)
    // Resources records thrown interrupts as bad headers; restore cancellation.
    progress.expose_interrupt()
    name :: dependencies.theories.filterNot(node => node == name || resources.loaded_theory(node))
  }

  /** The text of a member of the closure of `name`.  Only `name` itself must be
    * readable; an import that cannot be read is left out. */
  private def closure_text(
    name: Document.Node.Name, node: Document.Node.Name): Option[String] =
    if (node == name) Some(read_file(node))
    else
      Exn.capture(read_file(node)) match {
        case Exn.Res(text) => Some(text)
        case Exn.Exn(_) => None
      }

  /** Ensure a model exists for `name` and for every source theory it imports,
    * as far as they can be found. */
  private def register(
    name: Document.Node.Name, progress: Progress = new Progress): Unit = {
    progress.expose_interrupt()
    val closure = source_closure(name, progress)
    state.change { models =>
      val fresh = closure.filterNot(models.isDefinedAt)
      val loaded =
        for {
          node <- fresh
          _ = progress.expose_interrupt()
          text <- closure_text(name, node)
        } yield node -> MCP_Document_Model.init(pide_session, node, text)
      models ++ loaded
    }
    flush()
  }

  /** Reconcile the source closure at request entry. No background writer moves
    * the document while a synchronous verification is collecting its result. */
  private def refresh(name: Document.Node.Name, progress: Progress): Unit = {
    val closure = source_closure(name, progress).filter(is_modelled)
    val pushed =
      for {
        node <- closure
        _ = progress.expose_interrupt()
        text <- closure_text(name, node)
        _ = progress.expose_interrupt()
      } yield change_model(node)(_.set_text(text))
    if (pushed.contains(true)) flush()
  }

  /** Drop a node from the document, using our own text to compute the removal --
    * which by construction is what the document holds.
    *
    * Flush first: the removal is a delete of everything the model holds, so it
    * has to be computed from text the document has already been told about. A
    * model carrying unflushed edits would otherwise be removed by a delete of the
    * wrong length. */
  private def remove(name: Document.Node.Name): Boolean = {
    flush()
    val removal =
      state.change_result { models =>
        models.get(name) match {
          case None => (None, models)
          case Some(model) => (Some(model.removal_edits), models - name)
        }
      }
    removal match {
      case None => false
      case Some(edits) => pide_session.update(Document.Blobs.empty, edits); true
    }
  }


  /* editing */

  /* Both load the imports that the new text adds, and push everything in one
     update.  The change is already on disk at that point, so the request can no
     longer interrupt it. */

  /** Apply an already-located replacement and push it.  The offset was located
    * against a model read in this same transaction, which is what makes applying
    * it by position safe. */
  private def edit(name: Document.Node.Name, offsets: List[Text.Offset],
      old_string: String, new_string: String): Unit = {
    change_and_write(name)(model =>
      Some(offsets.reverse.foldLeft(model)((m, offset) => m.edit_at(offset, old_string, new_string))))
    register(name)
  }

  /** Adopt whole text and push only what differs. */
  private def set_text(name: Document.Node.Name, text: String): Unit = {
    change_and_write(name)(_.set_text(text))
    register(name)
  }


  /* the wait */

  private def check_delay: Time = pide_session.output_delay max Time.seconds(0.05)

  private def watchdog_timeout: Time =
    Time.seconds(pide_session.session_options.real("headless_prover_watchdog_timeout"))

  /** Hand the pending edits to the session, for example those of a cancelled request, so
    * that the prover has the text in memory.  Then wait until every source node in `name`'s closure has settled, or until the
    * request deadline or the watchdog stops us.  A port of Headless's bounded
    * wait, without its load staging: that staging is gated on a commit function
    * we never supply, so it already degenerated to "everything at once".
    *
    * Running out of time ends only the wait. The prover continues with the same
    * document, and the next wait goes on from there (plans/verify INV8).
    */
  def await(
    name: Document.Node.Name,
    check_limit: Time => Int,
    progress: Progress,
    wait_budget: => Option[Time] = None,
    transitions: Check_Transitions = Check_Transitions.Ignore
  ): MCP_Document_Models.Await_Result = {
    val delay = check_delay
    val watchdog = watchdog_timeout
    val sending = transitions.sending(get(name).map(_.revision).getOrElse(""))
    val edits =
      try flush()
      catch { case exn: Throwable => sending.stopped(MCP_Document_Models.stop(exn)); throw exn }
    val waiting = sending.sent(edits)

    val limit = check_limit(delay)
    val await_state =
      Synchronized(MCP_Document_Models.Await_State(List(name), watchdog))

    def check_state(beyond_limit: Boolean = false): Unit = {
      val doc_state = pide_session.get_state()
      doc_state.stable_tip_version match {
        case Some(version) =>
          await_state.change(_.check(resources, doc_state, version, beyond_limit))
        case None =>
          await_state.change(_.unassigned(beyond_limit))
      }
    }

    val consumer =
      Session.Consumer[Session.Commands_Changed]("MCP_Document_Models") { _ =>
        await_state.change(_.touch)
        check_state()
      }

    /* Two things are acquired here and each is given up by the finally that
       pairs with it, because the wait is left by an interrupt at least as often
       as by a result: a cancelled request interrupts the thread directly
       (mcp_session.scala, DirectOperation.interrupt), and Synchronized.wait
       throws out of guarded_access rather than returning through Await_State.
       Giving the timer up on the way out only when the wait returned normally
       would leave it repeating for the life of the process -- once per
       cancelled request, on the timer every other delay in Isabelle shares. */
    pide_session.commands_changed += consumer
    val captured = try {
      val check_progress = {
        var count = 0
        Event_Timer.request(resources.log, Time.now(), repeat = Some(delay)) {
          if (progress.stopped) await_state.change(_.cancel)
          else {
            count += 1
            check_state(limit > 0 && count > limit)
          }
        }
      }
      try {
        // A separate absolute timer also bounds waits shorter than one poll.
        // Poll-count rounding must never extend the request's remaining budget.
        val budget_timer = wait_budget.map(budget =>
          Event_Timer.request(resources.log, Time.now() + budget) { check_state(beyond_limit = true) })
        try MCP_Document_Models.follow(await_state, waiting)
        finally budget_timer.foreach(_.cancel())
      }
      finally check_progress.cancel()
    }
    finally { pide_session.commands_changed -= consumer }

    val result =
      try Exn.release(captured)
      catch {
        // A cancelled request stops the prover; a wait that ran out of time does not.
        case exn: Throwable if Exn.is_interrupt(exn) => cancel_evaluation(name); throw exn
      }
    // Retain recovery ownership after a failed/incomplete closure. In particular
    // root admission must keep reconciling and checking until its whole closure
    // succeeds, rather than accepting a failed but consolidated dependency.
    if (result.ready_for_recovery) recovery.change(_ -- result.nodes.map(_._1))
    result
  }


}

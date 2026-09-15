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

package isabelle.mcp

import isabelle._

import java.io.{File => JFile}


object MCP_Document_Models {
  /** A node's status once the wait has stopped, per node in the closure. */
  final class Await_Result private[MCP_Document_Models](
    val state: Document.State,
    val version: Document.Version,
    val nodes: List[(Document.Node.Name, Document_Status.Node_Status)]
  ) {
    def snapshot(name: Document.Node.Name): Document.Snapshot = state.snapshot(name)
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
  private[mcp] def node_settled(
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

  private final case class Await_State(
    targets: List[Document.Node.Name],
    watchdog_timeout: Time,
    last_update: Date = Date.now(),
    result: Option[Exn.Result[Await_Result]] = None
  ) {
    def touch: Await_State = copy(last_update = Date.now())

    def watchdog: Boolean =
      watchdog_timeout > Time.zero && Date.now() - last_update > watchdog_timeout

    def cancel: Await_State =
      if (result.isDefined) this else copy(result = Some(Exn.Exn(Exn.Interrupt())))

    def join: Option[(Exn.Result[Await_Result], Await_State)] =
      result.map((_, this))

    def check(
      resources: Resources,
      state: Document.State,
      version: Document.Version,
      beyond_limit: Boolean
    ): Await_State = {
      if (result.isDefined) this
      else {
        val now = Date.now()
        val statuses =
          for (name <- targets if !resources.loaded_theory(name))
            yield name -> Document_Status.Node_Status.make(now, state, version, name)
        val stopped = beyond_limit || watchdog
        val settled =
          statuses.forall({ case (name, st) => node_settled(version.nodes(name), st) })
        if (stopped || settled) {
          copy(result = Some(Exn.Res(new Await_Result(state, version, statuses))))
        }
        else this
      }
    }
  }
}

class MCP_Document_Models(val pide_session: MCP_Pide_Session) {
  private val resources: MCP_Pide_Resources = pide_session.resources

  private val state = Synchronized(Map.empty[Document.Node.Name, MCP_Document_Model])


  /* transactions */

  /* One lock over the document, held across whatever a caller needs to do as a
     unit.  It replaces two earlier mechanisms and subsumes both.

     It replaces per-call atomicity as the guarantee.  `Synchronized` still backs
     each map update, but per-call atomicity is not what callers needed: an edit
     is located against a text and then applied at that offset, and `edit_at` does
     not verify what it deletes, so the two halves have to share a hold.

     It also replaces the separate push lock that used to order flushes.  Every
     path that pushes now runs inside a transaction, so the order edits are
     computed in is already the order they are pushed in, and `update` is still
     called outside `state.change_result` rather than under it. */
  private val lock = new java.util.concurrent.locks.ReentrantLock(true)

  /** The only way to touch a model.
    *
    * A handle exists exactly while its transaction holds the lock, so a read, the
    * decision taken from it and the act that follows are one hold.  That is the
    * point: every one of these used to sit on the registry, where a caller could
    * read, decide and act across three separate holds with the file watcher free
    * to move the model in between.  Splitting them is now not expressible --
    * outside a transaction there is no handle to split with.
    *
    * The members it forwards to are `private` to the registry rather than
    * `private[mcp]`, which would have left them reachable from MCP_Session and
    * enforced nothing.  Being an inner class is what lets this reach them.
    *
    * Nothing here may block on the prover; see `await`.
    */
  final class Txn private[MCP_Document_Models] () {
    def get(name: Document.Node.Name): Option[MCP_Document_Model] =
      MCP_Document_Models.this.get(name)
    def is_modelled(name: Document.Node.Name): Boolean =
      MCP_Document_Models.this.is_modelled(name)
    def register(name: Document.Node.Name, progress: Progress = new Progress): Unit =
      MCP_Document_Models.this.register(name, progress)
    def refresh(name: Document.Node.Name): Unit =
      MCP_Document_Models.this.refresh(name)
    def edit(name: Document.Node.Name, offset: Text.Offset, old_string: String,
        new_string: String): Unit =
      MCP_Document_Models.this.edit(name, offset, old_string, new_string)
    def set_text(name: Document.Node.Name, text: String): Unit =
      MCP_Document_Models.this.set_text(name, text)
    def remove(name: Document.Node.Name): Boolean =
      MCP_Document_Models.this.remove(name)
  }

  private lazy val txn = new Txn()

  /** Run `body` with the document held. */
  def transaction[A](body: Txn => A): A = {
    lock.lockInterruptibly()
    try body(txn) finally lock.unlock()
  }

  /** Run `body` only if the document is free, and say whether it ran.
    *
    * For the file watcher, which runs as a Delay on Isabelle's one process-wide
    * timer: blocking there would stall every other Delay in the JVM.  Skipping
    * costs nothing, because `refresh` re-reads the closure at the start of every
    * verify and read_theory, so a skipped change is picked up by the next
    * request. */
  def try_transaction[A](body: Txn => A): Option[A] =
    if (!lock.tryLock()) None
    else { try Some(body(txn)) finally lock.unlock() }

  /** A snapshot that accounts for edits not yet pushed, so is_outdated is
    * meaningful.  PIDE wants the whole model collection, not one model.
    *
    * Outside the transaction deliberately: MCP_Root_Document.selector consults it
    * on essentially every ML call, and putting it behind the lock would queue
    * those behind a read_theory's dependency parsing.  It is a pure read whose
    * result is used read-only, so it needs no transaction.  It does take the
    * session state and the pending edits at two instants; pending edits are empty
    * between requests, so that window is real but inert. */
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
    * the text we hold and the watcher sees no change (plans/edit_theory INV4). */
  private def write_file(name: Document.Node.Name, text: String): Unit =
    File.write(name.path, text)


  /* pushing edits */

  /** Hand every model's pending edits to the session.  Returns false when there
    * was nothing to push, which is the case a self-write has to reach: no edits
    * means no new document version and so no re-checking at all. */
  private def flush(): Boolean = {
    val edits =
      state.change_result { models =>
        val flushed =
          for {
            (name, model) <- models.toList
            (edits, model1) <- model.flush_edits
          } yield (edits, name -> model1)
        (flushed.flatMap(_._1), models ++ flushed.map(_._2))
      }
    if (edits.isEmpty) false
    else { pide_session.update(Document.Blobs.empty, edits); true }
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

  /** Change a model and mirror the result to its file, as one step, so the two
    * cannot be written from different texts.  Holding the model and the file to
    * the same value is what lets the watcher recognise the write as ours. */
  private def change_and_write(
    name: Document.Node.Name
  )(f: MCP_Document_Model => Option[MCP_Document_Model]): Boolean =
    state.change_result { models =>
      models.get(name).flatMap(f) match {
        case None => (false, models)
        case Some(model1) =>
          write_file(name, model1.text)
          (true, models + (name -> model1))
      }
    }


  /* registration */

  /** Ensure a model exists for `name` and for every source theory it imports.
    *
    * Image theories are skipped: they belong to the prover, not to the document
    * (separation), and PIDE discards edits to them anyway.
    */
  private def register(
    name: Document.Node.Name, progress: Progress = new Progress): Unit = {
    val closure =
      resources.dependencies(List(name -> Position.none), progress = progress)
        .check_errors.theories.filterNot(resources.loaded_theory)
    val fresh =
      state.change_result { models =>
        val fresh = closure.filterNot(models.isDefinedAt)
        val loaded =
          for (node <- fresh)
            yield node -> MCP_Document_Model.init(pide_session, node, read_file(node))
        (fresh, models ++ loaded)
      }
    fresh.foreach(watch)
    flush()
  }

  /** Re-read every modelled theory in `name`'s closure and push what differs.
    *
    * The watcher brings external writes in, but only after its delay and only
    * when the document is free, so a program that writes a file and immediately
    * asks for a verdict could be answered from the text as it was before the
    * write.  Reading here closes that window and keeps verify's question -- is
    * this theory, as it now stands on disk, verified? -- answerable exactly.
    *
    * It costs one file read per theory and no prover work: a file equal to what we
    * hold yields no edit, which is the same comparison the watcher makes
    * (plans/edit_theory INV4).  What made the old path expensive was replacing the
    * text wholesale, not reading it.
    */
  private def refresh(name: Document.Node.Name): Unit = {
    val closure =
      resources.dependencies(List(name -> Position.none))
        .check_errors.theories.filter(is_modelled)
    val pushed =
      for (node <- closure; text <- read_file_opt(node))
        yield change_model(node)(_.set_text(text))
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

  /** Apply an already-located replacement and push it.  The offset was located
    * against a model read in this same transaction, which is what makes applying
    * it by position safe. */
  private def edit(name: Document.Node.Name, offset: Text.Offset,
      old_string: String, new_string: String): Unit = {
    change_and_write(name)(model => Some(model.edit_at(offset, old_string, new_string)))
    flush()
  }

  /** Adopt whole text and push only what differs. */
  private def set_text(name: Document.Node.Name, text: String): Unit = {
    change_and_write(name)(_.set_text(text))
    flush()
  }


  /* the wait */

  private def check_delay: Time = pide_session.output_delay max Time.seconds(0.05)

  private def watchdog_timeout: Time =
    Time.seconds(pide_session.session_options.real("headless_prover_watchdog_timeout"))

  /** Wait until every source node in `name`'s closure has settled, or until the
    * request deadline or the watchdog stops us.  A port of Headless's bounded
    * wait, without its load staging: that staging is gated on a commit function
    * we never supply, so it already degenerated to "everything at once".
    */
  def await(
    name: Document.Node.Name,
    ctx: Tool_Context,
    progress: Progress
  ): MCP_Document_Models.Await_Result = {
    val delay = check_delay
    val limit = ctx.check_limit(delay)
    val targets =
      resources.dependencies(List(name -> Position.none)).check_errors.theories

    val await_state =
      Synchronized(MCP_Document_Models.Await_State(targets, watchdog_timeout))

    def check_state(beyond_limit: Boolean = false): Unit = {
      val doc_state = pide_session.get_state()
      for (version <- doc_state.stable_tip_version) {
        await_state.change(_.check(resources, doc_state, version, beyond_limit))
      }
    }

    val consumer =
      Session.Consumer[Session.Commands_Changed](getClass.getName) { _ =>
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
    try {
      val check_progress = {
        var count = 0
        Event_Timer.request(Time.now(), repeat = Some(delay)) {
          if (progress.stopped) await_state.change(_.cancel)
          else {
            count += 1
            check_state(limit > 0 && count > limit)
          }
        }
      }
      try await_state.guarded_access(_.join)
      finally check_progress.cancel()
    }
    finally { pide_session.commands_changed -= consumer }

    Exn.release(await_state.guarded_access(_.join))
  }


  /* the file watcher */

  /* On each event from the file watcher we compare the contents: the bytes on
     disk against the bytes in memory.  Equal means the write was ours and there
     is nothing to do; different means someone else wrote it, and the difference
     is pushed as an edit (plans/edit_theory INV4).

     The comparison is the only thing available.  An event carries no writer and
     no kind -- create, modify and delete all arrive alike. */
  private val file_watcher: File_Watcher =
    File_Watcher(sync_files, pide_session.session_options.seconds("editor_load_delay"))

  private def watch(name: Document.Node.Name): Unit =
    file_watcher.register_parent(name.path.absolute_file)

  /* Nothing may leave this method.

     It is invoked as a Delay, which Isabelle runs as a task on one java.util.Timer
     shared by the whole process, and that Timer kills its own thread when a task
     throws.  Delay.run does not stop it: it catches to log and then rethrows.  So
     an exception here would take down every delay in the process along with ours
     -- PIDE's output flushing, consolidation and pruning, and the poll in `await`
     -- leaving a server that never finishes another request and never says why.
     Reading a file is not the only thing here that can fail: pushing reaches
     `update`, which reports a session on its way out by raising.

     We are a guest on that thread, so even an interrupt is contained rather than
     passed on.  Losing one watcher event costs a re-read on the next request;
     losing the timer costs the process. */
  private def sync_files(changed: Set[JFile]): Unit =
    try {
      /* Under the same lock every request takes, so a tool's edit cannot land
         between this read and the change it decides -- which would revert the
         edit in the document while the file kept it.  Skipped when the document
         is busy: the next request's refresh re-reads anyway, and blocking here
         would stall the timer this Delay shares with the rest of the JVM. */
      try_transaction { _ =>
        val touched =
          for {
            (name, _) <- state.value.toList
            if changed(name.path.absolute_file)
            text <- read_file_opt(name)
          } yield name -> text
        val pushed = touched.map({ case (name, text) => change_model(name)(_.set_text(text)) })
        if (pushed.contains(true)) flush()
      }
      ()
    }
    catch {
      case exn: Throwable =>
        Output.warning("MCP document watcher failed to sync: " + Exn.message(exn))
    }

  /* A delete arrives as an ordinary event and the read fails.  Do nothing: saving
     by rename produces a delete followed at once by a create, so reacting would
     tear down the theory and everything importing it for a file that exists again
     milliseconds later.  The model keeps its last text and the next explicit read
     reports the file as gone. */
  private def read_file_opt(name: Document.Node.Name): Option[String] =
    try Some(read_file(name))
    catch { case ERROR(_) => None }

  def shutdown(): Unit = file_watcher.shutdown()
}

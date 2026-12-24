/*  Title:      document/src/mcp_model_transitions.scala

The states of the document lock and of a check, for a host that follows them.  An object
stands for one state, and its methods are the ways out of it: each state is left exactly
once.  This component knows neither events nor requests.
*/

package isabelle.document


/** The outermost use of the document lock, on the thread that takes it. */
trait Lock_Transitions {
  def waiting(): Lock_Transitions.Waiting
}

object Lock_Transitions {
  trait Waiting {
    /** The thread has the lock, and holds it during this call. */
    def holding(): Holding
    /** An interrupt ended the wait. */
    def cancelled(): Unit
  }

  trait Holding {
    /** The thread has given the lock back. */
    def released(): Unit
  }

  object Ignore extends Lock_Transitions {
    private object State extends Waiting with Holding {
      def holding(): Holding = this
      def cancelled(): Unit = ()
      def released(): Unit = ()
    }
    def waiting(): Waiting = State
  }
}


/** One check of a theory and its imports, as the thread that waits for it sees it.  That
  * thread holds the document lock during all calls. */
trait Check_Transitions {
  /** @param revision of the text of the theory */
  def sending(revision: String): Check_Transitions.Sending
}

object Check_Transitions {
  enum Stop {
    /** The request has no time left. */
    case Time_Limit
    /** The prover has reported nothing for the time of the watchdog. */
    case No_Progress
    /** One of the two above, while the prover had not taken the text yet. */
    case No_Revision
    case Cancelled
    case Failed
  }

  /** @param finished the commands that ended, also with a warning or an error */
  final case class Commands(finished: Int, total: Int)

  trait Active {
    def stopped(why: Stop): Unit
  }

  trait Sending extends Active {
    /** @param edits the PIDE edits that were sent, 0 if the prover has the text already */
    def sent(edits: Int): Waiting
  }

  /** The prover has not taken the text yet. */
  trait Waiting extends Active {
    def checking(): Checking
  }

  trait Checking {
    /** The text has changed again. */
    def waiting(commands: Commands): Waiting
    def settled(commands: Commands): Unit
    def stopped(why: Stop, commands: Commands): Unit
  }

  object Ignore extends Check_Transitions {
    private object Start extends Sending with Waiting {
      def sent(edits: Int): Waiting = this
      def checking(): Checking = Check
      def stopped(why: Stop): Unit = ()
    }
    private object Check extends Checking {
      def waiting(commands: Commands): Waiting = Start
      def settled(commands: Commands): Unit = ()
      def stopped(why: Stop, commands: Commands): Unit = ()
    }
    def sending(revision: String): Sending = Start
  }
}

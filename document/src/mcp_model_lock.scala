/*  Title:      document/src/mcp_model_lock.scala

The one lock of the document.  A thread that holds it can take it again; only the
outermost use is reported.
*/

package isabelle.document

import java.util.concurrent.locks.ReentrantLock


final class Model_Lock {
  private val lock = new ReentrantLock(true)

  def hold[A](transitions: Lock_Transitions)(body: => A): A =
    if (lock.isHeldByCurrentThread) {
      lock.lockInterruptibly()
      try body finally lock.unlock()
    }
    else {
      val waiting = transitions.waiting()
      try lock.lockInterruptibly()
      catch { case exn: Throwable => waiting.cancelled(); throw exn }
      val holding =
        try waiting.holding()
        catch { case exn: Throwable => lock.unlock(); throw exn }
      try body finally { lock.unlock(); holding.released() }
    }
}

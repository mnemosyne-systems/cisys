/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

/** The cancellation and lifecycle state of one build attempt. */
interface BuildCancellation {
  boolean isCancelled();

  void start(Process process);

  /** The container command currently running, or null. */
  Process process();

  boolean confirmCancelled();

  void detach();

  boolean serverStopping();
}

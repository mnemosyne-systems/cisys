/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

/** The build log as the executor sees it. */
interface BuildLog extends BuildRuntime.LogSink {
  void line(String text);

  /** Masks every later occurrence of the values, and of each of their lines, in the log. */
  void mask(java.util.Collection<String> values);

  /** Ends process output, masking a value cut off at the end. */
  void endOutput();

  void close();

  Throwable failure();
}

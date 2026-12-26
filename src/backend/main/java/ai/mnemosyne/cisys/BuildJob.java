/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import java.nio.file.Path;
import java.util.function.Supplier;

/** Everything a build attempt needs to find and check out its source. */
record BuildJob(
    long id,
    String url,
    String branch,
    String expectedRevision,
    Path localMirror,
    boolean requireLocalMirror,
    Long builderId,
    Supplier<String> token) {}

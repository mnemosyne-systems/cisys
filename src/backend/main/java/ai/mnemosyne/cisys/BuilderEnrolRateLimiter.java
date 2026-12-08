/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR
 *   DISTRIBUTION OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/** A small per-address fixed-window counter for the unauthenticated enrol endpoint. */
@ApplicationScoped
public class BuilderEnrolRateLimiter {
  @ConfigProperty(name = "cisys.builders.enrol-rate-limit.requests", defaultValue = "10")
  int requests;

  @ConfigProperty(name = "cisys.builders.enrol-rate-limit.window-seconds", defaultValue = "60")
  int windowSeconds;

  @ConfigProperty(name = "cisys.builders.enrol-rate-limit.max-clients", defaultValue = "10000")
  int maxClients;

  private record Window(long start, AtomicInteger count) {}

  private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

  /** Zero when allowed, otherwise seconds to wait. A non-positive limit disables it. */
  long acquire(String client, long nowMillis) {
    if (requests <= 0) {
      return 0;
    }
    long windowMillis = Math.max(1, windowSeconds) * 1000L;
    if (maxClients > 0 && windows.size() >= maxClients && !windows.containsKey(client)) {
      Iterator<String> candidates = windows.keySet().iterator();
      if (candidates.hasNext()) {
        windows.remove(candidates.next());
      }
    }
    Window window =
        windows.compute(
            client,
            (key, current) ->
                current == null || nowMillis - current.start() >= windowMillis
                    ? new Window(nowMillis, new AtomicInteger())
                    : current);
    if (window.count().incrementAndGet() <= requests) {
      return 0;
    }
    long remaining = window.start() + windowMillis - nowMillis;
    return Math.max(1, (remaining + 999) / 1000);
  }

  void reset() {
    windows.clear();
  }
}

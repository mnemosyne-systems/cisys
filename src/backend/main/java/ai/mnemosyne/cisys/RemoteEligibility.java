/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS
 *   ECLIPSE PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THIS FILE CONSTITUTES RECIPIENT'S ACCEPTANCE OF THE AGREEMENT.
 */

package ai.mnemosyne.cisys;

import jakarta.enterprise.context.ApplicationScoped;
import org.eclipse.microprofile.config.inject.ConfigProperty;

/**
 * Decides whether a project may run its builds on a remote builder. The answer depends only on
 * static server configuration, so the same rule guards project settings and the queued builds that
 * become ineligible when the server is restarted with different configuration.
 */
@ApplicationScoped
public class RemoteEligibility {
  static final String DISABLED = "Remote builds are disabled on this server";
  static final String PRIVATE = "Private projects cannot use remote builders on this server";

  @ConfigProperty(name = "cisys.builders.enabled", defaultValue = "false")
  boolean enabled;

  @ConfigProperty(name = "cisys.builders.allow-private-projects", defaultValue = "false")
  boolean allowPrivateProjects;

  boolean enabled() {
    return enabled;
  }

  boolean allowPrivateProjects() {
    return allowPrivateProjects;
  }

  /**
   * Returns {@code null} when a remote build is allowed for the project, otherwise a short,
   * sanitized explanation safe to show to users.
   */
  String reason(boolean privateRepository) {
    if (!enabled) {
      return DISABLED;
    }
    if (privateRepository && !allowPrivateProjects) {
      return PRIVATE;
    }
    return null;
  }

  boolean allowed(boolean privateRepository) {
    return reason(privateRepository) == null;
  }

  /** Test seams: let a test exercise the disabled and private rules without a config reload. */
  void setEnabled(boolean value) {
    enabled = value;
  }

  void setAllowPrivateProjects(boolean value) {
    allowPrivateProjects = value;
  }
}

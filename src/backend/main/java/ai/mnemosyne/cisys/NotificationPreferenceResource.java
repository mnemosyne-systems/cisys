/*
 * Eclipse Public License - v 2.0
 *
 *   THE ACCOMPANYING PROGRAM IS PROVIDED UNDER THE TERMS OF THIS ECLIPSE
 *   PUBLIC LICENSE ("AGREEMENT"). ANY USE, REPRODUCTION OR DISTRIBUTION
 *   OF THE PROGRAM CONSTITUTES RECIPIENT'S ACCEPTANCE OF THIS AGREEMENT.
 */

package ai.mnemosyne.cisys;

import io.quarkus.security.Authenticated;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import java.time.Instant;
import java.util.Map;

/** Reads and updates the signed-in user's own email notification preferences. */
@Path("/api/profile/notifications")
@Authenticated
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class NotificationPreferenceResource {
  @Inject ProjectAccess access;
  @Inject NotificationService notifications;

  /** Preference fields sent when saving; all fields are required. */
  public record Input(Boolean myBuilds, Boolean buildComments, Boolean otherBuilds) {}

  /** The caller's saved preferences and whether email delivery is configured on this server. */
  public record View(
      boolean myBuilds, boolean buildComments, boolean otherBuilds, boolean emailConfigured) {}

  /** Returns the caller's notification preferences (all off until saved). */
  @GET
  public View get() {
    access.requireCisysRole();
    NotificationPreference pref =
        NotificationPreference.findFor(access.subject(), EmailNotificationChannel.ID);
    return new View(
        pref != null && pref.myBuilds,
        pref != null && pref.buildComments,
        pref != null && pref.otherBuilds,
        notifications.isChannelConfigured(EmailNotificationChannel.ID));
  }

  /** Saves the caller's notification preferences. */
  @PUT
  @Transactional
  public View update(Input input) {
    access.requireCisysRole();
    if (input == null
        || input.myBuilds() == null
        || input.buildComments() == null
        || input.otherBuilds() == null) {
      throw new WebApplicationException(
          Response.status(400)
              .type(MediaType.APPLICATION_JSON)
              .entity(Map.of("error", "myBuilds, buildComments and otherBuilds are required"))
              .build());
    }
    String subject = access.subject();
    boolean myBuilds = input.myBuilds();
    boolean buildComments = input.buildComments();
    boolean otherBuilds = input.otherBuilds();
    NotificationPreference.getEntityManager()
        .createNativeQuery(
            "insert into notificationpreference"
                + " (id, subject, channel, mybuilds, buildcomments, otherbuilds, updatedat)"
                + " values (nextval('notificationpreference_seq'), ?1, ?2, ?3, ?4, ?5, ?6)"
                + " on conflict (subject, channel) do update"
                + " set mybuilds = excluded.mybuilds,"
                + " buildcomments = excluded.buildcomments,"
                + " otherbuilds = excluded.otherbuilds,"
                + " updatedat = excluded.updatedat")
        .setParameter(1, subject)
        .setParameter(2, EmailNotificationChannel.ID)
        .setParameter(3, myBuilds)
        .setParameter(4, buildComments)
        .setParameter(5, otherBuilds)
        .setParameter(6, Instant.now())
        .executeUpdate();
    return new View(
        myBuilds,
        buildComments,
        otherBuilds,
        notifications.isChannelConfigured(EmailNotificationChannel.ID));
  }
}

package eu.wohlben.qits.artifacts.bus;

import eu.wohlben.qits.eventstream.control.EventFrame;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Native-image reflection registration for every type the event bus binds JSON to here (qits-2990),
 * qits-deployments-service's {@code EventWireReflection} arrangement.
 *
 * <p><b>Nothing registers these automatically.</b> {@code CanonicalJson} builds its own {@code
 * ObjectMapper} rather than the CDI one, so the build step that scans for what needs reflecting on
 * never sees the types it binds. On a JVM they bind regardless, which is what lets the omission
 * survive a green suite: the first release of {@link SoftwareReleaseOriginListener} went live
 * without this class and warned every {@code SoftwareRelease} in the log as "an unreadable payload"
 * ({@code cannot deserialize from Object value (no delegate- or property-based Creator)}),
 * recording nothing.
 *
 * <ul>
 *   <li>{@link EventFrame} — a live frame, and every row of the catch-up log.
 *   <li>{@code EventPage} — one catch-up page, by name because it is package-private in the
 *       library. Without it the stream works and catch-up alone fails.
 *   <li>{@link SoftwareReleaseOriginListener.SoftwareReleasePayload} — the payload read out of the
 *       frame.
 *   <li>{@link SoftwareReleaseUnchangedListener.SoftwareReleaseUnchangedPayload} — the same, for
 *       the vouch listener (qits-3598).
 * </ul>
 *
 * <p>Nothing here publishes, so no envelope or mix-in is listed. {@code EventWireReflectionTest}
 * fails naming any payload record of a listener in this package left out.
 */
@RegisterForReflection(
    targets = {
      EventFrame.class,
      SoftwareReleaseOriginListener.SoftwareReleasePayload.class,
      SoftwareReleaseUnchangedListener.SoftwareReleaseUnchangedPayload.class
    },
    classNames = {"eu.wohlben.qits.eventstream.control.EventPage"})
final class EventWireReflection {

  private EventWireReflection() {}
}

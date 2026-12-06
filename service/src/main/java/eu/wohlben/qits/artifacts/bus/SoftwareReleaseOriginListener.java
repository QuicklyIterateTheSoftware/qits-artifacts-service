package eu.wohlben.qits.artifacts.bus;

import eu.wohlben.qits.artifacts.control.ReleaseOriginService;
import eu.wohlben.qits.eventstream.QitsDurableEventListener;
import eu.wohlben.qits.eventstream.control.CanonicalJson;
import eu.wohlben.qits.eventstream.control.EventFrame;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Set;
import org.jboss.logging.Logger;

/**
 * qits-ci's {@code SoftwareRelease}, consumed durably, recorded as the release origin of the version
 * it names (qits-2990). Modelled on qits-deployments-service's {@code PdSoftwareReleaseSubscriber}.
 *
 * <p>qits-ci publishes <b>one event per released artifact</b> — a maven jar, an npm package, a docs
 * bundle and a docker image of one release are four events sharing a version — and every one is
 * recorded, whatever its package type: the store is keyed by what the event names, {@code
 * (packageType, packageName, version)}, and needs nothing of this service's own rows.
 *
 * <p><b>Logical ids only (qits-2909).</b> {@code releaseRequestQualifiedId} and {@code repoName}
 * are what is kept; {@code repoId} (a uuid) and {@code projectId} are deliberately not bound. Both
 * kept fields are NULLABLE and spelled as a missing key when absent — qits-ci publishes {@code
 * NON_NULL}, and an event from before either field existed, or a manual release, carries one or
 * neither. An event that carries neither has nothing to record and is not selected at all.
 *
 * <h2>What the library gives, and what this adds</h2>
 *
 * <p>Exactly-once <b>effect</b> per {@code (consumerId, event id)}: a live frame and a catch-up row
 * take one funnel and a duplicate finds the claim. But the record is written in a transaction of its
 * own ({@link ReleaseOriginService#record}, see there for the two-datasource reason), so the effect
 * commits before the claim and a crash between them re-delivers — which the store's upsert absorbs.
 * Order is not given either, and need not be: each event writes its own row, and a later event for
 * the same coordinate only fills what is still empty.
 *
 * <h2>Failure</h2>
 *
 * <p>A throw out of {@link #onFrame} leaves the event owed forever and stops this consumer's
 * catch-up behind it. So: an unreadable payload is warned and settled, an incomplete one is not
 * selected, and only a database that could not answer is let through — the next attempt is what
 * fixes it.
 */
@ApplicationScoped
public class SoftwareReleaseOriginListener implements QitsDurableEventListener {

  private static final Logger LOG = Logger.getLogger(SoftwareReleaseOriginListener.class);

  /** The event name qits-ci publishes under: {@code SoftwareRelease}'s simple class name. */
  static final String SIGNATURE = "SoftwareRelease";

  /**
   * This consumer's storage key, in {@code consumed_event} and {@code consumer_watermark}. <b>Never
   * change it</b>: a new value is a brand-new consumer, which replays the whole log again.
   *
   * <p>It was changed once, on purpose, for exactly that replay: the first live release, {@code
   * artifacts-software-released}, ran without {@link EventWireReflection}, read every payload as
   * unreadable and walked its watermark to the head of the log having recorded nothing. A fresh id
   * initializes at the epoch ({@link #replayFromEpoch()}) and records the history the first one
   * skipped; the old id's single watermark row is inert, since unselected events leave no claims.
   */
  static final String CONSUMER_ID = "artifacts-release-origins";

  /**
   * The fields this consumer reads. Unknown fields are ignored by the library's mapper, which is
   * what lets qits-ci add another.
   */
  public record SoftwareReleasePayload(
      String repoName,
      String version,
      String packageType,
      String packageName,
      String releaseRequestQualifiedId) {}

  @Inject ReleaseOriginService origins;

  @Override
  public String consumerId() {
    return CONSUMER_ID;
  }

  @Override
  public Set<String> signatures() {
    return Set.of(SIGNATURE);
  }

  /**
   * <b>This consumer replays from the epoch</b>, unlike the deployer: recording an origin has no
   * side effect, so the whole release history is wanted and harmless, and the door can answer for
   * versions released before this listener existed. The upsert makes a replay a no-op on anything
   * already recorded.
   */
  @Override
  public boolean replayFromEpoch() {
    return true;
  }

  /**
   * Only an event naming a coordinate and something to record about it. Reads nothing but the
   * payload, so it cannot fail on a database.
   */
  @Override
  public boolean selects(EventFrame frame) {
    SoftwareReleasePayload release = decode(frame);
    return release != null && recordable(release);
  }

  @Override
  public void onFrame(EventFrame frame) {
    SoftwareReleasePayload release = decode(frame);
    if (release == null || !recordable(release)) {
      // Warned in decode, or nothing to record: settled, because the next attempt would read the
      // same payload the same way.
      return;
    }
    origins.record(
        release.packageType(),
        release.packageName(),
        release.version(),
        release.releaseRequestQualifiedId(),
        release.repoName());
  }

  private static boolean recordable(SoftwareReleasePayload release) {
    return !isBlank(release.packageType())
        && !isBlank(release.packageName())
        && !isBlank(release.version())
        && (!isBlank(release.releaseRequestQualifiedId()) || !isBlank(release.repoName()));
  }

  /** Null on anything that will not read as this payload, warned about, never thrown. */
  private SoftwareReleasePayload decode(EventFrame frame) {
    try {
      return CanonicalJson.payloadTo(frame.payload(), SoftwareReleasePayload.class);
    } catch (RuntimeException e) {
      LOG.warnf("%s %s has an unreadable payload: %s", frame.name(), frame.id(), e.getMessage());
      return null;
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}

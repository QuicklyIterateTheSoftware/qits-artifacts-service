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
 * qits-ci's {@code SoftwareReleaseUnchanged}, consumed durably, recorded as a vouch for the version
 * it names (qits-3598). The twin of {@link SoftwareReleaseOriginListener}, and built the same way.
 *
 * <p>With {@code publish: if-changed}, a release whose artifact is identical to an existing version
 * uploads nothing: qits-ci decides "unchanged since {@code <version>}" and announces it as this
 * event, one per artifact, naming the repository that made the decision. So the existing version is
 * that repository's current version too, although {@code release_origin} records only whoever
 * uploaded it — and when the uploader has since retired, a purge naming it must not take the version
 * the live repository still releases as current. This listener keeps the fact: {@code (packageType,
 * packageName, unchangedSince, repoName)}, see {@code V14__release_vouch.sql}.
 *
 * <p><b>Logical ids only (qits-2909).</b> {@code repoName} and {@code releaseRequestQualifiedId}
 * are what is kept; {@code repoId}, {@code projectId}, {@code runId} and the vouching release's own
 * {@code version} are deliberately not bound. qits-ci publishes {@code NON_NULL}, so an absent field
 * is a missing key. An event without a coordinate, an {@code unchangedSince} or a {@code repoName}
 * has nothing to record and is not selected at all.
 *
 * <p>Delivery, ordering and failure are {@link SoftwareReleaseOriginListener}'s: the effect commits
 * in a transaction of its own ({@link ReleaseOriginService#recordVouch}) before the library's claim,
 * a re-delivery is absorbed by the upsert, an unreadable payload is warned and settled, and only a
 * database that could not answer is let through.
 */
@ApplicationScoped
public class SoftwareReleaseUnchangedListener implements QitsDurableEventListener {

  private static final Logger LOG = Logger.getLogger(SoftwareReleaseUnchangedListener.class);

  /** The event name qits-ci publishes under: {@code SoftwareReleaseUnchanged}. */
  static final String SIGNATURE = "SoftwareReleaseUnchanged";

  /**
   * This consumer's storage key, in {@code consumed_event} and {@code consumer_watermark}. <b>Never
   * change it</b>: a new value is a brand-new consumer, which replays the whole log again. Its own,
   * never {@link SoftwareReleaseOriginListener#CONSUMER_ID}: the two consumers keep separate
   * watermarks and separate claims.
   */
  static final String CONSUMER_ID = "artifacts-release-vouches";

  /**
   * The fields this consumer reads. Unknown fields are ignored by the library's mapper, which is
   * what lets qits-ci add another.
   */
  public record SoftwareReleaseUnchangedPayload(
      String repoName,
      String packageType,
      String packageName,
      String unchangedSince,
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
   * <b>This consumer replays from the epoch</b>, as the origin listener does: recording a vouch has
   * no side effect, and every vouch ever made is what keeps a purge from taking a version a live
   * repository still names. The upsert makes a replay a no-op on anything already recorded.
   */
  @Override
  public boolean replayFromEpoch() {
    return true;
  }

  /**
   * Only an event naming a coordinate, the version declared current and the repository that
   * declared it. Reads nothing but the payload, so it cannot fail on a database.
   */
  @Override
  public boolean selects(EventFrame frame) {
    SoftwareReleaseUnchangedPayload unchanged = decode(frame);
    return unchanged != null && recordable(unchanged);
  }

  @Override
  public void onFrame(EventFrame frame) {
    SoftwareReleaseUnchangedPayload unchanged = decode(frame);
    if (unchanged == null || !recordable(unchanged)) {
      // Warned in decode, or nothing to record: settled, because the next attempt would read the
      // same payload the same way.
      return;
    }
    origins.recordVouch(
        unchanged.packageType(),
        unchanged.packageName(),
        unchanged.unchangedSince(),
        unchanged.repoName(),
        unchanged.releaseRequestQualifiedId());
  }

  private static boolean recordable(SoftwareReleaseUnchangedPayload unchanged) {
    return !isBlank(unchanged.packageType())
        && !isBlank(unchanged.packageName())
        && !isBlank(unchanged.unchangedSince())
        && !isBlank(unchanged.repoName());
  }

  /** Null on anything that will not read as this payload, warned about, never thrown. */
  private SoftwareReleaseUnchangedPayload decode(EventFrame frame) {
    try {
      return CanonicalJson.payloadTo(frame.payload(), SoftwareReleaseUnchangedPayload.class);
    } catch (RuntimeException e) {
      LOG.warnf("%s %s has an unreadable payload: %s", frame.name(), frame.id(), e.getMessage());
      return null;
    }
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}

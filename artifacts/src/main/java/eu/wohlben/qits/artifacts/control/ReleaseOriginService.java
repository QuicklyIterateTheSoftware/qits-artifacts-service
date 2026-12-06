package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.dto.ReleaseOriginSummary;
import eu.wohlben.qits.artifacts.entity.ReleaseOrigin;
import eu.wohlben.qits.artifacts.entity.ReleaseOriginId;
import eu.wohlben.qits.artifacts.persistence.ReleaseOriginRepository;
import eu.wohlben.qits.blobstore.error.BadRequestException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Clock;
import java.util.List;
import java.util.Locale;

/**
 * Which release request produced each released version (qits-2990): written from qits-ci's {@code
 * SoftwareRelease} by the service's durable listener, read by the release-origin door.
 *
 * <p>The store is a log of what the events said, keyed by {@code (packageType, packageName,
 * version)}; it knows nothing about the bytes this service holds and the GC never collects it.
 */
@ApplicationScoped
public class ReleaseOriginService {

  @Inject ReleaseOriginRepository origins;

  Clock clock = Clock.systemUTC();

  /**
   * Records one release in a transaction of its OWN ({@code REQUIRES_NEW}).
   *
   * <p>The durable listener calls this inside the eventstream library's claim transaction, whose
   * {@code consumed_event} insert is on the {@code eventstream} datasource, while this row is on
   * {@code artifacts}. Both are non-XA and Narayana admits one one-phase resource per transaction,
   * so a write that JOINED the claim failed to enlist and left the event owed for good — live in
   * qits-network-access-service on 2026.1110.191501. Here the effect commits first and the claim
   * after; a crash between the two re-delivers the event, which {@link
   * ReleaseOriginRepository#record}'s upsert absorbs.
   *
   * @return false, storing nothing, when there is no coordinate or nothing to record about it
   */
  @Transactional(Transactional.TxType.REQUIRES_NEW)
  public boolean record(
      String packageType,
      String packageName,
      String version,
      String releaseRequestQualifiedId,
      String repositoryName) {
    String type = normalizedType(packageType);
    String name = trimmed(packageName);
    String ver = trimmed(version);
    String request = trimmed(releaseRequestQualifiedId);
    String repository = trimmed(repositoryName);
    if (type == null || name == null || ver == null || (request == null && repository == null)) {
      return false;
    }
    origins.record(type, name, ver, request, repository, clock.instant());
    return true;
  }

  /**
   * Every recorded version of one package, newest recording first, or the one version asked for —
   * an empty list when nothing is recorded, never a 404: an unrecorded release is an answer.
   */
  @Transactional
  public List<ReleaseOriginSummary> list(String packageType, String packageName, String version) {
    String type = normalizedType(packageType);
    String name = trimmed(packageName);
    if (type == null || name == null) {
      throw new BadRequestException("packageType and packageName are required");
    }
    String ver = trimmed(version);
    if (ver != null) {
      return origins
          .findByIdOptional(new ReleaseOriginId(type, name, ver))
          .map(ReleaseOriginService::summary)
          .stream()
          .toList();
    }
    return origins.ofPackage(type, name).stream().map(ReleaseOriginService::summary).toList();
  }

  private static ReleaseOriginSummary summary(ReleaseOrigin row) {
    return new ReleaseOriginSummary(
        row.packageType,
        row.packageName,
        row.version,
        row.releaseRequestQualifiedId,
        row.repositoryName,
        row.recordedAt);
  }

  private static String normalizedType(String packageType) {
    String type = trimmed(packageType);
    return type == null ? null : type.toLowerCase(Locale.ROOT);
  }

  private static String trimmed(String value) {
    if (value == null) {
      return null;
    }
    String stripped = value.strip();
    return stripped.isEmpty() ? null : stripped;
  }
}

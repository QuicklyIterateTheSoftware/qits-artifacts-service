package eu.wohlben.qits.artifacts.control;

import eu.wohlben.qits.artifacts.dto.ReleaseOriginSummary;
import eu.wohlben.qits.artifacts.entity.ReleaseOrigin;
import eu.wohlben.qits.artifacts.entity.ReleaseOriginId;
import eu.wohlben.qits.artifacts.entity.ReleaseVouch;
import eu.wohlben.qits.artifacts.persistence.ReleaseOriginRepository;
import eu.wohlben.qits.artifacts.persistence.ReleaseVouchRepository;
import eu.wohlben.qits.blobstore.error.BadRequestException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;

/**
 * Which release request produced each released version (qits-2990): written from qits-ci's {@code
 * SoftwareRelease} by the service's durable listener, read by the release-origin door.
 *
 * <p>The store is a log of what the events said, keyed by {@code (packageType, packageName,
 * version)}; it knows nothing about the bytes this service holds and the GC never collects it.
 *
 * <p>Beside who uploaded a version it keeps who VOUCHED for it (qits-3598): qits-ci's {@code
 * SoftwareReleaseUnchanged}, a release whose content was unchanged since an existing version and
 * that uploaded nothing. The door answers both, one entry per version either recorded.
 */
@ApplicationScoped
public class ReleaseOriginService {

  @Inject ReleaseOriginRepository origins;
  @Inject ReleaseVouchRepository vouches;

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
   * Records that {@code repositoryName} declared {@code version} current (qits-3598), in a
   * transaction of its OWN ({@code REQUIRES_NEW}) for {@link #record}'s two-datasource reason; a
   * re-delivery is absorbed by {@link ReleaseVouchRepository#record}'s upsert.
   *
   * @param version the version declared current — the event's {@code unchangedSince}, never the
   *     vouching release's own version
   * @return false, storing nothing, when the coordinate or the repository is missing
   */
  @Transactional(Transactional.TxType.REQUIRES_NEW)
  public boolean recordVouch(
      String packageType,
      String packageName,
      String version,
      String repositoryName,
      String releaseRequestQualifiedId) {
    String type = normalizedType(packageType);
    String name = trimmed(packageName);
    String ver = trimmed(version);
    String repository = trimmed(repositoryName);
    if (type == null || name == null || ver == null || repository == null) {
      return false;
    }
    vouches.record(
        type, name, ver, repository, trimmed(releaseRequestQualifiedId), clock.instant());
    return true;
  }

  /**
   * Every recorded version of one package, newest recording first, or the one version asked for —
   * an empty list when nothing is recorded, never a 404: an unrecorded release is an answer.
   *
   * <p>A version is listed when an upload of it OR a vouch for it is recorded (qits-3598). One with
   * vouches only carries no release request and no repository — nobody is recorded as uploading it
   * — and is placed by its first vouch's recording.
   */
  @Transactional
  public List<ReleaseOriginSummary> list(String packageType, String packageName, String version) {
    String type = normalizedType(packageType);
    String name = trimmed(packageName);
    if (type == null || name == null) {
      throw new BadRequestException("packageType and packageName are required");
    }
    String ver = trimmed(version);
    List<ReleaseOrigin> rows =
        ver != null
            ? origins.findByIdOptional(new ReleaseOriginId(type, name, ver)).stream().toList()
            : origins.ofPackage(type, name);
    Map<String, List<ReleaseVouch>> vouchesByVersion = new HashMap<>();
    for (ReleaseVouch vouch : vouches.ofPackage(type, name)) {
      if (ver == null || ver.equals(vouch.version)) {
        vouchesByVersion.computeIfAbsent(vouch.version, key -> new ArrayList<>()).add(vouch);
      }
    }
    List<ReleaseOriginSummary> out = new ArrayList<>();
    for (ReleaseOrigin row : rows) {
      out.add(summary(row, vouchesByVersion.remove(row.version)));
    }
    vouchesByVersion.forEach(
        (vouchedVersion, vouched) -> out.add(vouchedOnly(type, name, vouchedVersion, vouched)));
    out.sort(
        Comparator.comparing(ReleaseOriginSummary::recordedAt)
            .thenComparing(ReleaseOriginSummary::version)
            .reversed());
    return out;
  }

  private static ReleaseOriginSummary summary(ReleaseOrigin row, List<ReleaseVouch> vouched) {
    return new ReleaseOriginSummary(
        row.packageType,
        row.packageName,
        row.version,
        row.releaseRequestQualifiedId,
        row.repositoryName,
        row.recordedAt,
        vouchers(vouched));
  }

  private static ReleaseOriginSummary vouchedOnly(
      String type, String name, String version, List<ReleaseVouch> vouched) {
    Instant first =
        vouched.stream().map(vouch -> vouch.recordedAt).min(Comparator.naturalOrder()).orElseThrow();
    return new ReleaseOriginSummary(type, name, version, null, null, first, vouchers(vouched));
  }

  private static List<String> vouchers(List<ReleaseVouch> vouched) {
    if (vouched == null) {
      return List.of();
    }
    TreeSet<String> names = new TreeSet<>();
    vouched.forEach(vouch -> names.add(vouch.repositoryName));
    return List.copyOf(names);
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

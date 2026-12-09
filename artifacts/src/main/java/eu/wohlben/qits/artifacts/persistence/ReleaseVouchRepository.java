package eu.wohlben.qits.artifacts.persistence;

import eu.wohlben.qits.artifacts.entity.ReleaseVouch;
import eu.wohlben.qits.artifacts.entity.ReleaseVouchId;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.List;

@ApplicationScoped
public class ReleaseVouchRepository implements PanacheRepositoryBase<ReleaseVouch, ReleaseVouchId> {

  /**
   * Records one vouch, idempotently: inserts the row, or fills a still-NULL release request on the
   * one standing — a recorded request is never rewritten, and {@code recorded_at} stays the first
   * recording's.
   *
   * <p>One statement rather than find-then-persist, for {@link ReleaseOriginRepository#record}'s
   * reason: a live frame and a catch-up row of the same event may race each other.
   */
  public void record(
      String packageType,
      String packageName,
      String version,
      String repositoryName,
      String releaseRequestQualifiedId,
      Instant recordedAt) {
    getEntityManager()
        .createNativeQuery(
            "insert into release_vouch (package_type, package_name, version, repository_name,"
                + " release_request_qualified_id, recorded_at)"
                + " values (?1, ?2, ?3, ?4, ?5, ?6)"
                + " on conflict (package_type, package_name, version, repository_name) do update"
                + " set release_request_qualified_id = coalesce("
                + "release_vouch.release_request_qualified_id,"
                + " excluded.release_request_qualified_id)")
        .setParameter(1, packageType)
        .setParameter(2, packageName)
        .setParameter(3, version)
        .setParameter(4, repositoryName)
        .setParameter(5, releaseRequestQualifiedId)
        .setParameter(6, recordedAt)
        .executeUpdate();
  }

  /** Every vouch recorded for one package, any version, ordered by version then repository. */
  public List<ReleaseVouch> ofPackage(String packageType, String packageName) {
    return list(
        "packageType = ?1 and packageName = ?2",
        Sort.ascending("version").and("repositoryName"),
        packageType,
        packageName);
  }
}

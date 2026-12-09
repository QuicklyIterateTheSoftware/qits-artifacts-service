package eu.wohlben.qits.artifacts.persistence;

import eu.wohlben.qits.artifacts.entity.ReleaseOrigin;
import eu.wohlben.qits.artifacts.entity.ReleaseOriginId;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import io.quarkus.panache.common.Sort;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

@ApplicationScoped
public class ReleaseOriginRepository implements PanacheRepositoryBase<ReleaseOrigin, ReleaseOriginId> {

  /**
   * Records one release, idempotently: inserts the row, or fills the columns still NULL on the one
   * standing — a recorded release request or repository name is never rewritten, and {@code
   * recorded_at} stays the first recording's.
   *
   * <p>One statement rather than find-then-persist: a live frame and a catch-up row of the same
   * event may race each other, and the loser must not turn into a duplicate-key failure that leaves
   * the event owed.
   */
  public void record(
      String packageType,
      String packageName,
      String version,
      String releaseRequestQualifiedId,
      String repositoryName,
      Instant recordedAt) {
    getEntityManager()
        .createNativeQuery(
            "insert into release_origin (package_type, package_name, version,"
                + " release_request_qualified_id, repository_name, recorded_at)"
                + " values (?1, ?2, ?3, ?4, ?5, ?6)"
                + " on conflict (package_type, package_name, version) do update set"
                + " release_request_qualified_id = coalesce("
                + "release_origin.release_request_qualified_id,"
                + " excluded.release_request_qualified_id),"
                + " repository_name = coalesce(release_origin.repository_name,"
                + " excluded.repository_name)")
        .setParameter(1, packageType)
        .setParameter(2, packageName)
        .setParameter(3, version)
        .setParameter(4, releaseRequestQualifiedId)
        .setParameter(5, repositoryName)
        .setParameter(6, recordedAt)
        .executeUpdate();
  }

  /**
   * Every package one of {@code repositories} is recorded as publishing, by package type: what the
   * application purge takes as candidates whatever the package is called (qits-3629).
   */
  public Map<String, Set<String>> packagesPublishedBy(Collection<String> repositories) {
    Map<String, Set<String>> byType = new HashMap<>();
    if (repositories.isEmpty()) {
      return byType;
    }
    @SuppressWarnings("unchecked")
    List<Object[]> rows =
        getEntityManager()
            .createNativeQuery(
                "select distinct package_type, package_name from release_origin"
                    + " where repository_name in (?1)")
            .setParameter(1, repositories)
            .getResultList();
    for (Object[] row : rows) {
      byType.computeIfAbsent((String) row[0], key -> new TreeSet<>()).add((String) row[1]);
    }
    return byType;
  }

  /** Every recorded version of one package, newest recording first. */
  public List<ReleaseOrigin> ofPackage(String packageType, String packageName) {
    return list(
        "packageType = ?1 and packageName = ?2",
        Sort.descending("recordedAt").and("version", Sort.Direction.Descending),
        packageType,
        packageName);
  }
}

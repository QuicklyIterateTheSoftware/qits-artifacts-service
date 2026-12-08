package eu.wohlben.qits.artifacts.persistence;

import eu.wohlben.qits.artifacts.entity.PublishOwnership;
import eu.wohlben.qits.artifacts.entity.PublishOwnershipId;
import io.quarkus.hibernate.orm.panache.PanacheRepositoryBase;
import jakarta.enterprise.context.ApplicationScoped;
import java.time.Instant;

@ApplicationScoped
public class PublishOwnershipRepository
    implements PanacheRepositoryBase<PublishOwnership, PublishOwnershipId> {

  /**
   * Claims a coordinate for a repository unless one already owns it, and answers the owner as it
   * stands afterwards — the claimer's id on a first claim, the standing owner's otherwise.
   *
   * <p>One insert that does nothing on conflict, then a read, rather than find-then-persist: two
   * publishes of one coordinate race (maven PUTs a jar, a pom and their checksums in parallel), and
   * the loser must read the winner's row rather than fail on a duplicate key.
   */
  public String claim(String packageType, String packageName, String repositoryId, Instant at) {
    getEntityManager()
        .createNativeQuery(
            "insert into publish_ownership (package_type, package_name, repository_id, claimed_at)"
                + " values (?1, ?2, ?3, ?4) on conflict (package_type, package_name) do nothing")
        .setParameter(1, packageType)
        .setParameter(2, packageName)
        .setParameter(3, repositoryId)
        .setParameter(4, at)
        .executeUpdate();
    return (String)
        getEntityManager()
            .createNativeQuery(
                "select repository_id from publish_ownership"
                    + " where package_type = ?1 and package_name = ?2")
            .setParameter(1, packageType)
            .setParameter(2, packageName)
            .getSingleResult();
  }
}

package eu.wohlben.qits.artifacts.entity;

import eu.wohlben.qits.db.exposure.Technical;
import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * The githost repository that owns one published coordinate (qits-3549): claimed by the first
 * publish of it whose token carries a {@code repository} claim, and what a later claim-bearing
 * publish from another repository is refused against. See {@code V13__publish_ownership.sql}.
 */
@Entity
@Table(name = "publish_ownership")
@IdClass(PublishOwnershipId.class)
@Technical(reason = "the publish guard's ownership ledger; read and written only by the guard")
public class PublishOwnership extends PanacheEntityBase {

  /** {@code maven}, {@code npm}, {@code go}, or an SBOM's declared type. */
  @Id
  @Column(name = "package_type", length = 32)
  public String packageType;

  /** {@code eu.wohlben.qits:qits-eventstream}, {@code @qits/ui-components}, a Go module path. */
  @Id
  @Column(name = "package_name", length = 1024)
  public String packageName;

  /** The githost repository id the claim named, verbatim. */
  @Column(name = "repository_id", nullable = false)
  public String repositoryId;

  /** When the first claim-bearing publish claimed it. */
  @Column(name = "claimed_at", nullable = false)
  public Instant claimedAt;
}

package eu.wohlben.qits.artifacts.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * One repository that declared an already-released version current (qits-3598): qits-ci's {@code
 * SoftwareReleaseUnchanged}, recorded by the service's durable listener. See {@code
 * V14__release_vouch.sql}.
 *
 * <p>{@link ReleaseOrigin} is who uploaded a version's bytes; this is who vouched for them since —
 * a release whose content was unchanged uploads nothing and names the existing version instead. Any
 * number of repositories may vouch for one version, each once.
 */
@Entity
@Table(name = "release_vouch")
@IdClass(ReleaseVouchId.class)
public class ReleaseVouch extends PanacheEntityBase {

  /** As qits-ci names it, lowercased: {@code maven}, {@code npm}, {@code docker}, {@code docs}... */
  @Id
  @Column(name = "package_type", length = 32)
  public String packageType;

  /** Registry-unqualified, verbatim from the event, spelled as {@link ReleaseOrigin} spells it. */
  @Id
  @Column(name = "package_name", length = 1024)
  public String packageName;

  /** The version declared current — the event's {@code unchangedSince}. */
  @Id
  @Column(length = 128)
  public String version;

  /** The repository that declared it current. */
  @Id
  @Column(name = "repository_name")
  public String repositoryName;

  /** {@code <repository>-rr-<n>}, or null when the release carried none. */
  @Column(name = "release_request_qualified_id")
  public String releaseRequestQualifiedId;

  /** When this service first recorded the vouch. */
  @Column(name = "recorded_at", nullable = false)
  public Instant recordedAt;
}

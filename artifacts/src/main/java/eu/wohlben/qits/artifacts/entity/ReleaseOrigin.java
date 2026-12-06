package eu.wohlben.qits.artifacts.entity;

import io.quarkus.hibernate.orm.panache.PanacheEntityBase;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;
import java.time.Instant;

/**
 * Which release request produced one released version (qits-2990): qits-ci's {@code
 * SoftwareRelease}, recorded by the service's durable listener. See {@code V11__release_origin.sql}.
 *
 * <p>Named by logical id only (qits-2909): the release request by its qualified id, the repository
 * by its name. Either may be null — an older event or a manual release carries one or neither — but
 * never both, which the table's check says too.
 */
@Entity
@Table(name = "release_origin")
@IdClass(ReleaseOriginId.class)
public class ReleaseOrigin extends PanacheEntityBase {

  /** As qits-ci names it, lowercased: {@code maven}, {@code npm}, {@code docker}, {@code docs}... */
  @Id
  @Column(name = "package_type", length = 32)
  public String packageType;

  /**
   * Registry-unqualified, verbatim from the event: {@code qits/qits-ci}, {@code
   * eu.wohlben.qits:qits-eventstream}, {@code @qits/ui-components}.
   */
  @Id
  @Column(name = "package_name", length = 1024)
  public String packageName;

  @Id
  @Column(length = 128)
  public String version;

  /** {@code <repository>-rr-<n>}, or null when the release carried none. */
  @Column(name = "release_request_qualified_id")
  public String releaseRequestQualifiedId;

  /** The repository's name, or null when the release carried none. */
  @Column(name = "repository_name")
  public String repositoryName;

  /** When this service first recorded the release — not when it was released. */
  @Column(name = "recorded_at", nullable = false)
  public Instant recordedAt;
}

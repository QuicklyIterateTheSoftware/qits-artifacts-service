package eu.wohlben.qits.artifacts.entity;

import java.io.Serializable;
import java.util.Objects;

/**
 * The composite key of {@link ReleaseVouch}: package type, package name, version and the vouching
 * repository.
 */
public class ReleaseVouchId implements Serializable {

  public String packageType;
  public String packageName;
  public String version;
  public String repositoryName;

  public ReleaseVouchId() {}

  public ReleaseVouchId(
      String packageType, String packageName, String version, String repositoryName) {
    this.packageType = packageType;
    this.packageName = packageName;
    this.version = version;
    this.repositoryName = repositoryName;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof ReleaseVouchId id
        && Objects.equals(packageType, id.packageType)
        && Objects.equals(packageName, id.packageName)
        && Objects.equals(version, id.version)
        && Objects.equals(repositoryName, id.repositoryName);
  }

  @Override
  public int hashCode() {
    return Objects.hash(packageType, packageName, version, repositoryName);
  }
}

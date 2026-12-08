package eu.wohlben.qits.artifacts.entity;

import java.io.Serializable;
import java.util.Objects;

/** The composite key of {@link PublishOwnership}: package type and package name. */
public class PublishOwnershipId implements Serializable {

  public String packageType;
  public String packageName;

  public PublishOwnershipId() {}

  public PublishOwnershipId(String packageType, String packageName) {
    this.packageType = packageType;
    this.packageName = packageName;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PublishOwnershipId id
        && Objects.equals(packageType, id.packageType)
        && Objects.equals(packageName, id.packageName);
  }

  @Override
  public int hashCode() {
    return Objects.hash(packageType, packageName);
  }
}

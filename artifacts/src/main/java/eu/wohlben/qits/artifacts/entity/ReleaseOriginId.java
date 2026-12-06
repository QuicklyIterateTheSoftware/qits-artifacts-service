package eu.wohlben.qits.artifacts.entity;

import java.io.Serializable;
import java.util.Objects;

/** The composite key of {@link ReleaseOrigin}: package type, package name and version. */
public class ReleaseOriginId implements Serializable {

  public String packageType;
  public String packageName;
  public String version;

  public ReleaseOriginId() {}

  public ReleaseOriginId(String packageType, String packageName, String version) {
    this.packageType = packageType;
    this.packageName = packageName;
    this.version = version;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof ReleaseOriginId id
        && Objects.equals(packageType, id.packageType)
        && Objects.equals(packageName, id.packageName)
        && Objects.equals(version, id.version);
  }

  @Override
  public int hashCode() {
    return Objects.hash(packageType, packageName, version);
  }
}

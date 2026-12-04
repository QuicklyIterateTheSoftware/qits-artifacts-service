package eu.wohlben.qits.artifacts.gc;

import eu.wohlben.qits.artifacts.control.GoModulesProfile;
import eu.wohlben.qits.artifacts.control.GoRegistryCollection;
import eu.wohlben.qits.artifacts.control.GoVersion;
import eu.wohlben.qits.artifacts.entity.GoModuleFile;
import eu.wohlben.qits.artifacts.gc.dto.GcIdentity;
import eu.wohlben.qits.artifacts.persistence.ContentHashRepository;
import eu.wohlben.qits.artifacts.persistence.GoModuleFileRepository;
import eu.wohlben.qits.blobstore.control.BlobStore;
import eu.wohlben.qits.blobstore.entity.ArtifactRepository;
import eu.wohlben.qits.blobstore.persistence.ArtifactRepositoryRepository;
import io.quarkus.logging.Log;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The platform's own Go modules, as facts (qits-3108): one identity is one module VERSION, {@code
 * module@version}, with all of its files.
 *
 * <p><b>A version is collected whole.</b> Its {@code .info}, {@code .mod} and {@code .zip} are
 * separate rows, and a version with a {@code .mod} and no {@code .zip} is not servable, so the
 * identity folds the rows and {@link GoRegistryCollection#collect} removes them in one transaction,
 * with the version's content hash beside them.
 *
 * <p><b>Kept, in order:</b> a version some repository's go.mod on main requires (qits-maintenance's
 * {@code go} pins, {@link GcPins#pinsGoCoordinate}); anything the go.mod closure of the kept set
 * reaches ({@link GoKeepClosure}, seeded from those pins and from the engine's newest-two belt,
 * because minimal version selection reads the go.mod of every version in the graph); then the
 * engine's belt. If the closure cannot be completed, every Go identity is kept that run.
 *
 * <p>A release is a canonical version that is neither a pre-release nor a pseudo-version — the
 * platform publishes {@code v0.YYYYMMDD.HMMSS}. The group is {@code repository/module}, so two
 * modules never spend each other's belt slots.
 *
 * <p>What it does not do: no tombstone. A collected version re-opens for a publish, and the library
 * decides immutability by the row alone. Versions come from the release train's calver, so a
 * republish of a collected version with other bytes needs a release at the same second.
 */
@Singleton
public class GoModulesGcAdapter implements GcTypeAdapter {

  /** The separator between module path and version: neither can contain it. */
  static final String AT = "@";

  /** The largest go.mod the closure reads; Go's own limit for a go.mod is 16 MiB. */
  static final int MAX_GO_MOD_BYTES = 16 << 20;

  /** What every Go identity is kept under on a run whose closure could not be completed. */
  static String failClosed(String identity, String reason) {
    return "go collects nothing this run: the keep closure could not be completed at "
        + identity
        + " — "
        + reason
        + ". A partial closure is never a deletion, so every go identity is kept";
  }

  @Inject ArtifactRepositoryRepository repositories;
  @Inject GoModuleFileRepository files;
  @Inject GoRegistryCollection go;
  @Inject ContentHashRepository contentHashes;
  @Inject BlobStore blobs;

  @Override
  public String type() {
    return GoModulesProfile.KEY;
  }

  /** One version's rows, folded. */
  record Unit(
      String repository,
      String module,
      String version,
      Set<String> blobs,
      String modBlob,
      Instant stampedAt,
      Instant lastAccessAt) {

    String identity() {
      return module + AT + version;
    }

    GcCandidate candidate() {
      GoVersion parsed = GoVersion.parse(version);
      boolean released = parsed != null && !parsed.isPrerelease() && !parsed.isPseudo();
      return new GcCandidate(
          repository, identity(), repository + "/" + module, released, lastAccessAt, blobs, stampedAt);
    }
  }

  /** Every version of one repository, keyed by identity. */
  Map<String, Unit> units(String repository) {
    Map<String, List<GoModuleFile>> byIdentity = new LinkedHashMap<>();
    for (GoModuleFile row :
        files.<GoModuleFile>list("repository = ?1 order by modulePath, version, kind", repository)) {
      byIdentity.computeIfAbsent(row.modulePath + AT + row.version, key -> new ArrayList<>()).add(row);
    }
    Map<String, Unit> units = new LinkedHashMap<>();
    byIdentity.forEach(
        (identity, rows) -> {
          Set<String> blobIds = new LinkedHashSet<>();
          String modBlob = null;
          Instant stamped = null;
          Instant access = null;
          for (GoModuleFile row : rows) {
            blobIds.add(row.blobId);
            if (GoModuleFile.MOD.equals(row.kind)) {
              modBlob = row.blobId;
            }
            stamped = later(stamped, row.createdAt);
            access = later(later(access, row.createdAt), row.accessedAt);
          }
          GoModuleFile first = rows.get(0);
          units.put(
              identity,
              new Unit(repository, first.modulePath, first.version, blobIds, modBlob, stamped, access));
        });
    return units;
  }

  @Override
  public List<GcCandidate> enumerate() {
    List<GcCandidate> candidates = new ArrayList<>();
    for (ArtifactRepository repository : repositories.listAll()) {
      // The filter by type stays although no GO_PROXY row can exist here: the table is shared with
      // the cache half, and a leftover cache row must not be collected under the hosted rules.
      if (!GoModulesProfile.KEY.equals(repository.type)) {
        continue;
      }
      units(repository.name).values().forEach(unit -> candidates.add(unit.candidate()));
    }
    return List.copyOf(candidates);
  }

  @Override
  public GcPinned pinnedBy(List<GcCandidate> candidates, GcPins pins) {
    Set<String> hosted = new LinkedHashSet<>();
    Set<String> repositoryNames = new LinkedHashSet<>();
    for (GcCandidate candidate : candidates) {
      hosted.add(candidate.identity());
      repositoryNames.add(candidate.repository());
    }
    Set<String> seeds = new LinkedHashSet<>();
    for (GcCandidate belted : OwnArtifactsStrategy.lastReleasesPerGroup(candidates, this)) {
      seeds.add(belted.identity());
    }
    for (String identity : hosted) {
      if (pins.pinsGoCoordinate(identity) != null) {
        seeds.add(identity);
      }
    }

    Map<String, String> modBlobs = new HashMap<>();
    for (String repository : repositoryNames) {
      units(repository).forEach((identity, unit) -> modBlobs.putIfAbsent(identity, unit.modBlob()));
    }
    GoKeepClosure.Result closure =
        GoKeepClosure.from(seeds, hosted, identity -> read(modBlobs.get(identity)));

    if (closure instanceof GoKeepClosure.Incomplete incomplete) {
      String everything = failClosed(incomplete.identity(), incomplete.reason());
      Log.warnf("gc: %s", everything);
      return candidate -> {
        String byManifest = pins.pinsGoCoordinate(candidate.identity());
        return byManifest != null ? byManifest : everything;
      };
    }
    Map<String, String> reached = ((GoKeepClosure.Closed) closure).reached();
    return candidate -> {
      String byManifest = pins.pinsGoCoordinate(candidate.identity());
      return byManifest != null ? byManifest : reached.get(candidate.identity());
    };
  }

  /** Oldest first by semver precedence; what does not parse sorts below; ties on the identity. */
  @Override
  public Comparator<GcCandidate> byAge() {
    return Comparator.comparing(
            (GcCandidate candidate) -> versionOf(candidate.identity()), BY_VERSION)
        .thenComparing(GcCandidate::identity);
  }

  static final Comparator<String> BY_VERSION =
      (left, right) -> {
        GoVersion l = GoVersion.parse(left);
        GoVersion r = GoVersion.parse(right);
        if (l == null || r == null) {
          if (l != null) {
            return 1;
          }
          if (r != null) {
            return -1;
          }
          return left.compareTo(right);
        }
        return GoVersion.ORDER.compare(l, r);
      };

  @Override
  public GcStrategy.Applied delete(GcStrategy.Plan plan, GcStrategy.GraceWindow grace) {
    List<GcIdentity> deleted = new ArrayList<>();
    List<GcIdentity> withheld = new ArrayList<>();
    List<String> errors = new ArrayList<>();
    Map<String, Map<String, Unit>> byRepository = new HashMap<>();
    for (GcIdentity dead : plan.dead()) {
      Unit unit = byRepository.computeIfAbsent(dead.repository(), this::units).get(dead.identity());
      if (unit == null) {
        errors.add(dead.identity() + ": no such go version — the store moved since planning");
        continue;
      }
      // Young if its newest row is OR any of its files is (qits-1732).
      if (grace.withinGrace(unit.stampedAt()) || unit.blobs().stream().anyMatch(grace::withinGrace)) {
        withheld.add(dead);
        continue;
      }
      try {
        QuarkusTransaction.requiringNew()
            .run(
                () -> {
                  go.collect(unit.repository(), unit.module(), unit.version());
                  // The version's content hash goes with its files, in the same transaction.
                  contentHashes.deleteOne(unit.repository(), "go", unit.module(), unit.version());
                });
        deleted.add(dead);
      } catch (RuntimeException failed) {
        errors.add(dead.identity() + ": " + failed.getMessage());
      }
    }
    return new GcStrategy.Applied(deleted, withheld, errors);
  }

  private byte[] read(String blobId) throws IOException {
    if (blobId == null) {
      return null;
    }
    try (InputStream bytes = blobs.open(blobId)) {
      byte[] read = bytes.readNBytes(MAX_GO_MOD_BYTES + 1);
      if (read.length > MAX_GO_MOD_BYTES) {
        throw new IOException("blob " + blobId + " is larger than " + MAX_GO_MOD_BYTES + " bytes");
      }
      return read;
    }
  }

  private static String versionOf(String identity) {
    return identity.substring(identity.lastIndexOf(AT) + 1);
  }

  private static Instant later(Instant held, Instant other) {
    if (other == null) {
      return held;
    }
    return held == null || other.isAfter(held) ? other : held;
  }
}

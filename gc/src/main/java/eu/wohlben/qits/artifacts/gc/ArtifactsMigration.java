package eu.wohlben.qits.artifacts.gc;

import eu.wohlben.qits.artifacts.control.DaemonBinariesProfile;
import eu.wohlben.qits.artifacts.control.DocsProfile;
import eu.wohlben.qits.artifacts.control.GoModulesProfile;
import eu.wohlben.qits.artifacts.control.LiveBlobCensus;
import eu.wohlben.qits.artifacts.control.MavenPackagesProfile;
import eu.wohlben.qits.artifacts.control.NpmPackagesProfile;
import eu.wohlben.qits.artifacts.control.NpmRegistryCollection;
import eu.wohlben.qits.artifacts.control.OciImagesProfile;
import eu.wohlben.qits.artifacts.control.OciManifestFootprints;
import eu.wohlben.qits.artifacts.control.OciRegistryCollection;
import eu.wohlben.qits.artifacts.control.SbomProfile;
import eu.wohlben.qits.artifacts.entity.DocsSite;
import eu.wohlben.qits.artifacts.entity.NpmVersion;
import eu.wohlben.qits.artifacts.entity.OciManifest;
import eu.wohlben.qits.artifacts.entity.OciTag;
import eu.wohlben.qits.artifacts.gc.dto.GcDiskReport;
import eu.wohlben.qits.artifacts.gc.dto.GcIdentity;
import eu.wohlben.qits.artifacts.gc.dto.GcSweepOutcome;
import eu.wohlben.qits.artifacts.gc.dto.MigrationBlob;
import eu.wohlben.qits.artifacts.gc.dto.MigrationCensusItem;
import eu.wohlben.qits.artifacts.gc.dto.MigrationCensusPage;
import eu.wohlben.qits.artifacts.gc.dto.MigrationFailure;
import eu.wohlben.qits.artifacts.gc.dto.MigrationForgetReport;
import eu.wohlben.qits.artifacts.gc.dto.MigrationItem;
import eu.wohlben.qits.artifacts.persistence.ContentHashRepository;
import eu.wohlben.qits.artifacts.persistence.DocsFileRepository;
import eu.wohlben.qits.artifacts.persistence.DocsSiteRepository;
import eu.wohlben.qits.artifacts.persistence.NpmDistTagRepository;
import eu.wohlben.qits.artifacts.persistence.NpmVersionRepository;
import eu.wohlben.qits.artifacts.persistence.OciManifestRepository;
import eu.wohlben.qits.artifacts.persistence.OciTagRepository;
import eu.wohlben.qits.blobstore.control.BlobReclaim;
import eu.wohlben.qits.blobstore.control.CiBaselinesProfile;
import eu.wohlben.qits.blobstore.entity.ArtifactRecord;
import eu.wohlben.qits.blobstore.entity.ArtifactRepository;
import eu.wohlben.qits.blobstore.entity.RepositoryTypeProfile;
import eu.wohlben.qits.blobstore.error.BadRequestException;
import eu.wohlben.qits.blobstore.persistence.ArtifactRecordRepository;
import eu.wohlben.qits.blobstore.persistence.ArtifactRepositoryRepository;
import io.quarkus.logging.Log;
import io.quarkus.narayana.jta.QuarkusTransaction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The two migration APIs that empty this service into qits-artifacts-goservice (qits-3560). <b>Temporary:
 * delete this class when this service retires.</b>
 *
 * <p>{@link #census} lists every identity of one type with the blobs it references, so the Go
 * service can check it holds each one. {@link #forget} deletes the identities the Go service has
 * verified, unlinks the blobs nothing references any more and compacts the store, so the disk
 * space comes back.
 *
 * <p>Identities are spelled as the GC plan spells them: the same {@link GcTypeAdapter#enumerate()}
 * answers both. Two types differ, as the Go side asked: {@code docs} also lists the changelog sites
 * ({@code @changelog/...}) the GC never offers, spelled {@code name@version} like every docs site;
 * and {@code ci-baselines}, which has no GC identity because GC never deletes one, is named by its
 * blob digest {@code sha256:<64 hex>}, one per {@code (repository, blob)}, as an upload dedupes.
 *
 * <p>Forget deletes each identity through its type's own delete path, with no pins and no retention
 * window, and adds two steps the GC would only take on its next run:
 *
 * <ul>
 *   <li>An OCI tag takes with it the manifests no other tag of the image reaches, so its layers
 *       are released now rather than on the next sweep.
 *   <li>An npm version takes the dist-tags that name it, which the collect door would otherwise
 *       refuse.
 * </ul>
 *
 * <p><b>The blob grace window still applies, and that is safe rather than a stall.</b> It is
 * measured from {@code blob.stored_at}, the moment a blob was first stored, never from the moment it
 * lost its last reference. So a forget unlinks every released blob older than the window at once.
 * An identity whose own row or any of its blobs is younger than the window is left whole and
 * reported as failed, exactly as the sweep withholds it: deleting its rows would leave a young blob
 * with no row, which nothing can ever reclaim. The caller asks again later. A staging upload is
 * never at risk: it has no {@code blob} row, so no unlink can reach it, and an unlink only takes a
 * blob that lost a row in this request.
 */
@ApplicationScoped
public class ArtifactsMigration {

  /** The default and largest census page. */
  public static final int DEFAULT_LIMIT = 200;

  public static final int MAX_LIMIT = 500;

  /** The most items one forget takes. */
  public static final int MAX_FORGET = 200;

  /** A ci-baselines identity is its blob digest in this spelling. */
  private static final String BASELINE_PREFIX = "sha256:";

  private static final String FORGOTTEN = "forgotten by the migration to qits-artifacts-goservice";

  /** The types this migration covers, by wire name, in their stored key. */
  static final Map<String, String> TYPES = types();

  @Inject OciImagesGcAdapter oci;
  @Inject MavenPackagesGcAdapter maven;
  @Inject NpmPackagesGcAdapter npm;
  @Inject GoModulesGcAdapter go;
  @Inject DocsGcAdapter docs;
  @Inject DaemonBinariesGcAdapter daemons;
  @Inject SbomGcAdapter sboms;

  @Inject LiveBlobCensus census;
  @Inject BlobSweep sweep;
  @Inject BlobReclaim blobs;
  @Inject GcSweepExecutor executor;

  @Inject ArtifactRepositoryRepository repositories;
  @Inject ArtifactRecordRepository records;
  @Inject OciTagRepository ociTags;
  @Inject OciManifestRepository ociManifests;
  @Inject OciManifestFootprints footprints;
  @Inject OciRegistryCollection ociCollection;
  @Inject NpmVersionRepository npmVersions;
  @Inject NpmDistTagRepository npmDistTags;
  @Inject NpmRegistryCollection npmCollection;
  @Inject ContentHashRepository contentHashes;
  @Inject DocsSiteRepository docsSites;
  @Inject DocsFileRepository docsFiles;

  private static Map<String, String> types() {
    Map<String, String> types = new LinkedHashMap<>();
    for (String key :
        List.of(
            OciImagesProfile.KEY,
            MavenPackagesProfile.KEY,
            NpmPackagesProfile.KEY,
            GoModulesProfile.KEY,
            DocsProfile.KEY,
            DaemonBinariesProfile.KEY,
            SbomProfile.KEY,
            CiBaselinesProfile.KEY)) {
      types.put(RepositoryTypeProfile.wireNameOf(key), key);
    }
    return Map.copyOf(types);
  }

  /** One identity as this class sees it: where it lives and every blob it references. */
  private record Held(String repository, String identity, Set<String> blobs) {}

  // --- census ------------------------------------------------------------------------------------

  /**
   * One page of every identity of {@code type}, ordered by repository and then identity.
   *
   * @param cursor null for the first page, else the {@code nextCursor} of the page before
   * @param limit null for {@link #DEFAULT_LIMIT}
   * @throws BadRequestException an unknown type, a limit outside 1..{@link #MAX_LIMIT}, or a
   *     cursor this class did not write
   */
  public MigrationCensusPage census(String type, String cursor, Integer limit) {
    String key = keyOf(type);
    int size = limit == null ? DEFAULT_LIMIT : limit;
    if (size < 1 || size > MAX_LIMIT) {
      throw new BadRequestException("limit must be between 1 and " + MAX_LIMIT + ": " + size);
    }
    String[] after = cursor == null || cursor.isEmpty() ? null : decodeCursor(cursor);

    LiveBlobCensus.Census taken = census.take();
    Map<String, Long> declared = taken.live(key);
    List<MigrationCensusItem> items = new ArrayList<>();
    boolean more = false;
    for (Held held : held(key)) {
      if (after != null && compare(held, after[0], after[1]) <= 0) {
        continue;
      }
      if (items.size() == size) {
        more = true;
        break;
      }
      List<MigrationBlob> blobList = new ArrayList<>();
      for (String blobId : new TreeSet<>(held.blobs())) {
        Long bytes = taken.onDisk().get(blobId);
        blobList.add(
            new MigrationBlob(
                "sha256:" + blobId, bytes != null ? bytes : declared.getOrDefault(blobId, 0L)));
      }
      items.add(new MigrationCensusItem(type, held.repository(), held.identity(), blobList));
    }
    MigrationCensusItem last = items.isEmpty() ? null : items.get(items.size() - 1);
    String next = more ? encodeCursor(last.repository(), last.identity()) : null;
    return new MigrationCensusPage(items, next);
  }

  /** Every identity of one type, sorted by repository and then identity. */
  private List<Held> held(String key) {
    List<Held> held = new ArrayList<>();
    if (CiBaselinesProfile.KEY.equals(key)) {
      for (ArtifactRepository repository : repositories.listAll()) {
        if (!key.equals(repository.type)) {
          continue;
        }
        for (Object[] blob : records.listDistinctBlobs(repository.name)) {
          String blobId = (String) blob[0];
          held.add(new Held(repository.name, BASELINE_PREFIX + blobId, Set.of(blobId)));
        }
      }
    } else if (DocsProfile.KEY.equals(key)) {
      // Every site, changelogs included: the GC adapter skips those, the migration must not.
      for (ArtifactRepository repository : repositories.listAll()) {
        if (!key.equals(repository.type)) {
          continue;
        }
        for (DocsSite site : docsSites.<DocsSite>list("repository = ?1", repository.name)) {
          held.add(
              new Held(
                  site.repository,
                  site.name + "@" + site.version,
                  Set.copyOf(docsFiles.listBlobIds(site.repository, site.name, site.version))));
        }
      }
    } else {
      for (GcCandidate candidate : adapter(key).enumerate()) {
        held.add(new Held(candidate.repository(), candidate.identity(), candidate.blobs()));
      }
    }
    // One entry per name: the baseline query is distinct on (blob, size), not on the blob alone.
    Map<String, Held> unique = new TreeMap<>();
    for (Held one : held) {
      unique.putIfAbsent(one.repository() + "\n" + one.identity(), one);
    }
    List<Held> sorted = new ArrayList<>(unique.values());
    sorted.sort(Comparator.comparing(Held::repository).thenComparing(Held::identity));
    return sorted;
  }

  private static int compare(Held held, String repository, String identity) {
    int byRepository = held.repository().compareTo(repository);
    return byRepository != 0 ? byRepository : held.identity().compareTo(identity);
  }

  private static String encodeCursor(String repository, String identity) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString((repository + "\n" + identity).getBytes(StandardCharsets.UTF_8));
  }

  private static String[] decodeCursor(String cursor) {
    try {
      String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
      int newline = decoded.indexOf('\n');
      if (newline < 0) {
        throw new IllegalArgumentException("no separator");
      }
      return new String[] {decoded.substring(0, newline), decoded.substring(newline + 1)};
    } catch (IllegalArgumentException wrong) {
      throw new BadRequestException("not a cursor this service wrote: " + cursor);
    }
  }

  // --- forget ------------------------------------------------------------------------------------

  /**
   * Deletes the given identities, then unlinks the blobs nothing references any more and compacts
   * the store. Holds the GC run lock throughout, so no sweep runs beside it.
   *
   * <p>Never call this inside a transaction: the compaction refuses one.
   *
   * @throws BadRequestException more than {@link #MAX_FORGET} items, or an item with an unknown
   *     type or a missing field; nothing is deleted then
   */
  public MigrationForgetReport forget(List<MigrationItem> items) {
    if (items.size() > MAX_FORGET) {
      throw new BadRequestException(
          "at most " + MAX_FORGET + " items per forget, not " + items.size());
    }
    for (MigrationItem item : items) {
      if (item == null || item.repository() == null || item.identity() == null) {
        throw new BadRequestException("every item needs a type, a repository and an identity");
      }
      keyOf(item.type());
    }
    return executor.exclusive(() -> forgetLocked(items));
  }

  private MigrationForgetReport forgetLocked(List<MigrationItem> items) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.MICROS);
    GcStrategy.GraceWindow grace =
        GcStrategy.GraceWindow.since(now.minus(blobs.graceWindow()), blobs::lastWrittenAt);
    LiveBlobCensus.Census before = census.take();

    Map<String, Map<String, Held>> heldByType = new HashMap<>();
    Map<String, List<GcIdentity>> deletedByType = new TreeMap<>();
    Map<String, Set<String>> releasedByType = new TreeMap<>();
    List<MigrationItem> forgotten = new ArrayList<>();
    List<MigrationItem> unknown = new ArrayList<>();
    List<MigrationFailure> failed = new ArrayList<>();

    for (MigrationItem item : items) {
      String key = TYPES.get(item.type());
      Map<String, Held> index =
          heldByType.computeIfAbsent(
              key,
              type -> {
                Map<String, Held> byName = new HashMap<>();
                held(type).forEach(one -> byName.put(one.repository() + "\n" + one.identity(), one));
                return byName;
              });
      Held held = index.get(item.repository() + "\n" + item.identity());
      if (held == null) {
        unknown.add(item);
        continue;
      }
      String error;
      try {
        error = delete(key, held, grace);
      } catch (RuntimeException failure) {
        error = message(failure);
      }
      if (error != null) {
        failed.add(new MigrationFailure(item, error));
        continue;
      }
      // A repeat of the item in the same request is unknown now, as a later request would see it.
      index.remove(item.repository() + "\n" + item.identity());
      forgotten.add(item);
      deletedByType
          .computeIfAbsent(key, type -> new ArrayList<>())
          .add(new GcIdentity(held.repository(), held.identity(), FORGOTTEN));
      releasedByType.computeIfAbsent(key, type -> new HashSet<>()).addAll(held.blobs());
    }

    int unlinked = 0;
    long unlinkedBytes = 0;
    if (!releasedByType.isEmpty()) {
      Map<String, GcStrategy.Plan> plans = new TreeMap<>();
      releasedByType.forEach(
          (key, released) -> {
            // What the type still holds: the census before, less what was let go. A released blob a
            // surviving identity still names is caught by the sweep's fresh census and kept.
            Set<String> retained = new HashSet<>(before.live(key).keySet());
            retained.removeAll(released);
            plans.put(
                key, new GcStrategy.Plan(deletedByType.get(key), List.of(), released, retained));
          });
      GcSweepOutcome outcome = sweep.execute(before, plans);
      unlinked = outcome.blobsUnlinked();
      unlinkedBytes = outcome.bytesReclaimed();
    }
    GcDiskReport disk = executor.compact();
    Log.infof(
        "migration forget: %d forgotten, %d unknown, %d failed, %d blobs unlinked (%d bytes)",
        forgotten.size(), unknown.size(), failed.size(), unlinked, unlinkedBytes);
    return new MigrationForgetReport(forgotten, unknown, failed, unlinked, unlinkedBytes, disk);
  }

  /** Deletes one held identity; null when it went, else why it did not. */
  private String delete(String key, Held held, GcStrategy.GraceWindow grace) {
    if (CiBaselinesProfile.KEY.equals(key)) {
      return deleteBaseline(held, grace);
    }
    if (NpmPackagesProfile.KEY.equals(key)) {
      return deleteNpmVersion(held, grace);
    }
    GcIdentity identity = new GcIdentity(held.repository(), held.identity(), FORGOTTEN);
    GcStrategy.Plan plan =
        new GcStrategy.Plan(List.of(identity), List.of(), held.blobs(), Set.of());
    GcStrategy.Applied applied = adapter(key).delete(plan, grace);
    if (!applied.withheldByGraceWindow().isEmpty()) {
      return withheld();
    }
    if (!applied.errors().isEmpty()) {
      return String.join("; ", applied.errors());
    }
    if (applied.deleted().isEmpty()) {
      return "the delete path deleted nothing";
    }
    if (OciImagesProfile.KEY.equals(key)
        && !held.identity().contains(OciImagesGcAdapter.DIGEST_PREFIX)) {
      collectOrphanedManifests(held);
    }
    return null;
  }

  /**
   * After a tag went: deletes the manifests of its closure that no remaining tag of the image
   * reaches. The GC would collect them as untagged manifests on its next run; doing it now releases
   * their blobs in this request. A failure here leaves them as ordinary untagged manifests.
   */
  private void collectOrphanedManifests(Held tag) {
    String image = tag.identity().substring(0, tag.identity().lastIndexOf(':'));
    try {
      Map<String, OciManifest> rows = new HashMap<>();
      for (OciManifest manifest : ociManifests.listByImage(tag.repository(), image)) {
        rows.put(manifest.digest, manifest);
      }
      Set<String> reached = new HashSet<>();
      for (OciTag remaining : ociTags.listByImage(tag.repository(), image)) {
        reached.add(remaining.manifestDigest);
        OciManifest manifest = rows.get(remaining.manifestDigest);
        if (manifest != null) {
          reached.addAll(footprints.of(manifest).keySet());
        }
      }
      List<String> orphans =
          tag.blobs().stream()
              .filter(rows::containsKey)
              .filter(digest -> !reached.contains(digest))
              .sorted()
              .toList();
      if (orphans.isEmpty()) {
        return;
      }
      QuarkusTransaction.requiringNew()
          .run(
              () ->
                  orphans.forEach(
                      digest -> ociCollection.collectManifest(tag.repository(), image, digest)));
    } catch (RuntimeException failure) {
      Log.warnf(
          "migration forget: %s/%s left its manifests for the next sweep — %s",
          tag.repository(), tag.identity(), message(failure));
    }
  }

  /**
   * The npm adapter's delete, plus the dist-tags that name the version: the collect door refuses a
   * version a dist-tag still names. All in one transaction, so a refusal leaves the tags in place.
   */
  private String deleteNpmVersion(Held held, GcStrategy.GraceWindow grace) {
    int at = held.identity().lastIndexOf('@');
    String packageName = held.identity().substring(0, at);
    String version = held.identity().substring(at + 1);
    NpmVersion row = npmVersions.findOne(held.repository(), packageName, version).orElse(null);
    if (row == null) {
      return held.identity() + ": no such version row — the store moved since the census";
    }
    if (grace.withinGrace(row.createdAt) || grace.withinGrace(row.tarballBlobId)) {
      return withheld();
    }
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              npmDistTags.delete(
                  "repository = ?1 and packageName = ?2 and version = ?3",
                  held.repository(),
                  packageName,
                  version);
              npmCollection.collect(held.repository(), packageName, version);
              contentHashes.deleteOne(held.repository(), "npm", packageName, version);
            });
    return null;
  }

  /** Every record of one blob in one ci-baselines repository. GC itself never deletes these. */
  private String deleteBaseline(Held held, GcStrategy.GraceWindow grace) {
    String blobId = held.identity().substring(BASELINE_PREFIX.length());
    List<ArtifactRecord> rows =
        records.list("repository = ?1 and blobId = ?2", held.repository(), blobId);
    if (rows.isEmpty()) {
      return held.identity() + ": no such record — the store moved since the census";
    }
    if (grace.withinGrace(blobId)
        || rows.stream().anyMatch(row -> grace.withinGrace(row.createdAt))) {
      return withheld();
    }
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                records
                    .list("repository = ?1 and blobId = ?2", held.repository(), blobId)
                    .forEach(records::delete));
    return null;
  }

  private String withheld() {
    return "withheld: its row or one of its blobs was written inside the blob grace window ("
        + blobs.graceWindow()
        + "); ask again later";
  }

  private GcTypeAdapter adapter(String key) {
    return switch (key) {
      case OciImagesProfile.KEY -> oci;
      case MavenPackagesProfile.KEY -> maven;
      case NpmPackagesProfile.KEY -> npm;
      case GoModulesProfile.KEY -> go;
      case DocsProfile.KEY -> docs;
      case DaemonBinariesProfile.KEY -> daemons;
      case SbomProfile.KEY -> sboms;
      default -> throw new IllegalStateException("no adapter for " + key);
    };
  }

  private static String keyOf(String type) {
    String key = type == null ? null : TYPES.get(type);
    if (key == null) {
      throw new BadRequestException(
          "unknown type: " + type + " (known: " + new TreeSet<>(TYPES.keySet()) + ")");
    }
    return key;
  }

  private static String message(RuntimeException failure) {
    String message = failure.getMessage();
    return failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
  }
}

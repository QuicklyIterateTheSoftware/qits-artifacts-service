package eu.wohlben.qits.artifacts.gc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.artifacts.control.OciMediaTypes;
import eu.wohlben.qits.artifacts.entity.NpmDistTag;
import eu.wohlben.qits.artifacts.entity.OciManifest;
import eu.wohlben.qits.artifacts.entity.OciTag;
import eu.wohlben.qits.artifacts.gc.dto.MigrationBlob;
import eu.wohlben.qits.artifacts.gc.dto.MigrationCensusItem;
import eu.wohlben.qits.artifacts.gc.dto.MigrationCensusPage;
import eu.wohlben.qits.artifacts.gc.dto.MigrationForgetReport;
import eu.wohlben.qits.artifacts.gc.dto.MigrationItem;
import eu.wohlben.qits.blobstore.control.CiBaselinesProfile;
import eu.wohlben.qits.blobstore.entity.ArtifactRecord;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * The per-type halves of the migration forget (qits-3560) that the HTTP suite in {@code service}
 * does not reach: npm's dist-tags, ci-baselines' records, maven's coordinates, an OCI manifest two
 * tags share, and an item named twice in one request.
 */
@QuarkusTest
class ArtifactsMigrationTest extends GcFixture {

  @Inject ArtifactsMigration migration;

  @Test
  void anNpmVersionADistTagNamesIsForgottenWithItsTag() throws Exception {
    Store store = seed();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              NpmDistTag tag = new NpmDistTag();
              tag.repository = "npm";
              tag.packageName = "@qits/thing";
              tag.tag = "latest";
              tag.version = "1.0.0";
              tag.updatedAt = Instant.now();
              npmDistTags.persist(tag);
            });

    MigrationForgetReport report = migration.forget(List.of(npm("@qits/thing@1.0.0")));

    assertEquals(List.of(npm("@qits/thing@1.0.0")), report.forgotten(), report.toString());
    npmVersions.getEntityManager().clear(); // the test's session still holds the row it read
    assertTrue(npmVersions.findOne("npm", "@qits/thing", "1.0.0").isEmpty());
    assertEquals(0, npmDistTags.count("packageName = ?1 and tag = ?2", "@qits/thing", "latest"));
    assertFalse(blobStore.exists(store.tarball()), "the tarball only that version named is gone");
    assertTrue(blobStore.exists(store.shared()), "a blob another version still names stays");
    assertEquals(1, report.blobsUnlinked());
    assertEquals(TARBALL, report.bytesUnlinked());
    assertNotNull(report.disk(), "the store is compacted after the unlink");
  }

  @Test
  void aCiBaselineIsNamedByItsDigestAndForgottenWithEveryRecord() throws Exception {
    repositoryService.ensure("ci-baselines", CiBaselinesProfile.KEY);
    String blob = store(filled(77, (byte) 7));
    backdate(blob, Duration.ofDays(30));
    record("ci-baselines", blob, 77);

    MigrationCensusPage page = migration.census("ci-baselines", null, null);
    assertEquals(
        List.of(
            new MigrationCensusItem(
                "ci-baselines",
                "ci-baselines",
                "sha256:" + blob,
                List.of(new MigrationBlob("sha256:" + blob, 77)))),
        page.items());
    assertNull(page.nextCursor());

    MigrationItem item = new MigrationItem("ci-baselines", "ci-baselines", "sha256:" + blob);
    MigrationForgetReport report = migration.forget(List.of(item));

    assertEquals(List.of(item), report.forgotten(), report.toString());
    assertEquals(0, records.count("blobId", blob));
    assertFalse(blobStore.exists(blob));
    assertEquals(List.of(), migration.census("ci-baselines", null, null).items());
  }

  @Test
  void aChangelogSiteTheGcNeverOffersIsListedAndForgotten() throws Exception {
    repositoryService.ensure("docs", eu.wohlben.qits.artifacts.control.DocsProfile.KEY);
    String page = store(filled(33, (byte) 3));
    backdate(page, Duration.ofDays(30));
    docsSite(
        "docs",
        "@changelog/qits-ci-service",
        "2026.1210.1",
        Instant.now().minus(Duration.ofDays(30)),
        null,
        Map.of(),
        page);

    List<MigrationCensusItem> items = migration.census("docs", null, null).items();
    assertEquals(
        List.of(
            new MigrationCensusItem(
                "docs",
                "docs",
                "@changelog/qits-ci-service@2026.1210.1",
                List.of(new MigrationBlob("sha256:" + page, 33)))),
        items);

    MigrationItem item =
        new MigrationItem("docs", "docs", "@changelog/qits-ci-service@2026.1210.1");
    MigrationForgetReport report = migration.forget(List.of(item));

    assertEquals(List.of(item), report.forgotten(), report.toString());
    assertEquals(0, docsSites.count());
    assertFalse(blobStore.exists(page));
  }

  @Test
  void aMavenCoordinateIsForgottenWholeUnderTheIdentityTheCensusNames() throws Exception {
    MavenStore store = seedMaven();
    List<MigrationCensusItem> items = migration.census("maven-packages", null, null).items();
    assertEquals(1, items.size(), items.toString());
    MigrationCensusItem coordinate = items.get(0);
    assertEquals(
        List.of(
                new MigrationBlob("sha256:" + store.jar(), MAVEN_JAR),
                new MigrationBlob("sha256:" + store.pom(), MAVEN_POM))
            .stream()
            .sorted(java.util.Comparator.comparing(MigrationBlob::digest))
            .toList(),
        coordinate.blobs());

    MigrationItem item =
        new MigrationItem("maven-packages", coordinate.repository(), coordinate.identity());
    MigrationForgetReport report = migration.forget(List.of(item));

    assertEquals(List.of(item), report.forgotten(), report.toString());
    assertEquals(0, mavenArtifacts.count());
    assertFalse(blobStore.exists(store.jar()));
    assertFalse(blobStore.exists(store.pom()));
    assertEquals(2, report.blobsUnlinked());
  }

  @Test
  void aManifestTwoTagsShareGoesWithTheSecondTagOnly() throws Exception {
    repositoryService.ensure("qits", eu.wohlben.qits.artifacts.control.OciImagesProfile.KEY);
    String config = store(filled(CONFIG, (byte) 1));
    String layer = store(filled(LAYER_KEPT, (byte) 2));
    byte[] document = imageManifest(config, Map.of(layer, (long) LAYER_KEPT));
    String manifest = store(document);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              OciManifest row = new OciManifest();
              row.repository = "qits";
              row.imageName = "alpha";
              row.digest = manifest;
              row.mediaType = OciMediaTypes.OCI_MANIFEST_V1;
              row.size = document.length;
              row.createdAt = Instant.now();
              ociManifests.persist(row);
              for (String name : List.of("2026.1210.1", "latest")) {
                OciTag tag = new OciTag();
                tag.repository = "qits";
                tag.imageName = "alpha";
                tag.tag = name;
                tag.manifestDigest = manifest;
                tag.updatedAt = Instant.now();
                ociTags.persist(tag);
              }
            });
    for (String blob : List.of(config, layer, manifest)) {
      backdate(blob, Duration.ofDays(30));
    }

    MigrationForgetReport first = migration.forget(List.of(oci("alpha:2026.1210.1")));
    assertEquals(List.of(oci("alpha:2026.1210.1")), first.forgotten(), first.toString());
    assertEquals(0, first.blobsUnlinked(), "the latest tag still reaches every blob");
    assertTrue(ociManifests.findOne("qits", "alpha", manifest).isPresent());

    MigrationForgetReport second = migration.forget(List.of(oci("alpha:latest")));
    assertEquals(List.of(oci("alpha:latest")), second.forgotten(), second.toString());
    ociManifests.getEntityManager().clear(); // the test's session still holds the row it read
    assertTrue(ociManifests.findOne("qits", "alpha", manifest).isEmpty());
    assertEquals(3, second.blobsUnlinked());
    assertEquals(CONFIG + LAYER_KEPT + document.length, second.bytesUnlinked());
  }

  @Test
  void anItemNamedTwiceInOneRequestIsForgottenOnceThenUnknown() throws Exception {
    seed();
    MigrationItem item = npm("@qits/thing@1.0.0");

    MigrationForgetReport report = migration.forget(List.of(item, item));

    assertEquals(List.of(item), report.forgotten(), report.toString());
    assertEquals(List.of(item), report.unknown());
    assertEquals(List.of(), report.failed());
  }

  private static MigrationItem npm(String identity) {
    return new MigrationItem("npm-packages", "npm", identity);
  }

  private static MigrationItem oci(String identity) {
    return new MigrationItem("oci-images", "qits", identity);
  }

  private void record(String repository, String blobId, long size) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              ArtifactRecord row = new ArtifactRecord();
              row.id = UUID.randomUUID().toString();
              row.repository = repository;
              row.blobId = blobId;
              row.mediatype = "image/png";
              row.size = size;
              row.createdAt = Instant.now().minus(Duration.ofDays(30));
              row.metadata.put("git.repository.name", "qits-landing-app");
              row.metadata.put("qits.path", "baseline.png");
              records.persist(row);
            });
  }
}

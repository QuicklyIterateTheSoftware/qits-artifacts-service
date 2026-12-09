package eu.wohlben.qits.artifacts.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;

import eu.wohlben.qits.SuiteBearers;
import eu.wohlben.qits.artifacts.control.ArtifactsRepositorySeeder;
import eu.wohlben.qits.artifacts.entity.DocsSite;
import eu.wohlben.qits.artifacts.entity.MavenArtifact;
import eu.wohlben.qits.artifacts.entity.NpmDistTag;
import eu.wohlben.qits.artifacts.entity.NpmVersion;
import eu.wohlben.qits.artifacts.entity.OciManifest;
import eu.wohlben.qits.artifacts.entity.OciTag;
import eu.wohlben.qits.artifacts.entity.SbomDocument;
import eu.wohlben.qits.artifacts.entity.DaemonBinary;
import eu.wohlben.qits.artifacts.persistence.ContentHashRepository;
import eu.wohlben.qits.artifacts.persistence.DaemonBinaryRepository;
import eu.wohlben.qits.artifacts.persistence.DocsSiteRepository;
import eu.wohlben.qits.artifacts.persistence.MavenArtifactRepository;
import eu.wohlben.qits.artifacts.persistence.NpmDistTagRepository;
import eu.wohlben.qits.artifacts.persistence.NpmVersionRepository;
import eu.wohlben.qits.artifacts.persistence.NpmVersionTombstoneRepository;
import eu.wohlben.qits.artifacts.persistence.OciManifestRepository;
import eu.wohlben.qits.artifacts.persistence.OciTagRepository;
import eu.wohlben.qits.artifacts.persistence.ReleaseOriginRepository;
import eu.wohlben.qits.artifacts.persistence.ReleaseVouchRepository;
import eu.wohlben.qits.artifacts.persistence.SbomDocumentRepository;
import eu.wohlben.qits.blobstore.control.MetadataKeys;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * {@code POST /applications/{application}/purge} (qits-1941): a retired application's packages go
 * from every store type, and nothing whose name merely LOOKS like the application's goes with them —
 * nor any version of a matching name that another repository published (qits-3406).
 *
 * <p>Two kinds of row are the point of the seeding. The look-alikes: the candidate rules are name
 * equalities, and each unrelated row here is one a prefix or substring match would have taken —
 * {@code @contracts/xy} and {@code @contracts/x-other} beside {@code @contracts/x}, {@code
 * xy-golden-masters} beside {@code x-golden-masters}, {@code x-other-service-pacts-y} beside the
 * application's own pacts, the group {@code eu.wohlben.qits.x} beside the artifact {@code x}, the
 * image {@code xy} beside {@code x}. And the publishers: every version the purge is meant to take
 * carries a {@code release_origin} row (or, for docs, {@code git.repository.name}) naming {@code
 * x-service} or {@code x-frontend}, while {@code y-service-pacts-x-service} is recorded as {@code
 * y-service}'s — the consumer publishes it, so naming {@code x-service} leaves it. The cases that
 * add a second publisher ({@code x-goservice}) to the same names seed their extra versions
 * themselves, and so do the cases about vouches (qits-3598): a {@code release_vouch} row is a
 * repository that declared an existing version current, which makes the version that repository's
 * too. The rows are written straight into the tables: what is on trial
 * is which rows the purge selects and that it removes them through the collection doors, not how a
 * publish lands. The service module has no table reset, so the suite removes its own rows after
 * every case.
 */
@QuarkusTest
class ApplicationPurgeTest {

  private static final String PURGE = "/artifacts/api/applications/{application}/purge";
  private static final String BODY = "{\"repositories\":[\"x-service\",\"x-frontend\"]}";
  private static final String ONLY_X_SERVICE = "{\"repositories\":[\"x-service\"]}";

  private static final String DOCS = ArtifactsRepositorySeeder.DOCS;
  private static final String MAVEN = ArtifactsRepositorySeeder.MAVEN;
  private static final String NPM = ArtifactsRepositorySeeder.NPM;
  private static final String IMAGES = ArtifactsRepositorySeeder.IMAGES;
  private static final String SBOMS = ArtifactsRepositorySeeder.SBOMS;

  private static final List<String> SITES =
      List.of("@contracts/x", "@changelog/x-service", "@changelog/z-thing", "@contracts/xy",
          "@contracts/x-other", "@contracts/runner-thing");
  private static final List<String> ARTIFACTS =
      List.of("x-golden-masters", "x-service-pacts-y-service", "y-service-pacts-x-service",
          "xy-golden-masters", "x-other-service-pacts-y");
  private static final String GROUP = "eu.wohlben.qits";

  /**
   * Every file seeded: one release pom per artifact, a second version and a jar of the
   * application's golden masters, an artifact-level file outside every version directory (it goes
   * with the artifact), and the GROUP {@code eu.wohlben.qits.x}, which is not the artifact {@code x}.
   */
  private static final List<String> MAVEN_PATHS =
      java.util.stream.Stream.concat(
              ARTIFACTS.stream()
                  .map(artifactId -> artifactId + "/2100.1.0/" + artifactId + "-2100.1.0.pom"),
              java.util.stream.Stream.of(
                  "x-golden-masters/2100.1.0/x-golden-masters-2100.1.0.jar",
                  "x-golden-masters/2100.2.0/x-golden-masters-2100.2.0.pom",
                  "x-golden-masters/maven-metadata.xml.sha1",
                  "x/foo/2100.1.0/foo-2100.1.0.pom"))
          .map(underGroup -> "eu/wohlben/qits/" + underGroup)
          .toList();

  private static final List<String> SBOM_NAMES =
      List.of("qits/x", "qits/xy", GROUP + ":x-golden-masters", GROUP + ":x-runner-protocol");

  /** Every package name a {@code release_origin} or {@code release_vouch} row is seeded for. */
  private static final List<String> ORIGIN_NAMES =
      List.of(
          "@contracts/x",
          "@changelog/x-service",
          GROUP + ":x-golden-masters",
          GROUP + ":x-service-pacts-y-service",
          GROUP + ":y-service-pacts-x-service",
          "@qits/x-golden-masters",
          "qits/x",
          GROUP + ":x-runner-protocol",
          GROUP + ":x-runner-api",
          GROUP + ":y-runner-protocol",
          "org.example:x-thing",
          "@qits/runner-thing",
          "qits/x-runner",
          "@contracts/runner-thing",
          "x-runner-daemon");

  private static final List<String> NPM_PACKAGES =
      List.of("@qits/x-golden-masters", "@qits/xy-golden-masters");

  /** Seeded by the qits-3629 case alone, removed after every case with the rest. */
  private static final List<String> NPM_CLEANUP =
      List.of("@qits/x-golden-masters", "@qits/xy-golden-masters", "@qits/runner-thing");
  private static final List<String> IMAGE_NAMES = List.of("x", "xy", "x-runner");
  private static final String DAEMONS = ArtifactsRepositorySeeder.DAEMONS;

  private static final String MANIFEST_X = "1".repeat(64);
  private static final String MANIFEST_XY = "2".repeat(64);
  private static final String MANIFEST_X2 = "3".repeat(64);
  private static final String MANIFEST_X3 = "4".repeat(64);
  private static final String MANIFEST_UNTAGGED = "5".repeat(64);
  private static final String BLOB = "f".repeat(64);
  private static final Instant AT = Instant.parse("2026-11-01T00:00:00Z");

  @Inject ArtifactsRepositorySeeder seeder;
  @Inject DocsSiteRepository sites;
  @Inject MavenArtifactRepository mavenArtifacts;
  @Inject NpmVersionRepository npmVersions;
  @Inject NpmDistTagRepository npmDistTags;
  @Inject NpmVersionTombstoneRepository npmTombstones;
  @Inject OciTagRepository ociTags;
  @Inject OciManifestRepository ociManifests;
  @Inject SbomDocumentRepository sbomDocuments;
  @Inject ContentHashRepository contentHashes;
  @Inject ReleaseOriginRepository releaseOrigins;
  @Inject ReleaseVouchRepository releaseVouches;
  @Inject DaemonBinaryRepository daemonBinaries;

  @BeforeEach
  void seed() {
    seeder.ensureDefaults();
    cleanUp();
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              site("@contracts/x", "2100.1.0", null);
              site("@changelog/x-service", "2100.1.0", null);
              site("@changelog/x-service", "2100.2.0", null);
              // Named for nothing here, but published FROM a named repository.
              site("@changelog/z-thing", "2100.1.0", "x-frontend");
              site("@contracts/xy", "2100.1.0", null);
              site("@contracts/x-other", "2100.1.0", "x-other");

              MAVEN_PATHS.forEach(this::mavenFile);
              for (String artifactId : ARTIFACTS) {
                contentHash(MAVEN, "maven", GROUP + ":" + artifactId, "2100.1.0");
              }

              for (String name : NPM_PACKAGES) {
                npmVersion(name, "2100.1.0");
                npmDistTag(name, "latest", "2100.1.0");
                contentHash(NPM, "npm", name, "2100.1.0");
              }

              image("x", "2100.1.0", MANIFEST_X);
              image("xy", "2100.1.0", MANIFEST_XY);

              sbom("docker", "qits/x", "2100.1.0");
              sbom("maven", "eu.wohlben.qits:x-golden-masters", "2100.1.0");
              sbom("docker", "qits/xy", "2100.1.0");

              // Who published what. @changelog/z-thing is attributed by its docs metadata alone.
              origin("docs", "@contracts/x", "2100.1.0", "x-service");
              origin("docs", "@changelog/x-service", "2100.1.0", "x-service");
              origin("docs", "@changelog/x-service", "2100.2.0", "x-service");
              origin("maven", GROUP + ":x-golden-masters", "2100.1.0", "x-service");
              origin("maven", GROUP + ":x-golden-masters", "2100.2.0", "x-service");
              origin("maven", GROUP + ":x-service-pacts-y-service", "2100.1.0", "x-service");
              // The consumer's pacts against x-service are the consumer's release.
              origin("maven", GROUP + ":y-service-pacts-x-service", "2100.1.0", "y-service");
              origin("npm", "@qits/x-golden-masters", "2100.1.0", "x-service");
              origin("docker", "qits/x", "2100.1.0", "x-service");
            });
  }

  @AfterEach
  void cleanUp() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // Bulk deletes: the files and metadata of a docs version cascade in the schema.
              sites.delete("repository = ?1 and name in ?2", DOCS, SITES);
              mavenArtifacts.delete(
                  "repository = ?1 and (path in ?2 or path like ?3 or path like ?4 or path like ?5"
                      + " or path like ?6 or path like ?7)",
                  MAVEN,
                  MAVEN_PATHS,
                  "eu/wohlben/qits/x-golden-masters/%",
                  "eu/wohlben/qits/x-runner-protocol/%",
                  "eu/wohlben/qits/x-runner-api/%",
                  "eu/wohlben/qits/y-runner-protocol/%",
                  "org/example/x-thing/%");
              daemonBinaries.delete("repository = ?1 and name = ?2", DAEMONS, "x-runner-daemon");
              contentHashes.delete(
                  "repository = ?1 and packageName in ?2",
                  MAVEN,
                  java.util.stream.Stream.concat(
                          ARTIFACTS.stream().map(artifactId -> GROUP + ":" + artifactId),
                          java.util.stream.Stream.of(GROUP + ":x-runner-protocol"))
                      .toList());
              contentHashes.delete("repository = ?1 and packageName in ?2", NPM, NPM_CLEANUP);
              npmDistTags.delete("repository = ?1 and packageName in ?2", NPM, NPM_CLEANUP);
              npmVersions.delete("repository = ?1 and packageName in ?2", NPM, NPM_CLEANUP);
              npmTombstones.delete("repository = ?1 and packageName in ?2", NPM, NPM_CLEANUP);
              ociTags.delete("repository = ?1 and imageName in ?2", IMAGES, IMAGE_NAMES);
              ociManifests.delete("repository = ?1 and imageName in ?2", IMAGES, IMAGE_NAMES);
              sbomDocuments.delete("repository = ?1 and packageName in ?2", SBOMS, SBOM_NAMES);
              releaseOrigins.delete("packageName in ?1", ORIGIN_NAMES);
              releaseVouches.delete("packageName in ?1", ORIGIN_NAMES);
            });
  }

  @Test
  void thePurgeTakesExactlyTheApplicationsPackagesAndSaysSo() {
    List<Map<String, Object>> removed =
        given()
            .header("Authorization", SuiteBearers.platform())
            .contentType(ContentType.JSON)
            .body(BODY)
            .when()
            .post(PURGE, "x")
            .then()
            .statusCode(200)
            .body("application", is("x"))
            .extract()
            .jsonPath()
            .getList("removed");

    assertThat(
        removed.stream().map(ApplicationPurgeTest::line).toList(),
        contains(
            "docs docs @changelog/x-service [2100.1.0, 2100.2.0]",
            "docs docs @changelog/z-thing [2100.1.0]",
            "docs docs @contracts/x [2100.1.0]",
            "maven maven eu.wohlben.qits:x-golden-masters [2100.1.0, 2100.2.0]",
            "maven maven eu.wohlben.qits:x-service-pacts-y-service [2100.1.0]",
            "npm npm @qits/x-golden-masters [2100.1.0]",
            "oci qits x [2100.1.0, sha256:" + MANIFEST_X + "]",
            "sbom sboms docker/qits/x [2100.1.0]",
            "sbom sboms maven/eu.wohlben.qits:x-golden-masters [2100.1.0]"));

    // What went is gone from the tables, every look-alike is still standing, and so are the
    // consumer's pacts against x-service: y-service published them.
    assertThat(sites.listNames(DOCS), hasItems("@contracts/xy", "@contracts/x-other"));
    assertThat(sites.listNames(DOCS), not(hasItem("@contracts/x")));
    assertThat(sites.listNames(DOCS), not(hasItem("@changelog/x-service")));
    assertThat(sites.listNames(DOCS), not(hasItem("@changelog/z-thing")));
    assertThat(
        mavenArtifacts.listPaths(MAVEN).stream().filter(MAVEN_PATHS::contains).toList(),
        containsInAnyOrder(
            "eu/wohlben/qits/xy-golden-masters/2100.1.0/xy-golden-masters-2100.1.0.pom",
            "eu/wohlben/qits/x-other-service-pacts-y/2100.1.0/x-other-service-pacts-y-2100.1.0.pom",
            "eu/wohlben/qits/y-service-pacts-x-service/2100.1.0/y-service-pacts-x-service-2100.1.0.pom",
            "eu/wohlben/qits/x/foo/2100.1.0/foo-2100.1.0.pom"));
    assertFalse(
        contentHashes.findOne(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.1.0").isPresent());
    assertTrue(
        contentHashes.findOne(MAVEN, "maven", GROUP + ":xy-golden-masters", "2100.1.0").isPresent());
    assertFalse(npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertThat(npmDistTags.listTags(NPM, "@qits/x-golden-masters"), empty());
    // The door's tombstone: a decommissioned coordinate never comes to mean other bytes.
    assertTrue(npmTombstones.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertFalse(
        contentHashes.findOne(NPM, "npm", "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertTrue(npmVersions.findOne(NPM, "@qits/xy-golden-masters", "2100.1.0").isPresent());
    assertThat(npmDistTags.listTags(NPM, "@qits/xy-golden-masters"), hasSize(1));
    assertTrue(
        contentHashes.findOne(NPM, "npm", "@qits/xy-golden-masters", "2100.1.0").isPresent());
    assertThat(ociTags.listByImage(IMAGES, "x"), empty());
    assertThat(ociManifests.listByImage(IMAGES, "x"), empty());
    assertThat(ociTags.listByImage(IMAGES, "xy"), hasSize(1));
    assertThat(ociManifests.listByImage(IMAGES, "xy"), hasSize(1));
    assertFalse(sbomDocuments.findOne(SBOMS, "docker", "qits/x", "2100.1.0").isPresent());
    assertTrue(sbomDocuments.findOne(SBOMS, "docker", "qits/xy", "2100.1.0").isPresent());
  }

  @Test
  void aSecondPurgeFindsNothingAndSaysSo() {
    purgeAsThePlatform().body("removed", not(empty()));
    purgeAsThePlatform().body("application", is("x")).body("removed", empty());
  }

  @Test
  void onlyThePlatformMayPurgeAndARefusalRemovesNothing() {
    for (String caller :
        List.of(
            SuiteBearers.operator(),
            SuiteBearers.bearer("an-agent", "qits:agent"),
            SuiteBearers.ciRun())) {
      given()
          .header("Authorization", caller)
          .contentType(ContentType.JSON)
          .body(BODY)
          .when()
          .post(PURGE, "x")
          .then()
          .statusCode(403);
    }
    given().contentType(ContentType.JSON).body(BODY).when().post(PURGE, "x").then().statusCode(401);

    assertThat(sites.listNames(DOCS), hasItem("@contracts/x"));
    assertThat(ociTags.listByImage(IMAGES, "x"), hasSize(1));
  }

  @Test
  void aPurgeNamingNoRepositoryRemovesNothing() {
    // The application's name makes candidates; only a named repository's records attribute a
    // version. No body, an empty object and an empty list are all that answer.
    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .post(PURGE, "x")
        .then()
        .statusCode(200)
        .body("application", is("x"))
        .body("removed", empty());
    for (String body : List.of("{}", "{\"repositories\":[]}")) {
      given()
          .header("Authorization", SuiteBearers.platform())
          .contentType(ContentType.JSON)
          .body(body)
          .when()
          .post(PURGE, "x")
          .then()
          .statusCode(200)
          .body("removed", empty());
    }
    assertThat(sites.listNames(DOCS), hasItems("@contracts/x", "@changelog/x-service"));
    assertThat(
        mavenArtifacts.listPaths(MAVEN).stream().filter(MAVEN_PATHS::contains).toList(),
        containsInAnyOrder(MAVEN_PATHS.toArray()));
    assertTrue(npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertThat(ociTags.listByImage(IMAGES, "x"), hasSize(1));
    assertTrue(sbomDocuments.findOne(SBOMS, "docker", "qits/x", "2100.1.0").isPresent());
  }

  @Test
  void aVersionWithNoRecordedPublisherStays() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // No row at all for the contract site; a row naming no repository for the npm one.
              releaseOrigins.delete("packageType = ?1 and packageName = ?2", "docs", "@contracts/x");
              releaseOrigins.delete(
                  "packageType = ?1 and packageName = ?2", "npm", "@qits/x-golden-masters");
              releaseOrigins.record(
                  "npm", "@qits/x-golden-masters", "2100.1.0", "x-service-rr-1", null, AT);
            });

    List<Map<String, Object>> removed = purgeAsThePlatform().extract().jsonPath().getList("removed");

    List<Object> names = removed.stream().map(entry -> entry.get("name")).toList();
    assertThat(names, not(hasItem("@contracts/x")));
    assertThat(names, not(hasItem("@qits/x-golden-masters")));
    assertThat(names, hasItem("@changelog/x-service"));
    assertThat(sites.listNames(DOCS), hasItem("@contracts/x"));
    assertTrue(npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertThat(npmDistTags.listTags(NPM, "@qits/x-golden-masters"), hasSize(1));
  }

  /**
   * One name, two publishers, in every type: {@code x-service} retired and {@code x-goservice}
   * still publishes under the same names (the qits-githost-golden-masters case). Only x-service's
   * versions go, the report lists exactly those, and each package stays whole for x-goservice — its
   * dist-tag, its manifests, its maven-metadata.
   */
  @Test
  void aNameTwoRepositoriesPublishLosesOnlyTheNamedRepositorysVersions() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              // docs: one later version attributed by its metadata, one by release_origin only.
              site("@contracts/x", "2100.3.0", "x-goservice");
              site("@contracts/x", "2100.4.0", null);
              origin("docs", "@contracts/x", "2100.4.0", "x-goservice");

              // maven: x-goservice's version keeps the artifact-level file; a content hash whose
              // files are gone is judged by its own version's publisher.
              mavenFile("eu/wohlben/qits/x-golden-masters/2100.3.0/x-golden-masters-2100.3.0.pom");
              origin("maven", GROUP + ":x-golden-masters", "2100.3.0", "x-goservice");
              contentHash(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.3.0");
              contentHash(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.0.9");
              origin("maven", GROUP + ":x-golden-masters", "2100.0.9", "x-service");

              // npm: x-goservice's version keeps its own dist-tag; `latest` names x-service's.
              npmVersion("@qits/x-golden-masters", "2100.3.0");
              npmDistTag("@qits/x-golden-masters", "next", "2100.3.0");
              origin("npm", "@qits/x-golden-masters", "2100.3.0", "x-goservice");

              // oci: x-service's 2100.2.0 alone names MANIFEST_X2; x-goservice's 2100.1.1 also
              // names MANIFEST_X, so that manifest survives its removed tag; one untagged stays.
              imageTag("x", "2100.2.0", MANIFEST_X2, true);
              origin("docker", "qits/x", "2100.2.0", "x-service");
              imageTag("x", "2100.1.1", MANIFEST_X, false);
              origin("docker", "qits/x", "2100.1.1", "x-goservice");
              imageTag("x", "2100.3.0", MANIFEST_X3, true);
              origin("docker", "qits/x", "2100.3.0", "x-goservice");
              untaggedManifest("x", MANIFEST_UNTAGGED);

              // sbom: judged by the publisher of the image tag it describes; 2100.5.0 has none.
              sbom("docker", "qits/x", "2100.3.0");
              sbom("docker", "qits/x", "2100.5.0");
            });

    List<Map<String, Object>> removed =
        given()
            .header("Authorization", SuiteBearers.platform())
            .contentType(ContentType.JSON)
            .body(ONLY_X_SERVICE)
            .when()
            .post(PURGE, "x")
            .then()
            .statusCode(200)
            .extract()
            .jsonPath()
            .getList("removed");

    assertThat(
        removed.stream().map(ApplicationPurgeTest::line).toList(),
        contains(
            "docs docs @changelog/x-service [2100.1.0, 2100.2.0]",
            "docs docs @contracts/x [2100.1.0]",
            "maven maven eu.wohlben.qits:x-golden-masters [2100.0.9, 2100.1.0, 2100.2.0]",
            "maven maven eu.wohlben.qits:x-service-pacts-y-service [2100.1.0]",
            "npm npm @qits/x-golden-masters [2100.1.0]",
            "oci qits x [2100.1.0, 2100.2.0, sha256:" + MANIFEST_X2 + "]",
            "sbom sboms docker/qits/x [2100.1.0]",
            "sbom sboms maven/eu.wohlben.qits:x-golden-masters [2100.1.0]"));

    // docs: x-goservice's two versions of the site stand.
    assertFalse(sites.findOne(DOCS, "@contracts/x", "2100.1.0").isPresent());
    assertTrue(sites.findOne(DOCS, "@contracts/x", "2100.3.0").isPresent());
    assertTrue(sites.findOne(DOCS, "@contracts/x", "2100.4.0").isPresent());
    // x-frontend was not named this time, so the site only it published stays.
    assertThat(sites.listNames(DOCS), hasItem("@changelog/z-thing"));

    // maven: x-goservice's version and the artifact-level file stand; hashes follow versions.
    assertThat(
        mavenArtifacts.listPaths(MAVEN).stream()
            .filter(path -> path.startsWith("eu/wohlben/qits/x-golden-masters/"))
            .toList(),
        containsInAnyOrder(
            "eu/wohlben/qits/x-golden-masters/2100.3.0/x-golden-masters-2100.3.0.pom",
            "eu/wohlben/qits/x-golden-masters/maven-metadata.xml.sha1"));
    assertTrue(
        contentHashes.findOne(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.3.0").isPresent());
    assertFalse(
        contentHashes.findOne(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.1.0").isPresent());
    assertFalse(
        contentHashes.findOne(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.0.9").isPresent());

    // npm: the removed version's tag went, x-goservice's tag and version stand.
    assertFalse(npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertTrue(npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.3.0").isPresent());
    assertThat(
        npmDistTags.listTags(NPM, "@qits/x-golden-masters").stream()
            .map(tag -> tag.tag + "=" + tag.version)
            .toList(),
        contains("next=2100.3.0"));

    // oci: surviving tags, the manifest a surviving tag shares, and the untagged one stand.
    assertThat(
        ociTags.listByImage(IMAGES, "x").stream().map((OciTag tag) -> tag.tag).toList(),
        containsInAnyOrder("2100.1.1", "2100.3.0"));
    assertThat(
        ociManifests.listByImage(IMAGES, "x").stream().map((OciManifest m) -> m.digest).toList(),
        containsInAnyOrder(MANIFEST_X, MANIFEST_X3, MANIFEST_UNTAGGED));

    // sbom: x-goservice's document and the unattributed one stand.
    assertFalse(sbomDocuments.findOne(SBOMS, "docker", "qits/x", "2100.1.0").isPresent());
    assertTrue(sbomDocuments.findOne(SBOMS, "docker", "qits/x", "2100.3.0").isPresent());
    assertTrue(sbomDocuments.findOne(SBOMS, "docker", "qits/x", "2100.5.0").isPresent());

    // Idempotent: what is left is x-goservice's or nobody's, so a second call takes nothing.
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(ONLY_X_SERVICE)
        .when()
        .post(PURGE, "x")
        .then()
        .statusCode(200)
        .body("removed", empty());
  }

  /**
   * Every package a named repository is recorded as publishing is a candidate, whatever it is
   * called (qits-3629: {@code qits-workspaces-runner-daemon} published {@code
   * qits-workspaces-runner-protocol}). No name here matches a naming rule for {@code x}. The same
   * kind of name published by {@code y-service} stays, and so does one {@code y-goservice} vouched
   * for: a candidate is still judged by its publisher and vouchers together.
   */
  @Test
  void aNamedRepositorysPackagesGoWhateverTheyAreCalled() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              mavenFile("eu/wohlben/qits/x-runner-protocol/2100.1.0/x-runner-protocol-2100.1.0.pom");
              mavenFile("eu/wohlben/qits/x-runner-protocol/2100.1.0/x-runner-protocol-2100.1.0.jar");
              mavenFile("eu/wohlben/qits/x-runner-protocol/maven-metadata.xml");
              contentHash(MAVEN, "maven", GROUP + ":x-runner-protocol", "2100.1.0");
              origin("maven", GROUP + ":x-runner-protocol", "2100.1.0", "x-service");
              mavenFile("eu/wohlben/qits/y-runner-protocol/2100.1.0/y-runner-protocol-2100.1.0.pom");
              origin("maven", GROUP + ":y-runner-protocol", "2100.1.0", "y-service");
              mavenFile("eu/wohlben/qits/x-runner-api/2100.1.0/x-runner-api-2100.1.0.pom");
              origin("maven", GROUP + ":x-runner-api", "2100.1.0", "x-service");
              vouch("maven", GROUP + ":x-runner-api", "2100.1.0", "y-goservice");
              // Outside the platform group: only the publisher record makes it a candidate.
              mavenFile("org/example/x-thing/2100.1.0/x-thing-2100.1.0.pom");
              origin("maven", "org.example:x-thing", "2100.1.0", "x-service");

              npmVersion("@qits/runner-thing", "2100.1.0");
              npmDistTag("@qits/runner-thing", "latest", "2100.1.0");
              origin("npm", "@qits/runner-thing", "2100.1.0", "x-service");

              image("x-runner", "2100.1.0", MANIFEST_X3);
              origin("docker", "qits/x-runner", "2100.1.0", "x-service");

              site("@contracts/runner-thing", "2100.1.0", null);
              origin("docs", "@contracts/runner-thing", "2100.1.0", "x-service");

              daemon("x-runner-daemon", "2100.1.0");
              origin("daemon", "x-runner-daemon", "2100.1.0", "x-service");

              sbom("maven", GROUP + ":x-runner-protocol", "2100.1.0");
            });

    List<Map<String, Object>> removed =
        purgeAsThePlatform().extract().jsonPath().getList("removed");

    assertThat(
        removed.stream().map(ApplicationPurgeTest::line).toList(),
        hasItems(
            "daemon daemons x-runner-daemon [2100.1.0]",
            "docs docs @contracts/runner-thing [2100.1.0]",
            "maven maven eu.wohlben.qits:x-runner-protocol [2100.1.0]",
            "maven maven org.example:x-thing [2100.1.0]",
            "npm npm @qits/runner-thing [2100.1.0]",
            "oci qits x-runner [2100.1.0, sha256:" + MANIFEST_X3 + "]",
            "sbom sboms maven/eu.wohlben.qits:x-runner-protocol [2100.1.0]"));
    List<Object> names = removed.stream().map(entry -> entry.get("name")).toList();
    assertThat(names, not(hasItem(GROUP + ":y-runner-protocol")));
    assertThat(names, not(hasItem(GROUP + ":x-runner-api")));

    assertThat(
        mavenArtifacts.listPaths(MAVEN).stream()
            .filter(
                path ->
                    path.contains("runner-protocol/")
                        || path.contains("runner-api/")
                        || path.contains("x-thing/"))
            .toList(),
        containsInAnyOrder(
            "eu/wohlben/qits/y-runner-protocol/2100.1.0/y-runner-protocol-2100.1.0.pom",
            "eu/wohlben/qits/x-runner-api/2100.1.0/x-runner-api-2100.1.0.pom"));
    assertFalse(
        contentHashes.findOne(MAVEN, "maven", GROUP + ":x-runner-protocol", "2100.1.0").isPresent());
    assertFalse(npmVersions.findOne(NPM, "@qits/runner-thing", "2100.1.0").isPresent());
    assertThat(ociTags.listByImage(IMAGES, "x-runner"), empty());
    assertThat(ociManifests.listByImage(IMAGES, "x-runner"), empty());
    assertThat(sites.listNames(DOCS), not(hasItem("@contracts/runner-thing")));
    assertFalse(daemonBinaries.findOne(DAEMONS, "x-runner-daemon", "2100.1.0").isPresent());
    assertFalse(
        sbomDocuments.findOne(SBOMS, "maven", GROUP + ":x-runner-protocol", "2100.1.0").isPresent());
  }

  @Test
  void anOddNameOrBodyIsRefusedBeforeAnythingIsRemoved() {
    for (String body :
        List.of(
            "{\"repositories\":[\"\"]}",
            "{\"repositories\":[\"X-Service\"]}",
            "{\"repositories\":[\"-x\"]}",
            "{\"repositories\":\"x-service\"}",
            "not json")) {
      given()
          .header("Authorization", SuiteBearers.platform())
          .contentType(ContentType.JSON)
          .body(body)
          .when()
          .post(PURGE, "x")
          .then()
          .statusCode(400);
    }
    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .post(PURGE, "X")
        .then()
        .statusCode(400);
    assertThat(sites.listNames(DOCS), hasItem("@contracts/x"));
  }

  // --- vouches (qits-3598) -----------------------------------------------------------------------

  /**
   * A maven version x-service uploaded and x-goservice later declared current ("unchanged since
   * 2100.2.0") is x-goservice's current version too: a purge naming only x-service keeps it, and the
   * artifact-level file with it, while the version nobody else vouched for goes.
   */
  @Test
  void aMavenVersionAnUnnamedRepositoryVouchedForStays() {
    QuarkusTransaction.requiringNew()
        .run(() -> vouch("maven", GROUP + ":x-golden-masters", "2100.2.0", "x-goservice"));

    List<Map<String, Object>> removed = purge(ONLY_X_SERVICE);

    assertThat(
        removed.stream().map(ApplicationPurgeTest::line).toList(),
        hasItem("maven maven eu.wohlben.qits:x-golden-masters [2100.1.0]"));
    assertThat(
        mavenArtifacts.listPaths(MAVEN).stream()
            .filter(path -> path.startsWith("eu/wohlben/qits/x-golden-masters/"))
            .toList(),
        containsInAnyOrder(
            "eu/wohlben/qits/x-golden-masters/2100.2.0/x-golden-masters-2100.2.0.pom",
            "eu/wohlben/qits/x-golden-masters/maven-metadata.xml.sha1"));
  }

  /** The npm twin: the vouched-for version stays, and so does every dist-tag; no tombstone. */
  @Test
  void anNpmVersionAnUnnamedRepositoryVouchedForStaysWithItsDistTags() {
    QuarkusTransaction.requiringNew()
        .run(() -> vouch("npm", "@qits/x-golden-masters", "2100.1.0", "x-goservice"));

    List<Map<String, Object>> removed = purge(ONLY_X_SERVICE);

    assertThat(
        removed.stream().map(entry -> entry.get("name")).toList(),
        not(hasItem("@qits/x-golden-masters")));
    assertTrue(npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertThat(
        npmDistTags.listTags(NPM, "@qits/x-golden-masters").stream()
            .map(tag -> tag.tag + "=" + tag.version)
            .toList(),
        contains("latest=2100.1.0"));
    assertFalse(npmTombstones.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertTrue(
        contentHashes.findOne(NPM, "npm", "@qits/x-golden-masters", "2100.1.0").isPresent());
  }

  /**
   * Every other type judges the same set: a docs version, an image tag (with its manifest) and the
   * SBOM describing that tag stay when an unnamed repository vouched for them.
   */
  @Test
  void aVouchByAnUnnamedRepositoryKeepsDocsImagesAndTheirSboms() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              vouch("docs", "@contracts/x", "2100.1.0", "x-goservice");
              vouch("docker", "qits/x", "2100.1.0", "x-goservice");
            });

    List<Map<String, Object>> removed = purge(ONLY_X_SERVICE);

    List<Object> names = removed.stream().map(entry -> entry.get("name")).toList();
    assertThat(names, not(hasItem("@contracts/x")));
    assertThat(names, not(hasItem("x")));
    assertThat(names, not(hasItem("docker/qits/x")));
    assertTrue(sites.findOne(DOCS, "@contracts/x", "2100.1.0").isPresent());
    assertThat(ociTags.listByImage(IMAGES, "x"), hasSize(1));
    assertThat(ociManifests.listByImage(IMAGES, "x"), hasSize(1));
    assertTrue(sbomDocuments.findOne(SBOMS, "docker", "qits/x", "2100.1.0").isPresent());
    // What nobody else vouched for still goes.
    assertThat(names, hasItem("@changelog/x-service"));
  }

  /**
   * A version goes when its publisher AND every voucher are named — and a version no upload is
   * recorded for goes on named vouches alone (the content hash 2100.0.8 has no origin row).
   */
  @Test
  void aVersionWhosePublisherAndEveryVoucherAreNamedGoes() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              vouch("maven", GROUP + ":x-golden-masters", "2100.1.0", "x-frontend");
              vouch("npm", "@qits/x-golden-masters", "2100.1.0", "x-frontend");
              vouch("npm", "@qits/x-golden-masters", "2100.1.0", "x-service");
              contentHash(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.0.8");
              vouch("maven", GROUP + ":x-golden-masters", "2100.0.8", "x-frontend");
            });

    List<Map<String, Object>> removed = purge(BODY);

    assertThat(
        removed.stream().map(ApplicationPurgeTest::line).toList(),
        hasItems(
            "maven maven eu.wohlben.qits:x-golden-masters [2100.0.8, 2100.1.0, 2100.2.0]",
            "npm npm @qits/x-golden-masters [2100.1.0]"));
    assertFalse(npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
    assertFalse(
        contentHashes.findOne(MAVEN, "maven", GROUP + ":x-golden-masters", "2100.0.8").isPresent());
  }

  /**
   * Two decommissions in turn: x-service retires while x-goservice still vouches, then x-goservice
   * retires too. Naming either alone keeps the version — the other is still recorded for it — and
   * the purge that names both takes it.
   */
  @Test
  void purgingThePublisherThenTheVoucherKeepsThenRemoves() {
    QuarkusTransaction.requiringNew()
        .run(() -> vouch("npm", "@qits/x-golden-masters", "2100.1.0", "x-goservice"));

    // Each read in a transaction of its own: inside a @QuarkusTest one request context's session
    // would otherwise answer the last read from its cache after the purge removed the row.
    purge(ONLY_X_SERVICE);
    assertTrue(npmVersionStands());
    purge("{\"repositories\":[\"x-goservice\"]}");
    assertTrue(npmVersionStands());

    List<Map<String, Object>> removed =
        purge("{\"repositories\":[\"x-service\",\"x-goservice\"]}");

    assertThat(
        removed.stream().map(ApplicationPurgeTest::line).toList(),
        hasItem("npm npm @qits/x-golden-masters [2100.1.0]"));
    assertFalse(npmVersionStands());
    assertThat(npmDistTags.listTags(NPM, "@qits/x-golden-masters"), empty());
  }

  private boolean npmVersionStands() {
    return QuarkusTransaction.requiringNew()
        .call(() -> npmVersions.findOne(NPM, "@qits/x-golden-masters", "2100.1.0").isPresent());
  }

  private List<Map<String, Object>> purge(String body) {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(body)
        .when()
        .post(PURGE, "x")
        .then()
        .statusCode(200)
        .extract()
        .jsonPath()
        .getList("removed");
  }

  private io.restassured.response.ValidatableResponse purgeAsThePlatform() {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(BODY)
        .when()
        .post(PURGE, "x")
        .then()
        .statusCode(200);
  }

  private static String line(Map<String, Object> entry) {
    return entry.get("type")
        + " "
        + entry.get("repository")
        + " "
        + entry.get("name")
        + " "
        + entry.get("versions");
  }

  // --- the rows ----------------------------------------------------------------------------------

  private void site(String name, String version, String publishedFrom) {
    DocsSite row = new DocsSite();
    row.repository = DOCS;
    row.name = name;
    row.version = version;
    row.publishedAt = AT;
    if (publishedFrom != null) {
      row.metadata.put(MetadataKeys.GIT_REPOSITORY_NAME, publishedFrom);
    }
    sites.persist(row);
  }

  private void mavenFile(String path) {
    MavenArtifact row = new MavenArtifact();
    row.repository = MAVEN;
    row.path = path;
    row.blobId = BLOB;
    row.sizeBytes = 1;
    row.createdAt = AT;
    mavenArtifacts.persist(row);
  }

  private void contentHash(String repository, String ecosystem, String name, String version) {
    contentHashes.insertIfAbsent(repository, ecosystem, name, version, "v1:sha256:" + BLOB, AT);
  }

  private void npmVersion(String name, String version) {
    NpmVersion row = new NpmVersion();
    row.repository = NPM;
    row.packageName = name;
    row.version = version;
    row.tarballBlobId = BLOB;
    row.manifestJson = "{\"name\":\"" + name + "\",\"version\":\"" + version + "\"}";
    row.createdAt = AT;
    npmVersions.persist(row);
  }

  private void npmDistTag(String name, String tag, String version) {
    NpmDistTag row = new NpmDistTag();
    row.repository = NPM;
    row.packageName = name;
    row.tag = tag;
    row.version = version;
    row.updatedAt = AT;
    npmDistTags.persist(row);
  }

  private void image(String name, String tag, String digest) {
    imageTag(name, tag, digest, true);
  }

  private void untaggedManifest(String name, String digest) {
    OciManifest manifest = new OciManifest();
    manifest.repository = IMAGES;
    manifest.imageName = name;
    manifest.digest = digest;
    manifest.mediaType = "application/vnd.oci.image.manifest.v1+json";
    manifest.size = 1;
    manifest.createdAt = AT;
    ociManifests.persist(manifest);
  }

  /** A tag, and its manifest too when {@code withManifest} — a second tag reuses the first's. */
  private void imageTag(String name, String tag, String digest, boolean withManifest) {
    if (withManifest) {
      untaggedManifest(name, digest);
    }
    OciTag row = new OciTag();
    row.repository = IMAGES;
    row.imageName = name;
    row.tag = tag;
    row.manifestDigest = digest;
    row.updatedAt = AT;
    ociTags.persist(row);
  }

  private void origin(String type, String name, String version, String repository) {
    releaseOrigins.record(type, name, version, null, repository, AT);
  }

  private void vouch(String type, String name, String version, String repository) {
    releaseVouches.record(type, name, version, repository, null, AT);
  }

  private void daemon(String name, String version) {
    DaemonBinary row = new DaemonBinary();
    row.repository = DAEMONS;
    row.name = name;
    row.version = version;
    row.blobId = BLOB;
    row.sizeBytes = 1;
    row.publishedAt = AT;
    daemonBinaries.persist(row);
  }

  private void sbom(String type, String name, String version) {
    SbomDocument row = new SbomDocument();
    row.repository = SBOMS;
    row.packageType = type;
    row.packageName = name;
    row.version = version;
    row.blobId = BLOB;
    row.sizeBytes = 1;
    row.specVersion = "1.6";
    row.createdAt = AT;
    sbomDocuments.persist(row);
  }
}

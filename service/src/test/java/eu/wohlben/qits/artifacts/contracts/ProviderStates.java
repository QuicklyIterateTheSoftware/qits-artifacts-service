package eu.wohlben.qits.artifacts.contracts;

import static io.restassured.RestAssured.given;

import eu.wohlben.qits.artifacts.control.ArtifactsRepositorySeeder;
import eu.wohlben.qits.artifacts.control.ReleaseOriginService;
import eu.wohlben.qits.artifacts.entity.DaemonBinary;
import eu.wohlben.qits.artifacts.entity.DocsSite;
import eu.wohlben.qits.artifacts.entity.SbomDocument;
import eu.wohlben.qits.artifacts.persistence.DaemonBinaryRepository;
import eu.wohlben.qits.artifacts.persistence.DocsSiteRepository;
import eu.wohlben.qits.artifacts.persistence.SbomDocumentRepository;
import eu.wohlben.qits.blobstore.control.BlobService;
import eu.wohlben.qits.blobstore.control.BlobStore;
import eu.wohlben.qits.blobstore.control.MetadataKeys;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.restassured.response.Response;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Collections;
import java.util.Date;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.zip.CRC32;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;

/**
 * <b>qits-artifacts' provider states</b> (qits-1149): each seeds what one consumer situation needs
 * and hands back its parameters. A copy of qits-events-service's class of the same name.
 *
 * <p>Two callers. {@link GoldenMasterRecordingTest} runs a state before recording each operation
 * that names it, and {@link ConsumerPactVerificationTest}'s {@code @State} methods delegate here.
 * Both call {@link #cleanUp()} afterwards: the database is shared by every test in the run.
 *
 * <p>Every state works on fixed coordinates no other suite uses ({@code contract-*}), so a listing
 * holds the state's rows only, and {@link #cleanUp()} removes them by name. The recorded writes
 * (a publish into an empty coordinate) create rows too, so clean-up does not depend on what the
 * state itself created. Every state starts with a clean-up for the same reason.
 *
 * <p>The state names are the ones the consumers' round-1 pacts asked for, reconciled: see {@code
 * /tmp/claude-1000/pact-inventory/round2/qits-artifacts-service-states.md} (ticket qits-1149).
 */
@ApplicationScoped
public class ProviderStates {

  public static final String A_DAEMON_WITH_TWO_VERSIONS = "a daemon with two versions";
  public static final String A_DAEMON_NOTHING_PUBLISHED = "a daemon nothing has published";
  public static final String NO_SBOM = "no sbom published for the coordinate";
  public static final String AN_SBOM = "an sbom published for the coordinate";
  public static final String NO_DOCS = "no docs bundle published for the coordinate";
  public static final String A_DOCS_SITE = "a published docs site";
  public static final String A_DOCS_SITE_FROM_TWO_BRANCHES =
      "a docs site published from two branches";
  // qits-1948: `qits artifacts publish docs submit --if-changed`
  public static final String A_DOCS_SITE_WITH_A_CONTENT_HASH =
      "a docs site published with a content hash";
  // qits-2318: qits-landing-app's docs page — the whole catalog of the docs repository, once with a
  // site in every section the page groups by (and some with several versions, published at
  // different times, so a newest-first sort shows), and once with no site at all.
  public static final String A_DOCS_CATALOG_OF_EVERY_KIND = "a docs catalog of every kind";
  public static final String AN_EMPTY_DOCS_CATALOG = "an empty docs catalog";
  // qits-2337: qits-landing-app's docs page again — a catalog naming exactly two sites, each with a
  // git.repository.name, so listDocsSites' per-site latestRepository is in the recorded body (the
  // every-kind catalog above has one site with no repository, which would leave the field out of
  // that recording's filtered entries).
  public static final String A_DOCS_CATALOG_NAMING_CONTRACT_REPOSITORIES =
      "a docs catalog naming contract repositories";
  // qits-2337: qits-landing-app's docs reader page — a markdown user-flows site published from two
  // branches, whose newest bundle holds categorised and uncategorised stories, a README, a mermaid
  // block and an image; and an API-docs site holding one OpenAPI document. Two states over the
  // markdown bundle, one per file the consumer reads: the {path} param picks the file.
  public static final String A_MARKDOWN_DOCS_BUNDLE = "a published markdown docs bundle";
  public static final String A_MARKDOWN_DOCS_BUNDLE_IMAGE = "a published markdown docs bundle image";
  public static final String AN_APIDOCS_BUNDLE = "a published apidocs bundle";
  // qits-1951: the landing app's routes bundle. Three states over the same bundle, one per file the
  // consumer reads, because a state records one answer per operation and getDocsFile is one
  // operation: the state's {path} param is what picks the file.
  public static final String A_ROUTES_BUNDLE = "a published routes bundle";
  public static final String A_ROUTES_BUNDLE_FREEZE = "a published routes bundle freeze";
  public static final String A_ROUTES_BUNDLE_FONT = "a published routes bundle font";
  // qits-2059: the routes bundle as a landing release carrying qits-2047 writes it — every route
  // freeze categorised by kind and viewport — for the UI builder's kind chips and viewport switch.
  public static final String A_ROUTES_BUNDLE_WITH_VIEWPORTS =
      "a published routes bundle with kinds and viewports";
  // qits-1950: qits-landing-app reads a contracts bundle's entity map. The routes bundle is
  // published alongside it (the same publish {@link #aRoutesBundle} does) so listDocsSites has
  // two sites to answer with, the way a shared docs repository really does.
  public static final String A_CONTRACTS_BUNDLE = "a published contracts bundle with an entity map";
  // qits-2041: qits-landing-app's contracts, entity and UI-builder links. One set-up publishes two
  // contracts bundles — qits-githost's (a golden-master index whose states depend on a state of
  // the other bundle, and an entity map holding a projection) and qits-projects' (the entity map
  // above plus the index that dependency points into) — beside the routes bundle. Three states over
  // it, one per file the consumer reads: the {path} param picks the file.
  public static final String A_CONTRACTS_BUNDLE_WITH_AN_INDEX =
      "a published contracts bundle with a golden-master index";
  public static final String A_CONTRACTS_BUNDLE_A_DEPENDENCY_POINTS_INTO =
      "a published contracts bundle a dependency points into";
  public static final String A_CONTRACTS_BUNDLE_WITH_A_PROJECTION =
      "a published contracts bundle with a projection entity";
  public static final String CHANGELOGS = "a repository with published changelogs";
  public static final String NO_CHANGELOG = "a repository with no changelog";
  public static final String A_CONTENT_HASH = "a content hash recorded for the coordinate";
  public static final String A_STORE_WITH_CONTENT = "a registry store with content";
  public static final String UNPINNED_IDENTITIES = "a registry with unpinned identities";
  /**
   * The {@code %test} profile points every one of the five live pin urls at {@code localhost:1}, so
   * a plan read with no supplied pins — the {@code GET}, never the {@code POST}'s twin — finds every
   * source unreachable and every pin-dependent type refuses.
   */
  public static final String PIN_SOURCES_SILENT = "a registry whose pin sources do not answer";
  /**
   * qits-2138: {@link #UNPINNED_IDENTITIES}, named for the one repository they sit in — the daemon
   * repository — so the listing qits-orchestrator reads ({@code POST /gc/repositories}) has a row
   * to be filtered to.
   */
  public static final String A_REPOSITORY_WITH_UNPINNED_IDENTITIES =
      "a repository with unpinned identities";
  public static final String A_MAVEN_ARTIFACT = "a maven artifact published at a version";
  public static final String NO_MAVEN_ARTIFACT = "no maven artifact published at the version";
  public static final String AN_NPM_PACKAGE = "an npm package published at a version";
  public static final String NO_NPM_PACKAGE = "no npm package with the given name";
  public static final String AN_IMAGE = "an image pushed under a tag";
  public static final String NO_IMAGE = "no image with the given name";
  // qits-3108: qits-maintenance's LatestResolver reads a Go module's @v/list (qits-3115).
  public static final String A_GO_MODULE = "a go module published at a version";
  public static final String NO_GO_MODULE = "no go module with the given path";
  // qits-3164: the qits CLI's Go publish PUTs the .mod first, then the .zip
  public static final String A_GO_MOD_WITHOUT_ITS_ZIP =
      "a go module version with its go.mod published and no zip yet";
  // round 2: what the qits CLI, the bootstrap and qits-orchestrator asked for besides
  public static final String A_MAVEN_JAR = "a maven jar published at a version";
  public static final String NO_MAVEN_JAR = "no maven jar published at the version";
  public static final String AN_NPM_CONTENT_HASH = "a content hash recorded for an npm package";
  public static final String THE_CLI_AS_A_DAEMON = "the qits CLI published as a daemon";
  public static final String AN_UNFILEABLE_PIN = "a registry handed a pin it cannot file";
  // qits-1941: the decommission of a retired application
  public static final String AN_APPLICATION_WITH_PUBLISHED_ARTIFACTS =
      "an application with published artifacts";
  // qits-3560: the temporary migration to qits-artifacts-goservice — a census of a daemon and the
  // forget of it. Two states over the same seeding, one per operation.
  public static final String A_DAEMON_HELD_FOR_THE_MIGRATION =
      "a daemon held for the migration";
  public static final String A_DAEMON_THE_GO_SERVICE_HOLDS =
      "a daemon the go service already holds";
  // qits-2316: qits-landing-app's artifacts store page — the repository listing and each kind's
  // explorer listing, once over a store holding one artifact of every kind and once over one that
  // holds none on the contract coordinates.
  public static final String A_STORE_HOLDING_EVERY_KIND =
      "a store holding one artifact of every kind";
  public static final String A_STORE_WITH_NOTHING_PUBLISHED = "a store with nothing published";
  // qits-2324: qits-landing-app's artifacts image page — an image whose tag was pushed over, so one
  // of its two manifests is reachable by digest only and no tag names it.
  public static final String AN_IMAGE_WITH_AN_UNTAGGED_MANIFEST =
      "an image with a manifest no tag names";
  // qits-2325: qits-landing-app's artifacts maven package page — a coordinate with two versions,
  // each a pom and a jar, and an SBOM published for the newer one only.
  public static final String A_MAVEN_PACKAGE_WITH_AN_SBOM =
      "a maven coordinate with an sbom on one of two versions";
  // qits-2326: qits-landing-app's artifacts npm package page — a scoped package with two versions,
  // the newer carrying both dist-tags, and an SBOM published for the newer one only.
  public static final String A_SCOPED_NPM_PACKAGE_WITH_AN_SBOM =
      "a scoped npm package with an sbom on one of two versions";
  // qits-3302: qits-maintenance-service's go SBOM read (qits-3216) — a go module's declared name
  // with a cyclonedx-gomod-shaped document published at a calver version.
  public static final String A_GO_MODULE_WITH_AN_SBOM = "a go module with an sbom";
  // qits-2328: qits-landing-app's artifacts docs site page — one site two releases published, the
  // older one read since and the newer one never.
  public static final String A_DOCS_SITE_PUBLISHED_BY_TWO_RELEASES =
      "a docs site published by two releases";
  // qits-2990: the release-origin door — one docker package two releases recorded, the newer from a
  // release request, the older from a release that named only its repository.
  public static final String A_RELEASE_ORIGIN = "a release origin recorded for a version";
  // qits-3013: the qits CLI's `artifacts baselines push`/`pull` over the blob doors of the seeded
  // ci-baselines repository — once without the blob a row names (HEAD and GET 404, the upload 201),
  // once holding one (HEAD and GET 200).
  public static final String NO_BASELINE = "a ci-baselines repository without the blob";
  public static final String A_BASELINE = "a ci-baselines repository holding a blob";

  /** The repository a contract baseline names in {@code git.repository.name}. */
  static final String BASELINE_SOURCE = "contract-baselines-app";

  static final String BASELINE_UPLOAD_PATH = "baselines/contract/uploaded.png";
  static final String BASELINE_HELD_PATH = "baselines/contract/held.png";

  /**
   * The PNG the upload interaction sends: a valid signature and IHDR, distinct from every other
   * suite's (each salts its own) and from {@link #BASELINE_HELD_PNG}, so the upload's 404s hold.
   */
  static final byte[] BASELINE_UPLOAD_PNG = contractPng(0x3013_0001);

  /** The PNG {@link #A_BASELINE} stores. */
  static final byte[] BASELINE_HELD_PNG = contractPng(0x3013_0002);

  private static byte[] contractPng(int salt) {
    java.nio.ByteBuffer png = java.nio.ByteBuffer.allocate(8 + 4 + 4 + 13 + 4);
    png.put(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'});
    png.putInt(13).put("IHDR".getBytes(StandardCharsets.US_ASCII));
    png.putInt(1).putInt(1).put(new byte[] {8, 6, 0, 0, 0});
    png.putInt(salt);
    return png.array();
  }

  /** The release-origin state's package, its two versions and where they came from. */
  static final String ORIGIN_TYPE = "docker";

  static final String ORIGIN_PACKAGE = "qits/qits-contract-origin";
  static final String ORIGIN_VERSION = "2026.1206.120000";
  static final String ORIGIN_OLDER_VERSION = "2026.1205.120000";
  static final String ORIGIN_REPOSITORY = "qits-contract-origin-service";
  static final String ORIGIN_REQUEST = "qits-contract-origin-service-rr-12";

  /** The repository that declared {@link #ORIGIN_VERSION} current since (qits-3598). */
  static final String ORIGIN_VOUCHER = "qits-contract-origin-goservice";

  /** The daemon repository every deployment carries, and the one consumers name. */
  static final String DAEMONS = ArtifactsRepositorySeeder.DAEMONS;

  /** A name no other suite uses, so the listing holds this state's rows and nothing else. */
  static final String DAEMON = "contract-daemon";

  /** The newer of the two versions; the one a HEAD names. */
  static final String DAEMON_VERSION = "2026.2.0";

  /**
   * The version older than both of {@link #seedTwoDaemonVersions()}'s, which the GC's last-two rule
   * condemns (qits-2329).
   */
  static final String CONDEMNED_DAEMON_VERSION = "2026.0.1";

  /** The version a publish into the empty daemon creates. */
  static final String NEW_DAEMON_VERSION = "2026.3.0";

  /**
   * The name {@code qits update} reads its own releases under ({@code ArtifactsReleases.DAEMON_NAME}
   * in qits-platform-access-cli). Not a contract-only name: {@link #cleanUp()} deletes its rows in
   * this suite's database, which no other suite here relies on keeping across tests.
   */
  static final String CLI_DAEMON = "qits-platform-access-cli";

  /** The CLI's published release: a version {@code qits update} accepts as one (digits and dots). */
  static final String CLI_VERSION = "2100.1.0";

  /**
   * The daemon the migration states seed (qits-3560): one version, published and stored long
   * before the blob grace window, so a forget may take it.
   */
  static final String MIGRATED_DAEMON = "contract-migrated-daemon";

  static final String MIGRATED_DAEMON_VERSION = "2026.5.0";

  /** The forget body naming {@link #MIGRATED_DAEMON}'s one version. */
  public static final String MIGRATION_FORGET_BODY =
      "{\"items\":[{\"type\":\"daemon-binaries\",\"repository\":\""
          + ArtifactsRepositorySeeder.DAEMONS
          + "\",\"identity\":\""
          + MIGRATED_DAEMON
          + "@"
          + MIGRATED_DAEMON_VERSION
          + "\"}]}";

  /** The bytes a daemon publish sends — a stand-in for a binary, fixed so the digest is too. */
  public static final String DAEMON_BYTES = "contract-daemon 2026.3.0\n";

  static final String SBOM_TYPE = "maven";
  static final String SBOM_NAME = "eu.wohlben.qits:contract-artifact";
  static final String SBOM_VERSION = "2100.1.0";

  /**
   * The CycloneDX document the sbom states store and a publish sends: one root, two components
   * with purls, and the dependency graph — every member qits-maintenance's ingest reads.
   */
  public static final String SBOM_DOCUMENT =
      "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.6\",\"version\":1,"
          + "\"metadata\":{\"component\":{\"bom-ref\":\"pkg:maven/eu.wohlben.qits/contract-artifact@2100.1.0\","
          + "\"type\":\"library\",\"name\":\"contract-artifact\",\"version\":\"2100.1.0\","
          + "\"purl\":\"pkg:maven/eu.wohlben.qits/contract-artifact@2100.1.0\"}},"
          + "\"components\":["
          + "{\"bom-ref\":\"pkg:maven/eu.wohlben.qits/contract-library@1.0.0\",\"type\":\"library\","
          + "\"name\":\"contract-library\",\"version\":\"1.0.0\","
          + "\"purl\":\"pkg:maven/eu.wohlben.qits/contract-library@1.0.0\"},"
          + "{\"bom-ref\":\"pkg:npm/contract-helper@2.0.0\",\"type\":\"library\","
          + "\"name\":\"contract-helper\",\"version\":\"2.0.0\","
          + "\"purl\":\"pkg:npm/contract-helper@2.0.0\"}],"
          + "\"dependencies\":["
          + "{\"ref\":\"pkg:maven/eu.wohlben.qits/contract-artifact@2100.1.0\","
          + "\"dependsOn\":[\"pkg:maven/eu.wohlben.qits/contract-library@1.0.0\"]},"
          + "{\"ref\":\"pkg:maven/eu.wohlben.qits/contract-library@1.0.0\","
          + "\"dependsOn\":[\"pkg:npm/contract-helper@2.0.0\"]},"
          + "{\"ref\":\"pkg:npm/contract-helper@2.0.0\",\"dependsOn\":[]}]}";

  /** The CycloneDX media type a publish sends. */
  public static final String CYCLONEDX_JSON = "application/vnd.cyclonedx+json";

  static final String DOCS = ArtifactsRepositorySeeder.DOCS;
  static final String DOCS_SITE = "contract-docs-site";
  static final String DOCS_VERSION = "2100.1.0";
  static final String DOCS_FEATURE_VERSION = "2100.2.0";
  static final String DOCS_PATH = "index.html";
  static final String DOCS_BRANCH = "main";
  static final String DOCS_FEATURE_BRANCH = "feature/contract";

  /** The metadata a docs publish carries: the branch, as {@code X-Artifacts-Meta-<key>}. */
  static final String BRANCH_KEY = "git.branch.name";

  /**
   * The metadata key {@code qits artifacts publish docs submit --if-changed} stores its bundle's
   * hash under and reads back from the newest version, to skip a publish of unchanged content
   * (qits-1948). The service gives it no meaning: it is one more {@code X-Artifacts-Meta-<key>}.
   */
  static final String DOCS_CONTENT_HASH_KEY = "content.hash";

  /**
   * The hash that state publishes under {@link #DOCS_CONTENT_HASH_KEY}: fixed, so the recorded
   * metadata is byte-stable, and in the {@code sha256:<hex>} shape the CLI computes. Not the
   * bundle's real digest — the service never checks it, and the consumer only compares strings.
   */
  public static final String DOCS_CONTENT_HASH = "sha256:" + "d".repeat(64);

  /** The repository whose changelogs the changelog states publish, under {@code @changelog/}. */
  static final String CHANGELOG_REPOSITORY = "contract-repository";
  static final String CHANGELOG_VERSION = "2100.1.0";
  static final String CHANGELOG_SITE = "@changelog/" + CHANGELOG_REPOSITORY;

  /** The bundle a docs publish sends: one {@code index.html}, packed byte-stable. */
  public static final byte[] DOCS_BUNDLE =
      tarGz(Map.of(DOCS_PATH, "<!doctype html><title>contract docs</title>\n"));

  static final byte[] CHANGELOG_BUNDLE =
      tarGz(Map.of("CHANGELOG.md", "# Changelog\n\n## 2100.1.0\n\n- A contract entry.\n"));

  // --- the docs catalog naming contract repositories (qits-2337) -------------------------------

  /** The two sites {@link #A_DOCS_CATALOG_NAMING_CONTRACT_REPOSITORIES} publishes. */
  static final String NAMING_ROUTES_SITE = "@routes/contract-frontend";

  static final String NAMING_CONTRACTS_SITE = "@contracts/contract-service";
  static final String NAMING_ROUTES_REPOSITORY = "contract-frontend";
  static final String NAMING_CONTRACTS_REPOSITORY = "contract-service";

  /** When each site's one version was published: fixed, so the recorded instants are stable. */
  static final Instant NAMING_ROUTES_PUBLISHED_AT = Instant.parse("2026-02-05T10:00:00Z");

  static final Instant NAMING_CONTRACTS_PUBLISHED_AT = Instant.parse("2026-02-06T11:00:00Z");

  // --- the markdown and apidocs bundles (qits-2337) -------------------------------------------

  /**
   * A user-flows site as a service's release publishes it: a directory of markdown stories, one
   * {@code user-story.md} per story at {@code <category>/<story>/} or, uncategorised, at {@code
   * <story>/}, with a {@code README.md} at the root. Its versions are commit hashes, as the live
   * user-flows sites' are.
   */
  static final String USERFLOWS_SITE = "@userflows/contract-userflows";

  /** The older version, published from {@link #USERFLOWS_OTHER_BRANCH}. */
  static final String USERFLOWS_OTHER_VERSION = "1a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7e8f9a0b";

  /** The newest version, published from {@code main}: the one holding every story. */
  static final String USERFLOWS_VERSION = "9f8e7d6c5b4a39281706f5e4d3c2b1a098765432";

  static final String USERFLOWS_OTHER_BRANCH = "feature/other";
  static final String USERFLOWS_REPOSITORY = "contract-userflows-service";
  static final String USERFLOWS_README = "README.md";
  static final String USERFLOWS_FIRST_STORY = "alpha/first-story/user-story.md";
  static final String USERFLOWS_SECOND_STORY = "beta/second-story/user-story.md";
  static final String USERFLOWS_THIRD_STORY = "third-story/user-story.md";
  static final String USERFLOWS_SCREENSHOT = "alpha/first-story/screenshot.png";

  /** When each user-flows version was published: fixed, so the recorded instants are stable. */
  static final Instant USERFLOWS_OTHER_PUBLISHED_AT = Instant.parse("2026-02-01T08:00:00Z");

  static final Instant USERFLOWS_PUBLISHED_AT = Instant.parse("2026-02-03T09:30:00Z");

  /**
   * The story the reader renders in full: a fenced {@code mermaid} block and an image referenced
   * relative to the story's own directory, which sits beside it in the bundle.
   */
  static final String USERFLOWS_FIRST_STORY_MD =
      """
      # First story

      The operator opens the page and sees the flow.

      ```mermaid
      graph LR
        a --> b
      ```

      ![screenshot](screenshot.png)
      """;

  /**
   * A 1×1 transparent PNG — a real, decodable one (70 bytes), so a consumer's image element loads
   * it.
   */
  static final byte[] USERFLOWS_SCREENSHOT_BYTES =
      HexFormat.of()
          .parseHex(
              "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
                  + "0000000d4944415478da636460f85f0f0002870180eb47ba92"
                  + "0000000049454e44ae426082");

  /** The newest user-flows bundle: two categories of one story each, one uncategorised story. */
  static final byte[] USERFLOWS_BUNDLE =
      tarGzBytes(
          Map.of(
              USERFLOWS_README,
              utf8("# Contract user flows\n\nThe stories of the contract service.\n"),
              USERFLOWS_FIRST_STORY,
              utf8(USERFLOWS_FIRST_STORY_MD),
              USERFLOWS_SCREENSHOT,
              USERFLOWS_SCREENSHOT_BYTES,
              USERFLOWS_SECOND_STORY,
              utf8("# Second story\n\nThe operator filters the list.\n"),
              USERFLOWS_THIRD_STORY,
              utf8("# Third story\n\nA story in no category.\n")));

  /** The older bundle, from the other branch: the README alone. */
  static final byte[] USERFLOWS_OTHER_BUNDLE =
      tarGz(Map.of(USERFLOWS_README, "# Contract user flows\n\nAn earlier draft.\n"));

  /** An API-docs site: one OpenAPI document per version, as a service's release publishes it. */
  static final String APIDOCS_SITE = "@apidocs/contract-service";

  static final String APIDOCS_VERSION = "2100.1.0";
  static final String APIDOCS_PATH = "openapi.yml";
  static final String APIDOCS_REPOSITORY = "contract-service";

  static final String APIDOCS_OPENAPI_YML =
      """
      openapi: 3.0.3
      info:
        title: contract-service
        version: 2100.1.0
      paths:
        /contract/api/things:
          get:
            operationId: listThings
            summary: Lists the things
            responses:
              "200":
                description: The things
                content:
                  application/json:
                    schema:
                      type: array
                      items:
                        type: string
      """;

  static final byte[] APIDOCS_BUNDLE = tarGz(Map.of(APIDOCS_PATH, APIDOCS_OPENAPI_YML));

  // --- the routes bundle (qits-1951) ----------------------------------------------------------

  /**
   * The site qits-landing-app publishes its route map and its screenshot freezes under: {@code
   * manifest.json} at the root, one {@code .html} freeze per screenshot test at {@code
   * <spec>/<name>.html}, and the fonts the freezes load at {@code assets/}. The landing app reads
   * the newest version of it (qits-1951).
   */
  static final String ROUTES_SITE = "@routes/qits-landing";

  static final String ROUTES_VERSION = "2026.1109.73025";
  static final String ROUTES_MANIFEST = "manifest.json";
  static final String ROUTES_FREEZE_SPEC =
      "src/app/routes/projects/[slug]/repositories/project-repositories.page.browser.spec.ts";
  static final String ROUTES_FREEZE = ROUTES_FREEZE_SPEC + "/loaded.html";
  static final String ROUTES_ERROR_FREEZE = ROUTES_FREEZE_SPEC + "/error.html";
  static final String ROUTES_COMPONENT_SPEC =
      "src/app/layout/page-layout/page-layout.browser.spec.ts";
  static final String ROUTES_COMPONENT_FREEZE = ROUTES_COMPONENT_SPEC + "/slots.html";
  static final String ROUTES_FONT = "assets/inter-latin-400-normal.woff2";

  /**
   * The metadata the landing app's publish carries — fixed stand-ins in the live shape: no branch,
   * a content hash, the commit and the repository the bundle came from.
   */
  static final Map<String, String> ROUTES_METADATA =
      Map.of(
          DOCS_CONTENT_HASH_KEY,
          "sha256:" + "e".repeat(64),
          "git.commit.hash",
          "f".repeat(40),
          "git.repository.name",
          "qits-landing-app");

  /**
   * The route map, in the shape the landing app writes it: the nested route tree ({@code path},
   * {@code fullPath}, {@code redirectTo} on a redirect, {@code children} on a parent), every freeze
   * with the golden-master records its test replayed ({@code route} is null for a component
   * freeze), and {@code byRoute} — each route that has freezes, by full path, to their files.
   */
  static final String ROUTES_MANIFEST_JSON =
      """
      {"routes":[{"path":"","fullPath":"","children":[\
      {"path":"","fullPath":"","redirectTo":"projects"},\
      {"path":"projects","fullPath":"projects"},\
      {"path":"projects/:slug/repositories","fullPath":"projects/:slug/repositories"},\
      {"path":"projects/:slug/workspaces","fullPath":"projects/:slug/workspaces",\
      "redirectTo":"projects/:slug/agents"},\
      {"path":"**","fullPath":"**"}]}],\
      "freezes":[\
      {"file":"%1$s","spec":"%2$s",\
      "test":"PageLayoutComponent (screenshots) > fills every slot","name":"slots","route":null,\
      "records":[]},\
      {"file":"%3$s","spec":"%4$s",\
      "test":"ProjectRepositoriesPage (screenshots) > marks the page as loading, then as failed to load",\
      "name":"error","route":"projects/:slug/repositories",\
      "records":[{"provider":"qits-projects-service","state":"a project exists",\
      "operationId":"listProjects"}]},\
      {"file":"%5$s","spec":"%4$s",\
      "test":"ProjectRepositoriesPage (screenshots) > lists the project's repositories",\
      "name":"loaded","route":"projects/:slug/repositories",\
      "records":[{"provider":"qits-projects-service","state":"a project exists",\
      "operationId":"listProjects"},\
      {"provider":"qits-projects-service","state":"a project with repositories",\
      "operationId":"listProjectRepositories"}]}],\
      "byRoute":{"projects/:slug/repositories":["%3$s","%5$s"]}}
      """
          .formatted(
              ROUTES_COMPONENT_FREEZE,
              ROUTES_COMPONENT_SPEC,
              ROUTES_ERROR_FREEZE,
              ROUTES_FREEZE_SPEC,
              ROUTES_FREEZE);

  /**
   * Stands in for the Inter font the freezes load: the woff2 magic and a few bytes, NOT a real
   * font. Nothing here or in a consumer decodes it; what is recorded is its media type and length.
   */
  static final byte[] ROUTES_FONT_BYTES = {
    'w', 'O', 'F', '2', 0x00, 0x01, 0x00, 0x00, (byte) 0xca, (byte) 0xfe
  };

  /**
   * The routes bundle: the manifest, three small freezes and the font. Each freeze is a standalone
   * page as the landing app writes one — inline {@code <style>}, no script — whose {@code
   * @font-face} reaches the bundle root with one {@code ../} per directory the freeze sits in.
   */
  static final byte[] ROUTES_BUNDLE =
      tarGzBytes(
          Map.of(
              ROUTES_MANIFEST, utf8(ROUTES_MANIFEST_JSON),
              ROUTES_FREEZE, utf8(freezeHtml(ROUTES_FREEZE, "qits-landing-app")),
              ROUTES_ERROR_FREEZE, utf8(freezeHtml(ROUTES_ERROR_FREEZE, "Could not load")),
              ROUTES_COMPONENT_FREEZE, utf8(freezeHtml(ROUTES_COMPONENT_FREEZE, "Slots")),
              ROUTES_FONT, ROUTES_FONT_BYTES));

  // --- the routes bundle with kinds and viewports (qits-2059) ----------------------------------

  /** The landing release that carries qits-2047's kind and viewport UI. */
  static final String ROUTES_VIEWPORTS_VERSION = "2026.1111.50732";

  static final String ROUTES_LOADED_PHONE_FREEZE = ROUTES_FREEZE_SPEC + "/loaded-phone.html";
  static final String ROUTES_LOADED_TABLET_FREEZE = ROUTES_FREEZE_SPEC + "/loaded-tablet.html";
  static final String ROUTES_LOADED_DESKTOP_FREEZE = ROUTES_FREEZE_SPEC + "/loaded-desktop.html";
  static final String ROUTES_EMPTY_DESKTOP_FREEZE = ROUTES_FREEZE_SPEC + "/empty-desktop.html";

  /**
   * {@link #ROUTES_MANIFEST_JSON}'s route tree, with every route freeze carrying its {@code kind}
   * ({@code DATA}, {@code NO_DATA}, {@code ERROR}) and its {@code viewport} ({@code PHONE}, {@code
   * TABLET}, {@code DESKTOP}, or null for a freeze taken at the configured size), in the field
   * order the live landing manifest writes. The component freeze carries neither.
   */
  static final String ROUTES_VIEWPORTS_MANIFEST_JSON =
      """
      {"routes":[{"path":"","fullPath":"","children":[\
      {"path":"","fullPath":"","redirectTo":"projects"},\
      {"path":"projects","fullPath":"projects"},\
      {"path":"projects/:slug/repositories","fullPath":"projects/:slug/repositories"},\
      {"path":"projects/:slug/workspaces","fullPath":"projects/:slug/workspaces",\
      "redirectTo":"projects/:slug/agents"},\
      {"path":"**","fullPath":"**"}]}],\
      "freezes":[\
      {"file":"%1$s","spec":"%2$s",\
      "test":"PageLayoutComponent (screenshots) > fills every slot","name":"slots","route":null,\
      "records":[]},\
      {"file":"%3$s","spec":"%4$s",\
      "test":"ProjectRepositoriesPage (screenshots) > says the project has no repositories",\
      "name":"empty","kind":"NO_DATA","viewport":"DESKTOP","route":"projects/:slug/repositories",\
      "records":[{"provider":"qits-projects-service","state":"a project exists",\
      "operationId":"listProjects"},\
      {"provider":"qits-projects-service","state":"a project without repositories",\
      "operationId":"listProjectRepositories"}]},\
      {"file":"%5$s","spec":"%4$s",\
      "test":"ProjectRepositoriesPage (screenshots) > marks the page as loading, then as failed to load",\
      "name":"error","kind":"ERROR","viewport":null,"route":"projects/:slug/repositories",\
      "records":[{"provider":"qits-projects-service","state":"a project exists",\
      "operationId":"listProjects"}]},\
      {"file":"%6$s","spec":"%4$s",\
      "test":"ProjectRepositoriesPage (screenshots) > lists the project's repositories",\
      "name":"loaded","kind":"DATA","viewport":"PHONE","route":"projects/:slug/repositories",\
      "records":[{"provider":"qits-projects-service","state":"a project exists",\
      "operationId":"listProjects"},\
      {"provider":"qits-projects-service","state":"a project with repositories",\
      "operationId":"listProjectRepositories"}]},\
      {"file":"%7$s","spec":"%4$s",\
      "test":"ProjectRepositoriesPage (screenshots) > lists the project's repositories",\
      "name":"loaded","kind":"DATA","viewport":"TABLET","route":"projects/:slug/repositories",\
      "records":[{"provider":"qits-projects-service","state":"a project exists",\
      "operationId":"listProjects"},\
      {"provider":"qits-projects-service","state":"a project with repositories",\
      "operationId":"listProjectRepositories"}]},\
      {"file":"%8$s","spec":"%4$s",\
      "test":"ProjectRepositoriesPage (screenshots) > lists the project's repositories",\
      "name":"loaded","kind":"DATA","viewport":"DESKTOP","route":"projects/:slug/repositories",\
      "records":[{"provider":"qits-projects-service","state":"a project exists",\
      "operationId":"listProjects"},\
      {"provider":"qits-projects-service","state":"a project with repositories",\
      "operationId":"listProjectRepositories"}]}],\
      "byRoute":{"projects/:slug/repositories":["%3$s","%5$s","%6$s","%7$s","%8$s"]}}
      """
          .formatted(
              ROUTES_COMPONENT_FREEZE,
              ROUTES_COMPONENT_SPEC,
              ROUTES_EMPTY_DESKTOP_FREEZE,
              ROUTES_FREEZE_SPEC,
              ROUTES_ERROR_FREEZE,
              ROUTES_LOADED_PHONE_FREEZE,
              ROUTES_LOADED_TABLET_FREEZE,
              ROUTES_LOADED_DESKTOP_FREEZE);

  /** The routes bundle with kinds and viewports: the manifest, every freeze it names, the font. */
  static final byte[] ROUTES_VIEWPORTS_BUNDLE =
      tarGzBytes(
          Map.of(
              ROUTES_MANIFEST, utf8(ROUTES_VIEWPORTS_MANIFEST_JSON),
              ROUTES_LOADED_PHONE_FREEZE,
                  utf8(freezeHtml(ROUTES_LOADED_PHONE_FREEZE, "qits-landing-app")),
              ROUTES_LOADED_TABLET_FREEZE,
                  utf8(freezeHtml(ROUTES_LOADED_TABLET_FREEZE, "qits-landing-app")),
              ROUTES_LOADED_DESKTOP_FREEZE,
                  utf8(freezeHtml(ROUTES_LOADED_DESKTOP_FREEZE, "qits-landing-app")),
              ROUTES_EMPTY_DESKTOP_FREEZE,
                  utf8(freezeHtml(ROUTES_EMPTY_DESKTOP_FREEZE, "No repositories")),
              ROUTES_ERROR_FREEZE, utf8(freezeHtml(ROUTES_ERROR_FREEZE, "Could not load")),
              ROUTES_COMPONENT_FREEZE, utf8(freezeHtml(ROUTES_COMPONENT_FREEZE, "Slots")),
              ROUTES_FONT, ROUTES_FONT_BYTES));

  // --- the contracts bundle (qits-1950) -------------------------------------------------------

  /**
   * The site a service's own release publishes its {@code docs/entities.json} entity map under —
   * one per application, named {@code @contracts/<application>}, the same convention {@link
   * #PURGE_SITE} uses for the purge state. qits-landing-app reads the newest version of it, the
   * way it reads {@link #ROUTES_SITE}.
   */
  static final String CONTRACTS_SITE = "@contracts/qits-projects";

  static final String CONTRACTS_ENTITIES_PATH = "entities.json";

  /**
   * The metadata the entity map's publish carries: a content hash, the commit and the repository
   * the map came from — the same shape {@link #ROUTES_METADATA} uses, with its own fixed hash and
   * commit so the two bundles are never mistaken for one another in a recorded answer.
   */
  static final Map<String, String> CONTRACTS_METADATA =
      Map.of(
          DOCS_CONTENT_HASH_KEY,
          "sha256:" + "b".repeat(64),
          "git.commit.hash",
          "a".repeat(40),
          "git.repository.name",
          "qits-projects-service");

  /**
   * The entity map {@code docs/entities.json} carries (the entity-exposure-adoption shape,
   * qits-1945): four entities — two touched by the routes bundle's own golden master
   * ({@code Project}, read by {@code listProjects}; {@code Repository}, read by {@code
   * listProjectRepositories} — both already recorded off {@link #ROUTES_MANIFEST_JSON}), one
   * domain entity the routes bundle never reaches ({@code WorkEntity}), and one {@code @Technical}
   * entity with a reason and no operations ({@code LegacyPlacement}).
   */
  static final String CONTRACTS_ENTITIES_JSON =
      """
      {
        "formatVersion": 1,
        "application": "qits-projects",
        "entities": [
          {
            "entity": "eu.wohlben.qits.entities.domain.Project",
            "table": "project",
            "marking": "domain",
            "reason": null,
            "projectionOf": null,
            "knownGap": null,
            "dtos": [
              {
                "type": "eu.wohlben.qits.entities.dto.ProjectDto",
                "kind": "mapper",
                "via": null,
                "site": "ProjectMapper.toDto(Project)"
              }
            ],
            "operations": [
              {
                "operationId": "listProjects",
                "method": "GET",
                "path": "/projects",
                "dto": "eu.wohlben.qits.entities.dto.ProjectDto",
                "kind": "returns"
              },
              {
                "operationId": "getProject",
                "method": "GET",
                "path": "/projects/{projectId}",
                "dto": "eu.wohlben.qits.entities.dto.ProjectDto",
                "kind": "returns"
              }
            ]
          },
          {
            "entity": "eu.wohlben.qits.entities.domain.Repository",
            "table": "repository",
            "marking": "domain",
            "reason": null,
            "projectionOf": null,
            "knownGap": null,
            "dtos": [
              {
                "type": "eu.wohlben.qits.entities.dto.RepositoryDto",
                "kind": "mapper",
                "via": null,
                "site": "RepositoryMapper.toDto(Repository)"
              }
            ],
            "operations": [
              {
                "operationId": "listProjectRepositories",
                "method": "GET",
                "path": "/projects/{projectId}/repositories",
                "dto": "eu.wohlben.qits.entities.dto.RepositoryDto",
                "kind": "returns"
              }
            ]
          },
          {
            "entity": "eu.wohlben.qits.entities.entity.WorkEntity",
            "table": "work_entity",
            "marking": "domain",
            "reason": null,
            "projectionOf": null,
            "knownGap": null,
            "dtos": [
              {
                "type": "eu.wohlben.qits.entities.dto.WorkDto",
                "kind": "mapper",
                "via": null,
                "site": "WorkMapper.toDto(WorkEntity)"
              }
            ],
            "operations": [
              {
                "operationId": "getWork",
                "method": "GET",
                "path": "/work/{qualifiedId}",
                "dto": "eu.wohlben.qits.entities.dto.WorkDto",
                "kind": "returns"
              },
              {
                "operationId": "deleteWork",
                "method": "DELETE",
                "path": "/work/{qualifiedId}",
                "dto": null,
                "kind": "deletes"
              }
            ]
          },
          {
            "entity": "eu.wohlben.qits.entities.domain.LegacyPlacement",
            "table": "legacy_placement",
            "marking": "technical",
            "reason": "bookkeeping of a retired layout",
            "projectionOf": null,
            "knownGap": null,
            "dtos": [],
            "operations": []
          }
        ]
      }
      """;

  /**
   * Where a contracts bundle carries its provider's golden-master index, the index's body files
   * beside it under {@code golden-masters/<state-slug>/<operationId>.json} (qits-2041).
   */
  static final String GOLDEN_INDEX_PATH = "golden-masters/index.json";

  /**
   * qits-projects-service's golden-master index, in the shape every provider's recorder writes:
   * one state, {@code a project exists}, recording {@code listProjects} — the state and operation
   * the routes manifest's freeze records name, and the {@code {provider, state}} dependency
   * {@link #GITHOST_GOLDEN_INDEX_JSON} points into. No UUID and no instant anywhere, so nothing is
   * rewritten when it is recorded as an answer.
   */
  static final String PROJECTS_GOLDEN_INDEX_JSON =
      """
      {
        "formatVersion": 1,
        "provider": "qits-projects",
        "states": [
          {
            "name": "a project exists",
            "slug": "a-project-exists",
            "params": {
              "projectSlug": "qits"
            },
            "dependsOn": [],
            "operations": [
              {
                "operationId": "listProjects",
                "method": "GET",
                "path": "/projects/api/projects",
                "status": 200,
                "file": "a-project-exists/listProjects.json",
                "frozen": {
                  "ids": [],
                  "instants": [],
                  "strings": [],
                  "listFilteredTo": "$.entries"
                }
              }
            ]
          }
        ]
      }
      """;

  static final String PROJECTS_LIST_PROJECTS_JSON =
      """
      {
        "entries": [
          {
            "project": {
              "name": "qits",
              "slug": "qits",
              "description": "Seeded by the provider state 'a project exists'."
            }
          }
        ]
      }
      """;

  /**
   * The contracts bundle: the entity map and the golden-master index with its one body file,
   * packed byte-stable like every other bundle.
   */
  static final byte[] CONTRACTS_BUNDLE =
      tarGz(
          Map.of(
              CONTRACTS_ENTITIES_PATH, CONTRACTS_ENTITIES_JSON,
              GOLDEN_INDEX_PATH, PROJECTS_GOLDEN_INDEX_JSON,
              "golden-masters/a-project-exists/listProjects.json", PROJECTS_LIST_PROJECTS_JSON));

  // --- qits-githost's contracts bundle (qits-2041) ----------------------------------------------

  /** qits-githost-service's contracts site: {@code @contracts/<application>}, as above. */
  static final String GITHOST_CONTRACTS_SITE = "@contracts/qits-githost";

  /** Its publish metadata: the live shape again, with a hash and commit of its own. */
  static final Map<String, String> GITHOST_CONTRACTS_METADATA =
      Map.of(
          DOCS_CONTENT_HASH_KEY,
          "sha256:" + "c".repeat(64),
          "git.commit.hash",
          "9".repeat(40),
          "git.repository.name",
          "qits-githost-service");

  static final String GITHOST_CONTRACTS_JSON =
      """
      {
        "formatVersion": 1,
        "application": "qits-githost",
        "version": "2100.1.0",
        "packages": []
      }
      """;

  /**
   * qits-githost-service's entity map: {@code GitProject} as its real {@code docs/entities.json}
   * writes it — a projection of {@code qits-projects:Project}, the other bundle's entity — and one
   * domain entity whose operation, {@code getGitRepository}, {@link #GITHOST_GOLDEN_INDEX_JSON}
   * records.
   */
  static final String GITHOST_ENTITIES_JSON =
      """
      {
        "formatVersion": 1,
        "application": "qits-githost",
        "entities": [
          {
            "entity": "eu.wohlben.qits.githost.persistence.GitProject",
            "table": "git_project",
            "marking": "projection",
            "reason": null,
            "projectionOf": "qits-projects:Project",
            "knownGap": null,
            "dtos": [],
            "operations": []
          },
          {
            "entity": "eu.wohlben.qits.githost.persistence.GitRepository",
            "table": "git_repository",
            "marking": "domain",
            "reason": null,
            "projectionOf": null,
            "knownGap": null,
            "dtos": [
              {
                "type": "eu.wohlben.qits.githost.dto.GitRepositoryDto",
                "kind": "mapper",
                "via": null,
                "site": "GitRepositoryMapper.toDto(GitRepository)"
              }
            ],
            "operations": [
              {
                "operationId": "getGitRepository",
                "method": "GET",
                "path": "/githost/api/projects/{project}/repositories/{repository}",
                "dto": "eu.wohlben.qits.githost.dto.GitRepositoryDto",
                "kind": "returns"
              }
            ]
          }
        ]
      }
      """;

  /**
   * qits-githost-service's golden-master index: two states, the second depending on the first by
   * name (a state of the same bundle) and on {@code a project exists} of qits-projects by {@code
   * {provider, state}} — the dependency shape no real index on the estate records yet. No UUID and
   * no instant anywhere.
   */
  static final String GITHOST_GOLDEN_INDEX_JSON =
      """
      {
        "formatVersion": 1,
        "provider": "qits-githost",
        "states": [
          {
            "name": "a git project exists",
            "slug": "a-git-project-exists",
            "params": {
              "project": "qits"
            },
            "dependsOn": [],
            "operations": [
              {
                "operationId": "listGitProjects",
                "method": "GET",
                "path": "/githost/api/projects",
                "status": 200,
                "file": "a-git-project-exists/listGitProjects.json",
                "frozen": {
                  "ids": [],
                  "instants": [],
                  "strings": [],
                  "listFilteredTo": "$.projects"
                }
              }
            ]
          },
          {
            "name": "a git project with a repository",
            "slug": "a-git-project-with-a-repository",
            "params": {
              "project": "qits",
              "repository": "qits-githost-service"
            },
            "dependsOn": [
              "a git project exists",
              {
                "provider": "qits-projects",
                "state": "a project exists"
              }
            ],
            "operations": [
              {
                "operationId": "getGitRepository",
                "method": "GET",
                "path": "/githost/api/projects/{project}/repositories/{repository}",
                "status": 200,
                "file": "a-git-project-with-a-repository/getGitRepository.json",
                "responseHeaders": {
                  "Content-Type": "application/json"
                },
                "frozen": {
                  "ids": [],
                  "instants": [],
                  "strings": [],
                  "listFilteredTo": null
                }
              }
            ]
          }
        ]
      }
      """;

  static final String GITHOST_LIST_GIT_PROJECTS_JSON =
      """
      {
        "projects": [
          {
            "slug": "qits",
            "repositoryCount": 1
          }
        ]
      }
      """;

  static final String GITHOST_GET_GIT_REPOSITORY_JSON =
      """
      {
        "project": "qits",
        "name": "qits-githost-service",
        "defaultBranch": "main"
      }
      """;

  /** qits-githost's contracts bundle: contracts, entity map, index and the index's two bodies. */
  static final byte[] GITHOST_CONTRACTS_BUNDLE =
      tarGz(
          Map.of(
              "contracts.json", GITHOST_CONTRACTS_JSON,
              CONTRACTS_ENTITIES_PATH, GITHOST_ENTITIES_JSON,
              GOLDEN_INDEX_PATH, GITHOST_GOLDEN_INDEX_JSON,
              "golden-masters/a-git-project-exists/listGitProjects.json",
                  GITHOST_LIST_GIT_PROJECTS_JSON,
              "golden-masters/a-git-project-with-a-repository/getGitRepository.json",
                  GITHOST_GET_GIT_REPOSITORY_JSON));

  static final String HASH_TYPE = "maven";
  static final String HASH_GROUP = "eu.wohlben.qits";
  static final String HASH_ARTIFACT = "contract-artifact";
  static final String HASH_NAME = HASH_GROUP + ":" + HASH_ARTIFACT;
  static final String HASH_VERSION = "2100.1.0";
  static final String CONTENT_HASH = "v1:sha256:" + "c".repeat(64);

  /** The maven coordinate the published-artifact state deploys: a pom, as a release's marker. */
  static final String MAVEN_GROUP = "eu.wohlben.qits";
  static final String MAVEN_ARTIFACT = "contract-maven";
  static final String MAVEN_VERSION = "2100.1.0";

  /**
   * The bytes a jar deploy sends: a stand-in, since the repository stores a file's bytes without
   * reading them. Text, so the index can carry it as the request body a consumer replays.
   */
  public static final String MAVEN_JAR_BYTES = "contract jar 2100.1.0\n";

  /**
   * The two versions {@link #aMavenPackageWithAnSbom} deploys of {@link #MAVEN_ARTIFACT}; the SBOM
   * is published for the second only.
   */
  static final String MAVEN_PAGE_OLDER_VERSION = "2100.1.0";
  static final String MAVEN_PAGE_NEWER_VERSION = "2100.2.0";

  /**
   * {@link #SBOM_DOCUMENT}'s shape with {@code contract-maven} at {@link #MAVEN_PAGE_NEWER_VERSION}
   * as its root: what the maven package page's coordinate has published for its newer version.
   */
  static final String MAVEN_PAGE_SBOM_DOCUMENT =
      SBOM_DOCUMENT
          .replace(
              "eu.wohlben.qits/contract-artifact@2100.1.0",
              "eu.wohlben.qits/" + MAVEN_ARTIFACT + "@" + MAVEN_PAGE_NEWER_VERSION)
          .replace(
              "\"name\":\"contract-artifact\",\"version\":\"2100.1.0\"",
              "\"name\":\"" + MAVEN_ARTIFACT + "\",\"version\":\"" + MAVEN_PAGE_NEWER_VERSION + "\"");

  /** The coordinate nothing deploys, except the recorded publish into it (cleaned up after). */
  static final String MAVEN_ABSENT_ARTIFACT = "contract-absent";

  /** The npm package the published-package state publishes, unscoped so its path is one segment. */
  static final String NPM_PACKAGE = "contract-package";
  static final String NPM_ABSENT_PACKAGE = "contract-absent-package";
  static final String NPM_VERSION = "2100.1.0";
  static final String NPM_TAG = "main";

  /**
   * The scoped package {@link #aScopedNpmPackageWithAnSbom} publishes (qits-2326): its name holds the
   * {@code @} and the {@code /} a scoped name carries, which the npm package page's reads and the
   * sbom wire's allowReserved {@code packageName} must take literally.
   */
  static final String NPM_SCOPED_PACKAGE = "@contract/contract-scoped";

  /** The sbom wire's {@code packageType} for an npm package. */
  static final String NPM_SBOM_TYPE = "npm";

  /**
   * The two versions {@link #aScopedNpmPackageWithAnSbom} publishes of {@link #NPM_SCOPED_PACKAGE};
   * both dist-tags end on the newer one, and the SBOM is published for it only.
   */
  static final String NPM_PAGE_OLDER_VERSION = "2100.1.0";
  static final String NPM_PAGE_NEWER_VERSION = "2100.2.0";

  /**
   * {@link #SBOM_DOCUMENT}'s shape with {@link #NPM_SCOPED_PACKAGE} at {@link
   * #NPM_PAGE_NEWER_VERSION} as its root: what the npm package page's package has published for its
   * newer version.
   */
  static final String NPM_PAGE_SBOM_DOCUMENT =
      SBOM_DOCUMENT
          .replace(
              "pkg:maven/eu.wohlben.qits/contract-artifact@2100.1.0",
              "pkg:npm/%40contract/contract-scoped@" + NPM_PAGE_NEWER_VERSION)
          .replace(
              "\"name\":\"contract-artifact\",\"version\":\"2100.1.0\"",
              "\"name\":\"" + NPM_SCOPED_PACKAGE + "\",\"version\":\"" + NPM_PAGE_NEWER_VERSION + "\"");

  /** The sbom wire's {@code packageType} for a go module. */
  static final String GO_SBOM_TYPE = "go";

  /**
   * The declared name {@link #aGoModuleWithAnSbom} publishes its SBOM under: bare, as a go
   * repository's {@code .config/qits/} declares it — the platform adds the {@code qits.wohlben.eu/}
   * module prefix, which only the document's purls carry.
   */
  static final String GO_SBOM_NAME = "contract-module";

  /** The calver {@link #aGoModuleWithAnSbom} publishes at; its go version is {@link #GO_VERSION}. */
  static final String GO_SBOM_VERSION = "2100.101.10101";

  /** The root's purl: the module path at its go version, as cyclonedx-gomod writes it. */
  private static final String GO_SBOM_ROOT =
      "pkg:golang/qits.wohlben.eu/" + GO_SBOM_NAME + "@v0.21000101.10101?type=module";

  private static final String GO_SBOM_LIBRARY =
      "pkg:golang/qits.wohlben.eu/contract-golib@v0.21000101.10000?type=module";
  private static final String GO_SBOM_THIRD_PARTY =
      "pkg:golang/github.com/google/uuid@v1.6.0?type=module";

  /**
   * A cyclonedx-gomod-shaped CycloneDX 1.6 document (qits-3302): the module as the root
   * component, one internal and one third-party module required, each named by its module path
   * and versioned with its go version, purls of {@code pkg:golang/<module>@<version>?type=module},
   * and the dependency graph.
   */
  static final String GO_SBOM_DOCUMENT =
      "{\"bomFormat\":\"CycloneDX\",\"specVersion\":\"1.6\",\"version\":1,"
          + "\"metadata\":{\"component\":{\"bom-ref\":\"" + GO_SBOM_ROOT + "\","
          + "\"type\":\"application\",\"name\":\"qits.wohlben.eu/" + GO_SBOM_NAME + "\","
          + "\"version\":\"v0.21000101.10101\",\"purl\":\"" + GO_SBOM_ROOT + "\"}},"
          + "\"components\":["
          + "{\"bom-ref\":\"" + GO_SBOM_LIBRARY + "\",\"type\":\"library\","
          + "\"name\":\"qits.wohlben.eu/contract-golib\",\"version\":\"v0.21000101.10000\","
          + "\"scope\":\"required\",\"purl\":\"" + GO_SBOM_LIBRARY + "\"},"
          + "{\"bom-ref\":\"" + GO_SBOM_THIRD_PARTY + "\",\"type\":\"library\","
          + "\"name\":\"github.com/google/uuid\",\"version\":\"v1.6.0\","
          + "\"scope\":\"required\",\"purl\":\"" + GO_SBOM_THIRD_PARTY + "\"}],"
          + "\"dependencies\":["
          + "{\"ref\":\"" + GO_SBOM_ROOT + "\",\"dependsOn\":[\"" + GO_SBOM_LIBRARY + "\"]},"
          + "{\"ref\":\"" + GO_SBOM_LIBRARY + "\",\"dependsOn\":[\"" + GO_SBOM_THIRD_PARTY
          + "\"]},"
          + "{\"ref\":\"" + GO_SBOM_THIRD_PARTY + "\",\"dependsOn\":[]}]}";

  /** The image the pushed-image state pushes, in the {@code qits} images repository. */
  static final String IMAGE = "contract-image";
  static final String ABSENT_IMAGE = "contract-absent-image";
  static final String IMAGE_TAG = "2100.1.0";

  /**
   * The retired application the purge state publishes for, and the repository its request names.
   * Their packages: the contract docs site {@code @contracts/<application>} and the golden-masters
   * coordinate {@code eu.wohlben.qits:<application>-golden-masters}, each at one version.
   */
  static final String PURGE_APPLICATION = "contract-application";

  static final String PURGE_REPOSITORY = PURGE_APPLICATION + "-service";
  static final String PURGE_SITE = "@contracts/" + PURGE_APPLICATION;
  static final String PURGE_ARTIFACT = PURGE_APPLICATION + "-golden-masters";

  /** The body the purge is called with: the application's one repository. */
  public static final String PURGE_BODY = "{\"repositories\":[\"" + PURGE_REPOSITORY + "\"]}";

  /**
   * The six pin documents qits-orchestrator supplies to the plan and the sweep, each in its
   * source's own shape. None of them names the contract daemon, so its versions are unpinned.
   */
  public static final String GC_PINS =
      "{\"pins\":{"
          + "\"deployments\":{\"pins\":[{\"applicationName\":\"qits-artifacts\",\"shas\":[\"aaaa\",\"bbbb\"]}]},"
          + "\"ciDaemon\":{\"daemonName\":\"qits-ci-daemon\",\"daemonVersion\":\"2026.805.1\","
          + "\"previousDaemonVersion\":\"\",\"source\":\"adopted\"},"
          + "\"dependencies\":{\"generatedAt\":\"2026-09-04T20:00:00Z\","
          + "\"repositories\":[{\"name\":\"qits-githost-service\",\"status\":\"OK\"}],"
          + "\"pins\":[{\"ecosystem\":\"maven\",\"name\":\"eu.wohlben.qits:qits-blobstore\","
          + "\"version\":\"2026.903.85122\",\"repository\":\"qits-githost-service\","
          + "\"manifestPath\":\"pom.xml\"}]},"
          + "\"workspaceLaunches\":{\"generatedAt\":\"2026-09-05T06:00:00Z\","
          + "\"pins\":[{\"image\":\"qits/workspace\",\"version\":\"2026.903.120000\",\"launches\":\"workspace\"}]},"
          + "\"projectLaunches\":{\"generatedAt\":\"2026-09-05T06:00:00Z\","
          + "\"pins\":[{\"image\":\"qits/project-agent\",\"version\":\"2026.903.090000\",\"launches\":\"agent\"}]}"
          + "}}";

  /**
   * {@link #GC_PINS} with qits-maintenance's one pin spelled for an ecosystem this store hosts no
   * repository for ({@code cargo}): the store cannot file it, so the sweep refuses the whole run.
   */
  public static final String GC_PINS_UNFILEABLE =
      GC_PINS.replace("\"ecosystem\":\"maven\"", "\"ecosystem\":\"cargo\"");

  /**
   * What a state hands back: its parameters, keys sorted, and its unique tokens (none here).
   *
   * @param params the state's parameters, keys sorted — what a pact {@code @State} method returns.
   *     A UUID's frozen number in a param — the whole value or embedded in it — is sticky to the
   *     committed {@code golden-masters/index.json} ({@link Freezer#seed(Map, Map)}): adding or
   *     removing a param never renumbers the others
   * @param uniqueTokens random tokens the state had to put into names to keep them unique
   */
  public record Setup(Map<String, String> params, List<String> uniqueTokens) {}

  @Inject ArtifactsRepositorySeeder seeder;
  @Inject DaemonBinaryRepository daemonBinaries;
  @Inject DocsSiteRepository docsSites;
  @Inject SbomDocumentRepository sboms;
  @Inject BlobStore blobStore;
  @Inject ReleaseOriginService releaseOrigins;
  @Inject BlobService blobService;

  private final Map<String, Supplier<Setup>> states = new LinkedHashMap<>();

  public ProviderStates() {
    states.put(A_DAEMON_WITH_TWO_VERSIONS, this::aDaemonWithTwoVersions);
    states.put(A_DAEMON_NOTHING_PUBLISHED, this::aDaemonNothingPublished);
    states.put(NO_SBOM, this::noSbom);
    states.put(AN_SBOM, this::anSbom);
    states.put(NO_DOCS, this::noDocs);
    states.put(A_DOCS_SITE, this::aDocsSite);
    states.put(A_DOCS_SITE_FROM_TWO_BRANCHES, this::aDocsSiteFromTwoBranches);
    states.put(A_DOCS_SITE_WITH_A_CONTENT_HASH, this::aDocsSiteWithAContentHash);
    states.put(A_DOCS_CATALOG_OF_EVERY_KIND, this::aDocsCatalogOfEveryKind);
    states.put(AN_EMPTY_DOCS_CATALOG, this::anEmptyDocsCatalog);
    states.put(
        A_DOCS_CATALOG_NAMING_CONTRACT_REPOSITORIES, this::aDocsCatalogNamingContractRepositories);
    states.put(A_MARKDOWN_DOCS_BUNDLE, () -> aMarkdownDocsBundle(USERFLOWS_FIRST_STORY));
    states.put(A_MARKDOWN_DOCS_BUNDLE_IMAGE, () -> aMarkdownDocsBundle(USERFLOWS_SCREENSHOT));
    states.put(AN_APIDOCS_BUNDLE, this::anApidocsBundle);
    states.put(A_ROUTES_BUNDLE, () -> aRoutesBundle(ROUTES_MANIFEST));
    states.put(A_ROUTES_BUNDLE_FREEZE, () -> aRoutesBundle(ROUTES_FREEZE));
    states.put(A_ROUTES_BUNDLE_FONT, () -> aRoutesBundle(ROUTES_FONT));
    states.put(
        A_ROUTES_BUNDLE_WITH_VIEWPORTS,
        () -> aRoutesBundle(ROUTES_VIEWPORTS_VERSION, ROUTES_VIEWPORTS_BUNDLE, ROUTES_MANIFEST));
    states.put(A_CONTRACTS_BUNDLE, this::aContractsBundle);
    states.put(
        A_CONTRACTS_BUNDLE_WITH_AN_INDEX,
        () -> twoContractsBundles(GITHOST_CONTRACTS_SITE, GOLDEN_INDEX_PATH));
    states.put(
        A_CONTRACTS_BUNDLE_A_DEPENDENCY_POINTS_INTO,
        () -> twoContractsBundles(CONTRACTS_SITE, GOLDEN_INDEX_PATH));
    states.put(
        A_CONTRACTS_BUNDLE_WITH_A_PROJECTION,
        () -> twoContractsBundles(GITHOST_CONTRACTS_SITE, CONTRACTS_ENTITIES_PATH));
    states.put(CHANGELOGS, this::changelogs);
    states.put(NO_CHANGELOG, this::noChangelog);
    states.put(A_CONTENT_HASH, this::aContentHash);
    states.put(A_STORE_WITH_CONTENT, this::aStoreWithContent);
    states.put(UNPINNED_IDENTITIES, this::unpinnedIdentities);
    states.put(PIN_SOURCES_SILENT, this::pinSourcesSilent);
    states.put(A_REPOSITORY_WITH_UNPINNED_IDENTITIES, this::aRepositoryWithUnpinnedIdentities);
    states.put(A_MAVEN_ARTIFACT, this::aMavenArtifact);
    states.put(NO_MAVEN_ARTIFACT, this::noMavenArtifact);
    states.put(AN_NPM_PACKAGE, this::anNpmPackage);
    states.put(NO_NPM_PACKAGE, this::noNpmPackage);
    states.put(AN_IMAGE, this::anImage);
    states.put(NO_IMAGE, this::noImage);
    states.put(A_GO_MODULE, this::aGoModule);
    states.put(NO_GO_MODULE, this::noGoModule);
    states.put(A_GO_MOD_WITHOUT_ITS_ZIP, this::aGoModWithoutItsZip);
    states.put(A_MAVEN_JAR, this::aMavenJar);
    states.put(NO_MAVEN_JAR, this::noMavenJar);
    states.put(AN_NPM_CONTENT_HASH, this::anNpmContentHash);
    states.put(THE_CLI_AS_A_DAEMON, this::theCliAsADaemon);
    states.put(AN_UNFILEABLE_PIN, this::anUnfileablePin);
    states.put(AN_APPLICATION_WITH_PUBLISHED_ARTIFACTS, this::anApplicationWithPublishedArtifacts);
    states.put(A_DAEMON_HELD_FOR_THE_MIGRATION, this::aDaemonHeldForTheMigration);
    states.put(A_DAEMON_THE_GO_SERVICE_HOLDS, this::aDaemonHeldForTheMigration);
    states.put(A_STORE_HOLDING_EVERY_KIND, this::aStoreHoldingEveryKind);
    states.put(A_STORE_WITH_NOTHING_PUBLISHED, this::aStoreWithNothingPublished);
    states.put(AN_IMAGE_WITH_AN_UNTAGGED_MANIFEST, this::anImageWithAnUntaggedManifest);
    states.put(A_MAVEN_PACKAGE_WITH_AN_SBOM, this::aMavenPackageWithAnSbom);
    states.put(A_SCOPED_NPM_PACKAGE_WITH_AN_SBOM, this::aScopedNpmPackageWithAnSbom);
    states.put(A_GO_MODULE_WITH_AN_SBOM, this::aGoModuleWithAnSbom);
    states.put(A_DOCS_SITE_PUBLISHED_BY_TWO_RELEASES, this::aDocsSitePublishedByTwoReleases);
    states.put(A_RELEASE_ORIGIN, this::aReleaseOrigin);
    states.put(NO_BASELINE, this::noBaseline);
    states.put(A_BASELINE, this::aBaseline);
  }

  /** Every state name this provider answers for. */
  public Set<String> names() {
    return Collections.unmodifiableSet(states.keySet());
  }

  /** Runs the named state; an unknown name is a programming error, not an empty state. */
  public Setup setUp(String state) {
    Supplier<Setup> setup = states.get(state);
    if (setup == null) {
      throw new IllegalArgumentException(
          "No provider state '" + state + "' — this provider answers for " + states.keySet());
    }
    seeder.ensureDefaults();
    cleanUp();
    return setup.get();
  }

  /** {@link #setUp} for a pact {@code @State} method, which returns only the params. */
  public Map<String, String> params(String state) {
    return setUp(state).params();
  }

  /**
   * Deletes every row on the contract coordinates: the daemon's versions (and the CLI's), the sboms
   * (the contract artifact's, the {@code contract-maven} coordinate's, the scoped npm
   * package's and the go module's), the docs sites
   * (their files and metadata cascade), the {@code contract-maven} and {@code contract-absent} maven
   * files with their content hashes, the npm packages' versions, tags and tombstones (the scoped
   * one's too), and the contract images'
   * tags and manifests. The wires have no delete for most of these, so it is SQL on their own
   * tables. Blobs stay — they are content-addressed, the next run writes the same ones, and the GC
   * owns them. The content-hash pom of {@code contract-artifact} stays too: re-publishing the same
   * pom with the same hash is a green no-op.
   */
  public void cleanUp() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              daemonBinaries
                  .list(
                      "repository = ?1 and name in ?2",
                      DAEMONS,
                      List.of(DAEMON, CLI_DAEMON, MIGRATED_DAEMON))
                  .forEach(daemonBinaries::delete);
              sboms
                  .list(
                      "repository = ?1 and packageType = ?2 and packageName in ?3",
                      ArtifactsRepositorySeeder.SBOMS,
                      SBOM_TYPE,
                      List.of(SBOM_NAME, MAVEN_GROUP + ":" + MAVEN_ARTIFACT))
                  .forEach(sboms::delete);
              sboms
                  .list(
                      "repository = ?1 and packageType = ?2 and packageName = ?3",
                      ArtifactsRepositorySeeder.SBOMS,
                      NPM_SBOM_TYPE,
                      NPM_SCOPED_PACKAGE)
                  .forEach(sboms::delete);
              sboms
                  .list(
                      "repository = ?1 and packageType = ?2 and packageName = ?3",
                      ArtifactsRepositorySeeder.SBOMS,
                      GO_SBOM_TYPE,
                      GO_SBOM_NAME)
                  .forEach(sboms::delete);
              docsSites
                  .list(
                      "repository = ?1 and name in ?2",
                      DOCS,
                      List.of(
                          DOCS_SITE,
                          CHANGELOG_SITE,
                          PURGE_SITE,
                          ROUTES_SITE,
                          CONTRACTS_SITE,
                          GITHOST_CONTRACTS_SITE,
                          USERFLOWS_SITE,
                          APIDOCS_SITE,
                          NAMING_ROUTES_SITE,
                          NAMING_CONTRACTS_SITE))
                  .forEach(docsSites::delete);
              docsSites
                  .list("repository = ?1 and name in ?2", DOCS, DOCS_CATALOG.keySet())
                  .forEach(docsSites::delete);
              // The registries' tables live in the same persistence unit as the daemon rows.
              var entityManager = daemonBinaries.getEntityManager();
              entityManager
                  .createNativeQuery(
                      "delete from release_origin where package_name in (?1, ?2, ?3)")
                  .setParameter(1, ORIGIN_PACKAGE)
                  .setParameter(2, PURGE_SITE)
                  .setParameter(3, MAVEN_GROUP + ":" + PURGE_ARTIFACT)
                  .executeUpdate();
              entityManager
                  .createNativeQuery("delete from release_vouch where package_name = ?1")
                  .setParameter(1, ORIGIN_PACKAGE)
                  .executeUpdate();
              String group = MAVEN_GROUP.replace('.', '/') + "/";
              entityManager
                  .createNativeQuery(
                      "delete from maven_artifact where repository = ?1 and (path like ?2 or path"
                          + " like ?3 or path like ?4)")
                  .setParameter(1, ArtifactsRepositorySeeder.MAVEN)
                  .setParameter(2, group + MAVEN_ARTIFACT + "/%")
                  .setParameter(3, group + MAVEN_ABSENT_ARTIFACT + "/%")
                  .setParameter(4, group + PURGE_ARTIFACT + "/%")
                  .executeUpdate();
              entityManager
                  .createNativeQuery(
                      "delete from content_hash where repository = ?1 and package_name in (?2, ?3,"
                          + " ?4)")
                  .setParameter(1, ArtifactsRepositorySeeder.MAVEN)
                  .setParameter(2, MAVEN_GROUP + ":" + MAVEN_ARTIFACT)
                  .setParameter(3, MAVEN_GROUP + ":" + MAVEN_ABSENT_ARTIFACT)
                  .setParameter(4, MAVEN_GROUP + ":" + PURGE_ARTIFACT)
                  .executeUpdate();
              for (String table :
                  List.of("npm_dist_tag", "npm_version", "npm_version_tombstone")) {
                entityManager
                    .createNativeQuery(
                        "delete from " + table
                            + " where repository = ?1 and package_name in (?2, ?3, ?4)")
                    .setParameter(1, ArtifactsRepositorySeeder.NPM)
                    .setParameter(2, NPM_PACKAGE)
                    .setParameter(3, NPM_ABSENT_PACKAGE)
                    .setParameter(4, NPM_SCOPED_PACKAGE)
                    .executeUpdate();
              }
              entityManager
                  .createNativeQuery(
                      "delete from content_hash where repository = ?1 and package_name in (?2, ?3,"
                          + " ?4)")
                  .setParameter(1, ArtifactsRepositorySeeder.NPM)
                  .setParameter(2, NPM_PACKAGE)
                  .setParameter(3, NPM_ABSENT_PACKAGE)
                  .setParameter(4, NPM_SCOPED_PACKAGE)
                  .executeUpdate();
              for (String table : List.of("oci_tag", "oci_manifest")) {
                entityManager
                    .createNativeQuery(
                        "delete from " + table + " where repository = ?1 and image_name in (?2, ?3)")
                    .setParameter(1, ArtifactsRepositorySeeder.IMAGES)
                    .setParameter(2, IMAGE)
                    .setParameter(3, ABSENT_IMAGE)
                    .executeUpdate();
              }
              // The contract Go modules (qits-3164): the upload interactions publish them anew.
              for (String table : List.of("go_module_file", "go_module_version")) {
                entityManager
                    .createNativeQuery(
                        "delete from " + table + " where repository = ?1 and module_path in ?2")
                    .setParameter(1, ArtifactsRepositorySeeder.GO)
                    .setParameter(2, GO_MODULES)
                    .executeUpdate();
              }
              entityManager
                  .createNativeQuery(
                      "delete from content_hash where repository = ?1 and package_name in ?2")
                  .setParameter(1, ArtifactsRepositorySeeder.GO)
                  .setParameter(2, GO_MODULES)
                  .executeUpdate();
              // The contract baselines (qits-3013): the records only — the blobs stay, as every
              // blob does, and a serve needs a record in the repository, so the 404s hold.
              List<String> baselines =
                  List.of(sha256(BASELINE_UPLOAD_PNG), sha256(BASELINE_HELD_PNG));
              entityManager
                  .createNativeQuery(
                      "delete from artifact_metadata where record_id in (select id from"
                          + " artifact_record where repository = ?1 and blob_id in ?2)")
                  .setParameter(1, ArtifactsRepositorySeeder.CI_BASELINES)
                  .setParameter(2, baselines)
                  .executeUpdate();
              entityManager
                  .createNativeQuery(
                      "delete from artifact_record where repository = ?1 and blob_id in ?2")
                  .setParameter(1, ArtifactsRepositorySeeder.CI_BASELINES)
                  .setParameter(2, baselines)
                  .executeUpdate();
            });
  }

  // --- the ci-baselines states (qits-3013) ------------------------------------------------------

  /** The seeded repository holds no record of {@link #BASELINE_UPLOAD_PNG}; the upload adds one. */
  private Setup noBaseline() {
    Map<String, String> params = new TreeMap<>();
    params.put("repository", ArtifactsRepositorySeeder.CI_BASELINES);
    params.put("id", sha256(BASELINE_UPLOAD_PNG));
    params.put("repositoryName", BASELINE_SOURCE);
    params.put("path", BASELINE_UPLOAD_PATH);
    return new Setup(params, List.of());
  }

  /** {@link #BASELINE_HELD_PNG} uploaded as a CI run uploads it: a record in the repository. */
  private Setup aBaseline() {
    blobService.upload(
        ArtifactsRepositorySeeder.CI_BASELINES,
        "image/png",
        new java.util.HashMap<>(
            Map.of(
                "git.repository.name", BASELINE_SOURCE, "qits.path", BASELINE_HELD_PATH)),
        new ByteArrayInputStream(BASELINE_HELD_PNG));
    Map<String, String> params = new TreeMap<>();
    params.put("repository", ArtifactsRepositorySeeder.CI_BASELINES);
    params.put("id", sha256(BASELINE_HELD_PNG));
    return new Setup(params, List.of());
  }

  /** The state's slug: lower-cased, every run of non-alphanumerics replaced by {@code -}. */
  public static String slug(String state) {
    return state.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
  }

  // --- the daemon states -----------------------------------------------------------------------

  /**
   * Two versions of one daemon, the newer published a minute after the older, each with its bytes
   * stored — so the listing reads the rows and a HEAD of either version answers 200 with its digest.
   */
  private Setup aDaemonWithTwoVersions() {
    seedTwoDaemonVersions();
    return new Setup(daemonParams(DAEMON_VERSION), List.of());
  }

  /**
   * One version of {@link #MIGRATED_DAEMON}, its row and its blob aged ten years, so it is past the
   * blob grace window: the census lists it, and a forget deletes the row and unlinks the blob.
   */
  private Setup aDaemonHeldForTheMigration() {
    Instant longAgo = Instant.parse("2016-01-01T00:00:00Z");
    DaemonBinary row =
        daemonRow(
            MIGRATED_DAEMON,
            MIGRATED_DAEMON_VERSION,
            MIGRATED_DAEMON + " " + MIGRATED_DAEMON_VERSION + "\n",
            longAgo);
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              daemonBinaries.persist(row);
              daemonBinaries
                  .getEntityManager()
                  .createNativeQuery("update blob set stored_at = ?1 where id = ?2")
                  .setParameter(1, longAgo.atOffset(java.time.ZoneOffset.UTC))
                  .setParameter(2, row.blobId)
                  .executeUpdate();
            });
    Map<String, String> params = new TreeMap<>();
    params.put("daemon", MIGRATED_DAEMON);
    params.put("repository", DAEMONS);
    params.put("version", MIGRATED_DAEMON_VERSION);
    return new Setup(params, List.of());
  }

  /** The daemon repository exists; the daemon has no version in it. */
  private Setup aDaemonNothingPublished() {
    return new Setup(daemonParams(NEW_DAEMON_VERSION), List.of());
  }

  private void seedTwoDaemonVersions() {
    Instant first = Instant.parse("2100-01-01T00:00:00Z");
    DaemonBinary older = daemonRow("2026.1.0", "contract-daemon 2026.1.0", first);
    DaemonBinary newer =
        daemonRow(DAEMON_VERSION, "contract-daemon " + DAEMON_VERSION, first.plusSeconds(60));
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              daemonBinaries.persist(older);
              daemonBinaries.persist(newer);
            });
  }

  private static Map<String, String> daemonParams(String version) {
    Map<String, String> params = new TreeMap<>();
    params.put("daemon", DAEMON);
    params.put("repository", DAEMONS);
    params.put("version", version);
    return params;
  }

  /**
   * One release of the qits CLI in the daemon repository, under the name {@code qits update} reads:
   * the listing names it as the newest, a HEAD says its length and digest, a GET serves its bytes.
   */
  private Setup theCliAsADaemon() {
    DaemonBinary row =
        daemonRow(
            CLI_DAEMON,
            CLI_VERSION,
            CLI_DAEMON + " " + CLI_VERSION + "\n",
            Instant.parse("2100-01-01T00:00:00Z"));
    QuarkusTransaction.requiringNew().run(() -> daemonBinaries.persist(row));
    Map<String, String> params = new TreeMap<>();
    params.put("daemon", CLI_DAEMON);
    params.put("repository", DAEMONS);
    params.put("version", CLI_VERSION);
    return new Setup(params, List.of());
  }

  private DaemonBinary daemonRow(String version, String content, Instant publishedAt) {
    return daemonRow(DAEMON, version, content, publishedAt);
  }

  private DaemonBinary daemonRow(String name, String version, String content, Instant publishedAt) {
    byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
    String blobId = store(bytes);
    DaemonBinary row = new DaemonBinary();
    row.repository = DAEMONS;
    row.name = name;
    row.version = version;
    row.blobId = blobId;
    row.sizeBytes = bytes.length;
    row.publishedAt = publishedAt;
    return row;
  }

  /** Stores bytes in the blob store and answers their id, the sha256 hex. */
  private String store(byte[] bytes) {
    BlobStore.StagedBlob staged = blobStore.stage(new ByteArrayInputStream(bytes), bytes.length);
    blobStore.promote(staged);
    String expected = sha256(bytes);
    if (!expected.equals(staged.sha256())) {
      throw new IllegalStateException("the blob store hashed " + staged.sha256());
    }
    return expected;
  }

  // --- the sbom states -------------------------------------------------------------------------

  /** The sbom repository exists; the coordinate has no document. */
  private Setup noSbom() {
    return new Setup(sbomParams(), List.of());
  }

  /** {@link #SBOM_DOCUMENT} is published for the coordinate. */
  private Setup anSbom() {
    publishSbom();
    return new Setup(sbomParams(), List.of());
  }

  private void publishSbom() {
    publishSbom(SBOM_NAME, SBOM_VERSION, SBOM_DOCUMENT);
  }

  /** Publishes {@code document} as the {@link #SBOM_TYPE} package {@code name} at {@code version}. */
  private void publishSbom(String name, String version, String document) {
    publishSbom(SBOM_TYPE, name, version, document);
  }

  /** Publishes {@code document} as the {@code type} package {@code name} at {@code version}. */
  private void publishSbom(String type, String name, String version, String document) {
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType(CYCLONEDX_JSON)
            .body(document.getBytes(StandardCharsets.UTF_8))
            .put("/artifacts/sboms/" + type + "/" + name + "/-/" + version),
        "the sbom publish");
  }

  private static Map<String, String> sbomParams() {
    Map<String, String> params = new TreeMap<>();
    params.put("coordinate", SBOM_TYPE + "/" + SBOM_NAME);
    params.put("packageName", SBOM_NAME);
    params.put("packageType", SBOM_TYPE);
    params.put("version", SBOM_VERSION);
    return params;
  }

  // --- the docs states -------------------------------------------------------------------------

  /** The docs repository exists; the site has no version at all. */
  private Setup noDocs() {
    return new Setup(docsParams(), List.of());
  }

  /** One version of one site, published from {@code main}, holding {@code index.html}. */
  private Setup aDocsSite() {
    publishDocs(DOCS_SITE, DOCS_VERSION, DOCS_BUNDLE, DOCS_BRANCH);
    return new Setup(docsParams(), List.of());
  }

  /** Two versions of one site: one published from {@code main}, one from a feature branch. */
  private Setup aDocsSiteFromTwoBranches() {
    publishDocs(DOCS_SITE, DOCS_VERSION, DOCS_BUNDLE, DOCS_BRANCH);
    publishDocs(DOCS_SITE, DOCS_FEATURE_VERSION, DOCS_BUNDLE, DOCS_FEATURE_BRANCH);
    Map<String, String> params = new TreeMap<>();
    params.put("branch", DOCS_BRANCH);
    params.put("site", DOCS_SITE);
    return new Setup(params, List.of());
  }

  /**
   * One version of one site, published from {@code main} with a content hash in its metadata: what
   * {@code --if-changed} finds when the site's newest version holds the content it is about to
   * publish (qits-1948). The {@code hash} param is that value, for the consumer to send back.
   */
  private Setup aDocsSiteWithAContentHash() {
    publishDocs(
        DOCS_SITE,
        DOCS_VERSION,
        DOCS_BUNDLE,
        Map.of(BRANCH_KEY, DOCS_BRANCH, DOCS_CONTENT_HASH_KEY, DOCS_CONTENT_HASH));
    Map<String, String> params = new TreeMap<>();
    params.put("hash", DOCS_CONTENT_HASH);
    params.put("site", DOCS_SITE);
    params.put("version", DOCS_VERSION);
    return new Setup(params, List.of());
  }

  // --- the docs catalog (qits-2318) ------------------------------------------------------------

  /**
   * The docs catalog state's sites, by name, each to its versions (oldest first) with the instant
   * each was published at and the {@code git.repository.name} it was published with: one site per
   * section qits-landing-app's docs page groups by — API docs, user flows, guides, contracts,
   * routes, changelogs, and two unscoped storybooks, one under a package scope of its own and one
   * bare. Three sites carry more than one version, and every site's newest instant differs from
   * every other's, so a newest-first sort is visible.
   *
   * <p>The repositories are shaped for {@code latestRepository} (qits-2336): {@code
   * qits-ci-service} owns three sites in three sections, so a reader grouping by repository has a
   * group of more than one; {@code @qits/ui-components}' older version names a different
   * repository than its newest, so newest-wins is recorded; and the bare storybook names none, so
   * the omitted key is recorded.
   */
  static final Map<String, Map<String, CatalogVersion>> DOCS_CATALOG = docsCatalog();

  /** One version of a catalog site: when it was published, and from where (null: unnamed). */
  record CatalogVersion(Instant publishedAt, String repository) {}

  private static Map<String, Map<String, CatalogVersion>> docsCatalog() {
    Instant base = Instant.parse("2026-01-01T00:00:00Z");
    Map<String, Map<String, CatalogVersion>> catalog = new LinkedHashMap<>();
    catalog.put(
        "@apidocs/qits-ci",
        versions(
            "2026.101.10000", base.plusSeconds(3600), "qits-ci-service",
            "2026.105.10000", base.plusSeconds(5 * 86400 + 3600), "qits-ci-service",
            "2026.112.10000", base.plusSeconds(12 * 86400 + 3600), "qits-ci-service"));
    catalog.put(
        "@userflows/qits-events",
        versions("2026.110.20000", base.plusSeconds(10 * 86400 + 7200), "qits-events-service"));
    catalog.put(
        "@guides/qits-platform",
        versions("2026.103.30000", base.plusSeconds(3 * 86400 + 10800), "qits-qits"));
    catalog.put(
        "@contracts/qits-ci",
        versions("2026.114.40000", base.plusSeconds(14 * 86400 + 14400), "qits-ci-service"));
    catalog.put(
        ROUTES_SITE,
        versions(
            "2026.108.50000", base.plusSeconds(8 * 86400 + 18000), "qits-landing-app",
            "2026.116.50000", base.plusSeconds(16 * 86400 + 18000), "qits-landing-app"));
    catalog.put(
        "@changelog/qits-ci-service",
        versions("2026.115.60000", base.plusSeconds(15 * 86400 + 21600), "qits-ci-service"));
    catalog.put(
        "@qits/ui-components",
        versions(
            "2026.102.70000", base.plusSeconds(2 * 86400 + 25200), "qits-landing-app",
            "2026.113.70000", base.plusSeconds(13 * 86400 + 25200), "qits-ui-components-jslib"));
    catalog.put("qits-storybook", versions("1.0.0", base.plusSeconds(86400 + 28800), null));
    return Collections.unmodifiableMap(catalog);
  }

  private static Map<String, CatalogVersion> versions(Object... versionsInstantsRepositories) {
    Map<String, CatalogVersion> versions = new LinkedHashMap<>();
    for (int i = 0; i < versionsInstantsRepositories.length; i += 3) {
      versions.put(
          (String) versionsInstantsRepositories[i],
          new CatalogVersion(
              (Instant) versionsInstantsRepositories[i + 1],
              (String) versionsInstantsRepositories[i + 2]));
    }
    return Collections.unmodifiableMap(versions);
  }

  /**
   * Every site of {@link #DOCS_CATALOG}, each version published as {@link #aDocsSite} publishes its
   * one plus the {@code git.repository.name} the catalog names for it, then stamped with its fixed
   * instant: the server stamps a publish with the time it lands, which would leak into the
   * recording. One param per site, its name, so the catalog listing is filtered to these sites in a
   * store other suites share.
   */
  private Setup aDocsCatalogOfEveryKind() {
    Map<String, String> params = new TreeMap<>();
    DOCS_CATALOG.forEach(
        (site, versions) -> {
          versions.forEach(
              (version, published) -> {
                Map<String, String> metadata = new TreeMap<>();
                metadata.put(BRANCH_KEY, DOCS_BRANCH);
                if (published.repository() != null) {
                  metadata.put(MetadataKeys.GIT_REPOSITORY_NAME, published.repository());
                }
                publishDocs(site, version, DOCS_BUNDLE, metadata);
              });
          params.put("site" + params.size(), site);
        });
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                DOCS_CATALOG.forEach(
                    (site, versions) ->
                        versions.forEach(
                            (version, published) ->
                                docsSites.update(
                                    "publishedAt = ?1 where repository = ?2 and name = ?3 and"
                                        + " version = ?4",
                                    published.publishedAt(),
                                    DOCS,
                                    site,
                                    version))));
    return new Setup(params, List.of());
  }

  /**
   * The docs repository exists and holds no site of the contract catalog: {@code listDocsSites}
   * answers an empty list. The store is shared, so the recording keeps none of what other suites
   * published; nothing here deletes their sites.
   */
  private Setup anEmptyDocsCatalog() {
    return new Setup(Map.of(), List.of());
  }

  /**
   * {@link #NAMING_ROUTES_SITE} and {@link #NAMING_CONTRACTS_SITE}, each at one version carrying a
   * {@code git.repository.name}, then stamped with its fixed instant as {@link
   * #aDocsCatalogOfEveryKind} stamps its sites. Both sites name a repository (unlike {@link
   * #DOCS_CATALOG}'s {@code qits-storybook}, which names none), so {@code listDocsSites}' per-site
   * {@code latestRepository} is in the recorded body for both entries. One param per site, its name,
   * so the catalog listing is filtered to these two sites in a store other suites share.
   */
  private Setup aDocsCatalogNamingContractRepositories() {
    publishDocs(
        NAMING_ROUTES_SITE,
        DOCS_VERSION,
        DOCS_BUNDLE,
        Map.of(
            BRANCH_KEY, DOCS_BRANCH, MetadataKeys.GIT_REPOSITORY_NAME, NAMING_ROUTES_REPOSITORY));
    publishDocs(
        NAMING_CONTRACTS_SITE,
        DOCS_VERSION,
        DOCS_BUNDLE,
        Map.of(
            BRANCH_KEY, DOCS_BRANCH, MetadataKeys.GIT_REPOSITORY_NAME, NAMING_CONTRACTS_REPOSITORY));
    stampPublishedAt(NAMING_ROUTES_SITE, DOCS_VERSION, NAMING_ROUTES_PUBLISHED_AT);
    stampPublishedAt(NAMING_CONTRACTS_SITE, DOCS_VERSION, NAMING_CONTRACTS_PUBLISHED_AT);
    Map<String, String> params = new TreeMap<>();
    params.put("site0", NAMING_ROUTES_SITE);
    params.put("site1", NAMING_CONTRACTS_SITE);
    return new Setup(params, List.of());
  }

  // --- the markdown and apidocs bundles (qits-2337) -------------------------------------------

  /**
   * {@link #USERFLOWS_SITE} at two versions: {@link #USERFLOWS_OTHER_VERSION} from {@link
   * #USERFLOWS_OTHER_BRANCH}, then {@link #USERFLOWS_VERSION} from {@code main} — the newest, and the
   * one holding every story — each with the {@code git.repository.name} it came from, then stamped
   * with its fixed instant, as {@link #aDocsCatalogOfEveryKind} stamps its sites. The {@code path}
   * param names the one file of the newest version this state's {@code getDocsFile} reads.
   */
  private Setup aMarkdownDocsBundle(String path) {
    publishDocs(
        USERFLOWS_SITE,
        USERFLOWS_OTHER_VERSION,
        USERFLOWS_OTHER_BUNDLE,
        Map.of(
            BRANCH_KEY,
            USERFLOWS_OTHER_BRANCH,
            MetadataKeys.GIT_REPOSITORY_NAME,
            USERFLOWS_REPOSITORY));
    publishDocs(
        USERFLOWS_SITE,
        USERFLOWS_VERSION,
        USERFLOWS_BUNDLE,
        Map.of(BRANCH_KEY, DOCS_BRANCH, MetadataKeys.GIT_REPOSITORY_NAME, USERFLOWS_REPOSITORY));
    stampPublishedAt(USERFLOWS_SITE, USERFLOWS_OTHER_VERSION, USERFLOWS_OTHER_PUBLISHED_AT);
    stampPublishedAt(USERFLOWS_SITE, USERFLOWS_VERSION, USERFLOWS_PUBLISHED_AT);
    Map<String, String> params = new TreeMap<>();
    params.put("path", path);
    params.put("site", USERFLOWS_SITE);
    params.put("version", USERFLOWS_VERSION);
    return new Setup(params, List.of());
  }

  /**
   * {@link #APIDOCS_SITE} at {@link #APIDOCS_VERSION}, from {@code main}, holding {@link
   * #APIDOCS_PATH} — the site's only (so newest) version, stamped with a fixed instant. The {@code
   * path} param is that document.
   */
  private Setup anApidocsBundle() {
    publishDocs(
        APIDOCS_SITE,
        APIDOCS_VERSION,
        APIDOCS_BUNDLE,
        Map.of(BRANCH_KEY, DOCS_BRANCH, MetadataKeys.GIT_REPOSITORY_NAME, APIDOCS_REPOSITORY));
    stampPublishedAt(APIDOCS_SITE, APIDOCS_VERSION, USERFLOWS_PUBLISHED_AT);
    Map<String, String> params = new TreeMap<>();
    params.put("path", APIDOCS_PATH);
    params.put("site", APIDOCS_SITE);
    params.put("version", APIDOCS_VERSION);
    return new Setup(params, List.of());
  }

  /** Overwrites the instant the server stamped a docs publish with, which would leak otherwise. */
  private void stampPublishedAt(String site, String version, Instant publishedAt) {
    QuarkusTransaction.requiringNew()
        .run(
            () ->
                docsSites.update(
                    "publishedAt = ?1 where repository = ?2 and name = ?3 and version = ?4",
                    publishedAt,
                    DOCS,
                    site,
                    version));
  }

  /**
   * The landing app's routes bundle, {@link #ROUTES_SITE} at {@link #ROUTES_VERSION} with its
   * publish metadata, as the site's only (so newest) version. The {@code path} param names the one
   * file of it this state's {@code getDocsFile} reads.
   */
  private Setup aRoutesBundle(String path) {
    return aRoutesBundle(ROUTES_VERSION, ROUTES_BUNDLE, path);
  }

  /**
   * A routes bundle at {@code version} — the site's only (so newest) version — with the landing
   * app's publish metadata; {@code path} names the one file of it this state's {@code getDocsFile}
   * reads.
   */
  private Setup aRoutesBundle(String version, byte[] bundle, String path) {
    publishDocs(ROUTES_SITE, version, bundle, ROUTES_METADATA);
    Map<String, String> params = new TreeMap<>();
    params.put("path", path);
    params.put("site", ROUTES_SITE);
    params.put("version", version);
    return new Setup(params, List.of());
  }

  /**
   * One screenshot freeze as the landing app writes it: a standalone page, inline style only, the
   * font reached relative to the freeze's own directory, and an in-app link left as the app wrote
   * it.
   */
  static String freezeHtml(String file, String heading) {
    String toRoot = "../".repeat((int) file.chars().filter(c -> c == '/').count());
    return "<!doctype html>\n"
        + "<html lang=\"en\"><head><meta charset=\"utf-8\"><style>\n"
        + "@font-face { font-family: \"Inter Test\"; font-weight: 400; src: url(\""
        + toRoot
        + ROUTES_FONT
        + "\") format(\"woff2\"); }\n"
        + "body { margin: 0px; font-family: \"Inter Test\", sans-serif; }\n"
        + "</style></head><body><main><h1>"
        + heading
        + "</h1><a href=\"/projects/qits/repositories\">Repositories</a></main></body></html>\n";
  }

  /**
   * qits-projects-service's entity map, {@link #CONTRACTS_SITE} at the contracts version, alongside
   * the routes bundle — the same publish {@link #aRoutesBundle} does, so {@code listDocsSites}
   * answers with both sites, the way a shared docs repository really does. The {@code path} param
   * is always {@link #CONTRACTS_ENTITIES_PATH}, the file this state reads; the bundle's
   * golden-master index is read through {@link #A_CONTRACTS_BUNDLE_A_DEPENDENCY_POINTS_INTO}.
   */
  private Setup aContractsBundle() {
    publishDocs(ROUTES_SITE, ROUTES_VERSION, ROUTES_BUNDLE, ROUTES_METADATA);
    publishDocs(CONTRACTS_SITE, DOCS_VERSION, CONTRACTS_BUNDLE, CONTRACTS_METADATA);
    Map<String, String> params = new TreeMap<>();
    params.put("path", CONTRACTS_ENTITIES_PATH);
    params.put("site", CONTRACTS_SITE);
    params.put("version", DOCS_VERSION);
    return new Setup(params, List.of());
  }

  /**
   * qits-githost's and qits-projects' contracts bundles, both at the contracts version, beside the
   * routes bundle — three sites, the way a shared docs repository holds them (qits-2041). The
   * {@code site} and {@code path} params name the one file this state's {@code getDocsFile} reads.
   */
  private Setup twoContractsBundles(String site, String path) {
    publishDocs(ROUTES_SITE, ROUTES_VERSION, ROUTES_BUNDLE, ROUTES_METADATA);
    publishDocs(CONTRACTS_SITE, DOCS_VERSION, CONTRACTS_BUNDLE, CONTRACTS_METADATA);
    publishDocs(
        GITHOST_CONTRACTS_SITE, DOCS_VERSION, GITHOST_CONTRACTS_BUNDLE, GITHOST_CONTRACTS_METADATA);
    Map<String, String> params = new TreeMap<>();
    params.put("path", path);
    params.put("site", site);
    params.put("version", DOCS_VERSION);
    return new Setup(params, List.of());
  }

  /** One changelog bundle for one repository, under the {@code @changelog/} scope. */
  private Setup changelogs() {
    publishDocs(CHANGELOG_SITE, CHANGELOG_VERSION, CHANGELOG_BUNDLE, DOCS_BRANCH);
    return new Setup(changelogParams(), List.of());
  }

  /** The docs repository exists; the repository has no changelog bundle. */
  private Setup noChangelog() {
    return new Setup(changelogParams(), List.of());
  }

  private void publishDocs(String site, String version, byte[] bundle, String branch) {
    publishDocs(site, version, bundle, Map.of(BRANCH_KEY, branch));
  }

  /** A docs publish carrying each {@code metadata} entry as an {@code X-Artifacts-Meta-<key>}. */
  private void publishDocs(
      String site, String version, byte[] bundle, Map<String, String> metadata) {
    var request = given().urlEncodingEnabled(false).contentType("application/gzip");
    metadata.forEach((key, value) -> request.header("X-Artifacts-Meta-" + key, value));
    expect(
        201,
        request
            .body(bundle)
            .put("/artifacts/docs/" + DOCS + "/" + site + "/-/" + version),
        "the docs publish of " + site + "@" + version);
  }

  private static Map<String, String> docsParams() {
    Map<String, String> params = new TreeMap<>();
    params.put("path", DOCS_PATH);
    params.put("site", DOCS_SITE);
    params.put("version", DOCS_VERSION);
    return params;
  }

  private static Map<String, String> changelogParams() {
    Map<String, String> params = new TreeMap<>();
    params.put("repository", CHANGELOG_REPOSITORY);
    params.put("version", CHANGELOG_VERSION);
    return params;
  }

  // --- the content hash ------------------------------------------------------------------------

  /**
   * One maven version whose pom was published with a content hash. The pom is the version's
   * "published" marker, so it alone is enough; it is the only version of the name, so it is also the
   * newest.
   */
  private Setup aContentHash() {
    String path =
        "/artifacts/maven/"
            + ArtifactsRepositorySeeder.MAVEN
            + "/"
            + HASH_GROUP.replace('.', '/')
            + "/"
            + HASH_ARTIFACT
            + "/"
            + HASH_VERSION
            + "/"
            + HASH_ARTIFACT
            + "-"
            + HASH_VERSION
            + ".pom";
    String pom =
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<project>\n"
            + "  <modelVersion>4.0.0</modelVersion>\n"
            + "  <groupId>" + HASH_GROUP + "</groupId>\n"
            + "  <artifactId>" + HASH_ARTIFACT + "</artifactId>\n"
            + "  <version>" + HASH_VERSION + "</version>\n"
            + "</project>\n";
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/xml")
            .header("X-Artifacts-Content-Hash", CONTENT_HASH)
            .body(pom.getBytes(StandardCharsets.UTF_8))
            .put(path),
        "the pom publish");
    Map<String, String> params = new TreeMap<>();
    params.put("name", HASH_NAME);
    params.put("type", HASH_TYPE);
    params.put("version", HASH_VERSION);
    return new Setup(params, List.of());
  }

  /**
   * One npm version published with a content hash, as {@code qits artifacts publish npm} sends it
   * ({@code X-Artifacts-Content-Hash} on the publish document's PUT). It is the package's only
   * version, so it is also the newest.
   */
  private Setup anNpmContentHash() {
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .header("X-Artifacts-Content-Hash", CONTENT_HASH)
            .body(npmPublishDocument(NPM_PACKAGE).getBytes(StandardCharsets.UTF_8))
            .put("/artifacts/npm/" + ArtifactsRepositorySeeder.NPM + "/" + NPM_PACKAGE),
        "the npm publish with a content hash");
    Map<String, String> params = new TreeMap<>();
    params.put("name", NPM_PACKAGE);
    params.put("type", "npm");
    params.put("version", NPM_VERSION);
    return new Setup(params, List.of());
  }

  // --- the store and its GC --------------------------------------------------------------------

  /** A docs site, an sbom and a daemon with two versions, so every figure has something behind it. */
  private Setup aStoreWithContent() {
    publishDocs(DOCS_SITE, DOCS_VERSION, DOCS_BUNDLE, DOCS_BRANCH);
    publishSbom();
    seedTwoDaemonVersions();
    return new Setup(new TreeMap<>(), List.of());
  }

  /**
   * A daemon with two versions that none of the supplied pins names. Both are younger than the
   * grace window, so a plan counts them and a sweep withholds them: nothing is deleted.
   */
  private Setup unpinnedIdentities() {
    seedTwoDaemonVersions();
    return new Setup(new TreeMap<>(), List.of());
  }

  /**
   * Seeded as {@link #unpinnedIdentities()}, with the repository and the daemon named: the
   * per-repository routes take the one as their path segment, and the recordings keep only the
   * entries naming the other, since other suites' rows share the store.
   *
   * <p>qits-2329: plus a third, older version, {@link #CONDEMNED_DAEMON_VERSION}. The rule keeps the
   * last two releases of an identity whatever the pins say, so two versions alone leave the plan's
   * {@code dead} empty; the third is what it condemns. It is published in the past, since a row's
   * last access is its publish at the latest and one in the future would be "accessed inside the
   * window"; its blob is written now, so a sweep withholds it under the grace window.
   */
  private Setup aRepositoryWithUnpinnedIdentities() {
    seedTwoDaemonVersions();
    DaemonBinary condemned =
        daemonRow(
            CONDEMNED_DAEMON_VERSION,
            "contract-daemon " + CONDEMNED_DAEMON_VERSION,
            Instant.parse("2020-01-01T00:00:00Z"));
    QuarkusTransaction.requiringNew().run(() -> daemonBinaries.persist(condemned));
    Map<String, String> params = new TreeMap<>();
    params.put("daemon", DAEMON);
    params.put("repository", DAEMONS);
    return new Setup(params, List.of());
  }

  /**
   * Seeded the same as {@link #unpinnedIdentities()} — the point is not what the census finds, it is
   * that nothing gets to plan against it. The {@code %test} pin urls all name {@code localhost:1}, so
   * {@code GET /gc/plan}'s own read of live pins answers from no source at all and every
   * pin-dependent type refuses with "live pins unavailable".
   */
  private Setup pinSourcesSilent() {
    seedTwoDaemonVersions();
    return new Setup(new TreeMap<>(), List.of());
  }

  /**
   * Nothing to seed: a sweep handed {@link #GC_PINS_UNFILEABLE} refuses before its census, so the
   * receipt is the same whatever the store holds — {@code aborted} names the pin, nothing is deleted.
   */
  private Setup anUnfileablePin() {
    return new Setup(new TreeMap<>(), List.of());
  }

  /**
   * A retired application's packages, published as its release pipeline publishes them: its
   * contract docs site and its golden-masters pom, each with the release record qits-ci's {@code
   * SoftwareRelease} leaves naming {@link #PURGE_REPOSITORY} as the publisher. The purge takes a
   * version only when its recorded publisher is a repository the request names (qits-3406), so the
   * records are what make both go; the recorded answer names exactly those two — every other
   * state's rows are on names no purge rule matches.
   */
  private Setup anApplicationWithPublishedArtifacts() {
    releaseOrigins.record("docs", PURGE_SITE, DOCS_VERSION, null, PURGE_REPOSITORY);
    releaseOrigins.record(
        "maven", MAVEN_GROUP + ":" + PURGE_ARTIFACT, MAVEN_VERSION, null, PURGE_REPOSITORY);
    publishDocs(PURGE_SITE, DOCS_VERSION, DOCS_BUNDLE, DOCS_BRANCH);
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/xml")
            .body(mavenPom(PURGE_ARTIFACT).getBytes(StandardCharsets.UTF_8))
            .put(mavenPomPath(PURGE_ARTIFACT)),
        "the golden-masters pom deploy");
    Map<String, String> params = new TreeMap<>();
    params.put("application", PURGE_APPLICATION);
    params.put("repository", PURGE_REPOSITORY);
    return new Setup(params, List.of());
  }

  // --- the store explorer (qits-2316) ----------------------------------------------------------

  /**
   * The repositories every deployment seeds, in the order the seeder ensures them: what the
   * repository listing is recorded over, since other suites create repositories of their own.
   */
  public static final List<String> SEEDED_REPOSITORIES =
      List.of(
          ArtifactsRepositorySeeder.CI_SCREENSHOTS,
          ArtifactsRepositorySeeder.CI_VIDEOS,
          ArtifactsRepositorySeeder.CI_BASELINES,
          ArtifactsRepositorySeeder.IMAGES,
          ArtifactsRepositorySeeder.NPM,
          ArtifactsRepositorySeeder.MAVEN,
          DAEMONS,
          DOCS,
          ArtifactsRepositorySeeder.SBOMS,
          ArtifactsRepositorySeeder.GO);

  /**
   * One artifact of every kind on the contract coordinates, each published the way its own state
   * publishes it: an image pushed under a tag into {@code qits} ({@link #anImage}), one npm version
   * ({@link #anNpmPackage}), one maven coordinate ({@link #aMavenArtifact}), one daemon version and
   * one docs site version. No CI media: an upload needs a CI run, and the repository's rows are
   * other suites', so its listing is recorded empty.
   */
  private Setup aStoreHoldingEveryKind() {
    anImage();
    anNpmPackage();
    aMavenArtifact();
    DaemonBinary daemon =
        daemonRow(
            DAEMON_VERSION, "contract-daemon " + DAEMON_VERSION, Instant.parse("2100-01-01T00:00:00Z"));
    QuarkusTransaction.requiringNew().run(() -> daemonBinaries.persist(daemon));
    publishDocs(DOCS_SITE, DOCS_VERSION, DOCS_BUNDLE, DOCS_BRANCH);
    return new Setup(explorerParams(), List.of());
  }

  /** The seeded repositories, and nothing on any contract coordinate in them. */
  private Setup aStoreWithNothingPublished() {
    return new Setup(explorerParams(), List.of());
  }

  /**
   * {@link #IMAGE} pushed twice under {@link #IMAGE_TAG} with different content (qits-2324): first a
   * superseded build, then the one {@link #anImage} pushes. The tag moves to the second manifest,
   * and the first stays stored — reachable by its digest, named by no tag — which is the row the
   * image page's manifest listing exists to show. The setup's {@link #cleanUp} clears the image's
   * tags and manifests first, so both manifests are this state's own.
   */
  private Setup anImageWithAnUntaggedManifest() {
    pushImage(SUPERSEDED_IMAGE_CONTENT);
    pushImage(IMAGE_CONTENT);
    Map<String, String> params = new TreeMap<>();
    params.put("image", IMAGE);
    params.put("imagesRepository", ArtifactsRepositorySeeder.IMAGES);
    return new Setup(params, List.of());
  }

  /**
   * {@link #MAVEN_ARTIFACT} deployed whole at two versions (qits-2325), each a jar and then its pom
   * as a release deploys them, and a CycloneDX document ({@link #MAVEN_PAGE_SBOM_DOCUMENT})
   * published for the newer one only — so the maven package page has one version with an SBOM and
   * one without. The setup's {@link #cleanUp} clears the coordinate's maven rows and its SBOM first:
   * SBOMs are first-write-wins with no delete door, so the rows go by SQL, and both versions and
   * the document are this state's own.
   */
  private Setup aMavenPackageWithAnSbom() {
    for (String version : List.of(MAVEN_PAGE_OLDER_VERSION, MAVEN_PAGE_NEWER_VERSION)) {
      expect(
          201,
          given()
              .urlEncodingEnabled(false)
              .contentType("application/java-archive")
              .body(("contract jar " + version + "\n").getBytes(StandardCharsets.UTF_8))
              .put(mavenFilePath(MAVEN_ARTIFACT, version, ".jar")),
          "the maven jar deploy of " + version);
      expect(
          201,
          given()
              .urlEncodingEnabled(false)
              .contentType("application/xml")
              .body(mavenPom(MAVEN_ARTIFACT, version).getBytes(StandardCharsets.UTF_8))
              .put(mavenFilePath(MAVEN_ARTIFACT, version, ".pom")),
          "the maven pom deploy of " + version);
    }
    String coordinate = MAVEN_GROUP + ":" + MAVEN_ARTIFACT;
    publishSbom(coordinate, MAVEN_PAGE_NEWER_VERSION, MAVEN_PAGE_SBOM_DOCUMENT);
    Map<String, String> params = new TreeMap<>();
    params.put("mavenPackage", coordinate);
    params.put("mavenRepository", ArtifactsRepositorySeeder.MAVEN);
    params.put("packageName", coordinate);
    params.put("packageType", SBOM_TYPE);
    params.put("version", MAVEN_PAGE_NEWER_VERSION);
    return new Setup(params, List.of());
  }

  /**
   * {@link #NPM_SCOPED_PACKAGE} published at two versions (qits-2326), as {@code npm publish} sends
   * each — {@code latest} moving to the newer — then {@link #NPM_TAG} put on the newer too, and a
   * CycloneDX document ({@link #NPM_PAGE_SBOM_DOCUMENT}) published for the newer one only. So the
   * npm package page has one version carrying both dist-tags and an SBOM, and one carrying neither.
   * The writes spell the scoped name as the npm CLI does ({@code @contract%2fcontract-scoped}); the
   * sbom publish spells it literally, as the wire's allowReserved {@code packageName} says. The
   * setup's {@link #cleanUp} clears the package's npm rows and its SBOM first, so both versions,
   * the tags and the document are this state's own.
   */
  private Setup aScopedNpmPackageWithAnSbom() {
    String escaped = NPM_SCOPED_PACKAGE.replace("/", "%2f");
    for (String version : List.of(NPM_PAGE_OLDER_VERSION, NPM_PAGE_NEWER_VERSION)) {
      expect(
          201,
          given()
              .urlEncodingEnabled(false)
              .contentType("application/json")
              .body(
                  npmPublishDocument(NPM_SCOPED_PACKAGE, version).getBytes(StandardCharsets.UTF_8))
              .put("/artifacts/npm/" + ArtifactsRepositorySeeder.NPM + "/" + escaped),
          "the npm publish of " + NPM_SCOPED_PACKAGE + "@" + version);
    }
    expect(
        200,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body("\"" + NPM_PAGE_NEWER_VERSION + "\"")
            .put(
                "/artifacts/npm/" + ArtifactsRepositorySeeder.NPM + "/-/package/" + escaped
                    + "/dist-tags/" + NPM_TAG),
        "the dist-tag " + NPM_TAG + " onto " + NPM_PAGE_NEWER_VERSION);
    publishSbom(
        NPM_SBOM_TYPE, NPM_SCOPED_PACKAGE, NPM_PAGE_NEWER_VERSION, NPM_PAGE_SBOM_DOCUMENT);
    Map<String, String> params = new TreeMap<>();
    params.put("npmPackage", NPM_SCOPED_PACKAGE);
    params.put("npmRepository", ArtifactsRepositorySeeder.NPM);
    params.put("packageName", NPM_SCOPED_PACKAGE);
    params.put("packageType", NPM_SBOM_TYPE);
    params.put("version", NPM_PAGE_NEWER_VERSION);
    return new Setup(params, List.of());
  }

  /**
   * {@link #GO_SBOM_DOCUMENT} published for the go module {@link #GO_SBOM_NAME} at {@link
   * #GO_SBOM_VERSION} (qits-3302): the address qits-maintenance-service reads a go SBOM at, its
   * declared name and calver, with the module path and go version only inside the document. The
   * setup's {@link #cleanUp} clears the go SBOM row first, so the document is this state's own.
   */
  private Setup aGoModuleWithAnSbom() {
    publishSbom(GO_SBOM_TYPE, GO_SBOM_NAME, GO_SBOM_VERSION, GO_SBOM_DOCUMENT);
    Map<String, String> params = new TreeMap<>();
    params.put("packageName", GO_SBOM_NAME);
    params.put("packageType", GO_SBOM_TYPE);
    params.put("version", GO_SBOM_VERSION);
    return new Setup(params, List.of());
  }

  /**
   * {@link #DOCS_SITE} published by two releases, changelog-shaped (qits-2328): {@link
   * #DOCS_VERSION} carrying the repository, the commit and the release request that published it,
   * then read once through the docs wire — so its access stamp is set — and {@link
   * #DOCS_FEATURE_VERSION} carrying the branch besides, and never read. The docs site page lists
   * both, newest first: a read and an unread version, a version with a branch and one without.
   */
  /**
   * Two releases of one docker package recorded as the durable SoftwareRelease listener records
   * them (qits-2990): the older from a release that named only its repository, the newer from a
   * release request. Recorded in that order, so the newer is listed first. The newer is vouched
   * for by a second repository besides (qits-3598), the older by none.
   */
  private Setup aReleaseOrigin() {
    releaseOrigins.record(ORIGIN_TYPE, ORIGIN_PACKAGE, ORIGIN_OLDER_VERSION, null, ORIGIN_REPOSITORY);
    try {
      Thread.sleep(5);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    releaseOrigins.record(
        ORIGIN_TYPE, ORIGIN_PACKAGE, ORIGIN_VERSION, ORIGIN_REQUEST, ORIGIN_REPOSITORY);
    releaseOrigins.recordVouch(ORIGIN_TYPE, ORIGIN_PACKAGE, ORIGIN_VERSION, ORIGIN_VOUCHER, null);
    Map<String, String> params = new TreeMap<>();
    params.put("packageType", ORIGIN_TYPE);
    params.put("packageName", ORIGIN_PACKAGE);
    params.put("version", ORIGIN_VERSION);
    return new Setup(params, List.of());
  }

  private Setup aDocsSitePublishedByTwoReleases() {
    publishDocs(
        DOCS_SITE,
        DOCS_VERSION,
        RELEASE_DOCS_BUNDLE,
        Map.of(
            "git.repository.name",
            CHANGELOG_REPOSITORY,
            "git.commit.hash",
            "a".repeat(40),
            RELEASE_REQUEST_KEY,
            "qits-contract-rr-1"));
    expect(
        200,
        given()
            .urlEncodingEnabled(false)
            .get("/artifacts/docs/" + DOCS + "/" + DOCS_SITE + "/-/" + DOCS_VERSION + "/CHANGELOG.md"),
        "the read of " + DOCS_SITE + "@" + DOCS_VERSION);
    publishDocs(
        DOCS_SITE,
        DOCS_FEATURE_VERSION,
        NEXT_RELEASE_DOCS_BUNDLE,
        Map.of(
            "git.repository.name",
            CHANGELOG_REPOSITORY,
            "git.commit.hash",
            "b".repeat(40),
            RELEASE_REQUEST_KEY,
            "qits-contract-rr-2",
            BRANCH_KEY,
            DOCS_BRANCH));
    Map<String, String> params = new TreeMap<>();
    params.put("docsRepository", DOCS);
    params.put("docsSite", DOCS_SITE);
    return new Setup(params, List.of());
  }

  /** The metadata key a release's publish names its release request under. */
  static final String RELEASE_REQUEST_KEY = "release.request.qualified-id";

  /** {@link #aDocsSitePublishedByTwoReleases}' first release: one {@code CHANGELOG.md}. */
  static final byte[] RELEASE_DOCS_BUNDLE =
      tarGz(Map.of("CHANGELOG.md", "# Changelog\n\n## 2100.1.0\n\n- A contract entry.\n"));

  /** Its second release: the same changelog with one more entry. */
  static final byte[] NEXT_RELEASE_DOCS_BUNDLE =
      tarGz(
          Map.of(
              "CHANGELOG.md",
              "# Changelog\n\n## 2100.2.0\n\n- A second contract entry.\n\n"
                  + "## 2100.1.0\n\n- A contract entry.\n"));

  /**
   * The explorer states' params: each listing's repository under a name of its own, since one
   * state addresses six, and the contract name each listing is filtered to. {@code packageType}
   * and {@code packageName} address the maven coordinate's SBOM listing (qits-2325).
   */
  private static Map<String, String> explorerParams() {
    Map<String, String> params = new TreeMap<>();
    params.put("daemon", DAEMON);
    params.put("daemonsRepository", DAEMONS);
    params.put("docsRepository", DOCS);
    params.put("docsSite", DOCS_SITE);
    params.put("image", IMAGE);
    params.put("imagesRepository", ArtifactsRepositorySeeder.IMAGES);
    params.put("mavenPackage", MAVEN_GROUP + ":" + MAVEN_ARTIFACT);
    params.put("mavenRepository", ArtifactsRepositorySeeder.MAVEN);
    params.put("npmPackage", NPM_PACKAGE);
    params.put("npmRepository", ArtifactsRepositorySeeder.NPM);
    params.put("packageName", MAVEN_GROUP + ":" + MAVEN_ARTIFACT);
    params.put("packageType", SBOM_TYPE);
    params.put("screenshotsRepository", ArtifactsRepositorySeeder.CI_SCREENSHOTS);
    return params;
  }

  // --- the registry protocols: maven, npm, OCI --------------------------------------------------

  /**
   * One maven version deployed: its pom, the file every presence probe asks for. The repository
   * derives {@code maven-metadata.xml} from the deployed rows, so the version listing has this one
   * version in it.
   */
  private Setup aMavenArtifact() {
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/xml")
            .body(mavenPom(MAVEN_ARTIFACT).getBytes(StandardCharsets.UTF_8))
            .put(mavenPomPath(MAVEN_ARTIFACT)),
        "the maven pom deploy");
    return new Setup(mavenParams(MAVEN_ARTIFACT), List.of());
  }

  /** Nothing is deployed under the coordinate, at any version, and no content hash names it. */
  private Setup noMavenArtifact() {
    return new Setup(mavenParams(MAVEN_ABSENT_ARTIFACT), List.of());
  }

  /**
   * One maven version deployed whole, as a release deploys it: its jar, then its pom (the version's
   * "published" marker). The jar is what the bootstrap asks for.
   */
  private Setup aMavenJar() {
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/java-archive")
            .body(MAVEN_JAR_BYTES.getBytes(StandardCharsets.UTF_8))
            .put(mavenFilePath(MAVEN_ARTIFACT, ".jar")),
        "the maven jar deploy");
    return aMavenArtifact();
  }

  /** {@link #noMavenArtifact()}: no jar either, the one a publish PUTs before its pom. */
  private Setup noMavenJar() {
    return noMavenArtifact();
  }

  /** The pom a deploy of {@code artifactId} at {@link #MAVEN_VERSION} sends. */
  public static String mavenPom(String artifactId) {
    return mavenPom(artifactId, MAVEN_VERSION);
  }

  /** The pom a deploy of {@code artifactId} at {@code version} sends. */
  static String mavenPom(String artifactId, String version) {
    return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<project>\n"
        + "  <modelVersion>4.0.0</modelVersion>\n"
        + "  <groupId>" + MAVEN_GROUP + "</groupId>\n"
        + "  <artifactId>" + artifactId + "</artifactId>\n"
        + "  <version>" + version + "</version>\n"
        + "</project>\n";
  }

  private static String mavenPomPath(String artifactId) {
    return mavenFilePath(artifactId, ".pom");
  }

  private static String mavenFilePath(String artifactId, String extension) {
    return mavenFilePath(artifactId, MAVEN_VERSION, extension);
  }

  private static String mavenFilePath(String artifactId, String version, String extension) {
    return "/artifacts/maven/" + ArtifactsRepositorySeeder.MAVEN + "/"
        + MAVEN_GROUP.replace('.', '/') + "/" + artifactId + "/" + version + "/"
        + artifactId + "-" + version + extension;
  }

  private static Map<String, String> mavenParams(String artifactId) {
    Map<String, String> params = new TreeMap<>();
    params.put("artifact", artifactId);
    params.put("groupPath", MAVEN_GROUP.replace('.', '/'));
    params.put("name", MAVEN_GROUP + ":" + artifactId);
    params.put("type", "maven");
    params.put("version", MAVEN_VERSION);
    return params;
  }

  /**
   * One npm version published, as {@code npm publish} sends it, with {@code latest} on it. The
   * tarball is packed byte-stable, so its shasum and integrity in the packument are too.
   */
  private Setup anNpmPackage() {
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/json")
            .body(npmPublishDocument(NPM_PACKAGE).getBytes(StandardCharsets.UTF_8))
            .put("/artifacts/npm/" + ArtifactsRepositorySeeder.NPM + "/" + NPM_PACKAGE),
        "the npm publish");
    return new Setup(npmParams(NPM_PACKAGE), List.of());
  }

  /** No version of the package was ever published. */
  private Setup noNpmPackage() {
    return new Setup(npmParams(NPM_ABSENT_PACKAGE), List.of());
  }

  /** The tarball of {@code name} at {@link #NPM_VERSION}: {@code package/package.json}, packed byte-stable. */
  static byte[] npmTarball(String name) {
    return npmTarball(name, NPM_VERSION);
  }

  /** The tarball of {@code name} at {@code version}, packed byte-stable. */
  static byte[] npmTarball(String name, String version) {
    return tarGz(Map.of("package/package.json", npmManifest(name, version) + "\n"));
  }

  private static String npmManifest(String name, String version) {
    return "{\"name\":\"" + name + "\",\"version\":\"" + version
        + "\",\"description\":\"a contract package\",\"license\":\"MIT\"}";
  }

  /** The document {@code npm publish} PUTs for {@code name}: manifest, dist-tag and attachment. */
  public static String npmPublishDocument(String name) {
    return npmPublishDocument(name, NPM_VERSION);
  }

  /**
   * The document {@code npm publish} PUTs for {@code name} at {@code at}, moving {@code latest} to
   * it; the attachment is keyed by the full (scoped) name, as npm keys it.
   */
  static String npmPublishDocument(String name, String at) {
    byte[] tarball = npmTarball(name, at);
    String manifest = npmManifest(name, at);
    String version =
        manifest.substring(0, manifest.length() - 1)
            + ",\"_id\":\"" + name + "@" + at + "\",\"dist\":{\"shasum\":\""
            + hex("SHA-1", tarball) + "\",\"integrity\":\"sha512-"
            + java.util.Base64.getEncoder().encodeToString(digest("SHA-512", tarball)) + "\"}}";
    return "{\"_id\":\"" + name + "\",\"name\":\"" + name + "\","
        + "\"dist-tags\":{\"latest\":\"" + at + "\"},"
        + "\"versions\":{\"" + at + "\":" + version + "},"
        + "\"access\":\"public\","
        + "\"_attachments\":{\"" + name + "-" + at + ".tgz\":{"
        + "\"content_type\":\"application/octet-stream\",\"data\":\""
        + java.util.Base64.getEncoder().encodeToString(tarball) + "\",\"length\":"
        + tarball.length + "}}}";
  }

  /**
   * The npm states' params. {@code name} repeats {@code package}: qits-ci's and qits-maintenance's
   * presence and latest-version rows read a package by {@code name}, as they read every ecosystem.
   */
  private static Map<String, String> npmParams(String name) {
    Map<String, String> params = new TreeMap<>();
    params.put("name", name);
    params.put("package", name);
    params.put("tag", NPM_TAG);
    params.put("tarball", name + "-" + NPM_VERSION + ".tgz");
    params.put("version", NPM_VERSION);
    return params;
  }

  /**
   * One single-architecture image pushed under {@link #IMAGE_TAG}, as a client pushes it: the
   * config and layer blobs, then the manifest naming both. The layer is packed byte-stable, so the
   * manifest's digest — what {@code Docker-Content-Digest} answers — is the same on every machine.
   */
  private Setup anImage() {
    pushImage(IMAGE_CONTENT);
    return new Setup(imageParams(IMAGE), List.of());
  }

  /** What {@link #anImage}'s one layer holds: its {@code contract.txt}. */
  private static final String IMAGE_CONTENT = "a contract image\n";

  /** The build {@link #anImageWithAnUntaggedManifest} pushes first, and pushes over. */
  private static final String SUPERSEDED_IMAGE_CONTENT = "a superseded contract image\n";

  /**
   * Pushes {@link #IMAGE} under {@link #IMAGE_TAG} with one layer whose {@code contract.txt} holds
   * {@code content}, as a client pushes it: the config and layer blobs, then the manifest naming
   * both. A push of other content moves the tag and leaves the earlier manifest stored.
   */
  private void pushImage(String content) {
    String name = ArtifactsRepositorySeeder.IMAGES + "/" + IMAGE;
    byte[] layerTar = tar(Map.of("contract.txt", content));
    byte[] layer = storedGzip(layerTar);
    byte[] config =
        ("{\"architecture\":\"amd64\",\"os\":\"linux\",\"config\":{},"
                + "\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[\"sha256:" + sha256(layerTar)
                + "\"]}}")
            .getBytes(StandardCharsets.UTF_8);
    for (byte[] blob : List.of(config, layer)) {
      expect(
          201,
          given()
              .urlEncodingEnabled(false)
              .contentType("application/octet-stream")
              .body(blob)
              .post("/v2/" + name + "/blobs/uploads/?digest=sha256:" + sha256(blob)),
          "the blob upload");
    }
    String manifest =
        "{\"schemaVersion\":2,\"mediaType\":\"" + OCI_MANIFEST + "\","
            + "\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\","
            + "\"digest\":\"sha256:" + sha256(config) + "\",\"size\":" + config.length + "},"
            + "\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar+gzip\","
            + "\"digest\":\"sha256:" + sha256(layer) + "\",\"size\":" + layer.length + "}]}";
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType(OCI_MANIFEST)
            .body(manifest.getBytes(StandardCharsets.UTF_8))
            .put("/v2/" + name + "/manifests/" + IMAGE_TAG),
        "the manifest push");
  }

  /** The contract Go module: under the platform prefix, qits.<QITS_DOMAIN> (localhost in %test). */
  static final String GO_MODULE = "qits.localhost/contract-module";

  static final String GO_ABSENT_MODULE = "qits.localhost/contract-absent-module";

  /** A calver release as Go spells it: 2100.101.10101 is v0.21000101.10101. */
  static final String GO_VERSION = "v0.21000101.10101";

  /** A module whose go.mod is published and whose zip is not: what the zip upload lands on. */
  static final String GO_ZIPLESS_MODULE = "qits.localhost/contract-zipless-module";

  /** Every contract module path, which {@link #cleanUp} removes. */
  private static final List<String> GO_MODULES =
      List.of(GO_MODULE, GO_ABSENT_MODULE, GO_ZIPLESS_MODULE);

  /** The go.mod of a contract module, as the qits CLI uploads it and packs it in the zip. */
  static String goMod(String module) {
    return "module " + module + "\n\ngo 1.24\n";
  }

  /** The zip of a contract module at {@link #GO_VERSION}: its go.mod and one source file. */
  static byte[] goModuleZip(String module) {
    String prefix = module + "@" + GO_VERSION + "/";
    Map<String, byte[]> entries = new java.util.LinkedHashMap<>();
    entries.put(prefix + "go.mod", goMod(module).getBytes(StandardCharsets.UTF_8));
    entries.put(prefix + "contract.go", "package contract\n".getBytes(StandardCharsets.UTF_8));
    return goZip(entries);
  }

  /** One Go module version published as the qits CLI publishes it: its .mod, then its .zip. */
  private Setup aGoModule() {
    publishGoMod(GO_MODULE);
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("application/zip")
            .body(goModuleZip(GO_MODULE))
            .put(goBase(GO_MODULE) + ".zip"),
        "the module zip publish");
    return new Setup(goParams(GO_MODULE), List.of());
  }

  /** The first half of the CLI's publish: the .mod is stored, the .zip has not arrived. */
  private Setup aGoModWithoutItsZip() {
    publishGoMod(GO_ZIPLESS_MODULE);
    return new Setup(goParams(GO_ZIPLESS_MODULE), List.of());
  }

  private void publishGoMod(String module) {
    expect(
        201,
        given()
            .urlEncodingEnabled(false)
            .contentType("text/plain; charset=utf-8")
            .body(goMod(module).getBytes(StandardCharsets.UTF_8))
            .put(goBase(module) + ".mod"),
        "the go.mod publish");
  }

  private static String goBase(String module) {
    return "/artifacts/go/" + ArtifactsRepositorySeeder.GO + "/" + module + "/@v/" + GO_VERSION;
  }

  /** The Go repository exists; nothing was published under the module path. */
  private Setup noGoModule() {
    return new Setup(goParams(GO_ABSENT_MODULE), List.of());
  }

  private static Map<String, String> goParams(String module) {
    Map<String, String> params = new TreeMap<>();
    params.put("module", module);
    params.put("version", GO_VERSION);
    return params;
  }

  /** A zip of exactly these entries, byte-stable: fixed order and time, as Go's own zips. */
  private static byte[] goZip(Map<String, byte[]> entries) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
      for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
        java.util.zip.ZipEntry zipEntry = new java.util.zip.ZipEntry(entry.getKey());
        // Local fields, not an instant: the bytes must not depend on the JVM time zone.
        zipEntry.setTimeLocal(java.time.LocalDateTime.of(2100, 1, 1, 0, 0));
        zip.putNextEntry(zipEntry);
        zip.write(entry.getValue());
        zip.closeEntry();
      }
    } catch (java.io.IOException e) {
      throw new java.io.UncheckedIOException(e);
    }
    return out.toByteArray();
  }

  /** The images repository exists; no image of the name was ever pushed. */
  private Setup noImage() {
    return new Setup(imageParams(ABSENT_IMAGE), List.of());
  }

  /** The media type the pushed manifest carries. */
  static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";

  private static Map<String, String> imageParams(String image) {
    Map<String, String> params = new TreeMap<>();
    params.put("name", ArtifactsRepositorySeeder.IMAGES + "/" + image);
    params.put("tag", IMAGE_TAG);
    return params;
  }

  // --- helpers ---------------------------------------------------------------------------------

  private static void expect(int status, Response response, String what) {
    if (response.statusCode() != status) {
      throw new IllegalStateException(
          what + " answered " + response.statusCode() + ", expected " + status + ": "
              + response.asString());
    }
  }

  /**
   * A {@code .tar.gz} of the files, byte-stable: fixed entry order, mtime, owner and mode, and a
   * gzip written by {@link #storedGzip} — so the recorded request body is the same on every run and
   * on every machine.
   */
  static byte[] tarGz(Map<String, String> files) {
    return storedGzip(tar(files));
  }

  /** {@link #tarGz} of files given as bytes, for a bundle holding a binary file. */
  static byte[] tarGzBytes(Map<String, byte[]> files) {
    return storedGzip(tarBytes(files));
  }

  private static byte[] utf8(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  /** The tar {@link #tarGz} gzips: fixed entry order, mtime, owner and mode. */
  static byte[] tar(Map<String, String> files) {
    Map<String, byte[]> bytes = new TreeMap<>();
    files.forEach((path, text) -> bytes.put(path, utf8(text)));
    return tarBytes(bytes);
  }

  /** {@link #tar} of files given as bytes. */
  static byte[] tarBytes(Map<String, byte[]> files) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    try (TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
      // A path over ustar's 100 bytes gets a PAX header, as the landing app's own tar writes it
      // (qits-2059's freezes need it); a shorter one is written exactly as before.
      tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
      for (Map.Entry<String, byte[]> file : new TreeMap<>(files).entrySet()) {
        byte[] content = file.getValue();
        TarArchiveEntry entry = new TarArchiveEntry(file.getKey(), true);
        entry.setSize(content.length);
        entry.setModTime(new Date(0));
        entry.setMode(0644);
        entry.setUserId(0);
        entry.setGroupId(0);
        entry.setUserName("");
        entry.setGroupName("");
        tar.putArchiveEntry(entry);
        tar.write(content);
        tar.closeArchiveEntry();
      }
    } catch (IOException e) {
      throw new IllegalStateException("could not build the bundle", e);
    }
    return out.toByteArray();
  }

  /**
   * A gzip of the bytes with stored (uncompressed) deflate blocks. {@code GZIPOutputStream} is not
   * byte-stable: its deflate stream depends on the JVM's zlib build, and the CI image's differs
   * from a workstation's. Stored blocks have one encoding only.
   */
  static byte[] storedGzip(byte[] data) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    // magic, deflate, no flags, no mtime, no extra flags, OS unknown
    out.writeBytes(new byte[] {0x1f, (byte) 0x8b, 8, 0, 0, 0, 0, 0, 0, (byte) 0xff});
    int offset = 0;
    do {
      int length = Math.min(0xffff, data.length - offset);
      boolean last = offset + length == data.length;
      out.write(last ? 1 : 0);
      out.write(length & 0xff);
      out.write(length >>> 8);
      out.write(~length & 0xff);
      out.write((~length >>> 8) & 0xff);
      out.write(data, offset, length);
      offset += length;
    } while (offset < data.length);
    CRC32 crc = new CRC32();
    crc.update(data);
    writeIntLe(out, (int) crc.getValue());
    writeIntLe(out, data.length);
    return out.toByteArray();
  }

  private static void writeIntLe(ByteArrayOutputStream out, int value) {
    for (int shift = 0; shift < 32; shift += 8) {
      out.write((value >>> shift) & 0xff);
    }
  }

  private static String sha256(byte[] bytes) {
    return hex("SHA-256", bytes);
  }

  private static String hex(String algorithm, byte[] bytes) {
    return HexFormat.of().formatHex(digest(algorithm, bytes));
  }

  private static byte[] digest(String algorithm, byte[] bytes) {
    try {
      return MessageDigest.getInstance(algorithm).digest(bytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}

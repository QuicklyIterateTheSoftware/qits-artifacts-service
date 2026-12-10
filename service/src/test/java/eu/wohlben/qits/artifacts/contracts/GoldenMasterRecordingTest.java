package eu.wohlben.qits.artifacts.contracts;

import static io.restassured.RestAssured.given;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.IntNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import eu.wohlben.qits.SuiteBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * <b>Records qits-artifacts' provider golden masters</b> (qits-1149, a copy of
 * qits-events-service's) — {@code golden-masters/} at the repository root, the source of the
 * published golden-master artifact consumers write their pacts against.
 *
 * <p>For each (state, operation) pair in {@link #INTERACTIONS} it runs the state ({@link
 * ProviderStates}), calls the endpoint through REST-assured as the {@code %test} dev user, keeps
 * only the list entries the state created, freezes ids, instants and unique tokens ({@link
 * Freezer}) and renders {@code golden-masters/<state-slug>/<operationId>.json}; then it renders
 * {@code golden-masters/index.json} describing all of them.
 *
 * <p>What an index operation holds, beyond the route:
 *
 * <ul>
 *   <li>{@code query} — the query, apart from the {@code path}, when the call sends one.
 *   <li>{@code contentType} and {@code body} — the request body of a write that takes one: a JSON
 *       value for a JSON media type, a string for any other text. A binary body (a docs bundle) is
 *       {@code bodyBase64} instead. A write that takes no body records none.
 *   <li>{@code headers} — the request headers a call sends beyond its body's content type, by name;
 *       a value may name a state param as {@code {param}} (qits-3013: the blob upload's {@code
 *       X-Artifacts-Meta-*} metadata). A call that sends none records none.
 *   <li>{@code file} — when the answer is a JSON document ({@code <operationId>.json}), or a text
 *       document recorded verbatim ({@code <operationId>.<extension>}, {@link Op#textAnswer}: a
 *       docs bundle's screenshot freeze, qits-2041). A HEAD, a 404 (plain text) and any other docs
 *       file (raw bytes) record no file: the status, and {@code responseHeaders}, are the answer.
 *   <li>{@code responseHeaders} — the response headers consumers read ({@code
 *       Docker-Content-Digest}, {@code ETag}, {@code Content-Type}, {@code Content-Length}): the key
 *       every provider's index and the consumers' golden-master reader use (qits-2041).
 *   <li>{@code frozen.volatile} — the paths whose value depends on the whole shared store rather
 *       than on the state (the store figures, the GC counts). The recording holds {@code 0},
 *       {@code ""} or {@code []} there; a consumer matches them by type, as it does every unfrozen
 *       leaf.
 *   <li>{@code frozen.alsoFilteredTo} — present only when the answer has more than one list the
 *       recorder reduced to the state's own entries: the ones beside {@code listFilteredTo}.
 * </ul>
 *
 * <p>Every recorded operationId must be declared in the served OpenAPI document under the same
 * method, and the recording sends a body exactly when that operation declares a {@code
 * requestBody}.
 *
 * <p>It <b>compares by default</b> and fails with a unified diff per differing file — including a
 * committed {@code .json} (or recorded {@code .html}) file no interaction produces any more. {@code -Dgolden.update=true} (or {@code
 * QITS_GOLDEN_UPDATE=true}) rewrites instead, and deletes such stale files; see {@link
 * GoldenFiles}.
 */
@QuarkusTest
class GoldenMasterRecordingTest {

  static final int FORMAT_VERSION = 1;

  /** Declared first: {@link #INTERACTIONS} parses the request bodies with it. */
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String PROVIDER = "qits-artifacts";

  /**
   * The extensions a recorded answer is written under — what the stale-file sweep looks for: JSON
   * documents, and the text documents {@link Op#textAnswer} records: a screenshot freeze ({@code
   * html}, qits-2041), a markdown story and an OpenAPI document ({@code md}, {@code yml},
   * qits-2337), and a plain-text answer such as a Go version list ({@code txt}, qits-3164).
   */
  static final Set<String> RECORDED_EXTENSIONS = Set.of("json", "html", "md", "yml", "txt");

  /**
   * One recorded interaction. Build it with {@link #op}.
   *
   * @param listFilteredTo the array (a {@code $.a.b} path) reduced to the entries the state created,
   *     or null — the index's {@code frozen.listFilteredTo}
   * @param filteredOn the one param whose value marks an entry the state created, or null for any
   *     of them — needed where another param's value (a version) is common in the shared store
   * @param keptField with {@code keptValues}: the {@code listFilteredTo} array keeps exactly the
   *     entries whose top-level {@code keptField} equals one of {@code keptValues}, instead of those
   *     mentioning a param — for a list whose entries the state did not create (the seeded
   *     repositories), where a substring would also keep another suite's {@code unauthenticated-npm}
   * @param keptValues see {@code keptField}; empty keeps no entry at all
   * @param alsoFilteredTo further arrays reduced the same way as {@code listFilteredTo}, by the same
   *     ids — the index's {@code frozen.alsoFilteredTo}, present only when there are any (qits-2329:
   *     a repository plan's {@code dead} beside its {@code kept})
   * @param sortedBy for an array the provider answers in no guaranteed order: {@code
   *     <$.path-to-array>:<field.path in each entry>}, sorted by that field's value before freezing.
   *     Null when the order is the provider's own.
   * @param dropped top-level members removed from the answer: lists whose length and content
   *     depend on what the whole shared store holds, which no consumer reads
   * @param zeroNumbers every number in the answer depends on the whole store: record {@code 0}
   * @param blanked string paths ({@code $.a.b}) that depend on the whole store: record {@code ""}
   * @param emptied array paths ({@code $.a.b}) whose length and content depend on the whole store,
   *     and which no state can reduce to its own entries (blob ids): record {@code []}, listed in
   *     {@code frozen.volatile} like a zeroed number
   */
  record Interaction(
      String state,
      String operationId,
      String method,
      String path,
      Map<String, String> query,
      String contentType,
      JsonNode jsonBody,
      String textBody,
      byte[] binaryBody,
      Map<String, String> requestHeaders,
      int status,
      boolean recordsAnswer,
      String answerExtension,
      List<String> headers,
      String listFilteredTo,
      String filteredOn,
      String keptField,
      List<String> keptValues,
      List<String> alsoFilteredTo,
      String sortedBy,
      List<String> dropped,
      boolean zeroNumbers,
      List<String> blanked,
      List<String> emptied) {

    boolean sendsBody() {
      return jsonBody != null || textBody != null || binaryBody != null;
    }

    /** The recorded answer's file name in its state's directory. */
    String answerFile() {
      return operationId + "." + (answerExtension == null ? "json" : answerExtension);
    }
  }

  /** A mutable builder of one {@link Interaction}. */
  static final class Op {
    private final String state;
    private final String operationId;
    private final String method;
    private final String path;
    private final int status;
    private final Map<String, String> query = new LinkedHashMap<>();
    private String contentType;
    private JsonNode jsonBody;
    private String textBody;
    private byte[] binaryBody;
    private final Map<String, String> requestHeaders = new LinkedHashMap<>();
    private boolean recordsAnswer;
    private String answerExtension;
    private final List<String> headers = new ArrayList<>();
    private String listFilteredTo;
    private String filteredOn;
    private String keptField;
    private List<String> keptValues = List.of();
    private final List<String> alsoFilteredTo = new ArrayList<>();
    private String sortedBy;
    private final List<String> dropped = new ArrayList<>();
    private boolean zeroNumbers;
    private final List<String> blanked = new ArrayList<>();
    private final List<String> emptied = new ArrayList<>();

    private Op(String state, String operationId, String method, String path, int status) {
      this.state = state;
      this.operationId = operationId;
      this.method = method;
      this.path = path;
      this.status = status;
      // A JSON answer by default; a HEAD and a refusal (plain text) have none.
      this.recordsAnswer = !"HEAD".equals(method) && status < 300;
    }

    Op query(String name, String value) {
      query.put(name, value);
      return this;
    }

    Op json(String mediaType, String body) {
      contentType = mediaType;
      try {
        jsonBody = JSON.readTree(body);
      } catch (IOException e) {
        throw new IllegalArgumentException(body, e);
      }
      return this;
    }

    Op text(String mediaType, String body) {
      contentType = mediaType;
      textBody = body;
      return this;
    }

    Op binary(String mediaType, byte[] body) {
      contentType = mediaType;
      binaryBody = body;
      return this;
    }

    /**
     * A request header the call sends, recorded in the index's {@code headers}; {@code {param}} in
     * the value is the state's param, expanded on the wire and kept as the template in the index.
     */
    Op header(String name, String value) {
      requestHeaders.put(name, value);
      return this;
    }

    /** The answer is not a JSON document (raw file bytes): record the status and headers only. */
    Op raw() {
      recordsAnswer = false;
      answerExtension = null;
      return this;
    }

    /**
     * The answer is a text document, not JSON: record its bytes verbatim, unfrozen, as {@code
     * <operationId>.<extension>} (qits-2041: a routes bundle's {@code .html} freeze).
     */
    Op textAnswer(String extension) {
      if (!RECORDED_EXTENSIONS.contains(extension) || "json".equals(extension)) {
        throw new IllegalArgumentException(
            "A text answer is recorded as one of " + RECORDED_EXTENSIONS + " but json: " + extension);
      }
      recordsAnswer = true;
      answerExtension = extension;
      return this;
    }

    Op headers(String... names) {
      headers.addAll(List.of(names));
      return this;
    }

    Op filtered(String array) {
      listFilteredTo = array;
      return this;
    }

    /** {@link #filtered(String)}, keeping the entries that mention the {@code param}'s value. */
    Op filtered(String array, String param) {
      listFilteredTo = array;
      filteredOn = param;
      return this;
    }

    /**
     * A further {@code array} reduced exactly as the {@link #filtered(String, String)} one is, by
     * the same ids (qits-2329).
     */
    Op alsoFiltered(String array) {
      alsoFilteredTo.add(array);
      return this;
    }

    /**
     * The {@code array} keeps exactly the entries whose top-level {@code field} equals one of the
     * {@code values} — none, when there are none (qits-2316).
     */
    Op kept(String array, String field, List<String> values) {
      listFilteredTo = array;
      keptField = field;
      keptValues = List.copyOf(values);
      return this;
    }

    /** The {@code array} is answered in no guaranteed order: sort it by the entries' {@code field}. */
    Op sorted(String array, String field) {
      sortedBy = array + ":" + field;
      return this;
    }

    Op drop(String... members) {
      dropped.addAll(List.of(members));
      return this;
    }

    Op zeroNumbers() {
      zeroNumbers = true;
      return this;
    }

    Op blank(String... paths) {
      blanked.addAll(List.of(paths));
      return this;
    }

    /** Record these arrays as {@code []}: their entries are the whole store's (qits-2329). */
    Op emptied(String... paths) {
      emptied.addAll(List.of(paths));
      return this;
    }

    Interaction build() {
      return new Interaction(
          state,
          operationId,
          method,
          path,
          Map.copyOf(query),
          contentType,
          jsonBody,
          textBody,
          binaryBody,
          Map.copyOf(requestHeaders),
          status,
          recordsAnswer,
          answerExtension,
          List.copyOf(headers),
          listFilteredTo,
          filteredOn,
          keptField,
          keptValues,
          List.copyOf(alsoFilteredTo),
          sortedBy,
          List.copyOf(dropped),
          zeroNumbers,
          List.copyOf(blanked),
          List.copyOf(emptied));
    }
  }

  static Op op(String state, String operationId, String method, String path, int status) {
    return new Op(state, operationId, method, path, status);
  }

  private static final String DAEMON_VERSIONS =
      "/artifacts/api/repositories/{repository}/daemons/{daemon}/versions";
  private static final String DAEMON = "/artifacts/daemons/{daemon}/{version}";
  private static final String SBOM = "/artifacts/sboms/{packageType}/{packageName}/-/{version}";
  private static final String DOCS_SITES = "/artifacts/docs/docs";
  private static final String DOCS_SITE = "/artifacts/docs/docs/{site}";
  private static final String DOCS_VERSION = "/artifacts/docs/docs/{site}/-/{version}";
  private static final String DOCS_FILE = "/artifacts/docs/docs/{site}/-/{version}/{path}";
  private static final String CHANGELOG_SITE = "/artifacts/docs/docs/@changelog/{repository}";
  private static final String CHANGELOG_VERSION =
      "/artifacts/docs/docs/@changelog/{repository}/-/{version}";
  private static final String CHANGELOG_FILE =
      "/artifacts/docs/docs/@changelog/{repository}/-/{version}/CHANGELOG.md";
  private static final String CONTENT_HASH = "/artifacts/content-hashes/{type}/{name}/-/{version}";
  private static final String NEWEST_CONTENT_HASH =
      "/artifacts/content-hashes/{type}/{name}/-/newest";
  private static final String DAEMONS = "/artifacts/api/repositories/{repository}/daemons";
  private static final String MAVEN_POM =
      "/artifacts/maven/maven/{groupPath}/{artifact}/{version}/{artifact}-{version}.pom";
  private static final String MAVEN_JAR =
      "/artifacts/maven/maven/{groupPath}/{artifact}/{version}/{artifact}-{version}.jar";
  private static final String MAVEN_METADATA =
      "/artifacts/maven/maven/{groupPath}/{artifact}/maven-metadata.xml";
  private static final String NPM_PACKUMENT = "/artifacts/npm/npm/{package}";
  private static final String NPM_TARBALL = "/artifacts/npm/npm/{package}/-/{tarball}";
  private static final String NPM_DIST_TAG = "/artifacts/npm/npm/-/package/{package}/dist-tags/{tag}";
  private static final String IMAGE_MANIFEST = "/v2/{name}/manifests/{tag}";
  private static final String IMAGE_TAGS = "/v2/{name}/tags/list";
  private static final String GO_VERSION_LIST = "/artifacts/go/go/{module}/@v/list";
  private static final String GO_MOD = "/artifacts/go/go/{module}/@v/{version}.mod";
  private static final String GO_ZIP = "/artifacts/go/go/{module}/@v/{version}.zip";
  private static final String BLOBS = "/artifacts/api/repositories/{repository}/blobs";
  private static final String BLOB = BLOBS + "/{id}";

  /** The headers a stored binary answers with, which the CLI and the bootstrap read. */
  private static final String[] DIGEST_HEADERS = {
    "Content-Length", "Docker-Content-Digest", "ETag"
  };

  /** The GC answers' members that list the whole store, which no consumer reads. */
  private static final String[] STORE_WIDE_LISTS = {
    "configuration", "repositories", "types", "untouchable"
  };

  /**
   * Every recorded interaction. The consumers each one serves are in {@code
   * /tmp/claude-1000/pact-inventory/round2/qits-artifacts-service-states.md} (qits-1149).
   */
  static final List<Interaction> INTERACTIONS =
      Stream.of(
              List.of(
              // --- daemons: qits-maintenance (ArtifactPresence), qits-bootstrap, the qits CLI
              op(ProviderStates.A_DAEMON_WITH_TWO_VERSIONS, "listDaemonVersions", "GET", DAEMON_VERSIONS, 200)
                  .build(),
              op(ProviderStates.A_DAEMON_WITH_TWO_VERSIONS, "headDaemon", "HEAD", DAEMON, 200)
                  .headers(DIGEST_HEADERS)
                  .build(),
              // the qits CLI's update: the repository listing, the download, and a re-publish's 409
              op(ProviderStates.A_DAEMON_WITH_TWO_VERSIONS, "listDaemons", "GET", DAEMONS, 200)
                  .filtered("$.daemons", "daemon")
                  .build(),
              op(ProviderStates.A_DAEMON_WITH_TWO_VERSIONS, "getDaemon", "GET", DAEMON, 200)
                  .raw()
                  .headers("Content-Length")
                  .build(),
              op(ProviderStates.A_DAEMON_WITH_TWO_VERSIONS, "putDaemon", "PUT", DAEMON, 409)
                  .text("application/octet-stream", ProviderStates.DAEMON_BYTES)
                  .build(),
              // the qits CLI's update (ArtifactsReleases): its own name's newest release, then the
              // HEAD that says the length and digest, then the download
              op(ProviderStates.THE_CLI_AS_A_DAEMON, "listDaemons", "GET", DAEMONS, 200)
                  .filtered("$.daemons", "daemon")
                  .build(),
              op(ProviderStates.THE_CLI_AS_A_DAEMON, "headDaemon", "HEAD", DAEMON, 200)
                  .headers(DIGEST_HEADERS)
                  .build(),
              op(ProviderStates.THE_CLI_AS_A_DAEMON, "getDaemon", "GET", DAEMON, 200)
                  .raw()
                  .headers("Content-Length")
                  .build(),
              op(ProviderStates.A_DAEMON_NOTHING_PUBLISHED, "listDaemonVersions", "GET", DAEMON_VERSIONS, 200)
                  .build(),
              op(ProviderStates.A_DAEMON_NOTHING_PUBLISHED, "headDaemon", "HEAD", DAEMON, 404).build(),
              op(ProviderStates.A_DAEMON_NOTHING_PUBLISHED, "putDaemon", "PUT", DAEMON, 201)
                  .text("application/octet-stream", ProviderStates.DAEMON_BYTES)
                  .build(),
              // --- sboms: the qits CLI, qits-maintenance (SbomClient)
              op(ProviderStates.NO_SBOM, "putSbom", "PUT", SBOM, 201)
                  .json(ProviderStates.CYCLONEDX_JSON, ProviderStates.SBOM_DOCUMENT)
                  .build(),
              op(ProviderStates.NO_SBOM, "getSbom", "GET", SBOM, 404).build(),
              op(ProviderStates.NO_SBOM, "headSbom", "HEAD", SBOM, 404).build(),
              op(ProviderStates.AN_SBOM, "putSbom", "PUT", SBOM, 200)
                  .json(ProviderStates.CYCLONEDX_JSON, ProviderStates.SBOM_DOCUMENT)
                  .build(),
              op(ProviderStates.AN_SBOM, "getSbom", "GET", SBOM, 200)
                  .headers("Content-Type", "Docker-Content-Digest", "ETag")
                  .build(),
              op(ProviderStates.AN_SBOM, "headSbom", "HEAD", SBOM, 200).headers(DIGEST_HEADERS).build(),
              // --- docs: qits-docs (DocsUpstream), the qits CLI
              op(ProviderStates.NO_DOCS, "putDocs", "PUT", DOCS_VERSION, 201)
                  .binary("application/gzip", ProviderStates.DOCS_BUNDLE)
                  .build(),
              op(ProviderStates.NO_DOCS, "listDocsVersions", "GET", DOCS_SITE, 404).build(),
              op(ProviderStates.NO_DOCS, "getDocsVersion", "GET", DOCS_VERSION, 404).build(),
              op(ProviderStates.NO_DOCS, "getDocsFile", "GET", DOCS_FILE, 404).build(),
              // the qits CLI's docs publish of a version that exists
              op(ProviderStates.A_DOCS_SITE, "putDocs", "PUT", DOCS_VERSION, 409)
                  .binary("application/gzip", ProviderStates.DOCS_BUNDLE)
                  .build(),
              op(ProviderStates.A_DOCS_SITE, "listDocsSites", "GET", DOCS_SITES, 200)
                  .filtered("$.sites")
                  .build(),
              op(ProviderStates.A_DOCS_SITE, "listDocsVersions", "GET", DOCS_SITE, 200).build(),
              op(ProviderStates.A_DOCS_SITE, "getDocsVersion", "GET", DOCS_VERSION, 200).build(),
              op(ProviderStates.A_DOCS_SITE, "getDocsFile", "GET", DOCS_FILE, 200)
                  .raw()
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              op(ProviderStates.A_DOCS_SITE_FROM_TWO_BRANCHES, "listDocsVersions", "GET", DOCS_SITE, 200)
                  .query("meta.git.branch.name", "main")
                  .build(),
              // the qits CLI's `publish docs submit --if-changed`: the newest version's content.hash
              op(ProviderStates.A_DOCS_SITE_WITH_A_CONTENT_HASH, "listDocsVersions", "GET", DOCS_SITE, 200)
                  .build(),
              // --- the routes bundle: qits-landing-app (qits-1951) — the catalog, the site's versions,
              // the newest version's file list, then its files: the manifest (JSON, so recorded), a
              // freeze page and the font it loads (raw bytes: status and headers only)
              op(ProviderStates.A_ROUTES_BUNDLE, "listDocsSites", "GET", DOCS_SITES, 200)
                  .filtered("$.sites", "site")
                  .build(),
              op(ProviderStates.A_ROUTES_BUNDLE, "listDocsVersions", "GET", DOCS_SITE, 200).build(),
              op(ProviderStates.A_ROUTES_BUNDLE, "getDocsVersion", "GET", DOCS_VERSION, 200).build(),
              op(ProviderStates.A_ROUTES_BUNDLE, "getDocsFile", "GET", DOCS_FILE, 200)
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              // the freeze page itself, recorded verbatim (qits-2041): the UI builder reads its links
              op(ProviderStates.A_ROUTES_BUNDLE_FREEZE, "getDocsFile", "GET", DOCS_FILE, 200)
                  .textAnswer("html")
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              op(ProviderStates.A_ROUTES_BUNDLE_FONT, "getDocsFile", "GET", DOCS_FILE, 200)
                  .raw()
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              // --- the routes bundle with kinds and viewports: qits-landing-app's UI builder
              // (qits-2059) — the same reads, over a manifest whose route freezes carry kind and
              // viewport
              op(ProviderStates.A_ROUTES_BUNDLE_WITH_VIEWPORTS, "listDocsSites", "GET", DOCS_SITES, 200)
                  .filtered("$.sites", "site")
                  .build(),
              op(ProviderStates.A_ROUTES_BUNDLE_WITH_VIEWPORTS, "listDocsVersions", "GET", DOCS_SITE, 200)
                  .build(),
              op(ProviderStates.A_ROUTES_BUNDLE_WITH_VIEWPORTS, "getDocsVersion", "GET", DOCS_VERSION, 200)
                  .build(),
              op(ProviderStates.A_ROUTES_BUNDLE_WITH_VIEWPORTS, "getDocsFile", "GET", DOCS_FILE, 200)
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              // --- the contracts bundle: qits-landing-app's entity map read (qits-1950) — the state
              // also publishes the routes bundle, so the catalog has two sites to answer with, and
              // listDocsSites is recorded unfiltered (no params.values() of this state's own site name
              // mention the routes site) to keep both. entities.json is JSON, so unlike the routes
              // bundle's font and freeze files, its body is recorded too.
              op(ProviderStates.A_CONTRACTS_BUNDLE, "listDocsSites", "GET", DOCS_SITES, 200).build(),
              op(ProviderStates.A_CONTRACTS_BUNDLE, "listDocsVersions", "GET", DOCS_SITE, 200).build(),
              op(ProviderStates.A_CONTRACTS_BUNDLE, "getDocsFile", "GET", DOCS_FILE, 200)
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              // --- two contracts bundles: qits-landing-app's contracts, entity and UI-builder links
              // (qits-2041). One set-up publishes qits-githost's and qits-projects' bundles beside the
              // routes bundle; each state reads one file. listDocsSites is unfiltered: three sites.
              op(ProviderStates.A_CONTRACTS_BUNDLE_WITH_AN_INDEX, "listDocsSites", "GET", DOCS_SITES, 200)
                  .build(),
              op(ProviderStates.A_CONTRACTS_BUNDLE_WITH_AN_INDEX, "listDocsVersions", "GET", DOCS_SITE, 200)
                  .build(),
              op(ProviderStates.A_CONTRACTS_BUNDLE_WITH_AN_INDEX, "getDocsFile", "GET", DOCS_FILE, 200)
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              op(
                      ProviderStates.A_CONTRACTS_BUNDLE_A_DEPENDENCY_POINTS_INTO,
                      "listDocsVersions",
                      "GET",
                      DOCS_SITE,
                      200)
                  .build(),
              op(ProviderStates.A_CONTRACTS_BUNDLE_A_DEPENDENCY_POINTS_INTO, "getDocsFile", "GET", DOCS_FILE, 200)
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              op(ProviderStates.A_CONTRACTS_BUNDLE_WITH_A_PROJECTION, "getDocsFile", "GET", DOCS_FILE, 200)
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              // --- the markdown and apidocs bundles: qits-landing-app's docs reader (qits-2337) — a
              // user-flows site's versions (two branches), the newest version's file list, then its
              // story with a mermaid block and an image (recorded verbatim) and that image (raw
              // bytes: status and headers only); an API-docs site's versions, file list and OpenAPI
              // document (recorded verbatim). Their instants are pinned by the states and kept.
              op(ProviderStates.A_MARKDOWN_DOCS_BUNDLE, "listDocsVersions", "GET", DOCS_SITE, 200)
                  .build(),
              op(ProviderStates.A_MARKDOWN_DOCS_BUNDLE, "getDocsVersion", "GET", DOCS_VERSION, 200)
                  .build(),
              op(ProviderStates.A_MARKDOWN_DOCS_BUNDLE, "getDocsFile", "GET", DOCS_FILE, 200)
                  .textAnswer("md")
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              op(ProviderStates.A_MARKDOWN_DOCS_BUNDLE_IMAGE, "getDocsFile", "GET", DOCS_FILE, 200)
                  .raw()
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              op(ProviderStates.AN_APIDOCS_BUNDLE, "listDocsVersions", "GET", DOCS_SITE, 200).build(),
              op(ProviderStates.AN_APIDOCS_BUNDLE, "getDocsVersion", "GET", DOCS_VERSION, 200).build(),
              op(ProviderStates.AN_APIDOCS_BUNDLE, "getDocsFile", "GET", DOCS_FILE, 200)
                  .textAnswer("yml")
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              // --- changelogs: qits-maintenance (ChangelogClient), the qits CLI (bump-message). The
              // version's file list (getDocsVersion) and the CHANGELOG.md body itself (recorded
              // verbatim) are qits-2337, the same way the markdown bundle's are above.
              op(ProviderStates.CHANGELOGS, "listDocsVersions", "GET", CHANGELOG_SITE, 200).build(),
              op(ProviderStates.CHANGELOGS, "getDocsVersion", "GET", CHANGELOG_VERSION, 200).build(),
              op(ProviderStates.CHANGELOGS, "getDocsFile", "GET", CHANGELOG_FILE, 200)
                  .textAnswer("md")
                  .headers("Content-Length", "Content-Type", "ETag")
                  .build(),
              op(ProviderStates.NO_CHANGELOG, "listDocsVersions", "GET", CHANGELOG_SITE, 404).build(),
              op(ProviderStates.NO_CHANGELOG, "getDocsFile", "GET", CHANGELOG_FILE, 404).build(),
              // --- content hashes: the qits CLI
              op(ProviderStates.A_CONTENT_HASH, "getContentHash", "GET", CONTENT_HASH, 200).build(),
              op(ProviderStates.A_CONTENT_HASH, "getNewestContentHash", "GET", NEWEST_CONTENT_HASH, 200)
                  .build(),
              // the npm publish's if-changed decision
              op(ProviderStates.AN_NPM_CONTENT_HASH, "getContentHash", "GET", CONTENT_HASH, 200).build(),
              op(ProviderStates.AN_NPM_CONTENT_HASH, "getNewestContentHash", "GET", NEWEST_CONTENT_HASH, 200)
                  .build(),
              // --- maven: qits-ci (HttpArtifactPresence), qits-maintenance (LatestResolver,
              // ArtifactPresence), the bootstrap's probes, the qits CLI's deploy and pom reads
              op(ProviderStates.A_MAVEN_ARTIFACT, "getMavenFile", "GET", MAVEN_POM, 200)
                  .raw()
                  .headers("Content-Length")
                  .build(),
              op(ProviderStates.A_MAVEN_ARTIFACT, "getMavenMetadata", "GET", MAVEN_METADATA, 200)
                  .raw()
                  .headers("Content-Type")
                  .build(),
              op(ProviderStates.NO_MAVEN_ARTIFACT, "getMavenFile", "GET", MAVEN_POM, 404).build(),
              op(ProviderStates.NO_MAVEN_ARTIFACT, "getMavenMetadata", "GET", MAVEN_METADATA, 404)
                  .build(),
              op(ProviderStates.NO_MAVEN_ARTIFACT, "getContentHash", "GET", CONTENT_HASH, 404).build(),
              op(ProviderStates.NO_MAVEN_ARTIFACT, "getNewestContentHash", "GET", NEWEST_CONTENT_HASH, 404)
                  .build(),
              op(ProviderStates.NO_MAVEN_ARTIFACT, "putMavenFile", "PUT", MAVEN_POM, 201)
                  .text("application/xml", ProviderStates.mavenPom(ProviderStates.MAVEN_ABSENT_ARTIFACT))
                  .raw()
                  .build(),
              // the jar: the bootstrap's presence probe, and the CLI's deploy, which PUTs it before the pom
              op(ProviderStates.A_MAVEN_JAR, "getMavenFile", "GET", MAVEN_JAR, 200)
                  .raw()
                  .headers("Content-Length")
                  .build(),
              op(ProviderStates.NO_MAVEN_JAR, "getMavenFile", "GET", MAVEN_JAR, 404).build(),
              op(ProviderStates.NO_MAVEN_JAR, "putMavenFile", "PUT", MAVEN_JAR, 201)
                  .text("application/java-archive", ProviderStates.MAVEN_JAR_BYTES)
                  .raw()
                  .build(),
              // --- npm: qits-ci (HttpArtifactPresence), qits-maintenance (LatestResolver,
              // ArtifactPresence), the bootstrap's tarball probe, the qits CLI's publish and plan
              // dist.tarball is an absolute URL on whatever origin answered: the test server's port.
              op(ProviderStates.AN_NPM_PACKAGE, "getNpmPackument", "GET", NPM_PACKUMENT, 200)
                  .blank("$.versions[*].dist.tarball")
                  .build(),
              op(ProviderStates.AN_NPM_PACKAGE, "headNpmTarball", "HEAD", NPM_TARBALL, 200)
                  .headers("Content-Length")
                  .build(),
              // The body is the JSON string npm and the qits CLI send, quotes included, recorded as its
              // text: a consumer replays the text verbatim, and an unquoted version (which the door also
              // takes, for a hand-written curl) is not what either client sends.
              op(ProviderStates.AN_NPM_PACKAGE, "putNpmDistTag", "PUT", NPM_DIST_TAG, 200)
                  .text("application/json", "\"" + ProviderStates.NPM_VERSION + "\"")
                  .build(),
              op(ProviderStates.NO_NPM_PACKAGE, "getNpmPackument", "GET", NPM_PACKUMENT, 404).build(),
              op(ProviderStates.NO_NPM_PACKAGE, "headNpmTarball", "HEAD", NPM_TARBALL, 404).build(),
              op(ProviderStates.NO_NPM_PACKAGE, "putNpmPackage", "PUT", NPM_PACKUMENT, 201)
                  .json(
                      "application/json",
                      ProviderStates.npmPublishDocument(ProviderStates.NPM_ABSENT_PACKAGE))
                  .build(),
              // --- OCI: qits-ci (HttpImagePins), qits-maintenance (LatestResolver, ArtifactPresence),
              // the bootstrap's image probes
              op(ProviderStates.AN_IMAGE, "headImageManifest", "HEAD", IMAGE_MANIFEST, 200)
                  .headers("Docker-Content-Digest")
                  .build(),
              op(ProviderStates.AN_IMAGE, "getImageManifest", "GET", IMAGE_MANIFEST, 200)
                  .raw()
                  .headers("Content-Type", "Docker-Content-Digest")
                  .build(),
              op(ProviderStates.AN_IMAGE, "listImageTags", "GET", IMAGE_TAGS, 200)
                  .query("n", "1000")
                  .build(),
              op(ProviderStates.NO_IMAGE, "headImageManifest", "HEAD", IMAGE_MANIFEST, 404).build(),
              op(ProviderStates.NO_IMAGE, "getImageManifest", "GET", IMAGE_MANIFEST, 404).build(),
              // An image name nothing was pushed under lists no tags rather than answering 404.
              op(ProviderStates.NO_IMAGE, "listImageTags", "GET", IMAGE_TAGS, 200)
                  .query("n", "1000")
                  .build(),
              // --- Go (qits-3108): qits-maintenance's LatestResolver (qits-3115) and the qits CLI.
              // The list is plain text, one version per line, recorded verbatim (qits-3164).
              op(ProviderStates.A_GO_MODULE, "listGoModuleVersions", "GET", GO_VERSION_LIST, 200)
                  .textAnswer("txt")
                  .headers("Content-Type")
                  .build(),
              op(ProviderStates.NO_GO_MODULE, "listGoModuleVersions", "GET", GO_VERSION_LIST, 404)
                  .build(),
              // The qits CLI's Go publish (qits-3109, GoPublisher): the .mod first, then the .zip,
              // whose go.mod must equal the .mod. The CLI sends no .info. It also sends
              // X-Artifacts-Content-Hash on the .zip; a consumer adds that header itself.
              op(ProviderStates.NO_GO_MODULE, "putGoModuleMod", "PUT", GO_MOD, 201)
                  .text(
                      "text/plain; charset=utf-8",
                      ProviderStates.goMod(ProviderStates.GO_ABSENT_MODULE))
                  .raw()
                  .build(),
              op(ProviderStates.A_GO_MOD_WITHOUT_ITS_ZIP, "putGoModuleZip", "PUT", GO_ZIP, 201)
                  .binary(
                      "application/zip",
                      ProviderStates.goModuleZip(ProviderStates.GO_ZIPLESS_MODULE))
                  .raw()
                  .build(),
              // --- the store and its GC: qits-orchestrator
              op(ProviderStates.A_STORE_WITH_CONTENT, "getStoreSummary", "GET", "/artifacts/api/store/summary", 200)
                  .zeroNumbers()
                  .build(),
              // the GET is the plan's own read of live pins, never the orchestrator's supplied set —
              // recorded with every source silent, which is the fail-safe answer a reviewer actually
              // needs to see rather than one this suite has to stub.
              op(ProviderStates.PIN_SOURCES_SILENT, "getGcPlan", "GET", "/artifacts/api/gc/plan", 200)
                  .drop(STORE_WIDE_LISTS)
                  .drop("sweep")
                  .zeroNumbers()
                  .blank(
                      "$.summary.headline",
                      "$.summary.reclaimable",
                      "$.summary.types[*]",
                      "$.pins[*].url",
                      "$.pins[*].outcome",
                      "$.pinFailures[*]")
                  .build(),
              op(ProviderStates.UNPINNED_IDENTITIES, "planGcWithSuppliedPins", "POST", "/artifacts/api/gc/plan", 200)
                  .json("application/json", ProviderStates.GC_PINS)
                  .drop(STORE_WIDE_LISTS)
                  .drop("sweep")
                  .zeroNumbers()
                  .blank("$.summary.headline", "$.summary.reclaimable", "$.summary.types[*]")
                  .build(),
              op(ProviderStates.UNPINNED_IDENTITIES, "sweepGc", "POST", "/artifacts/api/gc/sweep", 200)
                  .json("application/json", ProviderStates.GC_PINS)
                  .drop(STORE_WIDE_LISTS)
                  .zeroNumbers()
                  .build(),
              // qits-2138: the repository listing over the same supplied set, once the pin sources
              // are the orchestrator's alone to read. Every row but the state's is another suite's,
              // so the list is filtered to the state's repository and every figure is store-wide.
              op(
                      ProviderStates.A_REPOSITORY_WITH_UNPINNED_IDENTITIES,
                      "planGcRepositoriesWithSuppliedPins",
                      "POST",
                      "/artifacts/api/gc/repositories",
                      200)
                  .json("application/json", ProviderStates.GC_PINS)
                  .filtered("$.repositories", "repository")
                  .zeroNumbers()
                  .build(),
              // a pin the store cannot file refuses the whole run: aborted, nothing deleted
              op(ProviderStates.AN_UNFILEABLE_PIN, "sweepGc", "POST", "/artifacts/api/gc/sweep", 200)
                  .json("application/json", ProviderStates.GC_PINS_UNFILEABLE)
                  .drop(STORE_WIDE_LISTS)
                  .zeroNumbers()
                  .build(),
              // --- the decommission of a retired application (qits-1941)
              op(
                      ProviderStates.AN_APPLICATION_WITH_PUBLISHED_ARTIFACTS,
                      "purgeApplication",
                      "POST",
                      "/artifacts/api/applications/{application}/purge",
                      200)
                  .json("application/json", ProviderStates.PURGE_BODY)
                  .build(),
              // --- the temporary migration to qits-artifacts-goservice (qits-3560): the census
              // of one type, kept to the state's daemon, and the forget of that daemon's version.
              // The forget's figures and its compaction report are the whole store's.
              op(
                      ProviderStates.A_DAEMON_HELD_FOR_THE_MIGRATION,
                      "migrationCensus",
                      "GET",
                      "/artifacts/api/migration/census",
                      200)
                  .query("type", "daemon-binaries")
                  .query("limit", "500")
                  .filtered("$.items", "daemon")
                  .build(),
              op(
                      ProviderStates.A_DAEMON_THE_GO_SERVICE_HOLDS,
                      "migrationForget",
                      "POST",
                      "/artifacts/api/migration/forget",
                      200)
                  .json("application/json", ProviderStates.MIGRATION_FORGET_BODY)
                  .zeroNumbers()
                  .blank("$.disk.state")
                  .build()),
              // --- the store explorer: qits-landing-app's artifacts store page (qits-2316) — the
              // repository listing, then each kind's listing in the repository that holds it
              explorer(ProviderStates.A_STORE_HOLDING_EVERY_KIND),
              explorer(ProviderStates.A_STORE_WITH_NOTHING_PUBLISHED),
              imagePage(ProviderStates.A_STORE_HOLDING_EVERY_KIND),
              imagePage(ProviderStates.A_STORE_WITH_NOTHING_PUBLISHED),
              // --- an image whose tag was pushed over (qits-2324): its row in the repository's
              // listing, then the image page's two reads, one manifest of the two untagged
              List.of(
                  op(
                          ProviderStates.AN_IMAGE_WITH_AN_UNTAGGED_MANIFEST,
                          "listImages",
                          "GET",
                          "/artifacts/api/repositories/{imagesRepository}/images",
                          200)
                      .filtered("$.images", "image")
                      .build()),
              imagePage(ProviderStates.AN_IMAGE_WITH_AN_UNTAGGED_MANIFEST),
              // --- the maven package page (qits-2325): one coordinate's versions and its SBOM
              // listing, which answers 404 where no document was ever published for it
              mavenPackagePage(ProviderStates.A_STORE_HOLDING_EVERY_KIND, 404),
              mavenPackagePage(ProviderStates.A_STORE_WITH_NOTHING_PUBLISHED, 404),
              // --- a coordinate with two versions and an SBOM on the newer one (qits-2325): its row
              // in the repository's listing, the page's two reads, and the document itself
              List.of(
                  op(
                          ProviderStates.A_MAVEN_PACKAGE_WITH_AN_SBOM,
                          "listMavenPackages",
                          "GET",
                          "/artifacts/api/repositories/{mavenRepository}/maven-packages",
                          200)
                      .filtered("$.packages", "mavenPackage")
                      .build()),
              mavenPackagePage(ProviderStates.A_MAVEN_PACKAGE_WITH_AN_SBOM, 200),
              List.of(
                  op(ProviderStates.A_MAVEN_PACKAGE_WITH_AN_SBOM, "getSbom", "GET", SBOM, 200)
                      .headers("Content-Type", "Docker-Content-Digest", "ETag")
                      .build()),
              // --- the npm package page (qits-2326): one package's versions with the dist-tags on
              // each. Its SBOM listing is not recorded again in these two states: each already
              // records listSbomVersions for the maven coordinate (qits-2325), a 404 there as it
              // would be for the npm package, and a state records an operationId once.
              npmPackageVersions(ProviderStates.A_STORE_HOLDING_EVERY_KIND),
              npmPackageVersions(ProviderStates.A_STORE_WITH_NOTHING_PUBLISHED),
              // --- a scoped package with two versions and an SBOM on the newer one (qits-2326): its
              // row in the repository's listing, the page's two reads, and the document itself —
              // the sbom paths carrying the scoped name's `@` and `/` literally (allowReserved)
              List.of(
                  op(
                          ProviderStates.A_SCOPED_NPM_PACKAGE_WITH_AN_SBOM,
                          "listNpmPackages",
                          "GET",
                          "/artifacts/api/repositories/{npmRepository}/packages",
                          200)
                      .filtered("$.packages", "npmPackage")
                      .build()),
              npmPackageVersions(ProviderStates.A_SCOPED_NPM_PACKAGE_WITH_AN_SBOM),
              List.of(
                  op(
                          ProviderStates.A_SCOPED_NPM_PACKAGE_WITH_AN_SBOM,
                          "listSbomVersions",
                          "GET",
                          "/artifacts/sboms/{packageType}/{packageName}",
                          200)
                      .build(),
                  op(ProviderStates.A_SCOPED_NPM_PACKAGE_WITH_AN_SBOM, "getSbom", "GET", SBOM, 200)
                      .headers("Content-Type", "Docker-Content-Digest", "ETag")
                      .build()),
              // --- a go module's SBOM (qits-3302): addressed by its bare declared name and calver,
              // a cyclonedx-gomod-shaped document — what qits-maintenance-service reads for go
              List.of(
                  op(
                          ProviderStates.A_GO_MODULE_WITH_AN_SBOM,
                          "listSbomVersions",
                          "GET",
                          "/artifacts/sboms/{packageType}/{packageName}",
                          200)
                      .build(),
                  op(ProviderStates.A_GO_MODULE_WITH_AN_SBOM, "getSbom", "GET", SBOM, 200)
                      .headers("Content-Type", "Docker-Content-Digest", "ETag")
                      .build()),
              // --- the release origins (qits-2990): which release request made each recorded
              // version of one package
              List.of(
                  op(ProviderStates.A_RELEASE_ORIGIN, "listReleaseOrigins", "GET",
                          "/artifacts/api/release-origins", 200)
                      .query("packageType", ProviderStates.ORIGIN_TYPE)
                      .query("packageName", ProviderStates.ORIGIN_PACKAGE)
                      .build()),
              // --- the blob doors over ci-baselines (qits-3013): the qits CLI's `artifacts
              // baselines push` asks HEAD before it uploads, `pull` downloads by digest. The upload
              // answers {id, existing}; `existing` depends on whether any earlier call in the run
              // stored the same bytes, and the CLI reads only `id`, so it is dropped.
              List.of(
                  op(ProviderStates.NO_BASELINE, "headBlob", "HEAD", BLOB, 404).build(),
                  op(ProviderStates.NO_BASELINE, "getBlob", "GET", BLOB, 404).build(),
                  op(ProviderStates.NO_BASELINE, "uploadBlob", "POST", BLOBS, 201)
                      .binary("image/png", ProviderStates.BASELINE_UPLOAD_PNG)
                      .header("X-Artifacts-Meta-git.repository.name", "{repositoryName}")
                      .header("X-Artifacts-Meta-qits.path", "{path}")
                      .drop("existing")
                      .build(),
                  op(ProviderStates.A_BASELINE, "headBlob", "HEAD", BLOB, 200)
                      .headers("Content-Length", "Content-Type")
                      .build(),
                  op(ProviderStates.A_BASELINE, "getBlob", "GET", BLOB, 200)
                      .raw()
                      .headers("Content-Length", "Content-Type")
                      .build()),
              // --- the docs site page (qits-2328): one site's versions, over the two explorer
              // states and over a site two releases published, one of them read and one never
              docsSitePage(ProviderStates.A_STORE_HOLDING_EVERY_KIND),
              docsSitePage(ProviderStates.A_STORE_WITH_NOTHING_PUBLISHED),
              docsSitePage(ProviderStates.A_DOCS_SITE_PUBLISHED_BY_TWO_RELEASES))
          .flatMap(List::stream)
          .toList();

  /**
   * The store explorer's reads in one state (qits-2316). Every listing but the repositories' is
   * filtered to the contract name the state publishes under, since other suites' rows share every
   * seeded repository; the repository listing is kept to the seeded rows, sorted by name, and its
   * figures are store-wide. The CI media listing is kept to nothing: no state uploads CI media.
   */
  private static List<Interaction> explorer(String state) {
    return List.of(
        op(state, "listRepositories", "GET", "/artifacts/api/repositories", 200)
            .kept("$.repositories", "name", ProviderStates.SEEDED_REPOSITORIES)
            .sorted("$.repositories", "name")
            .zeroNumbers()
            .build(),
        op(state, "listImages", "GET", "/artifacts/api/repositories/{imagesRepository}/images", 200)
            .filtered("$.images", "image")
            .build(),
        op(
                state,
                "listNpmPackages",
                "GET",
                "/artifacts/api/repositories/{npmRepository}/packages",
                200)
            .filtered("$.packages", "npmPackage")
            .build(),
        op(
                state,
                "listMavenPackages",
                "GET",
                "/artifacts/api/repositories/{mavenRepository}/maven-packages",
                200)
            .filtered("$.packages", "mavenPackage")
            .build(),
        op(state, "listDaemons", "GET", "/artifacts/api/repositories/{daemonsRepository}/daemons", 200)
            .filtered("$.daemons", "daemon")
            .build(),
        op(
                state,
                "listDocsSiteSummaries",
                "GET",
                "/artifacts/api/repositories/{docsRepository}/docs",
                200)
            .filtered("$.sites", "docsSite")
            .build(),
        op(
                state,
                "listArtifactRecords",
                "GET",
                "/artifacts/api/repositories/{screenshotsRepository}/blobs",
                200)
            .kept("$.records", "id", List.of())
            .build());
  }

  /**
   * The image page's reads in one state (qits-2324): one image's tags and its manifests, tagged or
   * not. Recorded unfiltered — both are scoped to the state's own image, whose rows every setup
   * clears first, so nothing another suite stores can appear in them.
   */
  private static List<Interaction> imagePage(String state) {
    return List.of(
        op(
                state,
                "listImageTagSummaries",
                "GET",
                "/artifacts/api/repositories/{imagesRepository}/images/{image}/tags",
                200)
            .build(),
        op(
                state,
                "listImageManifestSummaries",
                "GET",
                "/artifacts/api/repositories/{imagesRepository}/images/{image}/manifests",
                200)
            .build());
  }

  /**
   * The maven package page's reads in one state (qits-2325): one coordinate's versions, each with
   * its files, and the SBOM versions stored for it — {@code sbomStatus} 404 where none is. Recorded
   * unfiltered — both are scoped to the state's own coordinate, whose maven rows and SBOMs every
   * setup clears first, so nothing another suite stores can appear in them.
   */
  private static List<Interaction> mavenPackagePage(String state, int sbomStatus) {
    return List.of(
        op(
                state,
                "listMavenVersionSummaries",
                "GET",
                "/artifacts/api/repositories/{mavenRepository}/maven-packages/{mavenPackage}/versions",
                200)
            .build(),
        op(
                state,
                "listSbomVersions",
                "GET",
                "/artifacts/sboms/{packageType}/{packageName}",
                sbomStatus)
            .build());
  }

  /**
   * The npm package page's version read in one state (qits-2326): one package's versions, newest
   * publish order as the explorer answers it, each with its size, its times and the dist-tags on
   * it. Recorded unfiltered — the listing is scoped to the state's own package, whose npm rows every
   * setup clears first, so nothing another suite publishes can appear in it.
   */
  private static List<Interaction> npmPackageVersions(String state) {
    return List.of(
        op(
                state,
                "listNpmVersionSummaries",
                "GET",
                "/artifacts/api/repositories/{npmRepository}/packages/{npmPackage}/versions",
                200)
            .build());
  }

  /**
   * The docs site page's read in one state (qits-2328): one site's versions, newest first, with
   * each version's figures, its access stamp and its publish metadata. Recorded unfiltered and with
   * its figures kept — the listing is scoped to the state's own site, whose rows every setup clears
   * first, so nothing another suite publishes can appear in it.
   */
  private static List<Interaction> docsSitePage(String state) {
    return List.of(
        op(
                state,
                "listDocsVersionSummaries",
                "GET",
                "/artifacts/api/repositories/{docsRepository}/docs/{docsSite}/versions",
                200)
            .build());
  }

  private static final Pattern TEMPLATE_PARAM = Pattern.compile("\\{([^}]+)}");

  @Inject ProviderStates states;

  /**
   * The committed index's frozen params, slug → param → frozen value: what pins a param's frozen id
   * numbers ({@link Freezer#seed(Map, Map)}), read once before recording.
   */
  private Map<String, Map<String, String>> committedParams = Map.of();

  /**
   * The docs catalog: qits-landing-app's docs page (qits-2318) — the whole catalog of the docs
   * repository, filtered to the state's own sites (the store is shared), once holding a site of
   * every kind the page groups by and once holding none.
   */
  static final List<Interaction> DOCS_CATALOG_INTERACTIONS =
      List.of(
          op(ProviderStates.A_DOCS_CATALOG_OF_EVERY_KIND, "listDocsSites", "GET", DOCS_SITES, 200)
              .filtered("$.sites")
              .build(),
          op(ProviderStates.AN_EMPTY_DOCS_CATALOG, "listDocsSites", "GET", DOCS_SITES, 200)
              .filtered("$.sites")
              .build(),
          // qits-2337: both sites name a git.repository.name, so listDocsSites' per-site
          // latestRepository is in the recorded body.
          op(
                  ProviderStates.A_DOCS_CATALOG_NAMING_CONTRACT_REPOSITORIES,
                  "listDocsSites",
                  "GET",
                  DOCS_SITES,
                  200)
              .filtered("$.sites")
              .build());

  /**
   * The states whose instants are recorded as answered rather than frozen: each pins them to fixed
   * values itself, so the recording stays byte-stable while the newest-first order stays visible.
   */
  static final Set<String> KEPT_INSTANTS =
      Set.of(
          ProviderStates.A_DOCS_CATALOG_OF_EVERY_KIND,
          ProviderStates.A_MARKDOWN_DOCS_BUNDLE,
          ProviderStates.A_MARKDOWN_DOCS_BUNDLE_IMAGE,
          ProviderStates.AN_APIDOCS_BUNDLE);

  /** Every interaction this test records. */
  static List<Interaction> allInteractions() {
    return Stream.concat(INTERACTIONS.stream(), DOCS_CATALOG_INTERACTIONS.stream()).toList();
  }

  @Test
  void goldenMastersMatchTheProvider() throws IOException {
    Path dir = GoldenFiles.repositoryRoot().resolve("golden-masters");
    boolean update = GoldenFiles.updating();
    List<String> failures = new ArrayList<>();
    Set<String> written = new TreeSet<>();
    Map<String, Map<String, Boolean>> declared = declaredOperations();

    // slug -> recorded state, sorted by slug; operations sorted by operationId below
    Map<String, ObjectNode> indexStates = new TreeMap<>();
    Map<String, Map<String, ObjectNode>> indexOperations = new TreeMap<>();

    committedParams = committedParams(dir.resolve("index.json"));

    for (Interaction interaction : allInteractions()) {
      checkDeclared(interaction, declared, failures);

      Recorded recorded = record(interaction);
      String slug = ProviderStates.slug(interaction.state());
      String file = slug + "/" + interaction.answerFile();

      ObjectNode state = indexStates.get(slug);
      if (state == null) {
        state = JsonNodeFactory.instance.objectNode();
        state.put("name", interaction.state());
        state.put("slug", slug);
        state.set("params", recorded.params());
        state.set("dependsOn", JsonNodeFactory.instance.arrayNode());
        indexStates.put(slug, state);
      } else if (!state.get("params").equals(recorded.params())) {
        failures.add("State '" + interaction.state() + "' froze to different params per operation");
      }

      ObjectNode operation = JsonNodeFactory.instance.objectNode();
      operation.put("operationId", interaction.operationId());
      operation.put("method", interaction.method());
      operation.put("path", interaction.path());
      if (!interaction.query().isEmpty()) {
        ObjectNode query = operation.putObject("query");
        new TreeMap<>(interaction.query()).forEach(query::put);
      }
      if (interaction.sendsBody()) {
        operation.put("contentType", interaction.contentType());
        if (interaction.jsonBody() != null) {
          operation.set("body", interaction.jsonBody());
        } else if (interaction.textBody() != null) {
          operation.put("body", interaction.textBody());
        } else {
          operation.put(
              "bodyBase64", Base64.getEncoder().encodeToString(interaction.binaryBody()));
        }
      }
      if (!interaction.requestHeaders().isEmpty()) {
        ObjectNode headers = operation.putObject("headers");
        new TreeMap<>(interaction.requestHeaders()).forEach(headers::put);
      }
      operation.put("status", interaction.status());
      if (interaction.recordsAnswer()) {
        operation.put("file", file);
      }
      if (!recorded.headers().isEmpty()) {
        ObjectNode headers = operation.putObject("responseHeaders");
        recorded.headers().forEach(headers::put);
      }
      ObjectNode frozen = operation.putObject("frozen");
      frozen.set("ids", strings(recorded.freezer().idPaths()));
      frozen.set("instants", strings(recorded.freezer().instantPaths()));
      frozen.set("strings", strings(recorded.freezer().stringPaths()));
      if (!recorded.volatilePaths().isEmpty()) {
        frozen.set("volatile", strings(recorded.volatilePaths()));
      }
      if (interaction.listFilteredTo() == null) {
        frozen.putNull("listFilteredTo");
      } else {
        frozen.put("listFilteredTo", interaction.listFilteredTo());
      }
      if (!interaction.alsoFilteredTo().isEmpty()) {
        frozen.set("alsoFilteredTo", strings(interaction.alsoFilteredTo()));
      }
      if (indexOperations
              .computeIfAbsent(slug, k -> new TreeMap<>())
              .put(interaction.operationId(), operation)
          != null) {
        failures.add("Duplicate interaction " + file);
      }

      if (interaction.recordsAnswer()) {
        written.add(file);
        check(
            dir.resolve(file),
            recorded.text() != null ? recorded.text() : GoldenJson.render(recorded.body()),
            update,
            failures);
      }
    }

    ObjectNode index = JsonNodeFactory.instance.objectNode();
    index.put("formatVersion", FORMAT_VERSION);
    index.put("provider", PROVIDER);
    ArrayNode stateArray = index.putArray("states");
    indexStates.forEach(
        (slug, state) -> {
          ArrayNode operations = state.putArray("operations");
          indexOperations.get(slug).values().forEach(operations::add);
          stateArray.add(state);
        });
    written.add("index.json");
    check(dir.resolve("index.json"), GoldenJson.render(index), update, failures);

    for (String stale : committedRecordings(dir)) {
      if (written.contains(stale)) {
        continue;
      }
      if (update) {
        Files.delete(dir.resolve(stale));
      } else {
        failures.add(
            dir.resolve(stale)
                + " is committed but no interaction records it any more — rerun with"
                + " -Dgolden.update=true to delete it.");
      }
    }

    if (!failures.isEmpty()) {
      throw new AssertionError(String.join("\n\n", failures));
    }
  }

  private static void check(Path golden, String actual, boolean update, List<String> failures) {
    String failure = GoldenFiles.check(golden, actual, update, UnaryOperator.identity());
    if (failure != null) {
      failures.add(failure);
    }
  }

  /**
   * The served document's operations: operationId → method (lower case) → whether it declares a
   * request body.
   */
  private static Map<String, Map<String, Boolean>> declaredOperations() throws IOException {
    JsonNode document =
        JSON.readTree(
            given().queryParam("format", "json").get("/artifacts/q/openapi").then().statusCode(200)
                .extract().asString());
    Map<String, Map<String, Boolean>> declared = new HashMap<>();
    document
        .path("paths")
        .properties()
        .forEach(
            path ->
                path.getValue()
                    .properties()
                    .forEach(
                        method -> {
                          JsonNode operation = method.getValue();
                          if (operation.has("operationId")) {
                            declared
                                .computeIfAbsent(
                                    operation.get("operationId").asText(), k -> new HashMap<>())
                                .put(method.getKey(), operation.has("requestBody"));
                          }
                        }));
    return declared;
  }

  private static void checkDeclared(
      Interaction interaction, Map<String, Map<String, Boolean>> declared, List<String> failures) {
    Map<String, Boolean> methods = declared.get(interaction.operationId());
    String method = interaction.method().toLowerCase(Locale.ROOT);
    if (methods == null || !methods.containsKey(method)) {
      failures.add(
          interaction.method()
              + " "
              + interaction.operationId()
              + " is not declared in the served OpenAPI document (/artifacts/q/openapi).");
      return;
    }
    if (methods.get(method) != interaction.sendsBody()) {
      failures.add(
          interaction.operationId()
              + (interaction.sendsBody()
                  ? " takes no request body, but the recording sends one."
                  : " takes a request body, but the recording sends none."));
    }
  }

  /**
   * One interaction's frozen answer (null when it records none or records text), its verbatim text
   * answer (null unless {@link Op#textAnswer}), its frozen params, what was frozen where, the
   * response headers it records and the paths it made store-independent.
   */
  record Recorded(
      JsonNode body,
      String text,
      ObjectNode params,
      Freezer freezer,
      Map<String, String> headers,
      List<String> volatilePaths) {}

  private Recorded record(Interaction interaction) throws IOException {
    ProviderStates.Setup setup = states.setUp(interaction.state());
    try {
      return recordIn(interaction, setup);
    } finally {
      states.cleanUp();
    }
  }

  private Recorded recordIn(Interaction interaction, ProviderStates.Setup setup) throws IOException {
    Map<String, String> params = setup.params();

    RequestSpecification request = given().urlEncodingEnabled(false).queryParams(interaction.query());
    if (interaction.jsonBody() != null) {
      request =
          request
              .contentType(interaction.contentType())
              .body(interaction.jsonBody().toString().getBytes(StandardCharsets.UTF_8));
    } else if (interaction.textBody() != null) {
      request =
          request
              .contentType(interaction.contentType())
              .body(interaction.textBody().getBytes(StandardCharsets.UTF_8));
    } else if (interaction.binaryBody() != null) {
      request = request.contentType(interaction.contentType()).body(interaction.binaryBody());
    } else {
      // As a browser sends a body-less call: RestAssured would otherwise add a form content type.
      request = request.noContentType();
    }
    if (interaction.path().startsWith("/artifacts/api/")) {
      // A recorded call names no caller of its own, so the suite names one rather than leaning on a
      // forward-auth dev user (epic qits-543, qits-1358): a sweep and a purge are the platform's
      // (qits:system), every read a signed-in operator's. The header is sent, not recorded, so the
      // golden master stays the consumer's shape; the open wires never ask for an identity. A
      // blob upload is a CI run's alone (qits-3013), so it is sent as one. A migration forget is
      // the platform's too (qits-3560).
      request =
          request.header(
              "Authorization",
              interaction.path().endsWith("/sweep")
                      || interaction.path().endsWith("/purge")
                      || interaction.path().endsWith("/migration/forget")
                  ? SuiteBearers.platform()
                  : "POST".equals(interaction.method()) && interaction.path().endsWith("/blobs")
                      ? SuiteBearers.ciRun()
                      : SuiteBearers.operator());
    }
    for (Map.Entry<String, String> header : interaction.requestHeaders().entrySet()) {
      request = request.header(header.getKey(), expandValue(header.getValue(), params));
    }
    Response response =
        request.when().request(interaction.method(), expand(interaction.path(), params));
    String raw = response.asString();
    if (response.statusCode() != interaction.status()) {
      throw new AssertionError(
          interaction.method()
              + " "
              + interaction.path()
              + " in state '"
              + interaction.state()
              + "' answered "
              + response.statusCode()
              + ", expected "
              + interaction.status()
              + ": "
              + raw);
    }

    Map<String, String> headers = new LinkedHashMap<>();
    for (String name : interaction.headers()) {
      String value = response.getHeader(name);
      if (value == null) {
        throw new AssertionError(
            interaction.operationId() + " in state '" + interaction.state() + "' sent no " + name);
      }
      headers.put(name, value);
    }

    Freezer freezer =
        new Freezer()
            .seed(
                params,
                committedParams.getOrDefault(ProviderStates.slug(interaction.state()), Map.of()))
            .uniqueTokens(setup.uniqueTokens());
    if (KEPT_INSTANTS.contains(interaction.state())) {
      freezer.keepInstants();
    }
    ObjectNode frozenParams = JsonNodeFactory.instance.objectNode();
    params.forEach((k, v) -> frozenParams.put(k, freezer.freezeParam(v)));

    if (!interaction.recordsAnswer()) {
      return new Recorded(null, null, frozenParams, freezer, headers, List.of());
    }
    if (interaction.answerExtension() != null) {
      // Verbatim: the bytes as served, which GoldenFiles writes and compares as UTF-8 text.
      byte[] bytes = response.asByteArray();
      String text = new String(bytes, StandardCharsets.UTF_8);
      if (!Arrays.equals(bytes, text.getBytes(StandardCharsets.UTF_8))) {
        throw new AssertionError(
            interaction.operationId()
                + " in state '"
                + interaction.state()
                + "' answered bytes that are not UTF-8 text; record it .raw() instead");
      }
      return new Recorded(null, text, frozenParams, freezer, headers, List.of());
    }
    JsonNode body = JSON.readTree(raw);
    if (body.isObject()) {
      interaction.dropped().forEach(((ObjectNode) body)::remove);
    }
    body =
        recordable(
            body,
            interaction,
            interaction.filteredOn() == null
                ? params.values()
                : List.of(params.get(interaction.filteredOn())),
            setup.uniqueTokens());
    List<String> volatilePaths = new ArrayList<>();
    body = storeIndependent(body, interaction, volatilePaths);
    return new Recorded(freezer.freeze(body), null, frozenParams, freezer, headers, volatilePaths);
  }

  /**
   * The answer reduced to what the state controls: the {@code listFilteredTo} array keeps only the
   * entries mentioning an id the state created (its param values), and a {@code sortedBy} array is
   * put in seed order — by the field's value with the state's unique tokens blanked out, since a
   * random token would otherwise decide where its entry sorts. Package-private for the machinery
   * test.
   */
  static JsonNode recordable(
      JsonNode body,
      Interaction interaction,
      Collection<String> createdIds,
      Collection<String> uniqueTokens) {
    JsonNode out = body.deepCopy();
    List<String> filteredArrays = new ArrayList<>();
    if (interaction.listFilteredTo() != null) {
      filteredArrays.add(interaction.listFilteredTo());
    }
    filteredArrays.addAll(interaction.alsoFilteredTo());
    for (String path : filteredArrays) {
      ArrayNode list = array(out, path);
      ArrayNode kept = JsonNodeFactory.instance.arrayNode();
      for (JsonNode entry : list) {
        String text = entry.toString();
        if (interaction.keptField() != null
            ? interaction.keptValues().contains(entry.path(interaction.keptField()).asText())
            : createdIds.stream().anyMatch(text::contains)) {
          kept.add(entry);
        }
      }
      list.removeAll();
      list.addAll(kept);
    }
    if (interaction.sortedBy() != null) {
      String[] parts = interaction.sortedBy().split(":", 2);
      ArrayNode list = array(out, parts[0]);
      List<JsonNode> entries = new ArrayList<>();
      list.forEach(entries::add);
      String[] field = parts[1].split("\\.");
      entries.sort(
          Comparator.comparing(
              entry -> {
                JsonNode node = entry;
                for (String f : field) {
                  node = node.path(f);
                }
                String key = node.asText();
                for (String token : uniqueTokens) {
                  key = key.replace(token, "");
                }
                return key;
              }));
      list.removeAll();
      list.addAll(entries);
    }
    return out;
  }

  /**
   * The answer with what depends on the whole shared store replaced: every number by {@code 0}
   * ({@code zeroNumbers}) and the {@code blanked} strings by {@code ""}. Each changed path is added
   * to {@code changed}, de-duplicated, {@code [*]} for array elements.
   */
  static JsonNode storeIndependent(JsonNode body, Interaction interaction, List<String> changed) {
    Set<String> paths = new LinkedHashSet<>();
    JsonNode out = body.deepCopy();
    for (String path : interaction.emptied()) {
      array(out, path).removeAll();
      paths.add(path);
    }
    for (String path : interaction.blanked()) {
      if (blank(out, path.substring(2).split("\\."), 0) == 0) {
        throw new IllegalStateException(path + " names no string in " + body);
      }
      paths.add(path);
    }
    if (interaction.zeroNumbers()) {
      out = zero(out, "$", paths);
    }
    changed.addAll(paths);
    return out;
  }

  /**
   * Sets the strings at {@code segments} (from {@code at} on) to {@code ""}; a segment ending in
   * {@code [*]} names every element of that array, or every member of that object (an npm
   * packument's {@code versions}, keyed by version). Answers how many it set.
   */
  private static int blank(JsonNode node, String[] segments, int at) {
    String segment = segments[at];
    boolean each = segment.endsWith("[*]");
    String key = each ? segment.substring(0, segment.length() - 3) : segment;
    if (!(node instanceof ObjectNode object) || !object.has(key)) {
      return 0;
    }
    JsonNode child = object.get(key);
    boolean last = at == segments.length - 1;
    if (!each) {
      if (!last) {
        return blank(child, segments, at + 1);
      }
      if (!child.isTextual()) {
        return 0;
      }
      object.set(key, TextNode.valueOf(""));
      return 1;
    }
    if (child instanceof ObjectNode members) {
      int count = 0;
      Iterator<Map.Entry<String, JsonNode>> fields = members.fields();
      while (fields.hasNext()) {
        Map.Entry<String, JsonNode> member = fields.next();
        if (!last) {
          count += blank(member.getValue(), segments, at + 1);
        } else if (member.getValue().isTextual()) {
          member.setValue(TextNode.valueOf(""));
          count++;
        }
      }
      return count;
    }
    if (!(child instanceof ArrayNode array)) {
      return 0;
    }
    int count = 0;
    for (int i = 0; i < array.size(); i++) {
      if (!last) {
        count += blank(array.get(i), segments, at + 1);
      } else if (array.get(i).isTextual()) {
        array.set(i, TextNode.valueOf(""));
        count++;
      }
    }
    return count;
  }

  private static JsonNode zero(JsonNode node, String path, Set<String> paths) {
    if (node.isNumber()) {
      paths.add(path);
      return IntNode.valueOf(0);
    }
    if (node.isArray()) {
      ArrayNode out = JsonNodeFactory.instance.arrayNode();
      node.forEach(element -> out.add(zero(element, path + "[*]", paths)));
      return out;
    }
    if (node.isObject()) {
      ObjectNode out = JsonNodeFactory.instance.objectNode();
      Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
      while (fields.hasNext()) {
        Map.Entry<String, JsonNode> field = fields.next();
        out.set(field.getKey(), zero(field.getValue(), path + "." + field.getKey(), paths));
      }
      return out;
    }
    return node;
  }

  /** The array at a {@code $.a.b} path — the only JSONPath shape the table uses. */
  private static ArrayNode array(JsonNode root, String path) {
    if (!path.startsWith("$.")) {
      throw new IllegalArgumentException("Only $.a.b paths are supported: " + path);
    }
    JsonNode node = root;
    for (String segment : path.substring(2).split("\\.")) {
      node = node.path(segment);
    }
    if (!node.isArray()) {
      throw new IllegalStateException(path + " is not an array in " + root);
    }
    return (ArrayNode) node;
  }

  private static String expand(String template, Map<String, String> params) {
    Matcher m = TEMPLATE_PARAM.matcher(template);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String value = params.get(m.group(1));
      if (value == null) {
        throw new IllegalStateException(
            "Path " + template + " names {" + m.group(1) + "}, which the state does not return");
      }
      m.appendReplacement(out, Matcher.quoteReplacement(pathEncoded(value)));
    }
    m.appendTail(out);
    return out.toString();
  }

  /** A recorded header value with its {@code {param}}s replaced by the state's values, verbatim. */
  private static String expandValue(String template, Map<String, String> params) {
    Matcher m = TEMPLATE_PARAM.matcher(template);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String value = params.get(m.group(1));
      if (value == null) {
        throw new IllegalStateException(
            "Header " + template + " names {" + m.group(1) + "}, which the state does not return");
      }
      m.appendReplacement(out, Matcher.quoteReplacement(value));
    }
    m.appendTail(out);
    return out.toString();
  }

  /**
   * A param value as it goes on the wire: literal wherever RFC 3986 allows it in a path — the
   * slashes of a docs {@code path} and the {@code @} of a scoped site included, which the routes
   * need unencoded — and percent-encoded (UTF-8) everywhere else. The params stay the raw values:
   * a routes bundle's freeze sits under {@code [slug]/}, and a {@code [} is not a path character
   * (the edge answers 400 to it), so the call sends {@code %5Bslug%5D} and the route decodes it.
   */
  static String pathEncoded(String value) {
    StringBuilder out = new StringBuilder();
    for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
      char c = (char) (b & 0xff);
      if ((c >= 'a' && c <= 'z')
          || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9')
          || "-._~!$&'()*+,;=:@/%".indexOf(c) >= 0) {
        out.append(c);
      } else {
        out.append('%').append(String.format("%02X", b & 0xff));
      }
    }
    return out.toString();
  }

  private static ArrayNode strings(List<String> values) {
    ArrayNode out = JsonNodeFactory.instance.arrayNode();
    values.forEach(out::add);
    return out;
  }

  /**
   * Every committed recording under the directory — a file with one of the {@link
   * #RECORDED_EXTENSIONS} — relative and {@code /}-separated.
   */
  static List<String> committedRecordings(Path dir) throws IOException {
    if (!Files.isDirectory(dir)) {
      return List.of();
    }
    try (Stream<Path> files = Files.walk(dir)) {
      return files
          .filter(Files::isRegularFile)
          .filter(
              p -> {
                String name = p.getFileName().toString();
                int dot = name.lastIndexOf('.');
                return dot >= 0 && RECORDED_EXTENSIONS.contains(name.substring(dot + 1));
              })
          .map(p -> dir.relativize(p).toString().replace('\\', '/'))
          .sorted()
          .toList();
    }
  }

  /**
   * slug → frozen params of every state in the committed index ({@code states[].slug}, {@code
   * states[].params}); empty when there is no index yet.
   */
  static Map<String, Map<String, String>> committedParams(Path index) throws IOException {
    if (!Files.isRegularFile(index)) {
      return Map.of();
    }
    Map<String, Map<String, String>> out = new TreeMap<>();
    for (JsonNode state : JSON.readTree(index.toFile()).path("states")) {
      Map<String, String> params = new TreeMap<>();
      state.path("params").fields().forEachRemaining(p -> params.put(p.getKey(), p.getValue().asText()));
      out.put(state.path("slug").asText(), params);
    }
    return out;
  }
}

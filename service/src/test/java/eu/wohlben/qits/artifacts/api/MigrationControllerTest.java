package eu.wohlben.qits.artifacts.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.SuiteBearers;
import eu.wohlben.qits.artifacts.control.ArtifactsRepositorySeeder;
import eu.wohlben.qits.artifacts.control.OciMediaTypes;
import eu.wohlben.qits.artifacts.entity.OciManifest;
import eu.wohlben.qits.artifacts.entity.OciTag;
import eu.wohlben.qits.artifacts.persistence.OciManifestRepository;
import eu.wohlben.qits.artifacts.persistence.OciTagRepository;
import eu.wohlben.qits.blobstore.control.BlobStore;
import io.agroal.api.AgroalDataSource;
import io.quarkus.agroal.DataSource;
import io.quarkus.narayana.jta.QuarkusTransaction;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The two temporary migration APIs (qits-3560): {@code GET /migration/census} lists what this
 * service holds, {@code POST /migration/forget} deletes what qits-artifacts-goservice has copied.
 *
 * <p>The images are written straight into the tables over blobs stored through the store, under a
 * name unique to the run: this module has no table reset and no blob wipe. A case that needs
 * mature content ages the blobs and rows past the blob grace window the way production would see
 * them, by moving their stamps back.
 */
@QuarkusTest
class MigrationControllerTest {

  private static final String CENSUS = "/artifacts/api/migration/census";
  private static final String FORGET = "/artifacts/api/migration/forget";
  private static final String REPO = ArtifactsRepositorySeeder.IMAGES;

  @Inject ArtifactsRepositorySeeder seeder;
  @Inject BlobStore blobStore;
  @Inject OciManifestRepository manifests;
  @Inject OciTagRepository tags;

  @Inject
  @DataSource("artifacts")
  AgroalDataSource database;

  /** Unique per case, so neither rows nor blobs meet another case's. */
  private String image;

  private String salt;

  @BeforeEach
  void setUp() {
    seeder.ensureDefaults();
    salt = UUID.randomUUID().toString();
    image = "migration-" + salt.substring(0, 8);
  }

  @AfterEach
  void cleanUp() {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              tags.delete("repository = ?1 and imageName = ?2", REPO, image);
              manifests.delete("repository = ?1 and imageName = ?2", REPO, image);
            });
  }

  // --- roles and refusals -------------------------------------------------------------------------

  @Test
  void theCensusIsForThePlatformAndOperatorsOnly() {
    for (String allowed : List.of(SuiteBearers.platform(), SuiteBearers.operator())) {
      given()
          .header("Authorization", allowed)
          .queryParam("type", "oci-images")
          .when()
          .get(CENSUS)
          .then()
          .statusCode(200)
          .body("items", notNullValue());
    }
    for (String refused :
        List.of(SuiteBearers.bearer("an-agent", "qits:agent"), SuiteBearers.ciRun())) {
      given()
          .header("Authorization", refused)
          .queryParam("type", "oci-images")
          .when()
          .get(CENSUS)
          .then()
          .statusCode(403);
    }
    given().queryParam("type", "oci-images").when().get(CENSUS).then().statusCode(401);
  }

  @Test
  void theForgetIsThePlatformsOnly() throws Exception {
    String tag = matureImage("2026.1210.1");
    String body = forgetBody(List.of(item("oci-images", image + ":" + tag)));
    for (String refused :
        List.of(
            SuiteBearers.operator(),
            SuiteBearers.bearer("an-agent", "qits:agent"),
            SuiteBearers.ciRun())) {
      given()
          .header("Authorization", refused)
          .contentType(ContentType.JSON)
          .body(body)
          .when()
          .post(FORGET)
          .then()
          .statusCode(403);
    }
    given().contentType(ContentType.JSON).body(body).when().post(FORGET).then().statusCode(401);
    assertTrue(tags.findOne(REPO, image, tag).isPresent(), "a refused forget deletes nothing");
  }

  @Test
  void anUnknownTypeIsRefused() {
    given()
        .header("Authorization", SuiteBearers.platform())
        .queryParam("type", "ci-screenshots")
        .when()
        .get(CENSUS)
        .then()
        .statusCode(400)
        .body("message", containsString("unknown type"));
    given()
        .header("Authorization", SuiteBearers.platform())
        .when()
        .get(CENSUS)
        .then()
        .statusCode(400);
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(forgetBody(List.of(item("oci-mirror", "x:1"))))
        .when()
        .post(FORGET)
        .then()
        .statusCode(400)
        .body("message", containsString("unknown type"));
  }

  @Test
  void aLimitOutsideOneTo500AndAForeignCursorAreRefused() {
    for (String limit : List.of("0", "501")) {
      given()
          .header("Authorization", SuiteBearers.platform())
          .queryParam("type", "oci-images")
          .queryParam("limit", limit)
          .when()
          .get(CENSUS)
          .then()
          .statusCode(400);
    }
    given()
        .header("Authorization", SuiteBearers.platform())
        .queryParam("type", "oci-images")
        .queryParam("cursor", "not-a-cursor")
        .when()
        .get(CENSUS)
        .then()
        .statusCode(400);
  }

  @Test
  void aForgetOfMoreThan200ItemsIsRefusedWhole() throws Exception {
    String tag = matureImage("2026.1210.1");
    List<Map<String, String>> items = new ArrayList<>();
    items.add(item("oci-images", image + ":" + tag));
    IntStream.range(0, 200).forEach(i -> items.add(item("oci-images", image + ":none-" + i)));
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(forgetBody(items))
        .when()
        .post(FORGET)
        .then()
        .statusCode(400)
        .body("message", containsString("at most 200"));
    assertTrue(tags.findOne(REPO, image, tag).isPresent(), "nothing of a refused body is deleted");

    // Exactly 200 is allowed.
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(forgetBody(items.subList(1, 201)))
        .when()
        .post(FORGET)
        .then()
        .statusCode(200)
        .body("unknown.size()", org.hamcrest.Matchers.is(200));
  }

  // --- census -------------------------------------------------------------------------------------

  @Test
  void theCensusNamesAnIndexTagWithTheIndexItsChildAndTheChildsBlobs() throws Exception {
    byte[] config = bytes(7);
    byte[] layer = bytes(301);
    String configId = store(config);
    String layerId = store(layer);
    byte[] child = imageManifest(configId, config.length, layerId, layer.length);
    String childId = store(child);
    byte[] index = indexManifest(childId, child.length);
    String indexId = store(index);
    manifestRow(childId, child.length, OciMediaTypes.OCI_MANIFEST_V1);
    manifestRow(indexId, index.length, OciMediaTypes.OCI_INDEX_V1);
    tagRow("2026.1210.7", indexId);
    // An untagged manifest no tag reaches is an identity of its own, spelled image@sha256:<hex>.
    byte[] loose = imageManifest(configId, config.length, layerId, layer.length, "loose");
    String looseId = store(loose);
    manifestRow(looseId, loose.length, OciMediaTypes.OCI_MANIFEST_V1);

    Map<String, Map<String, Object>> mine = mine(walk("oci-images", 500));

    Map<String, Object> tagged = mine.get(image + ":2026.1210.7");
    assertEquals("oci-images", tagged.get("type"));
    assertEquals(REPO, tagged.get("repository"));
    assertEquals(
        Map.of(
            "sha256:" + indexId, (long) index.length,
            "sha256:" + childId, (long) child.length,
            "sha256:" + configId, (long) config.length,
            "sha256:" + layerId, (long) layer.length),
        blobsOf(tagged));
    assertTrue(mine.containsKey(image + "@sha256:" + looseId), mine.keySet().toString());
    assertFalse(
        mine.containsKey(image + "@sha256:" + childId),
        "the index's child rides on the index tag and is no identity of its own");
    assertEquals(2, mine.size(), mine.keySet().toString());
  }

  @Test
  void pagesWalkEveryIdentityOnceInAFixedOrder() throws Exception {
    for (int i = 1; i <= 5; i++) {
      matureImage("2026.1210." + i);
    }
    List<Map<String, Object>> all = walk("oci-images", 2);

    List<String> names = all.stream().map(MigrationControllerTest::name).toList();
    assertEquals(names.stream().distinct().toList(), names, "no identity is seen twice");
    List<String> sorted = new ArrayList<>(names);
    sorted.sort(null);
    assertEquals(sorted, names, "the order is repository, then identity");
    List<String> mine =
        all.stream()
            .filter(item -> ((String) item.get("identity")).startsWith(image + ":"))
            .map(item -> (String) item.get("identity"))
            .toList();
    assertEquals(
        IntStream.rangeClosed(1, 5).mapToObj(i -> image + ":2026.1210." + i).toList(), mine);
  }

  // --- forget -------------------------------------------------------------------------------------

  @Test
  void aForgetDeletesTheRowsAndUnlinksTheBlobs() throws Exception {
    String tag = matureImage("2026.1210.3");
    OciManifest manifest = manifests.listByImage(REPO, image).get(0);
    List<String> blobIds =
        blobsOf(mine(walk("oci-images", 500)).get(image + ":" + tag)).keySet().stream()
            .map(digest -> digest.substring("sha256:".length()))
            .toList();
    assertEquals(3, blobIds.size(), "manifest, config and layer");
    blobIds.forEach(id -> assertTrue(blobStore.exists(id)));

    JsonPath report =
        given()
            .header("Authorization", SuiteBearers.platform())
            .contentType(ContentType.JSON)
            .body(forgetBody(List.of(item("oci-images", image + ":" + tag))))
            .when()
            .post(FORGET)
            .then()
            .statusCode(200)
            .body("unknown", empty())
            .body("failed", empty())
            .body("disk", notNullValue())
            .extract()
            .jsonPath();

    assertEquals(List.of(image + ":" + tag), report.getList("forgotten.identity"));
    assertEquals(List.of("oci-images"), report.getList("forgotten.type"));
    assertEquals(3, report.getInt("blobsUnlinked"));
    manifests.getEntityManager().clear(); // the test's session still holds the row it read
    assertTrue(tags.findOne(REPO, image, tag).isEmpty(), "the tag row is gone");
    assertTrue(
        manifests.findOne(REPO, image, manifest.digest).isEmpty(),
        "the manifest no other tag reaches goes with it");
    blobIds.forEach(id -> assertFalse(blobStore.exists(id), id + " is unlinked"));
    assertFalse(mine(walk("oci-images", 500)).containsKey(image + ":" + tag));
  }

  @Test
  void aForgetOfAnIdentityNotHeldIsUnknownAndASecondForgetToo() throws Exception {
    String tag = matureImage("2026.1210.4");
    List<Map<String, String>> items =
        List.of(item("oci-images", image + ":" + tag), item("oci-images", image + ":never"));
    JsonPath first = forget(items);
    assertEquals(List.of(image + ":" + tag), first.getList("forgotten.identity"));
    assertEquals(List.of(image + ":never"), first.getList("unknown.identity"));

    JsonPath second = forget(items);
    assertEquals(List.of(), second.getList("forgotten"));
    assertEquals(
        List.of(image + ":" + tag, image + ":never"), second.getList("unknown.identity"));
    assertEquals(0, second.getInt("blobsUnlinked"));
  }

  @Test
  void anIdentityInsideTheGraceWindowFailsAndStaysWhole() throws Exception {
    String tag = "2026.1210.5";
    String digest = imageRows(tag);
    JsonPath report = forget(List.of(item("oci-images", image + ":" + tag)));

    assertEquals(List.of(), report.getList("forgotten"));
    assertEquals(List.of(image + ":" + tag), report.getList("failed.item.identity"));
    assertTrue(report.getString("failed[0].error").contains("grace window"), report.prettify());
    assertTrue(tags.findOne(REPO, image, tag).isPresent());
    assertTrue(blobStore.exists(digest), "a young blob is never unlinked, nor its row deleted");
  }

  // --- helpers ------------------------------------------------------------------------------------

  private JsonPath forget(List<Map<String, String>> items) {
    return given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(forgetBody(items))
        .when()
        .post(FORGET)
        .then()
        .statusCode(200)
        .extract()
        .jsonPath();
  }

  /** Every page of one type, following nextCursor until it is null. */
  private List<Map<String, Object>> walk(String type, int limit) {
    List<Map<String, Object>> all = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      var request =
          given()
              .header("Authorization", SuiteBearers.operator())
              .queryParam("type", type)
              .queryParam("limit", limit);
      if (cursor != null) {
        request = request.queryParam("cursor", cursor);
      }
      JsonPath page = request.when().get(CENSUS).then().statusCode(200).extract().jsonPath();
      List<Map<String, Object>> items = page.getList("items");
      assertTrue(items.size() <= limit);
      all.addAll(items);
      cursor = page.getString("nextCursor");
      assertTrue(++pages < 1000, "the walk ends");
    } while (cursor != null);
    return all;
  }

  private Map<String, Map<String, Object>> mine(List<Map<String, Object>> items) {
    Map<String, Map<String, Object>> mine = new HashMap<>();
    for (Map<String, Object> item : items) {
      String identity = (String) item.get("identity");
      if (REPO.equals(item.get("repository")) && identity.startsWith(image)) {
        mine.put(identity, item);
      }
    }
    return mine;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Long> blobsOf(Map<String, Object> item) {
    return ((List<Map<String, Object>>) item.get("blobs"))
        .stream()
            .collect(
                Collectors.toMap(
                    blob -> (String) blob.get("digest"),
                    blob -> ((Number) blob.get("size")).longValue()));
  }

  private static String name(Map<String, Object> item) {
    return item.get("repository") + "\u0000" + item.get("identity");
  }

  private static Map<String, String> item(String type, String identity) {
    return Map.of("type", type, "repository", REPO, "identity", identity);
  }

  private static String forgetBody(List<Map<String, String>> items) {
    return "{\"items\":["
        + items.stream()
            .map(
                item ->
                    "{\"type\":\""
                        + item.get("type")
                        + "\",\"repository\":\""
                        + item.get("repository")
                        + "\",\"identity\":\""
                        + item.get("identity")
                        + "\"}")
            .collect(Collectors.joining(","))
        + "]}";
  }

  /** One single-manifest image under {@code tag}, aged past the grace window. */
  private String matureImage(String tag) throws Exception {
    imageRows(tag);
    backdate();
    return tag;
  }

  /** One single-manifest image under {@code tag}, as young as a push a moment ago. */
  private String imageRows(String tag) throws Exception {
    byte[] config = bytes(11);
    byte[] layer = bytes(211);
    String configId = store(config);
    String layerId = store(layer);
    byte[] manifest = imageManifest(configId, config.length, layerId, layer.length, tag);
    String digest = store(manifest);
    manifestRow(digest, manifest.length, OciMediaTypes.OCI_MANIFEST_V1);
    tagRow(tag, digest);
    return digest;
  }

  /** Ages every blob, manifest and tag of this case's image by thirty days. */
  private void backdate() throws SQLException {
    Instant at = Instant.now().minus(30, ChronoUnit.DAYS);
    List<String> statements =
        List.of(
            "update oci_manifest set created_at = ? where repository = ? and image_name = ?",
            "update oci_tag set updated_at = ? where repository = ? and image_name = ?");
    try (Connection connection = database.getConnection()) {
      for (String sql : statements) {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
          statement.setObject(1, at.atOffset(ZoneOffset.UTC));
          statement.setString(2, REPO);
          statement.setString(3, image);
          statement.executeUpdate();
        }
      }
      for (OciManifest manifest : manifests.listByImage(REPO, image)) {
        try (PreparedStatement statement =
            connection.prepareStatement("update blob set stored_at = ? where id = ?")) {
          statement.setObject(1, at.atOffset(ZoneOffset.UTC));
          statement.setString(2, manifest.digest);
          statement.executeUpdate();
        }
        String document = new String(blobStore.open(manifest.digest).readAllBytes(), StandardCharsets.UTF_8);
        for (String part : document.split("sha256:")) {
          if (part.length() >= 64 && part.substring(0, 64).matches("[0-9a-f]{64}")) {
            try (PreparedStatement statement =
                connection.prepareStatement("update blob set stored_at = ? where id = ?")) {
              statement.setObject(1, at.atOffset(ZoneOffset.UTC));
              statement.setString(2, part.substring(0, 64));
              statement.executeUpdate();
            }
          }
        }
      }
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private void manifestRow(String digest, long size, String mediaType) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              OciManifest row = new OciManifest();
              row.repository = REPO;
              row.imageName = image;
              row.digest = digest;
              row.mediaType = mediaType;
              row.size = size;
              row.createdAt = Instant.now();
              manifests.persist(row);
            });
  }

  private void tagRow(String tag, String digest) {
    QuarkusTransaction.requiringNew()
        .run(
            () -> {
              OciTag row = new OciTag();
              row.repository = REPO;
              row.imageName = image;
              row.tag = tag;
              row.manifestDigest = digest;
              row.updatedAt = Instant.now();
              tags.persist(row);
            });
  }

  private String store(byte[] bytes) {
    BlobStore.StagedBlob staged = blobStore.stage(new ByteArrayInputStream(bytes), Long.MAX_VALUE);
    blobStore.promote(staged);
    return staged.sha256();
  }

  /** {@code length} bytes unique to this case. */
  private byte[] bytes(int length) {
    byte[] seed = (salt + ":" + length + ":").getBytes(StandardCharsets.UTF_8);
    byte[] bytes = new byte[length];
    for (int i = 0; i < length; i++) {
      bytes[i] = seed[i % seed.length];
    }
    return bytes;
  }

  private static byte[] imageManifest(String config, long configSize, String layer, long layerSize) {
    return imageManifest(config, configSize, layer, layerSize, "");
  }

  /** A real OCI image manifest; {@code note} makes two manifests over the same blobs differ. */
  private static byte[] imageManifest(
      String config, long configSize, String layer, long layerSize, String note) {
    return ("{\"schemaVersion\":2,\"mediaType\":\""
            + OciMediaTypes.OCI_MANIFEST_V1
            + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\","
            + "\"digest\":\"sha256:"
            + config
            + "\",\"size\":"
            + configSize
            + "},\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar+gzip\","
            + "\"digest\":\"sha256:"
            + layer
            + "\",\"size\":"
            + layerSize
            + "}],\"annotations\":{\"note\":\""
            + note
            + "\"}}")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] indexManifest(String child, long childSize) {
    return ("{\"schemaVersion\":2,\"mediaType\":\""
            + OciMediaTypes.OCI_INDEX_V1
            + "\",\"manifests\":[{\"mediaType\":\""
            + OciMediaTypes.OCI_MANIFEST_V1
            + "\",\"digest\":\"sha256:"
            + child
            + "\",\"size\":"
            + childSize
            + "}]}")
        .getBytes(StandardCharsets.UTF_8);
  }
}

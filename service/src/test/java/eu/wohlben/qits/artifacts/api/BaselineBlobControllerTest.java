package eu.wohlben.qits.artifacts.api;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.SuiteBearers;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.specification.RequestSpecification;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The ci-baselines type at the JSON boundary (qits-3013): qits-landing-app's regenerated baselines
 * — PNG screenshots, HTML freezes, the JSON manifest, woff2 fonts — uploaded by a CI run and read
 * back by content id.
 *
 * <p>Content is salted per run: this module has no blob wipe, and an identical body from an earlier
 * run would answer {@code existing: true} on its first upload.
 */
@QuarkusTest
class BaselineBlobControllerTest {

  private static final String BLOBS = "/artifacts/api/repositories/ci-baselines/blobs";

  private static final String RUN = UUID.randomUUID().toString();

  @BeforeEach
  void ensureRepo() {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType(ContentType.JSON)
        .body(Map.of("type", "ci-baselines"))
        .when()
        .put("/artifacts/api/repositories/ci-baselines")
        .then()
        .statusCode(200)
        .body("repository.type", is("ci-baselines"));
  }

  private static RequestSpecification upload(String mediaType, String path, byte[] body) {
    return given()
        .header("Authorization", SuiteBearers.ciRun())
        .contentType(mediaType)
        .headers(ArtifactsTestMedia.baselineHeaders(path))
        .body(body);
  }

  @Test
  void everyBaselineMediaTypeRoundTripsAndASecondIdenticalUploadAnswersExisting() {
    roundTrip("image/png", "shots/page.png", ArtifactsTestMedia.png(64, 32, RUN.hashCode()));
    roundTrip(
        "text/html",
        "freezes/page.html",
        ("<html><body><svg width=\"1\"></svg>" + RUN + "</body></html>")
            .getBytes(StandardCharsets.UTF_8));
    roundTrip(
        "application/json",
        "manifest.json",
        ("{\"run\":\"" + RUN + "\"}").getBytes(StandardCharsets.UTF_8));
    roundTrip("font/woff2", "assets/inter.woff2", ArtifactsTestMedia.woff2(RUN));
  }

  private void roundTrip(String mediaType, String path, byte[] body) {
    String id =
        upload(mediaType, path, body)
            .when()
            .post(BLOBS)
            .then()
            .statusCode(201)
            .body("existing", is(false))
            .extract()
            .path("id");
    upload(mediaType, path, body)
        .when()
        .post(BLOBS)
        .then()
        .statusCode(201)
        .body("id", is(id))
        .body("existing", is(true));

    byte[] served =
        given()
            .header("Authorization", SuiteBearers.operator())
            .when()
            .get(BLOBS + "/" + id)
            .then()
            .statusCode(200)
            .contentType(containsString(mediaType))
            .header("Cache-Control", containsString("immutable"))
            .extract()
            .asByteArray();
    assertArrayEquals(body, served);

    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .get(BLOBS + "?meta.qits.path=" + path)
        .then()
        .statusCode(200)
        .body("records.id", hasItem(id));
  }

  @Test
  void aSixtyFourMebibyteBaselineIsAcceptedAndOneByteMoreIsTheTypeCapsRefusal() throws Exception {
    // The HTTP ceiling (quarkus.http.limits.max-body-size=1088M) is far above the type's 64 MiB
    // cap, so a baseline at the cap is accepted, and one byte over is refused by BlobStore's own
    // cap — a 413 WITH the mapper's message, never the wire's empty one. Streamed, generated on the
    // fly: a 64 MiB array per request (and RestAssured's copies of it) is past a 1 GiB test heap.
    int cap = 64 * 1024 * 1024;
    HttpResponse<String> atCap = streamedJson("big/manifest.json", cap);
    assertEquals(201, atCap.statusCode(), atCap.body());
    HttpResponse<String> overCap = streamedJson("big/manifest-over.json", cap + 1L);
    assertEquals(413, overCap.statusCode(), overCap.body());
    assertTrue(overCap.body().contains("size cap"), overCap.body());
  }

  /**
   * POSTs a {@code size}-byte JSON document — {@code {"run":…,"size":…} padded with spaces — as a CI
   * run, without ever holding it in memory.
   */
  private static HttpResponse<String> streamedJson(String path, long size) throws Exception {
    byte[] head = ("{\"run\":\"" + RUN + "\",\"size\":" + size).getBytes(StandardCharsets.UTF_8);
    InputStream body =
        new InputStream() {
          private long at;

          @Override
          public int read() {
            if (at >= size) {
              return -1;
            }
            long i = at++;
            if (i < head.length) {
              return head[(int) i] & 0xff;
            }
            return i == size - 1 ? '}' : ' ';
          }

          @Override
          public int read(byte[] b, int off, int len) {
            if (at >= size) {
              return -1;
            }
            int n = (int) Math.min(len, size - at);
            for (int k = 0; k < n; k++) {
              b[off + k] = (byte) read();
            }
            return n;
          }
        };
    HttpRequest.Builder request =
        HttpRequest.newBuilder(
                URI.create(
                    RestAssured.baseURI + ":" + RestAssured.port + RestAssured.basePath + BLOBS))
            .header("Authorization", SuiteBearers.ciRun())
            .header("Content-Type", "application/json")
            .POST(
                HttpRequest.BodyPublishers.fromPublisher(
                    HttpRequest.BodyPublishers.ofInputStream(() -> body), size));
    ArtifactsTestMedia.baselineHeaders(path).forEach(request::header);
    try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
      return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
  }

  /**
   * The declared HEAD (qits-3013, {@code headBlob}): what the qits CLI's {@code baselines push}
   * asks before each upload — 404 before, 200 with the GET's type and length after, and no body.
   */
  @Test
  void aHeadAnswersWhetherTheRepositoryHoldsTheBaseline() {
    byte[] png = ArtifactsTestMedia.png(2, 3, RUN.hashCode() ^ 0x4EAD);
    String id = sha256(png);
    given()
        .header("Authorization", SuiteBearers.operator())
        .when()
        .head(BLOBS + "/" + id)
        .then()
        .statusCode(404);
    upload("image/png", "head/" + RUN + ".png", png).when().post(BLOBS).then().statusCode(201);
    byte[] answered =
        given()
            .header("Authorization", SuiteBearers.operator())
            .when()
            .head(BLOBS + "/" + id)
            .then()
            .statusCode(200)
            .header("Content-Type", "image/png")
            .header("Content-Length", Integer.toString(png.length))
            .extract()
            .asByteArray();
    assertArrayEquals(new byte[0], answered, "a HEAD carries no body");
    given().when().head(BLOBS + "/" + id).then().statusCode(401);
  }

  private static String sha256(byte[] bytes) {
    try {
      return java.util.HexFormat.of()
          .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void onlyACiRunUploadsABaseline() {
    given()
        .header("Authorization", SuiteBearers.operator())
        .contentType("application/json")
        .headers(ArtifactsTestMedia.baselineHeaders("refused.json"))
        .body(("{\"refused\":\"" + RUN + "\"}").getBytes(StandardCharsets.UTF_8))
        .when()
        .post(BLOBS)
        .then()
        .statusCode(403);
  }
}

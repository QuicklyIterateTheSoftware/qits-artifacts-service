package eu.wohlben.qits.go;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.SuiteBearers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.vertx.core.json.JsonObject;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The hosted Go modules in this service, end to end (qits-3108): a version published by PUTs of
 * its .mod, .zip and .info at {@code /artifacts/go/go}, read back by the GOPROXY protocol, and its
 * content hash read back where the qits CLI's {@code --if-changed} asks.
 *
 * <p>Absolute paths, because {@code /artifacts/go} is a literal in the library. Every case uses a
 * module of its own: the service suite has no table reset and versions are immutable. Modules sit
 * under {@code qits.localhost}, the prefix this service derives from {@code QITS_DOMAIN} in %test.
 */
@QuarkusTest
class GoRegistryTest {

  private static final AtomicInteger UNIQUE = new AtomicInteger();
  private static final String RUN = Long.toHexString(System.nanoTime());
  private static final String REPO = "go";
  private static final String V1 = "v0.20261128.112701";
  private static final String V2 = "v0.20261204.81632";
  private static final String HASH = "v1:sha256:" + "c".repeat(64);

  @TestHTTPResource("/")
  URL root;

  @BeforeEach
  void ensureRepository() {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType("application/json")
        .body("{\"type\":\"go-modules\"}")
        .when()
        .put("/artifacts/api/repositories/" + REPO)
        .then()
        .statusCode(200);
  }

  @Test
  void aVersionPublishesAndResolvesByTheGoproxyProtocol() {
    String module = module();
    String info = "{\"Version\":\"" + V1 + "\",\"Time\":\"2026-11-28T11:27:01Z\"}";
    try (GoClient go = client()) {
      assertEquals(201, go.put(REPO, module + "/@v/" + V1 + ".mod", TinyModule.goMod(module)).statusCode());
      HttpResponse<String> zip =
          go.put(REPO, module + "/@v/" + V1 + ".zip", TinyModule.zip(module, V1),
              "X-Artifacts-Content-Hash", HASH);
      assertEquals(201, zip.statusCode(), zip.body());
      assertEquals(201, go.put(REPO, module + "/@v/" + V1 + ".info", bytes(info)).statusCode());

      assertEquals(V1 + "\n", go.getText(REPO, module + "/@v/list").body());
      assertEquals(info, go.getText(REPO, module + "/@v/" + V1 + ".info").body());
      assertArrayEquals(TinyModule.goMod(module), go.get(REPO, module + "/@v/" + V1 + ".mod").body());
      HttpResponse<byte[]> served = go.get(REPO, module + "/@v/" + V1 + ".zip");
      assertEquals(200, served.statusCode());
      assertArrayEquals(TinyModule.zip(module, V1), served.body());
      assertEquals(info, go.getText(REPO, module + "/@latest").body());
    }

    JsonObject newest = contentHash(module, "newest");
    assertEquals("go", newest.getString("ecosystem"));
    assertEquals(module, newest.getString("name"));
    assertEquals(V1, newest.getString("version"));
    assertEquals(HASH, newest.getString("contentHash"));
  }

  @Test
  void theNewestContentHashFollowsSemverAndAVersionWithoutAZipIsNotPublished() {
    String module = module();
    try (GoClient go = client()) {
      publish(go, module, V2);
      publish(go, module, V1);
      // Only the .mod of a third version: not published, so neither listed nor newest.
      assertEquals(
          201, go.put(REPO, module + "/@v/v0.20261205.1.mod", TinyModule.goMod(module)).statusCode());

      assertEquals(V1 + "\n" + V2 + "\n", go.getText(REPO, module + "/@v/list").body());
    }
    JsonObject newest = contentHash(module, "newest");
    assertEquals(V2, newest.getString("version"));
    assertEquals(null, newest.getValue("contentHash"), "published without the header");
    assertEquals(V1, contentHash(module, V1).getString("version"));
    given().when().get("/artifacts/content-hashes/go/" + module + "/-/v0.20261205.1").then().statusCode(404);
    given().when().get("/artifacts/content-hashes/go/qits.localhost/never-published/-/newest").then().statusCode(404);
  }

  @Test
  void aModuleOutsideThePlatformPrefixIsRefused() {
    String module = "example.com/" + RUN + "/outside";
    try (GoClient go = client()) {
      HttpResponse<String> refused =
          go.put(REPO, module + "/@v/" + V1 + ".mod", TinyModule.goMod(module));
      assertEquals(403, refused.statusCode(), refused.body());
      assertTrue(refused.body().contains("qits.localhost"), refused.body());
    }
  }

  @Test
  void aPublishedFileIsImmutable() {
    String module = module();
    try (GoClient go = client()) {
      publish(go, module, V1);
      HttpResponse<String> again =
          go.put(REPO, module + "/@v/" + V1 + ".mod",
              (new String(TinyModule.goMod(module), StandardCharsets.UTF_8) + "// changed\n")
                  .getBytes(StandardCharsets.UTF_8));
      assertEquals(403, again.statusCode(), again.body());
    }
  }

  // --- fixture ---------------------------------------------------------------------------------

  private static String module() {
    return "qits.localhost/e2e-" + RUN + "-" + UNIQUE.incrementAndGet();
  }

  private static void publish(GoClient go, String module, String version) {
    assertEquals(201, go.put(REPO, module + "/@v/" + version + ".mod", TinyModule.goMod(module)).statusCode());
    assertEquals(201, go.put(REPO, module + "/@v/" + version + ".zip", TinyModule.zip(module, version)).statusCode());
  }

  private static JsonObject contentHash(String module, String version) {
    return new JsonObject(
        given()
            .when()
            .get("/artifacts/content-hashes/go/" + module + "/-/" + version)
            .then()
            .statusCode(200)
            .extract()
            .asString());
  }

  private GoClient client() {
    return new GoClient(URI.create(root.toString()));
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}

package eu.wohlben.qits.docs;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.SuiteBearers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.net.URI;
import java.net.URL;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The bundle cap, {@code qits.artifacts.docs.max-bundle-size}, on the uncompressed running total.
 *
 * <p>Asserted by lowering the cap, as {@code DaemonBinaryCapTest} does. A separate class because a
 * {@code @TestProfile} is per class.
 *
 * <p>qits-3246: the 413 used to name the budget left for the last file ("size cap of 26319 bytes"),
 * which reads as a cap nobody set. It must name the bundle cap.
 */
@QuarkusTest
@TestProfile(DocsBundleCapTest.TinyCap.class)
class DocsBundleCapTest {

  private static final AtomicInteger UNIQUE = new AtomicInteger();

  /** Two 600-byte files fit alone but not together. */
  public static class TinyCap implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      return Map.of("qits.artifacts.docs.max-bundle-size", "1K");
    }
  }

  @TestHTTPResource("/")
  URL root;

  @BeforeEach
  void ensureRepository() {
    given()
        .header("Authorization", SuiteBearers.platform())
        .contentType("application/json")
        .body("{\"type\":\"docs\"}")
        .when()
        .put("/artifacts/api/repositories/docs")
        .then()
        .statusCode(200);
  }

  private static byte[] bytes(int size, int seed) {
    byte[] content = new byte[size];
    for (int i = 0; i < size; i++) {
      content[i] = (byte) ((i * 31 + seed) % 251);
    }
    return content;
  }

  @Test
  void aBundleOverTheCapIsRefusedNamingTheBundleCap() {
    String site = "@routes/cap-" + UNIQUE.incrementAndGet() + "-" + System.nanoTime();
    byte[] bundle =
        new TinyBundle().file("a.html", bytes(600, 1)).file("b.html", bytes(600, 2)).toTarGz();
    try (DocsClient client = new DocsClient(URI.create(root.toString()))) {
      HttpResponse<String> refused = client.publish(site, "1.0.0", bundle);
      assertEquals(413, refused.statusCode(), refused.body());
      // The bundle cap (1K = 1024 bytes), not what was left of it for b.html (424 bytes).
      assertTrue(refused.body().contains("docs bundle cap of 1024 bytes"), refused.body());
      assertTrue(refused.body().contains("'b.html'"), refused.body());

      // Nothing was published, so the version is still free.
      assertEquals(404, client.version(site, "1.0.0").statusCode());
    }
  }

  @Test
  void aBundleUnderTheCapStillPublishes() {
    String site = "@routes/cap-" + UNIQUE.incrementAndGet() + "-" + System.nanoTime();
    byte[] bundle = new TinyBundle().file("a.html", bytes(600, 3)).toTarGz();
    try (DocsClient client = new DocsClient(URI.create(root.toString()))) {
      HttpResponse<String> published = client.publish(site, "1.0.0", bundle);
      assertEquals(201, published.statusCode(), published.body());
    }
  }
}

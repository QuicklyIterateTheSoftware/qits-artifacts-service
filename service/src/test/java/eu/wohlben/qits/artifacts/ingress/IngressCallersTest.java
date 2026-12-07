package eu.wohlben.qits.artifacts.ingress;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Every real caller of qits-artifacts, in the credential form it sends today, through the gate
 * (qits-3260), on the plain port (where the edge proxies) and on 443 (where a caller lands after
 * the cutover). Writes and reads end on real routes, so "the gate let it pass" and "the route
 * answered" are both proven. The forms are read from the callers' code:
 *
 * <ul>
 *   <li>A CI run (qits-ci's {@code CiSlotSpecs.runEnv}, {@code CiSlotSettings}): the run's {@code
 *       qits_tok_} as {@code Authorization: Bearer} (the {@code -gs} Maven header, npm's {@code
 *       _authToken}, Go's {@code GOAUTH}, buildkit's {@code HTTP_AUTH_TOKEN} for a tarball {@code
 *       ADD}), as the password of Basic with the run's subject (each repository's {@code
 *       .qits-maven-settings.xml}), and as docker's login {@code token:qits_tok_…} at the {@code
 *       /token} realm (buildkit's image push and pull).
 *   <li>An image build's Maven stage and {@code go mod download}: the commissioned client id and
 *       secret as Basic, spent at idp. The platform host's and the targets' dockerd log in the same
 *       way at the realm.
 *   <li>The services (qits-ci's pin and presence reads, qits-orchestrator's GC, qits-maintenance,
 *       qits-deployments' purge, qits-docs, qits-containers, the bootstrap): their {@code
 *       qits:system} client-credentials JWT.
 *   <li>The {@code qits} CLI in an agent container: a {@code qits_tok_}; on a workstation, a
 *       person's JWT.
 *   <li>The landing app: a person's JWT from the landing origin, with CORS. Its docs reader shows a
 *       page's images from {@code /artifacts/docs/…}, which the browser loads with the {@code
 *       qits-session} cookie alone; a person opens swagger-ui the same way.
 *   <li>The edge, until the cutover: any of the above as {@code Authorization: Bearer <JWT>} on
 *       8080.
 *   <li>The deployer's probe: no credential, on health only.
 * </ul>
 */
@QuarkusTest
@TestProfile(DirectIngressProfile.class)
class IngressCallersTest {

  private static final String HOST = DirectIngressProfile.HOST;

  private static final String LANDING = "https://qits." + DirectIngressProfile.DOMAIN;

  private static final String RUN_TOKEN = "qits_tok_ci-run-0001";

  private static final String PERSON_TOKEN = "qits_tok_person-0001";

  private static final String SESSION = "qits-session=session-0001";

  MockIdp idp;

  @Inject Vertx vertx;

  @TestHTTPResource("/")
  URL plain;

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  record Answer(int status, byte[] body, MultiMap headers) {
    String text() {
      return new String(body, StandardCharsets.UTF_8);
    }
  }

  /**
   * A fresh idp, and the hosted roots the callers write into, ensured by a platform service through
   * the gate the way a deployment ensures them.
   */
  @BeforeEach
  void freshIdpAndRoots() throws Exception {
    idp.reset();
    Map<String, String> roots =
        Map.of(
            "qits", "oci-images",
            "maven", "maven-packages",
            "docs", "docs");
    for (Map.Entry<String, String> root : roots.entrySet()) {
      Map<String, String> headers = auth("Bearer " + systemJwt());
      headers.put("Content-Type", "application/json");
      Answer ensured =
          send(
              false,
              HttpMethod.PUT,
              "/artifacts/api/repositories/" + root.getKey(),
              headers,
              ("{\"type\":\"" + root.getValue() + "\"}").getBytes(StandardCharsets.UTF_8));
      assertTrue(ensured.status() / 100 == 2, root.getKey() + ": " + ensured.text());
    }
  }

  @Test
  void aCiRunDeploysMavenWithItsTokenAndEveryReaderReadsIt() throws Exception {
    stubIntrospection(RUN_TOKEN, "qits:ci-run");
    for (boolean ssl : new boolean[] {false, true}) {
      String id = UUID.randomUUID().toString().substring(0, 8);
      String path =
          "/artifacts/maven/maven/eu/wohlben/callers/c-" + id + "/1.0.0/c-" + id + "-1.0.0.pom";
      byte[] pom = ("<project><artifactId>c-" + id + "</artifactId></project>").getBytes();
      // The -gs settings file's header: the run's token as a bearer.
      Answer deploy = send(ssl, HttpMethod.PUT, path, auth("Bearer " + RUN_TOKEN), pom);
      assertTrue(
          deploy.status() / 100 == 2, port(ssl) + ": " + deploy.status() + " " + deploy.text());
      // The repository's own settings file: Basic, the run's subject and its token.
      Answer basic = send(ssl, HttpMethod.GET, path, auth(basic("ci-run:" + RUN_TOKEN)), null);
      assertEquals(200, basic.status(), port(ssl));
      assertArrayEquals(pom, basic.body(), port(ssl));
      // A service's qits:system bearer (qits-ci's image pins read the hosted Maven repository).
      Answer system = send(ssl, HttpMethod.GET, path, auth("Bearer " + systemJwt()), null);
      assertEquals(200, system.status(), port(ssl));
    }
  }

  @Test
  void anImageBuildReadsWithTheClientPair() throws Exception {
    stubIntrospection(RUN_TOKEN, "qits:ci-run");
    String grant = idp.token().audience("qits-platform").groups("qits:system").mint();
    idp.service().stub("POST", "/idp/token", Map.of("access_token", grant, "expires_in", 300));
    for (boolean ssl : new boolean[] {false, true}) {
      String id = UUID.randomUUID().toString().substring(0, 8);
      String path =
          "/artifacts/maven/maven/eu/wohlben/callers/b-" + id + "/1.0.0/b-" + id + "-1.0.0.pom";
      byte[] pom = ("<project><artifactId>b-" + id + "</artifactId></project>").getBytes();
      Answer deploy = send(ssl, HttpMethod.PUT, path, auth("Bearer " + RUN_TOKEN), pom);
      assertTrue(deploy.status() / 100 == 2, port(ssl) + ": " + deploy.text());
      Answer read =
          send(ssl, HttpMethod.GET, path, auth(basic("dev-qits-ci-build:build-secret")), null);
      assertEquals(200, read.status(), port(ssl));
      assertArrayEquals(pom, read.body(), port(ssl));
    }
  }

  @Test
  void aCiRunPushesAnImageBlobThroughTheRealm() throws Exception {
    stubIntrospection(RUN_TOKEN, "qits:ci-run");
    for (boolean ssl : new boolean[] {false, true}) {
      String name = "qits/callers-" + UUID.randomUUID().toString().substring(0, 8);
      Answer token =
          send(
              ssl,
              HttpMethod.GET,
              "/token?service=" + HOST + "&scope=repository:" + name + ":push,pull",
              auth(basic("token:" + RUN_TOKEN)),
              null);
      assertEquals(200, token.status(), port(ssl) + ": " + token.text());
      String bearer = "Bearer " + new JsonObject(token.text()).getString("token");
      Answer start =
          send(ssl, HttpMethod.POST, "/v2/" + name + "/blobs/uploads/", auth(bearer), new byte[0]);
      assertEquals(202, start.status(), port(ssl) + ": " + start.text());
      String location = start.headers().get("Location");
      assertNotNull(location, port(ssl));
      URI upload = URI.create(location);
      String uploadPath =
          upload.getRawPath()
              + (upload.getRawQuery() == null ? "?" : "?" + upload.getRawQuery() + "&");
      byte[] blob = ("layer of " + name).getBytes(StandardCharsets.UTF_8);
      String digest = "sha256:" + sha256(blob);
      Map<String, String> headers = auth(bearer);
      headers.put("Content-Type", "application/octet-stream");
      // The body goes through the gate: the gate hands the request on as paused as it came.
      Answer done = send(ssl, HttpMethod.PUT, uploadPath + "digest=" + digest, headers, blob);
      assertEquals(201, done.status(), port(ssl) + ": " + done.text());
      Answer head =
          send(ssl, HttpMethod.HEAD, "/v2/" + name + "/blobs/" + digest, auth(bearer), null);
      assertEquals(200, head.status(), port(ssl));
    }
  }

  @Test
  void servicesReadWithTheirSystemBearer() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      Map<String, String> system = auth("Bearer " + systemJwt());
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/artifacts/api/repositories", system, null).status());
      // qits-docs-service's catalog read.
      assertEquals(200, send(ssl, HttpMethod.GET, "/artifacts/docs/docs", system, null).status());
      // qits-ci's presence read: the route answers, the gate let it through.
      Answer presence =
          send(ssl, HttpMethod.HEAD, "/v2/qits/no-such-image/manifests/1.0.0", system, null);
      assertEquals(404, presence.status(), port(ssl));
    }
  }

  @Test
  void theCliReadsWithACommissionedToken() throws Exception {
    stubIntrospection(PERSON_TOKEN, "qits:agent");
    for (boolean ssl : new boolean[] {false, true}) {
      Answer read =
          send(
              ssl,
              HttpMethod.GET,
              "/artifacts/api/repositories",
              auth("Bearer " + PERSON_TOKEN),
              null);
      assertEquals(200, read.status(), port(ssl));
    }
  }

  @Test
  void theLandingPageReadsTheApiWithAPersonsJwt() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      Map<String, String> preflight = new LinkedHashMap<>();
      preflight.put("Origin", LANDING);
      preflight.put("Access-Control-Request-Method", "GET");
      preflight.put("Access-Control-Request-Headers", "authorization");
      Answer options =
          send(ssl, HttpMethod.OPTIONS, "/artifacts/api/repositories", preflight, null);
      assertEquals(204, options.status(), port(ssl));
      assertEquals(LANDING, options.headers().get("Access-Control-Allow-Origin"), port(ssl));
      Map<String, String> headers = auth("Bearer " + personJwt());
      headers.put("Origin", LANDING);
      Answer read = send(ssl, HttpMethod.GET, "/artifacts/api/repositories", headers, null);
      assertEquals(200, read.status(), port(ssl));
      assertEquals(LANDING, read.headers().get("Access-Control-Allow-Origin"), port(ssl));
      assertEquals("true", read.headers().get("Access-Control-Allow-Credentials"), port(ssl));
    }
  }

  @Test
  void aSignedInBrowserReadsSwaggerAndDocsFilesWithItsCookie() throws Exception {
    idp.service()
        .stub(
            "POST",
            "/idp/api/sessions/introspect",
            Map.of(
                "userId",
                "0190b6a0-0000-7000-8000-000000000001",
                "expiresAt",
                Instant.now().plusSeconds(3600).toString()));
    for (boolean ssl : new boolean[] {false, true}) {
      Map<String, String> cookie = new LinkedHashMap<>();
      cookie.put("Cookie", SESSION);
      assertEquals(200, send(ssl, HttpMethod.GET, "/artifacts/q/openapi", cookie, null).status());
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/artifacts/q/swagger-ui/", cookie, null).status());
      // A docs page's image: the route answers (no such bundle here), the gate let it through.
      String image = "/artifacts/docs/docs/callers-site/-/1.0.0/images/shot.png";
      assertEquals(404, send(ssl, HttpMethod.GET, image, cookie, null).status(), port(ssl));
      assertEquals(401, send(ssl, HttpMethod.GET, image, Map.of(), null).status(), port(ssl));
      // The API is no session path: the landing app sends a bearer there.
      assertEquals(
          401, send(ssl, HttpMethod.GET, "/artifacts/api/repositories", cookie, null).status());
      // A session opens no publish: PublishGuard refuses a write with no bearer.
      Map<String, String> write = new LinkedHashMap<>(cookie);
      write.put("Origin", LANDING);
      Answer publish =
          send(
              ssl, HttpMethod.PUT, "/artifacts/docs/docs/callers-site/-/1.0.0", write, new byte[1]);
      assertEquals(401, publish.status(), port(ssl) + ": " + publish.text());
    }
  }

  @Test
  void onlyHealthIsAnonymous() throws Exception {
    for (boolean ssl : new boolean[] {false, true}) {
      assertEquals(
          200, send(ssl, HttpMethod.GET, "/artifacts/q/health/ready", Map.of(), null).status());
      Answer v2 = send(ssl, HttpMethod.GET, "/v2/", Map.of(), null);
      assertEquals(401, v2.status(), port(ssl));
      assertTrue(
          v2.headers()
              .getAll("WWW-Authenticate")
              .get(0)
              .startsWith("Bearer realm=\"https://" + HOST),
          port(ssl) + ": " + v2.headers().getAll("WWW-Authenticate"));
      assertEquals(
          401,
          send(ssl, HttpMethod.GET, "/artifacts/maven/maven/eu/wohlben/x/1/x-1.pom", Map.of(), null)
              .status());
      assertEquals(
          401, send(ssl, HttpMethod.GET, "/artifacts/api/repositories", Map.of(), null).status());
    }
  }

  @Test
  void aTlsRequestForAnotherNameIs421() throws Exception {
    assertEquals(
        421,
        send(
                true,
                HttpMethod.GET,
                "/artifacts/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
    assertEquals(
        200,
        send(
                false,
                HttpMethod.GET,
                "/artifacts/q/health/ready",
                Map.of(),
                null,
                "mirror.qits.example.test")
            .status());
  }

  private void stubIntrospection(String token, String role) {
    String jwt = idp.token().audience("qits-platform").groups(role).mint();
    idp.service()
        .stub("POST", "/idp/api/tokens/introspect", Map.of("accessToken", jwt, "expiresIn", 300));
  }

  private String systemJwt() {
    return idp.token().audience("qits-platform").groups("qits:system").mint();
  }

  private String personJwt() {
    return idp.token().audience("qits-platform").groups("qits:admin").mint();
  }

  private static Map<String, String> auth(String authorization) {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Authorization", authorization);
    return headers;
  }

  private static String port(boolean ssl) {
    return ssl ? "443" : "8080";
  }

  private Answer send(
      boolean ssl, HttpMethod method, String path, Map<String, String> headers, byte[] body)
      throws Exception {
    return send(ssl, method, path, headers, body, HOST);
  }

  private Answer send(
      boolean ssl,
      HttpMethod method,
      String path,
      Map<String, String> headers,
      byte[] body,
      String host)
      throws Exception {
    URL base = ssl ? tls : plain;
    HttpClient client =
        vertx.createHttpClient(
            new HttpClientOptions()
                .setSsl(ssl)
                .setTrustAll(true)
                .setVerifyHost(false)
                .setKeepAlive(false));
    try {
      RequestOptions options =
          new RequestOptions()
              .setMethod(method)
              .setServer(SocketAddress.inetSocketAddress(base.getPort(), base.getHost()))
              .setHost(host)
              .setPort(base.getPort())
              .setURI(path);
      headers.forEach(options::putHeader);
      return client
          .request(options)
          .compose(
              request ->
                  (body == null ? request.send() : request.send(Buffer.buffer(body)))
                      .compose(
                          response ->
                              response
                                  .body()
                                  .map(
                                      bytes ->
                                          new Answer(
                                              response.statusCode(),
                                              bytes.getBytes(),
                                              response.headers()))))
          .toCompletionStage()
          .toCompletableFuture()
          .get(30, TimeUnit.SECONDS);
    } finally {
      client.close();
    }
  }

  private static String basic(String pair) {
    return "Basic " + Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8));
  }

  private static String sha256(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }
}

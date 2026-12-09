package eu.wohlben.qits.artifacts.ingress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.PackagedProcessIT;
import eu.wohlben.qits.servicemock.idp.MockIdp;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusIntegrationTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.Test;

/**
 * qits-3558: pulls of a large layer over the service's own TLS listener, by fast, slow and aborting
 * clients at once, through the gate and the real registry route, against the packaged process with
 * the live memory caps (docker/entrypoint.sh). Under {@code -Dnative} that is the binary
 * qits-artifacts ships, which is where the defect showed: its event loops encrypt more slowly, the
 * blob sender's writes waited for them unseen, and the heap filled until a TLS record broke.
 * Every fast client must get the whole blob, and the process's resident set must stay bounded.
 */
@QuarkusIntegrationTest
@TestProfile(BlobPullUnderLoadIT.Direct.class)
class BlobPullUnderLoadIT {

  /**
   * This test's own idp for the gate. The shared one records what the story tests' process asks
   * it, and this process's key reads must not show up there.
   */
  private static MockIdp ownIdp;

  private static synchronized MockIdp idp() {
    if (ownIdp == null) {
      ownIdp = MockIdp.start();
    }
    return ownIdp;
  }

  /** The password of the test root's trust store; it guards nothing. */
  private static final String ROOTS_PASSWORD = "test-roots";

  /** The packaged-process profile, with direct ingress on: TLS on 443 and the gate. */
  public static class Direct implements QuarkusTestProfile {
    @Override
    public Map<String, String> getConfigOverrides() {
      Map<String, String> overrides =
          new LinkedHashMap<>(new PackagedProcessIT.TargetDirState().getConfigOverrides());
      MockIdp idp = idp();
      Path roots;
      try {
        TlsFiles files =
            new TlsFiles(Files.createDirectories(Path.of("target", "load-it-tls")));
        files.write(1);
        roots = Files.createDirectories(Path.of("target", "load-it-tls")).resolve("roots.p12");
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("test-root", TestCa.ROOT);
        try (OutputStream out = Files.newOutputStream(roots)) {
          store.store(out, ROOTS_PASSWORD.toCharArray());
        }
        overrides.put("QITS_TLS_CERT_FILE", files.cert.toAbsolutePath().toString());
        overrides.put("QITS_TLS_KEY_FILE", files.key.toAbsolutePath().toString());
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      overrides.put("QITS_SERVED_HOSTS", DirectIngressProfile.HOST);
      overrides.put("QITS_DOMAIN", DirectIngressProfile.DOMAIN);
      overrides.put("QITS_RESOURCE_IDP_CLIENT_ID", "dev-qits-artifacts");
      overrides.put("QITS_RESOURCE_IDP_CLIENT_SECRET", "artifacts-secret");
      overrides.put("qits.ingress.idp.url", idp.baseUrl());
      overrides.put("qits.ingress.idp.issuer", idp.issuer());
      overrides.put(
          "quarkus.oidc.public-key",
          java.util.Base64.getEncoder().encodeToString(idp.publicKey().getEncoded()));
      overrides.put("quarkus.oidc.token.issuer", idp.issuer());
      overrides.put("qits.auth.machine.required", "true");
      // The live caps (docker/entrypoint.sh).
      // qits-certificates-client (qits-3258) checks the deployer's files against the JDK's trust
      // store, and a packaged process cannot select a test bean: the process trusts the test root
      // as its JDK trust store, and never fetches, which this test does not need.
      overrides.put("qits.certificates.client.enabled", "false");
      overrides.put(
          "quarkus.test.arg-line",
          "-Xmx1024m -XX:MaxDirectMemorySize=768m -Dio.netty.maxDirectMemory=805306368"
              + " -Djavax.net.ssl.trustStore="
              + roots.toAbsolutePath()
              + " -Djavax.net.ssl.trustStoreType=PKCS12 -Djavax.net.ssl.trustStorePassword="
              + ROOTS_PASSWORD);
      return overrides;
    }
  }

  @TestHTTPResource(value = "/", tls = true)
  URL tls;

  @TestHTTPResource("/")
  URL plain;

  /**
   * The TLS port the process took. A launched process with a random TLS port tells it only in its
   * start line, so it is read from there.
   */
  URL tlsUrl() {
    try {
      java.util.regex.Matcher port =
          java.util.regex.Pattern.compile("https://[^:]+:(\\d+)")
              .matcher(Files.readString(Path.of("target", "quarkus.log")));
      String last = null;
      while (port.find()) {
        last = port.group(1);
      }
      return last == null ? tls : new URL("https://localhost:" + last + "/");
    } catch (IOException e) {
      return tls;
    }
  }

  URL plainUrl() {
    return plain;
  }

  private static long usedMemory() {
    return rss();
  }

  private static long settledMemory() throws InterruptedException {
    Thread.sleep(3000);
    return rss();
  }

  /** The resident set of the launched qits-artifacts process. */
  private static long rss() {
    try (Stream<Path> processes = Files.list(Path.of("/proc"))) {
      return processes
          .filter(p -> p.getFileName().toString().matches("\\d+"))
          .filter(BlobPullUnderLoadIT::isTheService)
          .mapToLong(BlobPullUnderLoadIT::residentBytes)
          .max()
          .orElse(0);
    } catch (IOException e) {
      return 0;
    }
  }

  private static boolean isTheService(Path process) {
    try {
      String cmdline =
          new String(Files.readAllBytes(process.resolve("cmdline")), StandardCharsets.UTF_8);
      return cmdline.contains("target/qits-artifacts") || cmdline.contains("quarkus-run.jar");
    } catch (IOException e) {
      return false;
    }
  }

  private static long residentBytes(Path process) {
    try {
      for (String line : Files.readAllLines(process.resolve("status"))) {
        if (line.startsWith("VmRSS:")) {
          return Long.parseLong(line.replaceAll("\\D", "")) * 1024;
        }
      }
    } catch (IOException | RuntimeException e) {
      return 0;
    }
    return 0;
  }

  private static final int BLOB = 192 << 20;

  @Test
  void pullsOverTlsHoldBoundedMemory() throws Exception {
    MockIdp idp = idp();
    String system = "Bearer " + idp.token().audience("qits-platform").groups("qits:system").mint();
    String name = "qits/load-" + System.nanoTime();
    ensureRoot(system);
    String digest =
        push("Bearer " + idp.token().audience("qits-platform").groups("qits:ci-run").mint(), name);
    String path = "/v2/" + name + "/blobs/" + digest;

    SSLContext tls = SSLContext.getInstance("TLS");
    tls.init(null, new TrustManager[] {new TrustAll()}, new SecureRandom());

    long baseline = settledMemory();
        long peak = 0;
    for (int round = 0; round < 3; round++) {
      ConcurrentLinkedQueue<Throwable> failures = new ConcurrentLinkedQueue<>();
      CountDownLatch stopSlow = new CountDownLatch(1);
      List<Thread> clients = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        clients.add(run("fast-" + i, failures, () -> readAll(tls, path, system, digest)));
      }
      for (int i = 0; i < 4; i++) {
        clients.add(run("slow-" + i, failures, () -> readSlowly(tls, path, system, stopSlow)));
      }
      for (int i = 0; i < 3; i++) {
        clients.add(
            run(
                "abort-" + i,
                failures,
                () -> {
                  for (int n = 0; n < 4; n++) {
                    readAndHangUp(tls, path, system, 2 << 20);
                  }
                }));
      }
      long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
      while (System.nanoTime() < until) {
        peak = Math.max(peak, usedMemory());
        Thread.sleep(250);
      }
      stopSlow.countDown();
      for (Thread client : clients) {
        client.join(Duration.ofSeconds(180).toMillis());
        assertTrue(!client.isAlive(), client.getName() + " did not finish");
      }
      long settled = settledMemory();
      assertTrue(failures.isEmpty(), "clients failed: " + failures);
    }
    // Before qits-3558 the native process went past 2 GiB here and clients saw bad_record_mac. A
    // resident set never shrinks much (the collector and Netty's pools keep what they took), so the
    // bound is on the peak, with room for both.
    assertTrue(
        peak - baseline < (384 << 20),
        "pulls held " + ((peak - baseline) >> 20) + " MiB at their peak");
  }

  // --- the pulls -----------------------------------------------------------------------------

  private void readAll(SSLContext tls, String path, String auth, String digest) throws Exception {
    try (SSLSocket socket = open(tls)) {
      InputStream in = request(socket, path, auth);
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[256 * 1024];
      long got = 0;
      int n;
      while (got < BLOB && (n = in.read(buffer)) > 0) {
        sha.update(buffer, 0, n);
        got += n;
      }
      assertEquals(BLOB, got, "the whole blob arrived");
      assertEquals(digest, "sha256:" + HexFormat.of().formatHex(sha.digest()));
    }
  }

  private void readSlowly(SSLContext tls, String path, String auth, CountDownLatch stop)
      throws Exception {
    try (SSLSocket socket = open(tls)) {
      InputStream in = request(socket, path, auth);
      byte[] buffer = new byte[16 * 1024];
      long got = 0;
      while (stop.getCount() > 0) {
        int n = in.read(buffer);
        if (n < 0) {
          throw new IOException("the body ended after " + got + " bytes");
        }
        got += n;
        Thread.sleep(5);
      }
    }
  }

  private void readAndHangUp(SSLContext tls, String path, String auth, int bytes)
      throws Exception {
    try (SSLSocket socket = open(tls)) {
      InputStream in = request(socket, path, auth);
      byte[] buffer = new byte[64 * 1024];
      long got = 0;
      while (got < bytes) {
        int n = in.read(buffer);
        if (n < 0) {
          throw new IOException("the body ended after " + got + " bytes");
        }
        got += n;
      }
    }
  }

  private SSLSocket open(SSLContext tls) throws IOException {
    SSLSocket socket = (SSLSocket) tls.getSocketFactory().createSocket();
    socket.setReceiveBufferSize(64 * 1024);
    socket.connect(new InetSocketAddress(tlsUrl().getHost(), tlsUrl().getPort()), 5000);
    socket.setSoTimeout(120_000);
    return socket;
  }

  private static InputStream request(Socket socket, String path, String auth) throws IOException {
    OutputStream out = socket.getOutputStream();
    out.write(
        ("GET "
                + path
                + " HTTP/1.1\r\nHost: "
                + DirectIngressProfile.HOST
                + "\r\nAuthorization: "
                + auth
                + "\r\n\r\n")
            .getBytes(StandardCharsets.US_ASCII));
    out.flush();
    InputStream in = socket.getInputStream();
    StringBuilder head = new StringBuilder();
    while (!head.toString().endsWith("\r\n\r\n")) {
      int b = in.read();
      if (b < 0) {
        throw new IOException("connection ended in the head: " + head);
      }
      head.append((char) b);
    }
    if (!head.toString().startsWith("HTTP/1.1 200")) {
      throw new IOException("not a 200: " + head);
    }
    return in;
  }

  // --- the push, over plain HTTP to keep it quick ---------------------------------------------

  private void ensureRoot(String system) throws Exception {
    java.net.http.HttpResponse<String> put =
        http()
            .send(
                java.net.http.HttpRequest.newBuilder(plain("/artifacts/api/repositories/qits"))
                    .header("Authorization", system)
                    .header("Content-Type", "application/json")
                    .PUT(
                        java.net.http.HttpRequest.BodyPublishers.ofString(
                            "{\"type\":\"oci-images\"}"))
                    .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    assertTrue(put.statusCode() / 100 == 2, put.statusCode() + " " + put.body());
  }

  private String push(String system, String name) throws Exception {
    MessageDigest sha = MessageDigest.getInstance("SHA-256");
    byte[] block = new byte[1 << 20];
    new SecureRandom().nextBytes(block);
    for (int i = 0; i < BLOB / block.length; i++) {
      sha.update(block);
    }
    String digest = "sha256:" + HexFormat.of().formatHex(sha.digest());
    java.net.http.HttpResponse<String> start =
        http()
            .send(
                java.net.http.HttpRequest.newBuilder(plain("/v2/" + name + "/blobs/uploads/"))
                    .header("Authorization", system)
                    .POST(java.net.http.HttpRequest.BodyPublishers.noBody())
                    .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    assertEquals(202, start.statusCode(), start.body());
    String location = start.headers().firstValue("Location").orElseThrow();
    String sep = location.contains("?") ? "&" : "?";
    java.net.http.HttpResponse<String> done =
        http()
            .send(
                java.net.http.HttpRequest.newBuilder(plain(location + sep + "digest=" + digest))
                    .header("Authorization", system)
                    .header("Content-Type", "application/octet-stream")
                    .PUT(
                        java.net.http.HttpRequest.BodyPublishers.ofInputStream(
                            () -> new Repeating(block, BLOB)))
                    .build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    assertEquals(201, done.statusCode(), done.body());
    return digest;
  }

  private java.net.URI plain(String path) {
    String base = plainUrl().toString().replaceAll("/$", "");
    return java.net.URI.create(path.startsWith("http") ? path : base + path);
  }

  private static java.net.http.HttpClient http() {
    return java.net.http.HttpClient.newBuilder()
        .version(java.net.http.HttpClient.Version.HTTP_1_1)
        .build();
  }

  /** One block, again and again, to {@code size} bytes. */
  private static final class Repeating extends InputStream {
    private final byte[] block;
    private final long size;
    private long position;

    Repeating(byte[] block, long size) {
      this.block = block;
      this.size = size;
    }

    @Override
    public int read() {
      return position < size ? block[(int) (position++ % block.length)] & 0xff : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (position >= size) {
        return -1;
      }
      int at = (int) (position % block.length);
      int n = (int) Math.min(Math.min(len, block.length - at), size - position);
      System.arraycopy(block, at, b, off, n);
      position += n;
      return n;
    }
  }

  private static Thread run(String name, ConcurrentLinkedQueue<Throwable> failures, Body body) {
    Thread thread =
        new Thread(
            () -> {
              try {
                body.run();
              } catch (Throwable t) {
                failures.add(new AssertionError(name + ": " + t, t));
              }
            },
            name);
    thread.start();
    return thread;
  }

  private interface Body {
    void run() throws Exception;
  }

  private static final class TrustAll implements X509TrustManager {
    @Override
    public void checkClientTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public void checkServerTrusted(X509Certificate[] chain, String authType) {}

    @Override
    public X509Certificate[] getAcceptedIssuers() {
      return new X509Certificate[0];
    }
  }
}

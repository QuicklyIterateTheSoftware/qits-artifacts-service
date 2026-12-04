package eu.wohlben.qits.go;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

/**
 * A synthetic GOPROXY client: GET, HEAD and PUT on raw paths. The suite may not assume the go
 * toolchain is installed and has no network, so the protocol round trip is proved with this.
 * Paths are sent as written, as the go command sends them.
 */
public final class GoClient implements AutoCloseable {

  private final URI base;
  private final HttpClient http =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

  public GoClient(URI base) {
    this.base = base;
  }

  @Override
  public void close() {
    http.close();
  }

  public HttpResponse<String> put(String repository, String path, byte[] bytes, String... headers) {
    HttpRequest.Builder request =
        request(repository, path).PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
    for (int i = 0; i < headers.length; i += 2) {
      request.header(headers[i], headers[i + 1]);
    }
    return send(request, HttpResponse.BodyHandlers.ofString());
  }

  public HttpResponse<byte[]> get(String repository, String path) {
    return send(request(repository, path).GET(), HttpResponse.BodyHandlers.ofByteArray());
  }

  public HttpResponse<String> getText(String repository, String path) {
    return send(request(repository, path).GET(), HttpResponse.BodyHandlers.ofString());
  }

  public HttpResponse<Void> head(String repository, String path) {
    return send(
        request(repository, path).method("HEAD", HttpRequest.BodyPublishers.noBody()),
        HttpResponse.BodyHandlers.discarding());
  }

  public HttpResponse<String> delete(String repository, String path) {
    return send(request(repository, path).DELETE(), HttpResponse.BodyHandlers.ofString());
  }

  private HttpRequest.Builder request(String repository, String path) {
    return HttpRequest.newBuilder(URI.create(base + "artifacts/go/" + repository + "/" + path));
  }

  private <T> HttpResponse<T> send(HttpRequest.Builder builder, HttpResponse.BodyHandler<T> body) {
    try {
      return http.send(builder.build(), body);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }
}

package eu.wohlben.qits.artifacts.api;

import eu.wohlben.qits.blobstore.control.ArtifactMetadataHeaders;
import eu.wohlben.qits.blobstore.control.ArtifactQueryService;
import eu.wohlben.qits.blobstore.control.BlobService;
import eu.wohlben.qits.blobstore.dto.ArtifactRecordDto;
import eu.wohlben.qits.blobstore.dto.UploadResult;
import eu.wohlben.qits.blobstore.mapper.ArtifactRecordMapper;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;
import org.eclipse.microprofile.openapi.annotations.responses.APIResponse;

/**
 * The artifacts blob boundary (docs/epics/qits-artifacts/): upload (raw body stream + {@code
 * X-Artifacts-Meta-*} headers), serve and HEAD by content id, and metadata query with the {@code
 * latest} collapse. Every door is named in the OpenAPI document under the operationId its golden
 * master records ({@code uploadBlob}, {@code getBlob}, {@code headBlob} since qits-3013, {@code
 * listArtifactRecords} since qits-2316). The upload is a CI run's alone; every read needs one of
 * the four read roles and a bearer — a bare {@code <img src>} without one is a 401.
 *
 * <p>The upload injects the body as an {@link InputStream} — RESTEasy Reactive streams it, so
 * {@link BlobService} writes it to disk incrementally (no whole-video buffer). The wire size is
 * bounded by {@code quarkus.http.limits.max-body-size} (a hard global ceiling on every route — see
 * the service config), sized to the largest type cap; the specific per-type cap is enforced while
 * streaming.
 */
@Path("/repositories/{repo}/blobs")
public class BlobController {

  /**
   * Metadata rides these request headers (flat strings map cleanly to headers). Case-insensitive.
   * The parsing itself is {@link ArtifactMetadataHeaders}', shared with the docs wire.
   */
  static final String META_PREFIX = ArtifactMetadataHeaders.PREFIX;

  @Inject BlobService blobService;

  @Inject ArtifactQueryService queryService;

  @Inject ArtifactRecordMapper recordMapper;

  @POST
  @Produces(MediaType.APPLICATION_JSON)
  // Named (qits-3013): golden-masters/ records it; the qits CLI's `artifacts baselines push` sends
  // it. The body is the file's raw bytes, typed by Content-Type; the metadata rides
  // X-Artifacts-Meta-<key> headers, which the repository type's profile requires by key.
  @Operation(
      operationId = "uploadBlob",
      summary = "Stores one file under its content id (sha256) with a metadata record.",
      description =
          "The body is the file's bytes, typed by Content-Type and sniffed against the repository"
              + " type's media types; the metadata rides X-Artifacts-Meta-<key> headers. Answers"
              + " 201 {id, existing}: id is the sha256 hex, existing whether those bytes were"
              + " already stored. 413 past the type's size cap.")
  @RequestBody(
      required = true,
      content = @Content(mediaType = "*/*", schema = @Schema(type = SchemaType.STRING, format = "binary")))
  @APIResponse(
      responseCode = "201",
      description = "Stored: {id, existing}.",
      content =
          @Content(
              mediaType = MediaType.APPLICATION_JSON,
              schema = @Schema(implementation = UploadResult.class)))
  @APIResponse(responseCode = "400", description = "A media type or a required metadata key the type refuses.")
  @APIResponse(responseCode = "413", description = "Past the repository type's size cap.")
  // Only CI publishes (USER RULING 2026-09-13): CI media is a CI run's upload, never a person's,
  // an agent's or a platform service's.
  @jakarta.annotation.security.RolesAllowed(PublishGuard.CI_RUN)
  public Response upload(
      @PathParam("repo") String repo,
      @HeaderParam(HttpHeaders.CONTENT_TYPE) String contentType,
      @Context HttpHeaders headers,
      InputStream body) {
    UploadResult result = blobService.upload(repo, contentType, metadataFrom(headers), body);
    return Response.status(Response.Status.CREATED).entity(result).build();
  }

  @GET
  @Path("/{id}")
  // Named (qits-3013): golden-masters/ records it; the qits CLI's `artifacts baselines pull` reads it.
  @Operation(
      operationId = "getBlob",
      summary = "One stored file's bytes by content id, typed as uploaded; 404 when the repository holds no record of it.")
  @APIResponse(
      responseCode = "200",
      description = "The bytes, typed as uploaded; Cache-Control immutable.",
      content = @Content(mediaType = "*/*", schema = @Schema(type = SchemaType.STRING, format = "binary")))
  @APIResponse(responseCode = "404", description = "No record of the content id in the repository.")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:agent", "qits:system", "qits:ci-run"})
  public Response serve(@PathParam("repo") String repo, @PathParam("id") String id) {
    BlobService.BlobContent content = blobService.serve(repo, id);
    return Response.ok(content.stream())
        .type(content.mediatype())
        .header(HttpHeaders.CONTENT_LENGTH, content.size())
        // Content-addressed ids never change meaning — cache aggressively and immutably.
        .header(HttpHeaders.CACHE_CONTROL, "public, max-age=31536000, immutable")
        .build();
  }

  /**
   * {@link #serve}'s answer without the bytes (qits-3013): whether the repository holds a record of
   * the content id, and its type and length. Declared rather than left to the implicit HEAD-of-GET
   * so the OpenAPI document names it — the qits CLI's {@code artifacts baselines push} asks it
   * before every upload. It resolves exactly as {@link #serve} does (same guard, same 404, same
   * access stamp) and closes the stream unread.
   */
  @HEAD
  @Path("/{id}")
  @Operation(
      operationId = "headBlob",
      summary = "Whether the repository holds a record of the content id; its type and length in the headers.")
  @APIResponse(responseCode = "200", description = "Held: Content-Type and Content-Length as a GET answers.")
  @APIResponse(responseCode = "404", description = "No record of the content id in the repository.")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:agent", "qits:system", "qits:ci-run"})
  public Response head(@PathParam("repo") String repo, @PathParam("id") String id) {
    BlobService.BlobContent content = blobService.serve(repo, id);
    try {
      content.stream().close();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return Response.ok()
        .type(content.mediatype())
        .header(HttpHeaders.CONTENT_LENGTH, content.size())
        .header(HttpHeaders.CACHE_CONTROL, "public, max-age=31536000, immutable")
        .build();
  }

  public record ListBlobsResponse(List<ArtifactRecordDto> records) {}

  @GET
  @Produces(MediaType.APPLICATION_JSON)
  // Named: golden-masters/ records it under this operationId (qits-2316); qits-landing-app's
  // artifacts store page reads it.
  @Operation(operationId = "listArtifactRecords")
  @jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:agent", "qits:system", "qits:ci-run"})
  public ListBlobsResponse query(
      @PathParam("repo") String repo,
      @Context UriInfo uriInfo,
      @QueryParam("accessed-after") String accessedAfter,
      @QueryParam("accessed-before") String accessedBefore,
      @QueryParam("created-after") String createdAfter,
      @QueryParam("created-before") String createdBefore,
      @QueryParam("min-size") String minSize,
      @QueryParam("max-size") String maxSize,
      @QueryParam("never-accessed") String neverAccessed) {
    Map<String, String> predicates = new LinkedHashMap<>();
    boolean latest = false;
    for (var entry : uriInfo.getQueryParameters().entrySet()) {
      String key = entry.getKey();
      String value = entry.getValue().isEmpty() ? "" : entry.getValue().get(0);
      if (key.startsWith("meta.")) {
        predicates.put(key.substring("meta.".length()), value);
      } else if (key.equals("latest")) {
        latest = value.isBlank() || Boolean.parseBoolean(value);
      }
    }
    var records =
        queryService
            .query(
                repo,
                predicates,
                latest,
                ArtifactListFilters.parse(
                    accessedAfter, accessedBefore, createdAfter, createdBefore, minSize, maxSize,
                    neverAccessed))
            .stream()
            .map(recordMapper::toDto)
            .toList();
    return new ListBlobsResponse(records);
  }

  /**
   * Collects {@code X-Artifacts-Meta-<key>} request headers into the flat metadata map — the JAX-RS
   * thin adapter over the shared reading (which also strips server-owned keys and enforces the wire
   * caps; a violation surfaces as this boundary's ordinary 400).
   */
  private static Map<String, String> metadataFrom(HttpHeaders headers) {
    try {
      return ArtifactMetadataHeaders.fromLists(headers.getRequestHeaders());
    } catch (IllegalArgumentException capped) {
      throw new jakarta.ws.rs.BadRequestException(capped.getMessage(), capped);
    }
  }
}

package eu.wohlben.qits.artifacts.api;

import eu.wohlben.qits.artifacts.control.ReleaseOriginService;
import eu.wohlben.qits.artifacts.dto.ReleaseOriginSummary;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.parameters.Parameter;

/**
 * Which release request produced a released version (qits-2990): the lookup door over what the
 * durable {@code SoftwareRelease} listener recorded.
 *
 * <p>A door of its own rather than a field on the version listings: the origin is a fact about a
 * release, recorded for every package type qits-ci releases, and not about the bytes this service
 * holds — so the maven, npm, image, daemon and docs reads stay exactly as their consumers pinned
 * them. Query parameters, because a package name holds slashes, a colon or an {@code @}.
 */
@Path("/release-origins")
@Produces(MediaType.APPLICATION_JSON)
@jakarta.annotation.security.RolesAllowed({"qits:admin", "qits:agent", "qits:system", "qits:ci-run"})
public class ReleaseOriginController {

  @Inject ReleaseOriginService origins;

  public record ListReleaseOriginsResponse(List<ReleaseOriginSummary> origins) {}

  /**
   * Every recorded version of one package, newest recording first — or only {@code version} when
   * it is given. An empty list when nothing is recorded; 400 without packageType or packageName.
   */
  @GET
  // Named: golden-masters/ records it under this operationId (qits-2990).
  @Operation(operationId = "listReleaseOrigins")
  public ListReleaseOriginsResponse list(
      @Parameter(description = "As qits-ci names it: maven, npm, docker, docs, go... (any case)")
          @QueryParam("packageType")
          String packageType,
      @Parameter(
              description =
                  "Registry-unqualified, as the release named it: qits/qits-ci,"
                      + " eu.wohlben.qits:qits-eventstream, @qits/ui-components")
          @QueryParam("packageName")
          String packageName,
      @Parameter(description = "One version; absent lists every recorded version")
          @QueryParam("version")
          String version) {
    return new ListReleaseOriginsResponse(origins.list(packageType, packageName, version));
  }
}

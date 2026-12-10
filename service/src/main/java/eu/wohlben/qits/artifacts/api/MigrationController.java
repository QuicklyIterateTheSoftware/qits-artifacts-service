package eu.wohlben.qits.artifacts.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eu.wohlben.qits.artifacts.gc.ArtifactsMigration;
import eu.wohlben.qits.artifacts.gc.dto.MigrationCensusPage;
import eu.wohlben.qits.artifacts.gc.dto.MigrationForgetReport;
import eu.wohlben.qits.artifacts.gc.dto.MigrationItem;
import eu.wohlben.qits.blobstore.error.BadRequestException;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.microprofile.openapi.annotations.Operation;
import org.eclipse.microprofile.openapi.annotations.enums.SchemaType;
import org.eclipse.microprofile.openapi.annotations.media.Content;
import org.eclipse.microprofile.openapi.annotations.media.Schema;
import org.eclipse.microprofile.openapi.annotations.parameters.RequestBody;

/**
 * The migration to qits-artifacts-goservice (qits-3560): list what this service holds, and forget
 * what the Go service has verified. <b>Temporary: delete with {@link ArtifactsMigration}.</b>
 *
 * <p>Not {@code @Transactional}: a forget ends with the store's compaction, which refuses a
 * caller's transaction.
 */
@Path("/migration")
@Produces(MediaType.APPLICATION_JSON)
public class MigrationController {

  @Inject ArtifactsMigration migration;
  @Inject ObjectMapper objectMapper;

  @GET
  @Path("/census")
  @Operation(operationId = "migrationCensus")
  @jakarta.annotation.security.RolesAllowed({"qits:system", "qits:admin"})
  public MigrationCensusPage census(
      @QueryParam("type") String type,
      @QueryParam("cursor") String cursor,
      @QueryParam("limit") Integer limit) {
    return migration.census(type, cursor, limit);
  }

  @POST
  @Path("/forget")
  @Operation(operationId = "migrationForget")
  @jakarta.annotation.security.RolesAllowed("qits:system")
  public MigrationForgetReport forget(
      @RequestBody(
              content =
                  @Content(
                      mediaType = MediaType.APPLICATION_JSON,
                      schema = @Schema(type = SchemaType.OBJECT)))
          String body) {
    return migration.forget(itemsIn(body));
  }

  private List<MigrationItem> itemsIn(String body) {
    if (body == null || body.isBlank()) {
      throw refused("no body");
    }
    JsonNode document;
    try {
      document = objectMapper.readTree(body);
    } catch (JsonProcessingException wrong) {
      throw refused(wrong.getOriginalMessage());
    }
    JsonNode items = document.path("items");
    if (!document.isObject() || !items.isArray()) {
      throw refused("items is not an array");
    }
    if (items.size() > ArtifactsMigration.MAX_FORGET) {
      throw refused("at most " + ArtifactsMigration.MAX_FORGET + " items, not " + items.size());
    }
    List<MigrationItem> parsed = new ArrayList<>();
    for (JsonNode item : items) {
      if (!item.path("type").isTextual()
          || !item.path("repository").isTextual()
          || !item.path("identity").isTextual()) {
        throw refused("every item needs a string type, repository and identity");
      }
      parsed.add(
          new MigrationItem(
              item.get("type").asText(),
              item.get("repository").asText(),
              item.get("identity").asText()));
    }
    return parsed;
  }

  private static BadRequestException refused(String why) {
    return new BadRequestException(
        "the forget body must be {\"items\":[{\"type\":…,\"repository\":…,\"identity\":…}]}: "
            + why);
  }
}

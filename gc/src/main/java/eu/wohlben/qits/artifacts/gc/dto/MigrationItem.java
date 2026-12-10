package eu.wohlben.qits.artifacts.gc.dto;

/**
 * One identity of one type, as the migration to qits-artifacts-goservice names it (qits-3560).
 *
 * <p>Temporary: it goes when this service retires.
 *
 * @param type the GC wire type, such as {@code oci-images}
 * @param repository the {@code artifact_repository} row
 * @param identity the identity exactly as the GC plan spells it for that type
 */
public record MigrationItem(String type, String repository, String identity) {}

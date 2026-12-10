package eu.wohlben.qits.artifacts.gc.dto;

/**
 * One blob an identity references, for the migration census (qits-3560).
 *
 * @param digest {@code sha256:<64 hex>}
 * @param size bytes
 */
public record MigrationBlob(String digest, long size) {}

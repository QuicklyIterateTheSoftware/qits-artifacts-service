package eu.wohlben.qits.artifacts.gc.dto;

import java.util.List;

/**
 * What a migration forget did (qits-3560).
 *
 * @param forgotten items whose rows are gone
 * @param unknown items this service does not hold
 * @param failed items left whole, with the reason
 * @param blobsUnlinked blobs the following blob sweep unlinked
 * @param bytesUnlinked the data size of those blobs
 * @param disk what the compaction after the sweep measured, or null when it failed
 */
public record MigrationForgetReport(
    List<MigrationItem> forgotten,
    List<MigrationItem> unknown,
    List<MigrationFailure> failed,
    int blobsUnlinked,
    long bytesUnlinked,
    GcDiskReport disk) {}

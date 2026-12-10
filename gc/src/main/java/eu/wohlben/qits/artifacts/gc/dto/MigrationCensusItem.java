package eu.wohlben.qits.artifacts.gc.dto;

import java.util.List;

/**
 * One identity this service holds, with every blob it references (qits-3560).
 *
 * @param blobs sorted by digest
 */
public record MigrationCensusItem(
    String type, String repository, String identity, List<MigrationBlob> blobs) {}

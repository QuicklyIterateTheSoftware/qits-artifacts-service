package eu.wohlben.qits.artifacts.gc.dto;

import java.util.List;

/**
 * One page of the migration census (qits-3560).
 *
 * @param nextCursor the cursor for the next page, or null on the last page
 */
public record MigrationCensusPage(List<MigrationCensusItem> items, String nextCursor) {}

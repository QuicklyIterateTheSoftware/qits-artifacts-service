package eu.wohlben.qits.artifacts.gc.dto;

/** An item a forget could not delete, and why (qits-3560). */
public record MigrationFailure(MigrationItem item, String error) {}

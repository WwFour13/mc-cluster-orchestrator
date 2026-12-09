package com.cluster.cloud.sync;


/**
 * Parsed status and metadata from the remote {@code manifest.json} generation check.
 */
public record CloudGenerationResult(
        int generation,
        Status status,
        String detailMessage,
        String minOrchestratorVersion,
        String timestamp,
        String coreSource,
        String mcVersion,
        int paperBuild,
        String coreSha256
) {
    public CloudGenerationResult(int generation, Status status, String detailMessage) {
        this(generation, status, detailMessage, null, null, null, null, 0, null);
    }

    public CloudGenerationResult(int generation, Status status, String detailMessage, String minOrchestratorVersion) {
        this(generation, status, detailMessage, minOrchestratorVersion, null, null, null, 0, null);
    }

    public CloudGenerationResult(int generation, Status status, String detailMessage, String minOrchestratorVersion, String timestamp) {
        this(generation, status, detailMessage, minOrchestratorVersion, timestamp, null, null, 0, null);
    }

    public enum Status {
        OK, FRESH_BUCKET, TIMEOUT, AUTH_ERROR, CLOCK_SKEW, NETWORK_ERROR, CORRUPT_JSON, QUOTA_EXCEEDED, ERROR
    }
}

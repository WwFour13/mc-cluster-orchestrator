package com.cluster.app;


/**
 * Outcome of session teardown and shutdown synchronization.
 */
public enum CleanupResult {
    LOCAL_ONLY,
    CLOUD_SYNCED,
    CLOUD_RELEASED_WITHOUT_PUSH,
    FAILED_RECOVERY_BACKUP,
    FAILED
}

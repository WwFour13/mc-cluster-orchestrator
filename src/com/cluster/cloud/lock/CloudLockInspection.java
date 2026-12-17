package com.cluster.cloud.lock;

import com.cluster.util.CommandResult;

/**
 * Result of strictly inspecting the remote {@code cluster.lock} object.
 */
public record CloudLockInspection(
        Status status,
        String host,
        String lockId,
        boolean released,
        boolean emergency,
        String timestamp,
        String quotaResetAt,
        String detailMessage,
        CommandResult rawResult
) {
    public enum Status {
        ACTIVE_NORMAL,
        ACTIVE_EMERGENCY,
        RELEASED,
        NOT_FOUND,
        TRANSIENT_ERROR,
        CORRUPT_OR_INVALID
    }

    public boolean isActiveLock() {
        return status == Status.ACTIVE_NORMAL || status == Status.ACTIVE_EMERGENCY;
    }

    public boolean isReleasedOrMissing() {
        return status == Status.RELEASED || status == Status.NOT_FOUND;
    }
}

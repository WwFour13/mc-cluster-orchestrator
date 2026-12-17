package com.cluster.cloud.lock;

/**
 * Tracks active cloud-lock ownership state for a hosting session.
 * Sessions do not expire locally on a wall-clock/monotonic timeout; transient cloud errors
 * mark ownership unverified while keeping a running server alive until ownership is re-verified
 * or definitively superseded by an external Force Unlock.
 */
public class CloudLockLease {
    private final String lockId;
    private final String host;
    private final int staleTimeoutMinutes;
    private volatile LeaseState state;
    private volatile boolean ownershipVerified;
    private volatile String unverifiedReason = "";
    private final Object stateLock = new Object();

    public CloudLockLease(String lockId, String host, int staleTimeoutMinutes, int heartbeatSeconds) {
        this.lockId = lockId;
        this.host = host;
        this.staleTimeoutMinutes = staleTimeoutMinutes;
        this.state = LeaseState.ACTIVE;
        this.ownershipVerified = true;
    }

    public String getLockId() { return lockId; }
    public String getHost() { return host; }
    public LeaseState getState() { return state; }
    public int getStaleTimeoutMinutes() { return staleTimeoutMinutes; }

    public boolean isOwnershipVerified() {
        synchronized (stateLock) {
            return state == LeaseState.ACTIVE && ownershipVerified;
        }
    }

    public String getUnverifiedReason() {
        return unverifiedReason;
    }

    public boolean isLeaseValid() {
        return isOwnershipVerified();
    }

    public boolean isSessionActive() {
        synchronized (stateLock) {
            return state == LeaseState.ACTIVE;
        }
    }

    public void markOwnershipUnverified(String reason) {
        synchronized (stateLock) {
            if (state != LeaseState.ACTIVE) return;
            this.ownershipVerified = false;
            this.unverifiedReason = reason != null ? reason : "Cloud ownership unverified";
        }
    }

    public boolean updateVerifiedHeartbeat() {
        synchronized (stateLock) {
            if (state != LeaseState.ACTIVE) {
                System.err.println("[SAFETY GUARD] Rejecting heartbeat renewal: Session is permanently " + state);
                return false;
            }
            this.ownershipVerified = true;
            this.unverifiedReason = "";
            return true;
        }
    }

    public void transitionToLost(String reason) {
        synchronized (stateLock) {
            if (state == LeaseState.LOST || state == LeaseState.STOPPED) return;
            this.state = LeaseState.LOST;
            this.ownershipVerified = false;
            this.unverifiedReason = reason != null ? reason : "Lock superseded or lost";
            System.err.println("\n========================================================");
            System.err.println("[LOCK SUPERSEDED FAIL-STOP] CLOUD OWNERSHIP LOST!");
            System.err.println("  Reason: " + reason);
            System.err.println("  Immediate fail-stop triggered: Minecraft server and Playit tunnel will be halted.");
            System.err.println("  All future cloud pushes and lock releases under the old lock are permanently revoked.");
            System.err.println("  Local unpushed world remains preserved for recovery.");
            System.err.println("========================================================\n");
        }
    }

    public void transitionStopping() {
        synchronized (stateLock) {
            if (state == LeaseState.ACTIVE) {
                state = LeaseState.STOPPING;
            }
        }
    }

    public void transitionStopped() {
        synchronized (stateLock) {
            state = LeaseState.STOPPED;
        }
    }
}

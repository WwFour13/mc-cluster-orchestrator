package com.cluster.cloud.lock;


/** Monotonic in-memory lease timer tracking ownership validity for the active cloud lock. */
public class CloudLockLease {
    private final String lockId;
    private final String host;
    private final int staleTimeoutMinutes;
    private final long leaseDurationNanos;
    private volatile LeaseState state;
    private volatile long leaseDeadlineNanos;
    private final Object stateLock = new Object();

    public CloudLockLease(String lockId, String host, int staleTimeoutMinutes, int heartbeatSeconds) {
        this.lockId = lockId;
        this.host = host;
        this.staleTimeoutMinutes = staleTimeoutMinutes;
        this.leaseDurationNanos = CloudLockManager.calculateLeaseDurationSeconds(staleTimeoutMinutes) * 1_000_000_000L;

        long now = System.nanoTime();
        this.leaseDeadlineNanos = now + this.leaseDurationNanos;
        this.state = LeaseState.ACTIVE;
    }

    public String getLockId() { return lockId; }
    public String getHost() { return host; }
    public LeaseState getState() { return state; }
    public int getStaleTimeoutMinutes() { return staleTimeoutMinutes; }

    public boolean isLeaseValid() {
        synchronized (stateLock) {
            if (state != LeaseState.ACTIVE) return false;
            if (System.nanoTime() >= leaseDeadlineNanos) {
                transitionToLost("Lease deadline elapsed without verified cloud heartbeat renewal.");
                return false;
            }
            return true;
        }
    }

    public boolean updateVerifiedHeartbeat() {
        synchronized (stateLock) {
            if (state != LeaseState.ACTIVE) {
                System.err.println("[SAFETY GUARD] Rejecting heartbeat renewal: Session is permanently " + state);
                return false;
            }
            long now = System.nanoTime();
            if (now >= leaseDeadlineNanos) {
                transitionToLost("Lease expired before heartbeat verification completed.");
                return false;
            }
            this.leaseDeadlineNanos = now + leaseDurationNanos;
            return true;
        }
    }

    public void transitionToLost(String reason) {
        synchronized (stateLock) {
            if (state == LeaseState.LOST || state == LeaseState.STOPPED) return;
            this.state = LeaseState.LOST;
            System.err.println("\n========================================================");
            System.err.println("[STALE-HOST FAIL-STOP] HOSTING SESSION PERMANENTLY LOST!");
            System.err.println("  Reason: " + reason);
            System.err.println("  Immediate fail-stop triggered: Minecraft server and Playit tunnel will be halted.");
            System.err.println("  All future heartbeats, cloud pushes, and lock releases are permanently revoked.");
            System.err.println("  Local world will be preserved non-authoritatively for recovery.");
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

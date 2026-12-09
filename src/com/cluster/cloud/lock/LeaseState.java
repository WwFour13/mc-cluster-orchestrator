package com.cluster.cloud.lock;


/** Lifecycle states of an active cloud-lock lease for a hosting session. */
public enum LeaseState {
    IDLE,
    ACTIVE,
    LOST,
    STOPPING,
    STOPPED
}

package com.chunking.engine.scheduler.access;

// tracks managedBlock waits without touching Lithium
public interface SyncWaitDepthAccess {
    void chunking$enterSyncWait();

    void chunking$exitSyncWait();
}

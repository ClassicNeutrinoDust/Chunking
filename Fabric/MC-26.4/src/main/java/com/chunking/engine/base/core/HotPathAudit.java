package com.chunking.engine.base.core;

import java.util.concurrent.atomic.LongAdder;

// Lightweight diagnostic counters for -Dchunking.profile=true so future MC ports
// immediately show if a key fast path stops firing.
public final class HotPathAudit {
    public static final boolean ENABLED = Boolean.getBoolean("chunking.profile");

    public static final LongAdder DO_FILL_SIGN_HINT_HITS = new LongAdder();
    public static final LongAdder BULK_SEC_UNIFORM_HITS = new LongAdder();
    public static final LongAdder BULK_SEC_MIXED_HITS = new LongAdder();
    public static final LongAdder BULK_SEC_AQUIFER_HITS = new LongAdder();
    public static final LongAdder SURFACE_NOISE_BATCH_HITS = new LongAdder();
    public static final LongAdder DIRECT_ENCODER_HITS = new LongAdder();
    public static final LongAdder DIRECT_ENCODER_FALLBACKS = new LongAdder();

    private HotPathAudit() {}

    public static void reset() {
        DO_FILL_SIGN_HINT_HITS.reset();
        BULK_SEC_UNIFORM_HITS.reset();
        BULK_SEC_MIXED_HITS.reset();
        BULK_SEC_AQUIFER_HITS.reset();
        SURFACE_NOISE_BATCH_HITS.reset();
        DIRECT_ENCODER_HITS.reset();
        DIRECT_ENCODER_FALLBACKS.reset();
    }

    public static String summary() {
        return "HotPathAudit[doFillSign=" + DO_FILL_SIGN_HINT_HITS.sum()
                + ", bulkUni=" + BULK_SEC_UNIFORM_HITS.sum()
                + ", bulkMix=" + BULK_SEC_MIXED_HITS.sum()
                + ", bulkAq=" + BULK_SEC_AQUIFER_HITS.sum()
                + ", surfBatch=" + SURFACE_NOISE_BATCH_HITS.sum()
                + ", encHits=" + DIRECT_ENCODER_HITS.sum()
                + ", encFallback=" + DIRECT_ENCODER_FALLBACKS.sum() + "]";
    }
}

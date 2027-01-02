package com.chunking.engine.client;

import java.util.Arrays;

// alloc-free max-heap for K nearest dirty sections
public final class DirtySectionSelector {
    private DirtySectionSelector() {}

    // bias XZ over Y so nearby terrain fills evenly
    public static double scoreSection(double dx, double dy, double dz) {
        double scaledDy = dy * 0.5D;
        double horizSq = dx * dx + dz * dz;
        return horizSq * 16.0D + scaledDy * scaledDy;
    }

    // forward camera cone gets 0.55x weight, behind camera gets 2.5x
    public static double scoreSectionWithLook(
            double dx, double dy, double dz,
            double lx, double ly, double lz
    ) {
        double base = scoreSection(dx, dy, dz);
        double lenSq = dx * dx + dy * dy + dz * dz;
        if (lenSq <= 16.0D * 16.0D) {
            return base * 0.5D;
        }
        double invLen = 1.0D / Math.sqrt(lenSq);
        double dot = (dx * lx + dy * ly + dz * lz) * invLen;
        if (dot > 0.25D) {
            return base * 0.55D;
        }
        if (dot < -0.20D) {
            return base * 2.5D;
        }
        return base;
    }

    public static <T> void siftDownMax(double[] scores, T[] items, int size, int idx) {
        double s = scores[idx];
        T item = items[idx];
        int half = size >>> 1;
        while (idx < half) {
            int child = (idx << 1) + 1;
            double cScore = scores[child];
            int right = child + 1;
            if (right < size && scores[right] > cScore) {
                child = right;
                cScore = scores[right];
            }
            if (s >= cScore) {
                break;
            }
            scores[idx] = cScore;
            items[idx] = items[child];
            idx = child;
        }
        scores[idx] = s;
        items[idx] = item;
    }

    // skip early if filled >= cap && score >= scores[0]
    public static <T> int insertCandidate(double[] scores, T[] items, int filled, int cap, double score, T item) {
        if (filled < cap) {
            items[filled] = item;
            scores[filled] = score;
            int nextFilled = filled + 1;
            if (nextFilled == cap) {
                heapifyMax(scores, items, nextFilled);
            }
            return nextFilled;
        }
        scores[0] = score;
        items[0] = item;
        siftDownMax(scores, items, filled, 0);
        return filled;
    }

    public static <T> void heapifyMax(double[] scores, T[] items, int filled) {
        for (int k = (filled >>> 1) - 1; k >= 0; k--) {
            siftDownMax(scores, items, filled, k);
        }
    }

    public static <T> void sortAscending(double[] scores, T[] items, int filled, int cap) {
        if (filled <= 1) {
            return;
        }
        if (filled < cap) {
            heapifyMax(scores, items, filled);
        }
        for (int end = filled - 1; end > 0; end--) {
            double maxScore = scores[0];
            T maxItem = items[0];
            scores[0] = scores[end];
            items[0] = items[end];
            scores[end] = maxScore;
            items[end] = maxItem;
            siftDownMax(scores, items, end, 0);
        }
    }

    public static <T> void clearReferences(T[] items, int filled) {
        if (filled > 0) {
            Arrays.fill(items, 0, filled, null);
        }
    }
}

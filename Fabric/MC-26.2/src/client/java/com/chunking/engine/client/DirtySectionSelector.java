package com.chunking.engine.client;

import java.util.Arrays;

// Pure, allocation-free bounded max-heap helper for radial top-K dirty section selection. Keeps the K
// lowest-score entries (nearest to the camera) in a max-heap keyed by distance score, then sorts the
// retained entries in ascending order so the render thread extracts and compiles the nearest sections
// first.
public final class DirtySectionSelector {
    private DirtySectionSelector() {}

    // Computes the anisotropic radial priority score for a section center relative to the camera.
    // Horizontal distance is weighted more heavily than vertical distance so nearby terrain fills in
    // uniformly around the horizon.
    public static double scoreSection(double dx, double dy, double dz) {
        double scaledDy = dy * 0.5D;
        double horizSq = dx * dx + dz * dz;
        return horizSq * 16.0D + scaledDy * scaledDy;
    }

    // Restores the max-heap invariant downward from idx within [0, size).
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

    // Inserts a candidate entry into a bounded max-heap of capacity cap, returning the updated fill count.
    // Callers should skip candidates with filled >= cap && score >= scores[0] before invoking this method.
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

    // Converts the prefix [0, filled) into a valid max-heap.
    public static <T> void heapifyMax(double[] scores, T[] items, int filled) {
        for (int k = (filled >>> 1) - 1; k >= 0; k--) {
            siftDownMax(scores, items, filled, k);
        }
    }

    // Sorts the filled entries in ascending score order (nearest first).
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

    // Clears object references in [0, filled) to avoid retaining stale sections between frames.
    public static <T> void clearReferences(T[] items, int filled) {
        if (filled > 0) {
            Arrays.fill(items, 0, filled, null);
        }
    }
}

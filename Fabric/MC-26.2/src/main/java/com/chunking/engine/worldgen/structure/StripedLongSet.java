package com.chunking.engine.worldgen.structure;

import it.unimi.dsi.fastutil.longs.AbstractLongSet;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.util.NoSuchElementException;

// 64-stripe synchronized LongSet replacing global LongSets.synchronize in StructureCheck
public final class StripedLongSet extends AbstractLongSet {
    private final LongOpenHashSet[] sets;
    private final Object[] locks;
    private final int mask;

    public StripedLongSet(int stripeCount) {
        int n = 1;
        while (n < stripeCount) {
            n <<= 1;
        }
        this.sets = new LongOpenHashSet[n];
        this.locks = new Object[n];
        this.mask = n - 1;
        for (int i = 0; i < n; i++) {
            this.sets[i] = new LongOpenHashSet(16);
            this.locks[i] = new Object();
        }
    }

    private int stripe(long key) {
        long z = key + 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return (int) (z ^ (z >>> 31)) & this.mask;
    }

    @Override
    public boolean add(long k) {
        int s = stripe(k);
        synchronized (this.locks[s]) {
            return this.sets[s].add(k);
        }
    }

    @Override
    public boolean contains(long k) {
        int s = stripe(k);
        synchronized (this.locks[s]) {
            return this.sets[s].contains(k);
        }
    }

    @Override
    public boolean remove(long k) {
        int s = stripe(k);
        synchronized (this.locks[s]) {
            return this.sets[s].remove(k);
        }
    }

    @Override
    public void clear() {
        for (int i = 0; i < this.sets.length; i++) {
            synchronized (this.locks[i]) {
                this.sets[i].clear();
            }
        }
    }

    @Override
    public int size() {
        int total = 0;
        for (int i = 0; i < this.sets.length; i++) {
            synchronized (this.locks[i]) {
                total += this.sets[i].size();
            }
        }
        return total;
    }

    @Override
    public LongIterator iterator() {
        long[] snapshot;
        int count = 0;
        for (int i = 0; i < this.sets.length; i++) {
            synchronized (this.locks[i]) {
                count += this.sets[i].size();
            }
        }
        snapshot = new long[count];
        int idx = 0;
        for (int i = 0; i < this.sets.length; i++) {
            synchronized (this.locks[i]) {
                LongIterator it = this.sets[i].iterator();
                while (it.hasNext()) {
                    if (idx == snapshot.length) {
                        break;
                    }
                    snapshot[idx++] = it.nextLong();
                }
            }
        }
        final int len = idx;
        return new LongIterator() {
            private int pos;

            @Override
            public boolean hasNext() {
                return this.pos < len;
            }

            @Override
            public long nextLong() {
                if (this.pos >= len) {
                    throw new NoSuchElementException();
                }
                return snapshot[this.pos++];
            }
        };
    }
}

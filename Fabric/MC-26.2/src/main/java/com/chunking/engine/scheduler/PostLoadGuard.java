package com.chunking.engine.scheduler;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

// Zero-overhead guard for re-entrant Level.getChunk(cx, cz) calls during LevelChunk.runPostLoad().
// Uses an AtomicInteger fast-path so normal gameplay incurs zero ThreadLocal lookups.
public final class PostLoadGuard {
    private static final AtomicInteger ACTIVE_COUNT = new AtomicInteger();
    private static final ThreadLocal<Stack> THREAD_STACK = ThreadLocal.withInitial(Stack::new);

    private static final class Stack {
        Level[] levels = new Level[8];
        long[] keys = new long[8];
        LevelChunk[] chunks = new LevelChunk[8];
        int depth;

        void push(Level level, long packedPos, LevelChunk chunk) {
            int d = this.depth;
            if (d == this.levels.length) {
                int next = d << 1;
                this.levels = Arrays.copyOf(this.levels, next);
                this.keys = Arrays.copyOf(this.keys, next);
                this.chunks = Arrays.copyOf(this.chunks, next);
            }
            this.levels[d] = level;
            this.keys[d] = packedPos;
            this.chunks[d] = chunk;
            this.depth = d + 1;
        }

        int pop() {
            int d = this.depth - 1;
            if (d >= 0) {
                this.levels[d] = null;
                this.chunks[d] = null;
                this.depth = d;
            }
            return this.depth;
        }

        LevelChunk find(Level level, long packedPos) {
            for (int i = this.depth - 1; i >= 0; i--) {
                if (this.keys[i] == packedPos && this.levels[i] == level) {
                    return this.chunks[i];
                }
            }
            return null;
        }
    }

    private PostLoadGuard() {}

    public static boolean isAnyActive() {
        return ACTIVE_COUNT.get() > 0;
    }

    public static void enter(LevelChunk chunk) {
        if (chunk == null) {
            return;
        }
        Level level = chunk.getLevel();
        if (level == null || level.isClientSide()) {
            return;
        }
        THREAD_STACK.get().push(level, chunk.getPos().pack(), chunk);
        ACTIVE_COUNT.incrementAndGet();
    }

    public static void exit(LevelChunk chunk) {
        if (chunk == null) {
            return;
        }
        Level level = chunk.getLevel();
        if (level == null || level.isClientSide()) {
            return;
        }
        THREAD_STACK.get().pop();
        ACTIVE_COUNT.decrementAndGet();
    }

    public static LevelChunk getActive(Level level, int chunkX, int chunkZ) {
        if (ACTIVE_COUNT.get() <= 0 || level == null || level.isClientSide()) {
            return null;
        }
        Stack s = THREAD_STACK.get();
        if (s.depth == 0) {
            return null;
        }
        return s.find(level, ChunkPos.pack(chunkX, chunkZ));
    }
}

package com.chunking.engine.noise;

import com.chunking.engine.base.compat.ModCompat;
import com.google.common.collect.MapMaker;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseRouter;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;

// Per-thread DAG memoization scope, static chunk-invariant sub-DAG cache, and Spline.Coordinate
// interning for NoiseChunk.<init> mapAll passes. Vanilla DensityFunction$1RecursiveVisitor walks
// every shared node repeatedly across router fields; short-circuiting chunk-invariant vanilla
// sub-DAGs skips memo lookup, child recursion, and Lithostitched MapAllCache entirely.
public final class RouterCache {
    public static final class WrapState {
        public boolean active;
        public int depth;
        public boolean sawHolderHolder;
        public IdentityHashMap<DensityFunction, Boolean> invariantSet;
        public final IdentityHashMap<DensityFunction, DensityFunction> memo = new IdentityHashMap<>(512);
        public final IdentityHashMap<DensityFunction, DensityFunctions.Spline.Coordinate> coordMemo =
                new IdentityHashMap<>(16);
    }

    private record RouterEntry(NoiseRouter router, IdentityHashMap<DensityFunction, Boolean> invariantSet) {}

    private static final ConcurrentMap<NoiseRouter, IdentityHashMap<DensityFunction, Boolean>> ROUTER_INV_CACHE =
            new MapMaker().weakKeys().makeMap();
    private static volatile RouterEntry lastRouterEntry;

    private static final ThreadLocal<WrapState> STATE_TL = ThreadLocal.withInitial(WrapState::new);

    private RouterCache() {}

    public static IdentityHashMap<DensityFunction, Boolean> getOrComputeInvariantSet(NoiseRouter router) {
        if (router == null) {
            return null;
        }
        RouterEntry last = lastRouterEntry;
        if (last != null && last.router == router) {
            return last.invariantSet;
        }
        IdentityHashMap<DensityFunction, Boolean> existing = ROUTER_INV_CACHE.get(router);
        if (existing != null) {
            lastRouterEntry = new RouterEntry(router, existing);
            return existing;
        }
        IdentityHashMap<DensityFunction, Boolean> built = analyzeRouter(router);
        IdentityHashMap<DensityFunction, Boolean> prev = ROUTER_INV_CACHE.putIfAbsent(router, built);
        IdentityHashMap<DensityFunction, Boolean> result = prev != null ? prev : built;
        lastRouterEntry = new RouterEntry(router, result);
        return result;
    }

    private static IdentityHashMap<DensityFunction, Boolean> analyzeRouter(NoiseRouter router) {
        IdentityHashMap<DensityFunction, Boolean> visited = new IdentityHashMap<>(256);
        analyzeNode(router.barrierNoise(), visited);
        analyzeNode(router.fluidLevelFloodednessNoise(), visited);
        analyzeNode(router.fluidLevelSpreadNoise(), visited);
        analyzeNode(router.lavaNoise(), visited);
        analyzeNode(router.temperature(), visited);
        analyzeNode(router.vegetation(), visited);
        analyzeNode(router.continents(), visited);
        analyzeNode(router.erosion(), visited);
        analyzeNode(router.depth(), visited);
        analyzeNode(router.ridges(), visited);
        analyzeNode(router.preliminarySurfaceLevel(), visited);
        analyzeNode(router.finalDensity(), visited);
        analyzeNode(router.veinToggle(), visited);
        analyzeNode(router.veinRidged(), visited);
        analyzeNode(router.veinGap(), visited);

        int trueCount = 0;
        for (Boolean v : visited.values()) {
            if (Boolean.TRUE.equals(v)) {
                trueCount++;
            }
        }
        IdentityHashMap<DensityFunction, Boolean> invariant = new IdentityHashMap<>(Math.max(16, trueCount * 2));
        for (Map.Entry<DensityFunction, Boolean> e : visited.entrySet()) {
            if (Boolean.TRUE.equals(e.getValue())) {
                invariant.put(e.getKey(), Boolean.TRUE);
            }
        }
        return invariant;
    }

    private static boolean analyzeNode(DensityFunction df, IdentityHashMap<DensityFunction, Boolean> visited) {
        if (df == null) {
            return true;
        }
        Boolean prev = visited.get(df);
        if (prev != null) {
            return prev;
        }
        // Cycle guard: mark false before recursing into children.
        visited.put(df, Boolean.FALSE);
        if (ModCompat.isNoiseChunkModified()) {
            return false;
        }
        if ((!ModCompat.isVanillaClass(df.getClass())
                && !ModCompat.isStatelessModDensityFunction(df)
                && !ModCompat.isChunkIndependentModDensityFunctionClass(df.getClass()))
                || df instanceof DensityFunctions.MarkerOrMarked
                || df instanceof DensityFunctions.HolderHolder
                || df instanceof DensityFunctions.BeardifierOrMarker) {
            return false;
        }
        String simple = df.getClass().getSimpleName();
        if (simple.startsWith("Blend")) {
            return false;
        }
        boolean[] hasDep = new boolean[1];
        df.mapChildren(child -> {
            if (!analyzeNode(child, visited)) {
                hasDep[0] = true;
            }
            return child;
        });
        if (!hasDep[0]) {
            visited.put(df, Boolean.TRUE);
            return true;
        }
        return false;
    }

    public static DensityFunctions.Spline.Coordinate internSplineCoordinate(WrapState s, DensityFunction mapped) {
        DensityFunctions.Spline.Coordinate cached = s.coordMemo.get(mapped);
        if (cached != null) {
            return cached;
        }
        DensityFunctions.Spline.Coordinate created = new DensityFunctions.Spline.Coordinate(mapped);
        s.coordMemo.put(mapped, created);
        return created;
    }

    public static WrapState beginNewChunk() {
        return beginNewChunk(null);
    }

    public static WrapState beginNewChunk(NoiseRouter router) {
        WrapState s = STATE_TL.get();
        if (s.depth == 0) {
            // Compute invariant set while s.active is still false so recursive analysis never
            // triggers BoundFlatSpline or recursive visitor memoization.
            s.active = false;
            s.invariantSet = (router != null) ? getOrComputeInvariantSet(router) : null;
            s.sawHolderHolder = false;
            s.active = true;
        } else {
            s.active = false;
        }
        s.depth++;
        return s;
    }

    public static void resumeScope() {
        WrapState s = STATE_TL.get();
        if (s.depth == 1) {
            s.active = true;
        }
    }

    public static void pauseScope() {
        STATE_TL.get().active = false;
    }

    public static void endNewChunk() {
        WrapState s = STATE_TL.get();
        if (s.depth > 0) {
            s.depth--;
        }
        if (s.depth == 0) {
            s.active = false;
            s.invariantSet = null;
            s.memo.clear();
            s.coordMemo.clear();
        }
    }

    public static WrapState getIfActive() {
        WrapState s = STATE_TL.get();
        return s.active ? s : null;
    }

    public static void seedIdempotent(DensityFunction df) {
        WrapState s = STATE_TL.get();
        if (!s.sawHolderHolder && df != null) {
            s.memo.put(df, df);
        }
    }

    public static void markHolderHolder() {
        WrapState s = STATE_TL.get();
        if (s.active) {
            s.sawHolderHolder = true;
        }
    }
}

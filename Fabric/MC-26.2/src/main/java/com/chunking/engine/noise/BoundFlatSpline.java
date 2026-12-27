package com.chunking.engine.noise;

import com.mojang.serialization.MapCodec;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

// Compiled spline template + lightweight bound wrapper that eliminates CubicSpline$Multipoint
// deep-cloning during NoiseChunk.<init> mapAll passes. Only the K unique coordinate DensityFunctions
// are rebound per chunk instead of cloning every Multipoint node in the tree.
public final class BoundFlatSpline implements DensityFunction.SimpleFunction {
    private static final int SCRATCH_DEPTH = 4;

    private static final class ScratchStack {
        int depth;
        final float[][] coords = new float[SCRATCH_DEPTH][];
        final long[][] masks = new long[SCRATCH_DEPTH][1];

        float[] acquire(int len) {
            int d = this.depth++;
            if (d < SCRATCH_DEPTH) {
                float[] arr = this.coords[d];
                if (arr == null || arr.length < len) {
                    arr = new float[Math.max(len, 8)];
                    this.coords[d] = arr;
                }
                return arr;
            }
            return new float[len];
        }

        long[] acquireMask(int d) {
            if (d < SCRATCH_DEPTH) {
                long[] m = this.masks[d];
                m[0] = 0L;
                return m;
            }
            return new long[1];
        }

        void release() {
            this.depth--;
        }
    }

    private static final ThreadLocal<ScratchStack> SCRATCH_TL = ThreadLocal.withInitial(ScratchStack::new);

    public static final class Template {
        final JitSupport.FlatSpline flat;
        final DensityFunction[] coordFns;
        final int nodeCount;
        final float minValue;
        final float maxValue;
        final CubicSpline<DensityFunctions.Spline.Coordinate> originalSpline;

        Template(
                JitSupport.FlatSpline flat,
                DensityFunction[] coordFns,
                int nodeCount,
                float minValue,
                float maxValue,
                CubicSpline<DensityFunctions.Spline.Coordinate> originalSpline
        ) {
            this.flat = flat;
            this.coordFns = coordFns;
            this.nodeCount = nodeCount;
            this.minValue = minValue;
            this.maxValue = maxValue;
            this.originalSpline = originalSpline;
        }

        public DensityFunction bind(DensityFunction origSplineDf, DensityFunction.Visitor visitor) {
            DensityFunction[] orig = this.coordFns;
            int k = orig.length;
            DensityFunction[] mapped = null;
            boolean boundsUnchanged = true;
            for (int i = 0; i < k; i++) {
                DensityFunction o = orig[i];
                DensityFunction m = visitor.apply(o);
                if (m != o) {
                    if (mapped == null) {
                        mapped = new DensityFunction[k];
                        System.arraycopy(orig, 0, mapped, 0, i);
                    }
                    if (boundsUnchanged && (m.minValue() != o.minValue() || m.maxValue() != o.maxValue())) {
                        boundsUnchanged = false;
                    }
                }
                if (mapped != null) {
                    mapped[i] = m;
                }
            }
            if (mapped == null) {
                return origSplineDf;
            }
            if (!boundsUnchanged) {
                return new DensityFunctions.Spline(this.originalSpline.mapCoordinates(c -> c.mapChildren(visitor)));
            }
            return new BoundFlatSpline(this, mapped, this.minValue, this.maxValue);
        }
    }

    private final Template template;
    private final DensityFunction[] boundCoords;
    private final double minValue;
    private final double maxValue;
    private KeyDispatchDataCodec<BoundFlatSpline> codec;

    BoundFlatSpline(Template template, DensityFunction[] boundCoords, double minValue, double maxValue) {
        this.template = template;
        this.boundCoords = boundCoords;
        this.minValue = minValue;
        this.maxValue = maxValue;
    }

    public static Template compile(CubicSpline<DensityFunctions.Spline.Coordinate> spline) {
        IdentityHashMap<DensityFunction, Integer> coordMap = new IdentityHashMap<>(8);
        ArrayList<DensityFunction> coordList = new ArrayList<>(8);
        int[] countBox = new int[1];
        JitSupport.FlatSpline flat = flatten(spline, coordMap, coordList, countBox);
        return new Template(
                flat,
                coordList.toArray(DensityFunction[]::new),
                countBox[0],
                spline.minValue(),
                spline.maxValue(),
                spline
        );
    }

    private static JitSupport.FlatSpline flatten(
            CubicSpline<DensityFunctions.Spline.Coordinate> cs,
            IdentityHashMap<DensityFunction, Integer> coordMap,
            ArrayList<DensityFunction> coordList,
            int[] countBox
    ) {
        countBox[0]++;
        if (cs instanceof CubicSpline.Constant<DensityFunctions.Spline.Coordinate> c) {
            return new JitSupport.FlatConst(c.value());
        }
        CubicSpline.Multipoint<DensityFunctions.Spline.Coordinate> mp =
                (CubicSpline.Multipoint<DensityFunctions.Spline.Coordinate>) cs;
        DensityFunction fn = mp.coordinate().function();
        Integer slot = coordMap.get(fn);
        if (slot == null) {
            slot = coordList.size();
            coordMap.put(fn, slot);
            coordList.add(fn);
        }
        List<CubicSpline<DensityFunctions.Spline.Coordinate>> vals = mp.values();
        JitSupport.FlatSpline[] children = new JitSupport.FlatSpline[vals.size()];
        for (int i = 0; i < children.length; i++) {
            children[i] = flatten(vals.get(i), coordMap, coordList, countBox);
        }
        return new JitSupport.FlatBranch(slot, mp.locations(), children, mp.derivatives());
    }

    public Template template() {
        return this.template;
    }

    public JitSupport.FlatSpline flat() {
        return this.template.flat;
    }

    public DensityFunction[] boundCoords() {
        return this.boundCoords;
    }

    public int nodeCount() {
        return this.template.nodeCount;
    }

    @Override
    public double compute(FunctionContext ctx) {
        DensityFunction[] fns = this.boundCoords;
        int k = fns.length;
        ScratchStack stack = SCRATCH_TL.get();
        int d = stack.depth;
        float[] coords = stack.acquire(k);
        try {
            if (k <= 64) {
                long[] maskBox = stack.acquireMask(d);
                return evalMask(this.template.flat, fns, coords, maskBox, ctx);
            }
            boolean[] done = new boolean[k];
            return evalBool(this.template.flat, fns, coords, done, ctx);
        } finally {
            stack.release();
        }
    }

    private static float evalMask(
            JitSupport.FlatSpline sp,
            DensityFunction[] fns,
            float[] coords,
            long[] maskBox,
            FunctionContext ctx
    ) {
        if (sp instanceof JitSupport.FlatConst fc) {
            return fc.value();
        }
        JitSupport.FlatBranch b = (JitSupport.FlatBranch) sp;
        int slot = b.coordSlot();
        long bit = 1L << slot;
        float c;
        if ((maskBox[0] & bit) != 0L) {
            c = coords[slot];
        } else {
            c = (float) fns[slot].compute(ctx);
            coords[slot] = c;
            maskBox[0] |= bit;
        }
        float[] locs = b.locs();
        float[] derivs = b.derivs();
        JitSupport.FlatSpline[] vals = b.values();
        int i = findInterval(locs, c);
        int last = locs.length - 1;
        if (i < 0) {
            return linearExtend(c, locs, evalMask(vals[0], fns, coords, maskBox, ctx), derivs, 0);
        }
        if (i == last) {
            return linearExtend(c, locs, evalMask(vals[last], fns, coords, maskBox, ctx), derivs, last);
        }
        float l0 = locs[i];
        float l1 = locs[i + 1];
        float dx = l1 - l0;
        float t = (c - l0) / dx;
        float v0 = evalMask(vals[i], fns, coords, maskBox, ctx);
        float v1 = evalMask(vals[i + 1], fns, coords, maskBox, ctx);
        float diff = v1 - v0;
        float a = derivs[i] * dx - diff;
        float bm = -derivs[i + 1] * dx + diff;
        return Mth.lerp(t, v0, v1) + t * (1.0F - t) * Mth.lerp(t, a, bm);
    }

    private static float evalBool(
            JitSupport.FlatSpline sp,
            DensityFunction[] fns,
            float[] coords,
            boolean[] done,
            FunctionContext ctx
    ) {
        if (sp instanceof JitSupport.FlatConst fc) {
            return fc.value();
        }
        JitSupport.FlatBranch b = (JitSupport.FlatBranch) sp;
        int slot = b.coordSlot();
        float c;
        if (done[slot]) {
            c = coords[slot];
        } else {
            c = (float) fns[slot].compute(ctx);
            coords[slot] = c;
            done[slot] = true;
        }
        float[] locs = b.locs();
        float[] derivs = b.derivs();
        JitSupport.FlatSpline[] vals = b.values();
        int i = findInterval(locs, c);
        int last = locs.length - 1;
        if (i < 0) {
            return linearExtend(c, locs, evalBool(vals[0], fns, coords, done, ctx), derivs, 0);
        }
        if (i == last) {
            return linearExtend(c, locs, evalBool(vals[last], fns, coords, done, ctx), derivs, last);
        }
        float l0 = locs[i];
        float l1 = locs[i + 1];
        float dx = l1 - l0;
        float t = (c - l0) / dx;
        float v0 = evalBool(vals[i], fns, coords, done, ctx);
        float v1 = evalBool(vals[i + 1], fns, coords, done, ctx);
        float diff = v1 - v0;
        float a = derivs[i] * dx - diff;
        float bm = -derivs[i + 1] * dx + diff;
        return Mth.lerp(t, v0, v1) + t * (1.0F - t) * Mth.lerp(t, a, bm);
    }

    private static int findInterval(float[] locs, float c) {
        int lo = 0;
        int hi = locs.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (c < locs[mid]) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo - 1;
    }

    private static float linearExtend(float c, float[] locs, float val, float[] derivs, int idx) {
        float d = derivs[idx];
        return d == 0.0F ? val : val + d * (c - locs[idx]);
    }

    @Override
    public void fillArray(double[] out, ContextProvider cp) {
        cp.fillAllDirectly(out, this);
    }

    @Override
    public DensityFunction mapChildren(Visitor visitor) {
        DensityFunction[] cur = this.boundCoords;
        int k = cur.length;
        DensityFunction[] mapped = null;
        boolean boundsUnchanged = true;
        for (int i = 0; i < k; i++) {
            DensityFunction o = cur[i];
            DensityFunction m = visitor.apply(o);
            if (m != o) {
                if (mapped == null) {
                    mapped = new DensityFunction[k];
                    System.arraycopy(cur, 0, mapped, 0, i);
                }
                if (boundsUnchanged && (m.minValue() != o.minValue() || m.maxValue() != o.maxValue())) {
                    boundsUnchanged = false;
                }
            }
            if (mapped != null) {
                mapped[i] = m;
            }
        }
        if (mapped == null) {
            return this;
        }
        if (!boundsUnchanged) {
            return new DensityFunctions.Spline(this.template.originalSpline.mapCoordinates(c -> c.mapChildren(visitor)));
        }
        return new BoundFlatSpline(this.template, mapped, this.minValue, this.maxValue);
    }

    @Override
    public double minValue() {
        return this.minValue;
    }

    @Override
    public double maxValue() {
        return this.maxValue;
    }

    @Override
    public KeyDispatchDataCodec<? extends DensityFunction> codec() {
        KeyDispatchDataCodec<BoundFlatSpline> c = this.codec;
        if (c == null) {
            c = KeyDispatchDataCodec.of(MapCodec.unit(this));
            this.codec = c;
        }
        return c;
    }
}

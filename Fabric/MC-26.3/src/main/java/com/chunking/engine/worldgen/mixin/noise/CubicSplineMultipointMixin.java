package com.chunking.engine.worldgen.mixin.noise;

import net.minecraft.util.CubicSpline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

// skip per-sample invokedynamic IntPredicate allocation in
@Mixin(CubicSpline.Multipoint.class)
public abstract class CubicSplineMultipointMixin {
    /**
     * @author Chunking
     * @reason Inline zero-alloc search avoids allocating IntPredicate lambda on every spline evaluation.
     */
    @Overwrite
    private static int findIntervalStart(float[] locations, float value) {
        int len = locations.length;
        if (len <= 8) {
            for (int i = 0; i < len; i++) {
                if (value < locations[i]) {
                    return i - 1;
                }
            }
            return len - 1;
        }
        int lo = 0;
        int hi = len;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (value < locations[mid]) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        return lo - 1;
    }
}

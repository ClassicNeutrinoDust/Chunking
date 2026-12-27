package com.chunking.engine.noise.mixin;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.noise.RouterCache;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// Reuses DensityFunctions$Spline$Coordinate instances during mapChildren when the visitor returns
// the same DensityFunction instance, and interns wrapped coordinates per chunk scope to avoid
// redundant record allocations across spline graphs.
@Mixin(DensityFunctions.Spline.Coordinate.class)
public abstract class DensitySplineCoordinateMixin {
    @Shadow
    @Final
    private DensityFunction function;

    /**
     * @author Chunking
     * @reason Avoid allocating duplicate Spline.Coordinate wrappers during mapChildren.
     */
    @Overwrite
    public DensityFunctions.Spline.Coordinate mapChildren(DensityFunction.Visitor visitor) {
        DensityFunction fn = this.function;
        DensityFunction mapped = visitor.apply(fn);
        if (ModConfig.SIMD_NOISE) {
            if (mapped == fn) {
                return (DensityFunctions.Spline.Coordinate) (Object) this;
            }
            RouterCache.WrapState s = RouterCache.getIfActive();
            if (s != null) {
                return RouterCache.internSplineCoordinate(s, mapped);
            }
        }
        return new DensityFunctions.Spline.Coordinate(mapped);
    }
}

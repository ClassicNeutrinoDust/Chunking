package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Arrays;

// Arrays.fill per column instead of virtual calls
@Mixin(targets = "net.minecraft.world.level.levelgen.densityfunction.op.SliceFunction$YSampler")
public abstract class SliceFunctionYSamplerMixin {
    @Shadow
    @Final
    private DensitySampler input;

    @Shadow
    @Final
    private int y;

    /**
     * @author Chunking
     * @reason Bulk Arrays.fill per column eliminates virtual DensityVolume/DensityBuffer calls across Y.
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        int sizeY = vol.sizeY();
        if (sizeY == 1 && vol.minBlockY() == this.y) {
            this.input.sampleVolume(ctx, outBuf, vol);
            return;
        }
        int sizeX = vol.sizeX();
        int sizeZ = vol.sizeZ();
        DensityVolume sliceVol = new DensityVolume(
                sizeX, 1, sizeZ,
                vol.minBlockX(), this.y, vol.minBlockZ(),
                vol.stepBlockX(), vol.stepBlockY(), vol.stepBlockZ()
        );
        try (ScopedDensityBuffer sliceBuf = ctx.acquireBuffer(sliceVol)) {
            this.input.sampleVolume(ctx, sliceBuf, sliceVol);
            float[] src = ((DensityBufferAccessor) sliceBuf).chunking$values();
            float[] dst = ((DensityBufferAccessor) outBuf).chunking$values();
            int cols = sizeX * sizeZ;
            if (sizeY == 1) {
                System.arraycopy(src, 0, dst, 0, cols);
            } else {
                for (int c = 0; c < cols; c++) {
                    int base = c * sizeY;
                    Arrays.fill(dst, base, base + sizeY, src[c]);
                }
            }
        }
    }
}

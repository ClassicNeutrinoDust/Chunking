package com.chunking.engine.worldgen.mixin.noise;

import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import com.chunking.engine.worldgen.noise.BeardifierAccess;
import com.chunking.engine.worldgen.noise.DoFillHints;
import net.minecraft.world.level.levelgen.densityfunction.ContextBoundSampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.ScopedDensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// direct float[] add + empty Beardifier/const skips
@Mixin(BinaryFunction.AddSampler.class)
public abstract class BinaryAddSamplerMixin {
    @Shadow
    @Final
    private DensitySampler left;

    @Shadow
    @Final
    private DensitySampler right;

    /**
     * @author Chunking
     * @reason Unwrap ContextBoundSampler to skip empty Beardifier; add directly on float[].
     */
    @Overwrite
    public void sampleVolume(SamplerContext ctx, DensityBuffer outBuf, DensityVolume vol) {
        int signY = DoFillHints.takeSignOnlyAboveY();
        DensitySampler l = this.left;
        if (l instanceof ContextBoundSampler cbs) {
            l = ctx.getFieldOrDefault(cbs.key(), cbs.fallbackSampler());
        }
        DensitySampler r = this.right;
        if (r instanceof ContextBoundSampler cbs) {
            r = ctx.getFieldOrDefault(cbs.key(), cbs.fallbackSampler());
        }
        if (l instanceof BeardifierAccess ba) {
            boolean empty = ba.chunking$isEmptyFor(vol);
            if (signY < Integer.MAX_VALUE) {
                int childSignY = empty ? signY : Math.max(signY, ba.chunking$maxBlockY());
                DoFillHints.setSignOnlyAboveY(childSignY);
                try {
                    r.sampleVolume(ctx, outBuf, vol);
                } finally {
                    DoFillHints.clear();
                }
            } else {
                r.sampleVolume(ctx, outBuf, vol);
            }
            if (!empty) {
                ba.chunking$addToVolume(((DensityBufferAccessor) outBuf).chunking$values(), vol);
            }
            return;
        }
        if (r instanceof BeardifierAccess ba) {
            boolean empty = ba.chunking$isEmptyFor(vol);
            if (signY < Integer.MAX_VALUE) {
                int childSignY = empty ? signY : Math.max(signY, ba.chunking$maxBlockY());
                DoFillHints.setSignOnlyAboveY(childSignY);
                try {
                    l.sampleVolume(ctx, outBuf, vol);
                } finally {
                    DoFillHints.clear();
                }
            } else {
                l.sampleVolume(ctx, outBuf, vol);
            }
            if (!empty) {
                ba.chunking$addToVolume(((DensityBufferAccessor) outBuf).chunking$values(), vol);
            }
            return;
        }
        if (r instanceof ConstantFunction.Sampler cs) {
            l.sampleVolume(ctx, outBuf, vol);
            float rv = cs.value();
            if (rv != 0.0F) {
                float[] vals = ((DensityBufferAccessor) outBuf).chunking$values();
                for (int i = 0, n = outBuf.size(); i < n; i++) {
                    vals[i] += rv;
                }
            }
            return;
        }
        if (l instanceof ConstantFunction.Sampler cs) {
            r.sampleVolume(ctx, outBuf, vol);
            float lv = cs.value();
            if (lv != 0.0F) {
                float[] vals = ((DensityBufferAccessor) outBuf).chunking$values();
                for (int i = 0, n = outBuf.size(); i < n; i++) {
                    vals[i] += lv;
                }
            }
            return;
        }
        l.sampleVolume(ctx, outBuf, vol);
        float[] lVals = ((DensityBufferAccessor) outBuf).chunking$values();
        int size = outBuf.size();
        try (ScopedDensityBuffer rBuf = ctx.acquireBuffer(vol)) {
            r.sampleVolume(ctx, rBuf, vol);
            float[] rVals = ((DensityBufferAccessor) rBuf).chunking$values();
            for (int i = 0; i < size; i++) {
                lVals[i] += rVals[i];
            }
        }
    }
}

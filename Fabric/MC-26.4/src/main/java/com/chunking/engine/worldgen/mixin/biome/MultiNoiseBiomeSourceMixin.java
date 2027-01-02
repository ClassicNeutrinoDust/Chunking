package com.chunking.engine.worldgen.mixin.biome;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.biome.access.ClimateParameterListAccess;
import com.chunking.engine.worldgen.biome.access.ClimateRTreeAccess;
import com.chunking.engine.worldgen.biome.access.MultiNoiseBiomeSourceAccess;
import com.chunking.engine.worldgen.mixin.accessor.noise.DensityBufferAccessor;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;


// pool climate DensityBuffers, sample Y-invariant channels in 2D, +
@Mixin(MultiNoiseBiomeSource.class)
public abstract class MultiNoiseBiomeSourceMixin implements MultiNoiseBiomeSourceAccess {
    @Shadow
    private Climate.ParameterList<Holder<Biome>> parameters() {
        throw new AssertionError();
    }

    @Override
    public Climate.ParameterList<Holder<Biome>> chunking$parameters() {
        return this.parameters();
    }

    // 0 = unknown, 1 = Y-invariant (2D climate), -1 = Y-varying (3D climate)
    @Unique
    private volatile byte chunking$yInvariantState;

    @Unique
    private static final class ChunkClimateScratch {
        int depthVolSize;
        int vol2dSize;
        int vol3dSize;
        DensityBuffer depth;
        DensityBuffer temp2d;
        DensityBuffer humid2d;
        DensityBuffer cont2d;
        DensityBuffer eros2d;
        DensityBuffer weird2d;
        DensityBuffer temp3d;
        DensityBuffer humid3d;
        DensityBuffer cont3d;
        DensityBuffer eros3d;
        DensityBuffer weird3d;
        long[] dQs = new long[128];

        void ensureCommon(int neededDepthVolSize, int neededY) {
            if (this.depthVolSize != neededDepthVolSize) {
                this.depthVolSize = neededDepthVolSize;
                this.depth = DensityBuffer.createUnpooled(neededDepthVolSize);
            }
            if (neededY > this.dQs.length) {
                this.dQs = new long[neededY];
            }
        }

        void ensure2d(int needed2dSize) {
            if (this.vol2dSize != needed2dSize) {
                this.vol2dSize = needed2dSize;
                this.temp2d = DensityBuffer.createUnpooled(needed2dSize);
                this.humid2d = DensityBuffer.createUnpooled(needed2dSize);
                this.cont2d = DensityBuffer.createUnpooled(needed2dSize);
                this.eros2d = DensityBuffer.createUnpooled(needed2dSize);
                this.weird2d = DensityBuffer.createUnpooled(needed2dSize);
            }
        }

        void ensure3d(int needed3dSize) {
            if (this.vol3dSize != needed3dSize) {
                this.vol3dSize = needed3dSize;
                this.temp3d = DensityBuffer.createUnpooled(needed3dSize);
                this.humid3d = DensityBuffer.createUnpooled(needed3dSize);
                this.cont3d = DensityBuffer.createUnpooled(needed3dSize);
                this.eros3d = DensityBuffer.createUnpooled(needed3dSize);
                this.weird3d = DensityBuffer.createUnpooled(needed3dSize);
            }
        }
    }

    @Unique
    private static final ThreadLocal<ChunkClimateScratch> CHUNKING$CLIMATE_SCRATCH =
            ThreadLocal.withInitial(ChunkClimateScratch::new);

    @Unique
    private static final class ChunkBiomeResolver implements net.minecraft.world.level.biome.NoiseBiomeResolver {
        private final Object[] resolved;
        private final int qx;
        private final int qy;
        private final int qz;
        private final int sizeZ;
        private final int sizeY;

        ChunkBiomeResolver(Object[] resolved, int qx, int qy, int qz, int sizeZ, int sizeY) {
            this.resolved = resolved;
            this.qx = qx;
            this.qy = qy;
            this.qz = qz;
            this.sizeZ = sizeZ;
            this.sizeY = sizeY;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Holder<Biome> getNoiseBiome(int x, int y, int z) {
            int xi = x - this.qx;
            int yi = y - this.qy;
            int zi = z - this.qz;
            return (Holder<Biome>) this.resolved[(xi * this.sizeZ + zi) * this.sizeY + yi];
        }
    }



    @Inject(method = "createResolverForChunk", at = @At("HEAD"), cancellable = true)
    @SuppressWarnings("unchecked")
    private void chunking$fastCreateResolverForChunk(
            Climate.Sampler sampler,
            int qx,
            int qy,
            int qz,
            int sizeX,
            int sizeY,
            int sizeZ,
            CallbackInfoReturnable<net.minecraft.world.level.biome.NoiseBiomeResolver> cir
    ) {
        if (!ModConfig.SIMD_NOISE || ((Object) this).getClass() != MultiNoiseBiomeSource.class) {
            return;
        }
        if (sizeX <= 0 || sizeY <= 0 || sizeZ <= 0) {
            return;
        }
        Climate.ParameterList<Holder<Biome>> params = this.parameters();
        if (!((Object) params instanceof ClimateParameterListAccess<?> paramAcc)) {
            return;
        }
        ClimateRTreeAccess<Holder<Biome>> rtree =
                ((ClimateParameterListAccess<Holder<Biome>>) paramAcc).chunking$index();
        if (rtree == null) {
            return;
        }

        int minX = QuartPos.toBlock(qx);
        int minY = QuartPos.toBlock(qy);
        int minZ = QuartPos.toBlock(qz);

        DensityVolume vol = new DensityVolume(sizeX, sizeY, sizeZ, minX, minY, minZ, 4, 4, 4);
        int volSize = vol.size();
        if (volSize <= 0) {
            return;
        }

        ChunkClimateScratch sc = CHUNKING$CLIMATE_SCRATCH.get();
        sc.ensureCommon(volSize, sizeY);

        Object[] resolved = new Object[volSize];
        long[] dQs = sc.dQs;
        boolean canColumnBatch = rtree.chunking$supportsColumnBatch();
        byte yState = canColumnBatch ? this.chunking$yInvariantState : -1;

        if (yState == 1) {
            // Y-invariant: sample once per column
            DensityVolume vol2d = new DensityVolume(sizeX, 1, sizeZ, minX, minY, minZ, 4, 4, 4);
            sc.ensure2d(vol2d.size());

            sampler.temperature().sampleVolume(sc.temp2d, vol2d);
            sampler.humidity().sampleVolume(sc.humid2d, vol2d);
            sampler.continentalness().sampleVolume(sc.cont2d, vol2d);
            sampler.erosion().sampleVolume(sc.eros2d, vol2d);
            sampler.weirdness().sampleVolume(sc.weird2d, vol2d);
            sampler.depth().sampleVolume(sc.depth, vol);

            float[] tArr = ((DensityBufferAccessor) sc.temp2d).chunking$values();
            float[] hArr = ((DensityBufferAccessor) sc.humid2d).chunking$values();
            float[] cArr = ((DensityBufferAccessor) sc.cont2d).chunking$values();
            float[] eArr = ((DensityBufferAccessor) sc.eros2d).chunking$values();
            float[] wArr = ((DensityBufferAccessor) sc.weird2d).chunking$values();
            float[] dArr = ((DensityBufferAccessor) sc.depth).chunking$values();

            for (int xi = 0; xi < sizeX; xi++) {
                int xColOff = xi * sizeZ;
                for (int zi = 0; zi < sizeZ; zi++) {
                    int idx2d = xColOff + zi;
                    int base = idx2d * sizeY;
                    for (int yi = 0; yi < sizeY; yi++) {
                        dQs[yi] = Climate.quantizeCoord(dArr[base + yi]);
                    }
                    rtree.chunking$searchColumnBatch(
                            Climate.quantizeCoord(tArr[idx2d]),
                            Climate.quantizeCoord(hArr[idx2d]),
                            Climate.quantizeCoord(cArr[idx2d]),
                            Climate.quantizeCoord(eArr[idx2d]),
                            Climate.quantizeCoord(wArr[idx2d]),
                            dQs, sizeY, resolved, base, 1
                    );
                }
            }

            cir.setReturnValue(new ChunkBiomeResolver(resolved, qx, qy, qz, sizeZ, sizeY));
            return;
        }

        sc.ensure3d(volSize);

        sampler.temperature().sampleVolume(sc.temp3d, vol);
        sampler.humidity().sampleVolume(sc.humid3d, vol);
        sampler.continentalness().sampleVolume(sc.cont3d, vol);
        sampler.erosion().sampleVolume(sc.eros3d, vol);
        sampler.depth().sampleVolume(sc.depth, vol);
        sampler.weirdness().sampleVolume(sc.weird3d, vol);

        float[] tArr = ((DensityBufferAccessor) sc.temp3d).chunking$values();
        float[] hArr = ((DensityBufferAccessor) sc.humid3d).chunking$values();
        float[] cArr = ((DensityBufferAccessor) sc.cont3d).chunking$values();
        float[] eArr = ((DensityBufferAccessor) sc.eros3d).chunking$values();
        float[] dArr = ((DensityBufferAccessor) sc.depth).chunking$values();
        float[] wArr = ((DensityBufferAccessor) sc.weird3d).chunking$values();

        boolean checkYConst = canColumnBatch && yState == 0;
        boolean allColumnsYConst = true;

        for (int xi = 0; xi < sizeX; xi++) {
            int xOff = xi * sizeZ * sizeY;
            for (int zi = 0; zi < sizeZ; zi++) {
                int base = xOff + zi * sizeY;
                float tf = tArr[base];
                float hf = hArr[base];
                float cf = cArr[base];
                float ef = eArr[base];
                float wf = wArr[base];

                boolean xzConst = checkYConst;
                if (xzConst) {
                    for (int yi = 1; yi < sizeY; yi++) {
                        int k = base + yi;
                        if (tArr[k] != tf || hArr[k] != hf || cArr[k] != cf || eArr[k] != ef || wArr[k] != wf) {
                            xzConst = false;
                            allColumnsYConst = false;
                            break;
                        }
                    }
                }

                if (xzConst) {
                    for (int yi = 0; yi < sizeY; yi++) {
                        dQs[yi] = Climate.quantizeCoord(dArr[base + yi]);
                    }
                    rtree.chunking$searchColumnBatch(
                            Climate.quantizeCoord(tf),
                            Climate.quantizeCoord(hf),
                            Climate.quantizeCoord(cf),
                            Climate.quantizeCoord(ef),
                            Climate.quantizeCoord(wf),
                            dQs, sizeY, resolved, base, 1
                    );
                } else {
                    for (int yi = 0; yi < sizeY; yi++) {
                        int k = base + yi;
                        resolved[k] = rtree.chunking$searchRaw(
                                Climate.quantizeCoord(tArr[k]),
                                Climate.quantizeCoord(hArr[k]),
                                Climate.quantizeCoord(cArr[k]),
                                Climate.quantizeCoord(eArr[k]),
                                Climate.quantizeCoord(dArr[k]),
                                Climate.quantizeCoord(wArr[k])
                        );
                    }
                }
            }
        }

        if (checkYConst) {
            if (!allColumnsYConst) {
                this.chunking$yInvariantState = -1;
            } else if (sizeY > 1) {
                // require multiple Y layers before trusting Y-invariance for future 2D samples
                this.chunking$yInvariantState = 1;
            }
        }

        cir.setReturnValue(new ChunkBiomeResolver(resolved, qx, qy, qz, sizeZ, sizeY));
    }
}

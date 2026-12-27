package com.chunking.engine.worldgen.biome;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;

// Thread-local chunk biome grid populated in a single AVX2 column-batch pass for wrapper
// BiomeSource delegates (e.g. Lithostitched InjectorBiomeSource wrapping MultiNoiseBiomeSource).
// Wrapper injectors still run unmodified while delegate.getNoiseBiome() resolves in O(1).
public final class ActiveBiomeGrid {
    private static final ThreadLocal<ActiveBiomeGrid> TL = ThreadLocal.withInitial(ActiveBiomeGrid::new);

    private MultiNoiseBiomeSource target;
    private Climate.Sampler sampler;
    private int baseQx;
    private int minQy;
    private int baseQz;
    private int totalYQuarts;
    private Object[] grid;

    private ActiveBiomeGrid() {}

    public static void activate(
            MultiNoiseBiomeSource target,
            Climate.Sampler sampler,
            int baseQx,
            int minQy,
            int baseQz,
            int totalYQuarts,
            Object[] grid
    ) {
        ActiveBiomeGrid s = TL.get();
        s.target = target;
        s.sampler = sampler;
        s.baseQx = baseQx;
        s.minQy = minQy;
        s.baseQz = baseQz;
        s.totalYQuarts = totalYQuarts;
        s.grid = grid;
    }

    public static void clear() {
        ActiveBiomeGrid s = TL.get();
        s.target = null;
        s.sampler = null;
        s.grid = null;
    }

    @SuppressWarnings("unchecked")
    public static Holder<Biome> lookup(MultiNoiseBiomeSource self, Climate.Sampler sampler, int qx, int qy, int qz) {
        ActiveBiomeGrid s = TL.get();
        if (self == null || s.target != self || s.sampler != sampler || s.grid == null) {
            return null;
        }
        int lx = qx - s.baseQx;
        int lz = qz - s.baseQz;
        int ly = qy - s.minQy;
        if ((lx | lz) >= 0 && lx < 4 && lz < 4 && ly >= 0 && ly < s.totalYQuarts) {
            return (Holder<Biome>) s.grid[(ly << 4) | (lz << 2) | lx];
        }
        return null;
    }
}

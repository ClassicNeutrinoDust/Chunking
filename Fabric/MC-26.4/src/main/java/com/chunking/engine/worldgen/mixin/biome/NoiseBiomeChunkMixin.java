package com.chunking.engine.worldgen.mixin.biome;

import com.chunking.engine.chunk.access.PalettedContainerAccess;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.NoiseBiomeChunk;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// O(1) uniform-section fast path for NoiseBiomeChunk.getNoiseBiome.
@Mixin(NoiseBiomeChunk.class)
public abstract class NoiseBiomeChunkMixin {
    @Shadow
    @Final
    private PalettedContainerRO<Holder<Biome>>[] noiseBiomeSections;

    @Shadow
    @Final
    private int ySize;

    @Shadow
    @Final
    private int minQuartY;

    /**
     * @author Chunking
     * @reason Return uniform section biome directly before calling PalettedContainerRO.get.
     */
    @Overwrite
    @SuppressWarnings("unchecked")
    public Holder<Biome> getNoiseBiome(int qx, int qy, int qz) {
        int relY = Math.clamp((long) qy - this.minQuartY, 0, this.ySize - 1);
        PalettedContainerRO<Holder<Biome>> sec = this.noiseBiomeSections[QuartPos.toSection(relY)];
        if ((Object) sec instanceof PalettedContainerAccess<?> rawAcc) {
            Holder<Biome> single = ((PalettedContainerAccess<Holder<Biome>>) rawAcc).chunking$getSingleUniformValue();
            if (single != null) {
                return single;
            }
        }
        return sec.get(qx & 3, relY & 3, qz & 3);
    }
}

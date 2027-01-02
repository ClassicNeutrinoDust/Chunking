package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.access.ChunkAccessCleanup;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import com.chunking.engine.chunk.access.PalettedDataAccess;
import net.minecraft.core.Holder;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collections;
import java.util.Map;
import java.util.Set;

// drops NoiseChunk after CARVERS; returns emptyMap()
@Mixin(ChunkAccess.class)
public abstract class ChunkAccessMixin implements ChunkAccessCleanup {
    @Shadow
    protected NoiseChunk noiseChunk;

    @Shadow
    @Final
    private Map<Structure, StructureStart> structureStarts;

    @Shadow
    @Final
    protected LevelChunkSection[] sections;

    @Override
    public void chunking$releaseNoiseChunk() {
        this.noiseChunk = null;
    }

    /**
     * @author Chunking
     * @reason Skip Consumer lambda and duplicate consecutive biome inserts across sections.
     */
    @Overwrite
    @SuppressWarnings("unchecked")
    public void collectBiomesInPalette(Set<Holder<Biome>> set) {
        Holder<Biome> lastAdded = null;
        LevelChunkSection[] secs = this.sections;
        for (int s = 0, n = secs.length; s < n; s++) {
            PalettedContainerRO<Holder<Biome>> biomes = secs[s].getBiomes();
            if ((Object) biomes instanceof PalettedContainerAccess<?> rawPca) {
                PalettedDataAccess<Holder<Biome>> da = ((PalettedContainerAccess<Holder<Biome>>) rawPca).chunking$dataAccess();
                if (da != null) {
                    Palette<Holder<Biome>> pal = da.chunking$palette();
                    if (da.chunking$storage() instanceof ZeroBitStorage) {
                        Holder<Biome> b = pal.valueFor(0);
                        if (b != lastAdded) {
                            set.add(b);
                            lastAdded = b;
                        }
                    } else {
                        int ps = pal.getSize();
                        for (int i = 0; i < ps; i++) {
                            Holder<Biome> b = pal.valueFor(i);
                            if (b != lastAdded) {
                                set.add(b);
                                lastAdded = b;
                            }
                        }
                    }
                    continue;
                }
            }
            biomes.forEachInPalette(set::add);
        }
    }

    @Inject(method = "getAllStarts", at = @At("HEAD"), cancellable = true)
    private void chunking$returnEmptyStartsZeroAlloc(CallbackInfoReturnable<Map<Structure, StructureStart>> cir) {
        if (this.structureStarts.isEmpty()) {
            cir.setReturnValue(Collections.emptyMap());
        }
    }
}

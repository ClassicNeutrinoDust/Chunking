package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.FastHeightmap;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.util.Set;

// Replaces vanilla per-block Set) scans with Set) to skip empty sections and direct-read non-empty
// sections without MutableBlockPos or ObjectListIterator churn.
@Mixin(Heightmap.class)
public abstract class HeightmapMixin {
    /**
     * @author Chunking
     * @reason Section-wise empty-skipping heightmap priming.
     */
    @Overwrite
    public static void primeHeightmaps(ChunkAccess chunk, Set<Heightmap.Types> types) {
        FastHeightmap.primeHeightmaps(chunk, types);
    }
}

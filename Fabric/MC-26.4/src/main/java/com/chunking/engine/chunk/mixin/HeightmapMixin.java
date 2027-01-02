package com.chunking.engine.chunk.mixin;

import com.chunking.engine.chunk.FastHeightmap;
import com.chunking.engine.chunk.access.HolderTagFlagsAccess;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.util.Set;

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

    /**
     * @author Chunking
     * @reason Avoid SetN.contains tag lookup on every OCEAN_FLOOR heightmap check.
     */
    @Overwrite
    private static boolean lambda$static$1(BlockState state) {
        if ((Object) state.getBlock().builtInRegistryHolder() instanceof HolderTagFlagsAccess acc) {
            return acc.chunking$isHeightmapMotion();
        }
        return state.is(BlockTags.BLOCKS_MOTION_IN_HEIGHTMAP);
    }
}

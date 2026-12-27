package com.chunking.engine.lighting.mixin;

import com.chunking.engine.chunk.access.PalettedContainerAccess;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.lighting.ChunkSkyLightSources;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.shapes.Shapes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

// Fast, bit-exact ChunkSkyLightSources.fillFrom and isEdgeOccluded avoiding MutableBlockPos churn,
// redundant VoxelShape occlusion checks on non-shape-occluding blocks, and repeated
// section/uniform-palette traversal across forest canopies.
@Mixin(ChunkSkyLightSources.class)
public abstract class ChunkSkyLightSourcesMixin {
    @Shadow
    @Final
    private int minY;

    @Shadow
    protected abstract void fill(int value);

    @Shadow
    protected abstract void set(int index, int value);

    @Shadow
    private static int index(int x, int z) {
        throw new AssertionError();
    }

    @Unique
    private static final class FillScratch {
        boolean[] onlyAir = new boolean[32];
        BlockState[] uniformStates = new BlockState[32];
        byte[] uniformKind = new byte[32];
    }

    @Unique
    private static final ThreadLocal<FillScratch> CHUNKING$FILL_SCRATCH_TL =
            ThreadLocal.withInitial(FillScratch::new);

    /**
     * @author Chunking
     * @reason Fast-path blocks that do not use shape-based light occlusion to skip VoxelShape lookups.
     */
    @Overwrite
    private static boolean isEdgeOccluded(BlockState above, BlockState below) {
        if (below.getLightDampening() != 0) {
            return true;
        }
        if (!above.useShapeForLightOcclusion() && !below.useShapeForLightOcclusion()) {
            return false;
        }
        return Shapes.faceShapeOccludes(
                LightEngine.getOcclusionShape(above, Direction.DOWN),
                LightEngine.getOcclusionShape(below, Direction.UP)
        );
    }

    /**
     * @author Chunking
     * @reason Precompute per-section air/uniform flags and scan columns using raw ints instead of MutableBlockPos.
     */
    @Overwrite
    @SuppressWarnings("unchecked")
    public void fillFrom(ChunkAccess chunk) {
        int highest = chunk.getHighestFilledSectionIndex();
        if (highest == -1) {
            this.fill(this.minY);
            return;
        }
        LevelChunkSection[] sections = chunk.getSections();
        int minSectionY = chunk.getMinSectionY();
        BlockState air = Blocks.AIR.defaultBlockState();

        int len = highest + 1;
        FillScratch scratch = CHUNKING$FILL_SCRATCH_TL.get();
        if (scratch.onlyAir.length < len) {
            scratch.onlyAir = new boolean[len];
            scratch.uniformStates = new BlockState[len];
            scratch.uniformKind = new byte[len];
        }
        boolean[] onlyAir = scratch.onlyAir;
        BlockState[] uniformStates = scratch.uniformStates;
        byte[] uniformKind = scratch.uniformKind;
        for (int s = 0; s < len; s++) {
            onlyAir[s] = false;
            uniformStates[s] = null;
            uniformKind[s] = 0;
            LevelChunkSection sec = sections[s];
            if (sec.hasOnlyAir()) {
                onlyAir[s] = true;
                continue;
            }
            PalettedContainer<BlockState> states = sec.getStates();
            if ((Object) states instanceof PalettedContainerAccess<?> acc) {
                BlockState val = ((PalettedContainerAccess<BlockState>) acc).chunking$getSingleUniformValue();
                if (val != null) {
                    uniformStates[s] = val;
                    if (val.getLightDampening() != 0) {
                        uniformKind[s] = 1;
                    } else if (!val.useShapeForLightOcclusion()) {
                        uniformKind[s] = 2;
                    }
                }
            }
        }

        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                int foundY = chunking$findLowestSourceYFast(
                        sections, onlyAir, uniformStates, uniformKind, minSectionY, highest, lx, lz, air
                );
                this.set(index(lx, lz), Math.max(foundY, this.minY));
            }
        }
        java.util.Arrays.fill(uniformStates, 0, len, null);
    }

    @Unique
    private int chunking$findLowestSourceYFast(
            LevelChunkSection[] sections,
            boolean[] onlyAir,
            BlockState[] uniformStates,
            byte[] uniformKind,
            int minSectionY,
            int highest,
            int lx,
            int lz,
            BlockState air
    ) {
        BlockState above = air;
        int aboveY = (minSectionY + highest + 1) << 4;
        for (int s = highest; s >= 0; s--) {
            int secBaseY = (minSectionY + s) << 4;
            if (onlyAir[s]) {
                if (above.useShapeForLightOcclusion() && isEdgeOccluded(above, air)) {
                    return aboveY;
                }
                above = air;
                aboveY = secBaseY;
                continue;
            }
            byte uk = uniformKind[s];
            if (uk == 1) {
                return aboveY;
            }
            if (uk == 2) {
                BlockState u = uniformStates[s];
                if (above.useShapeForLightOcclusion() && isEdgeOccluded(above, u)) {
                    return aboveY;
                }
                above = u;
                aboveY = secBaseY;
                continue;
            }
            LevelChunkSection sec = sections[s];
            for (int ly = 15; ly >= 0; ly--) {
                BlockState below = sec.getBlockState(lx, ly, lz);
                if (below.getLightDampening() != 0
                        || ((above.useShapeForLightOcclusion() || below.useShapeForLightOcclusion())
                            && isEdgeOccluded(above, below))) {
                    return aboveY;
                }
                above = below;
                aboveY--;
            }
        }
        return this.minY;
    }
}

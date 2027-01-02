package com.chunking.engine.worldgen.mixin.surface;

import com.chunking.engine.chunk.access.LevelChunkSectionAccess;
import com.chunking.engine.chunk.access.PalettedContainerAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.levelgen.Heightmap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

// direct section reads/writes with lastRead cache to skip duplicate
@Mixin(targets = "net.minecraft.world.level.levelgen.material.MaterialSystem$1")
public abstract class MaterialSystemColumnMixin {
    @Shadow
    @Final
    ChunkAccess val$protoChunk;

    @Shadow
    @Final
    BlockPos.MutableBlockPos val$columnPos;

    @Shadow
    @Final
    int val$minY;

    @Shadow
    @Final
    int val$maxY;

    @Unique
    private LevelChunkSection[] chunking$sections;

    @Unique
    private int chunking$minSecY;

    @Unique
    private int chunking$secCount;

    @Unique
    private int chunking$lastSecIdx;

    @Unique
    private LevelChunkSection chunking$lastSec;

    @Unique
    private PalettedContainer<BlockState> chunking$lastStates;

    @Unique
    private BlockState chunking$lastUniform;

    @Unique
    private int chunking$lastReadX;

    @Unique
    private int chunking$lastReadY;

    @Unique
    private int chunking$lastReadZ;

    @Unique
    private BlockState chunking$lastReadState;

    @Unique
    private static final BlockState CHUNKING$AIR = Blocks.AIR.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$STONE = Blocks.STONE.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$DEEPSLATE = Blocks.DEEPSLATE.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$DIRT = Blocks.DIRT.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$GRASS_BLOCK = Blocks.GRASS_BLOCK.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$SAND = Blocks.SAND.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$NETHERRACK = Blocks.NETHERRACK.defaultBlockState();
    @Unique
    private static final BlockState CHUNKING$END_STONE = Blocks.END_STONE.defaultBlockState();

    @Unique
    private static final Set<BlockState> CHUNKING$FAST_OPAQUE_SURFACES = chunking$buildFastOpaqueSet();

    @Unique
    private static Set<BlockState> chunking$buildFastOpaqueSet() {
        Set<BlockState> set = Collections.newSetFromMap(new IdentityHashMap<>(32));
        set.add(CHUNKING$STONE);
        set.add(CHUNKING$DEEPSLATE);
        set.add(CHUNKING$DIRT);
        set.add(CHUNKING$GRASS_BLOCK);
        set.add(CHUNKING$SAND);
        set.add(Blocks.RED_SAND.defaultBlockState());
        set.add(Blocks.SANDSTONE.defaultBlockState());
        set.add(Blocks.RED_SANDSTONE.defaultBlockState());
        set.add(Blocks.GRAVEL.defaultBlockState());
        set.add(Blocks.BEDROCK.defaultBlockState());
        set.add(Blocks.TERRACOTTA.defaultBlockState());
        set.add(CHUNKING$NETHERRACK);
        set.add(Blocks.TUFF.defaultBlockState());
        set.add(Blocks.GRANITE.defaultBlockState());
        set.add(Blocks.DIORITE.defaultBlockState());
        set.add(Blocks.ANDESITE.defaultBlockState());
        set.add(Blocks.SNOW_BLOCK.defaultBlockState());
        set.add(Blocks.PACKED_ICE.defaultBlockState());
        set.add(Blocks.CLAY.defaultBlockState());
        set.add(Blocks.MUD.defaultBlockState());
        set.add(Blocks.CALCITE.defaultBlockState());
        set.add(Blocks.BASALT.defaultBlockState());
        set.add(Blocks.BLACKSTONE.defaultBlockState());
        set.add(CHUNKING$END_STONE);
        set.add(Blocks.PODZOL.defaultBlockState());
        set.add(Blocks.COARSE_DIRT.defaultBlockState());
        set.add(Blocks.MYCELIUM.defaultBlockState());
        set.add(Blocks.SOUL_SAND.defaultBlockState());
        set.add(Blocks.SOUL_SOIL.defaultBlockState());
        return set;
    }

    @Unique
    private static boolean chunking$isFastOpaqueSurface(BlockState s) {
        if (s == CHUNKING$STONE || s == CHUNKING$DEEPSLATE || s == CHUNKING$DIRT
                || s == CHUNKING$GRASS_BLOCK || s == CHUNKING$SAND
                || s == CHUNKING$NETHERRACK || s == CHUNKING$END_STONE) {
            return true;
        }
        return CHUNKING$FAST_OPAQUE_SURFACES.contains(s);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initColumnCache(CallbackInfo ci) {
        this.chunking$sections = this.val$protoChunk.getSections();
        this.chunking$minSecY = this.val$protoChunk.getMinSectionY();
        this.chunking$secCount = this.chunking$sections.length;
        this.chunking$lastSecIdx = Integer.MIN_VALUE;
        this.chunking$lastReadY = Integer.MIN_VALUE;
    }

    @Unique
    @SuppressWarnings("unchecked")
    private BlockState chunking$refreshUniform(LevelChunkSection sec, PalettedContainer<BlockState> states) {
        BlockState uniform;
        if (sec.hasOnlyAir()) {
            uniform = CHUNKING$AIR;
        } else if ((Object) states instanceof PalettedContainerAccess<?> acc) {
            uniform = ((PalettedContainerAccess<BlockState>) acc).chunking$getSingleUniformValue();
        } else {
            uniform = null;
        }
        this.chunking$lastUniform = uniform;
        return uniform;
    }

    /**
     * @author Chunking
     * @reason Direct PalettedContainer read with uniform-section and last-read cache.
     */
    @Overwrite
    public BlockState getBlock(int y) {
        if (y < this.val$minY || y > this.val$maxY) {
            return CHUNKING$AIR;
        }
        int secIdx = (y >> 4) - this.chunking$minSecY;
        if (secIdx < 0 || secIdx >= this.chunking$secCount) {
            return CHUNKING$AIR;
        }
        PalettedContainer<BlockState> states;
        BlockState uniform;
        if (secIdx == this.chunking$lastSecIdx) {
            states = this.chunking$lastStates;
            uniform = this.chunking$lastUniform;
        } else {
            LevelChunkSection sec = this.chunking$sections[secIdx];
            this.chunking$lastSecIdx = secIdx;
            this.chunking$lastSec = sec;
            states = sec.getStates();
            this.chunking$lastStates = states;
            uniform = this.chunking$refreshUniform(sec, states);
        }
        int lx = this.val$columnPos.getX() & 15;
        int lz = this.val$columnPos.getZ() & 15;
        BlockState state = uniform != null ? uniform : states.get(lx, y & 15, lz);
        this.chunking$lastReadX = lx;
        this.chunking$lastReadY = y;
        this.chunking$lastReadZ = lz;
        this.chunking$lastReadState = state;
        return state;
    }

    /**
     * @author Chunking
     * @reason Reuse lastReadState to avoid duplicate getBlockState and fast-path solid-to-solid writes.
     */
    @Overwrite
    public void setBlock(int y, BlockState state) {
        if (y < this.val$minY || y > this.val$maxY) {
            return;
        }
        int secIdx = (y >> 4) - this.chunking$minSecY;
        if (secIdx >= 0 && secIdx < this.chunking$secCount) {
            LevelChunkSection sec;
            PalettedContainer<BlockState> states;
            BlockState uniform;
            if (secIdx == this.chunking$lastSecIdx) {
                sec = this.chunking$lastSec;
                states = this.chunking$lastStates;
                uniform = this.chunking$lastUniform;
            } else {
                sec = this.chunking$sections[secIdx];
                this.chunking$lastSecIdx = secIdx;
                this.chunking$lastSec = sec;
                states = sec.getStates();
                this.chunking$lastStates = states;
                uniform = this.chunking$refreshUniform(sec, states);
            }
            int lx = this.val$columnPos.getX() & 15;
            int ly = y & 15;
            int lz = this.val$columnPos.getZ() & 15;
            BlockState oldState;
            if (y == this.chunking$lastReadY && lx == this.chunking$lastReadX && lz == this.chunking$lastReadZ) {
                oldState = this.chunking$lastReadState;
            } else if (uniform != null) {
                oldState = uniform;
            } else {
                oldState = states.get(lx, ly, lz);
            }
            if (oldState == state) {
                return;
            }
            boolean fastOk = chunking$isFastOpaqueSurface(oldState) && chunking$isFastOpaqueSurface(state);
            if (!fastOk) {
                fastOk = !oldState.isAir() && !state.isAir()
                        && oldState.getFluidState().isEmpty() && state.getFluidState().isEmpty()
                        && Heightmap.Types.MOTION_BLOCKING.isOpaque().test(oldState)
                        && Heightmap.Types.MOTION_BLOCKING.isOpaque().test(state)
                        && !(oldState.getBlock() instanceof LeavesBlock)
                        && !(state.getBlock() instanceof LeavesBlock)
                        && !state.hasBlockEntity();
            }
            if (fastOk) {
                ((LevelChunkSectionAccess) sec).chunking$setBlockStateUnchecked(lx, ly, lz, state);
                this.chunking$lastUniform = null;
                this.chunking$lastReadX = lx;
                this.chunking$lastReadY = y;
                this.chunking$lastReadZ = lz;
                this.chunking$lastReadState = state;
                return;
            }
            this.chunking$lastUniform = null;
        }
        this.chunking$lastReadY = Integer.MIN_VALUE;
        this.val$protoChunk.setBlockState(this.val$columnPos.setY(y), state);
    }
}

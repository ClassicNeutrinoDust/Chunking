package com.chunking.engine.worldgen.mixin.feature;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.feature.TreeLeafScratch;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.LevelSimulatedReader;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;
import java.util.Set;

// Eliminates per-tree 7x HashSet<BlockPos>, Sets.union, Direction.values() array clones, and per-leaf
// BlockPos.immutable() allocations inside TreeFeature.updateLeaves, and avoids Predicate dispatch in
// validTreePos/isAirOrLeaves/isVine.
@Mixin(TreeFeature.class)
public abstract class TreeFeatureMixin {
    @Unique
    private static final int CHUNKING$MAX_LEAF_VOLUME = 262_144;

    @Unique
    private static final Direction[] CHUNKING$DIRS = Direction.values();

    /**
     * @author Chunking
     * @reason Avoid Predicate/CallbackInfoReturnable allocations on BlockGetter vine checks.
     */
    @Overwrite
    public static boolean isVine(LevelSimulatedReader level, BlockPos pos) {
        if (level instanceof BlockGetter bg) {
            return bg.getBlockState(pos).is(Blocks.VINE);
        }
        return level.isStateAtPosition(pos, s -> s.is(Blocks.VINE));
    }

    /**
     * @author Chunking
     * @reason Avoid Predicate/CallbackInfoReturnable allocations on BlockGetter air/leaves checks.
     */
    @Overwrite
    public static boolean isAirOrLeaves(LevelSimulatedReader level, BlockPos pos) {
        if (level instanceof BlockGetter bg) {
            BlockState state = bg.getBlockState(pos);
            return state.isAir() || state.is(BlockTags.LEAVES);
        }
        return level.isStateAtPosition(pos, s -> s.isAir() || s.is(BlockTags.LEAVES));
    }

    /**
     * @author Chunking
     * @reason Avoid Predicate/CallbackInfoReturnable allocations on BlockGetter tree-pos checks.
     */
    @Overwrite
    public static boolean validTreePos(LevelSimulatedReader level, BlockPos pos) {
        if (level instanceof BlockGetter bg) {
            BlockState state = bg.getBlockState(pos);
            return state.isAir() || state.is(BlockTags.REPLACEABLE_BY_TREES);
        }
        return level.isStateAtPosition(pos, s -> s.isAir() || s.is(BlockTags.REPLACEABLE_BY_TREES));
    }

    @Inject(method = "updateLeaves", at = @At("HEAD"), cancellable = true)
    private static void chunking$fastUpdateLeaves(
            LevelAccessor level,
            BoundingBox box,
            Set<BlockPos> logs,
            Set<BlockPos> decorations,
            Set<BlockPos> roots,
            CallbackInfoReturnable<DiscreteVoxelShape> cir
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS) {
            return;
        }
        int xSpan = box.getXSpan();
        int ySpan = box.getYSpan();
        int zSpan = box.getZSpan();
        if (xSpan <= 0 || ySpan <= 0 || zSpan <= 0 || xSpan > 1024 || ySpan > 1024 || zSpan > 1024) {
            return;
        }
        long volLong = (long) xSpan * (long) ySpan * (long) zSpan;
        if (volLong > CHUNKING$MAX_LEAF_VOLUME) {
            return;
        }
        int vol = (int) volLong;
        int minX = box.minX();
        int minY = box.minY();
        int minZ = box.minZ();

        DiscreteVoxelShape shape = new BitSetDiscreteVoxelShape(xSpan, ySpan, zSpan);
        for (BlockPos pos : decorations) {
            if (box.isInside(pos)) {
                shape.fill(pos.getX() - minX, pos.getY() - minY, pos.getZ() - minZ);
            }
        }
        for (BlockPos pos : roots) {
            if (box.isInside(pos)) {
                shape.fill(pos.getX() - minX, pos.getY() - minY, pos.getZ() - minZ);
            }
        }

        TreeLeafScratch scratch = TreeLeafScratch.acquire();
        final boolean isWorldGenRegion = level instanceof WorldGenRegion;
        ChunkAccess[] grid = null;
        int centerCx = 0;
        int centerCz = 0;
        int chunkMinY = 0;
        int chunkMaxY = 0;
        int chunkMinSec = 0;
        int lastGridIdx = -1;
        int lastSecIdx = -1;
        LevelChunkSection lastSec = null;
        BlockState airState = Blocks.AIR.defaultBlockState();
        try {
            if (isWorldGenRegion) {
                WorldGenRegion wgr = (WorldGenRegion) level;
                centerCx = wgr.getCenter().x();
                centerCz = wgr.getCenter().z();
                grid = scratch.grid;
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        ChunkAccess c = wgr.hasChunk(centerCx + dx, centerCz + dz)
                                ? wgr.getChunk(centerCx + dx, centerCz + dz)
                                : null;
                        grid[(dz + 1) * 3 + (dx + 1)] = c;
                    }
                }
                ChunkAccess centerChunk = grid[4];
                if (centerChunk != null) {
                    chunkMinY = centerChunk.getMinY();
                    chunkMaxY = chunkMinY + centerChunk.getHeight() - 1;
                    chunkMinSec = chunkMinY >> 4;
                } else {
                    Arrays.fill(grid, null);
                    grid = null;
                }
            }
            Arrays.fill(scratch.sizes, 0);
            byte[] queuedMask = scratch.queuedMask;
            if (queuedMask.length < vol) {
                queuedMask = new byte[Math.max(vol, queuedMask.length << 1)];
                scratch.queuedMask = queuedMask;
            }
            Arrays.fill(queuedMask, 0, vol, (byte) 0);

            for (BlockPos pos : logs) {
                if (!box.isInside(pos)) {
                    continue;
                }
                int rx = pos.getX() - minX;
                int ry = pos.getY() - minY;
                int rz = pos.getZ() - minZ;
                int idx = (ry * zSpan + rz) * xSpan + rx;
                if ((queuedMask[idx] & 1) == 0) {
                    queuedMask[idx] |= 1;
                    scratch.push(0, (ry << 20) | (rz << 10) | rx);
                }
            }

            BlockPos.MutableBlockPos curPos = scratch.curPos;
            BlockPos.MutableBlockPos nbPos = scratch.nbPos;
            int dist = 0;
            while (true) {
                while (dist < 7 && scratch.sizes[dist] == 0) {
                    dist++;
                }
                if (dist >= 7) {
                    break;
                }
                int sz = --scratch.sizes[dist];
                int packed = scratch.buckets[dist][sz];
                int rx = packed & 1023;
                int rz = (packed >>> 10) & 1023;
                int ry = packed >>> 20;
                if (dist != 0 && shape.isFull(rx, ry, rz)) {
                    continue;
                }

                int wx = minX + rx;
                int wy = minY + ry;
                int wz = minZ + rz;
                if (dist != 0) {
                    curPos.set(wx, wy, wz);
                    BlockState state = null;
                    if (grid != null && wy >= chunkMinY && wy <= chunkMaxY) {
                        int dcx = (wx >> 4) - centerCx;
                        int dcz = (wz >> 4) - centerCz;
                        if (dcx >= -1 && dcx <= 1 && dcz >= -1 && dcz <= 1) {
                            int gIdx = (dcz + 1) * 3 + (dcx + 1);
                            int sIdx = (wy >> 4) - chunkMinSec;
                            LevelChunkSection sec;
                            if (gIdx == lastGridIdx && sIdx == lastSecIdx) {
                                sec = lastSec;
                            } else {
                                ChunkAccess c = grid[gIdx];
                                sec = (c != null) ? c.getSection(sIdx) : null;
                                lastGridIdx = gIdx;
                                lastSecIdx = sIdx;
                                lastSec = sec;
                            }
                            state = (sec == null || sec.hasOnlyAir()) ? airState : sec.getBlockState(wx & 15, wy & 15, wz & 15);
                        }
                    }
                    if (state == null) {
                        state = level.getBlockState(curPos);
                    }
                    if (state.hasProperty(BlockStateProperties.DISTANCE)) {
                        BlockState updated = state.setValue(BlockStateProperties.DISTANCE, dist);
                        if (updated != state) {
                            level.setBlock(isWorldGenRegion ? curPos : curPos.immutable(), updated, 19);
                        }
                    }
                }
                shape.fill(rx, ry, rz);

                for (int d = 0; d < CHUNKING$DIRS.length; d++) {
                    Direction dir = CHUNKING$DIRS[d];
                    int nrx = rx + dir.getStepX();
                    int nry = ry + dir.getStepY();
                    int nrz = rz + dir.getStepZ();
                    if (nrx < 0 || nrx >= xSpan || nry < 0 || nry >= ySpan || nrz < 0 || nrz >= zSpan) {
                        continue;
                    }
                    if (shape.isFull(nrx, nry, nrz)) {
                        continue;
                    }
                    int nwx = minX + nrx;
                    int nwy = minY + nry;
                    int nwz = minZ + nrz;
                    BlockState ns = null;
                    if (grid != null && nwy >= chunkMinY && nwy <= chunkMaxY) {
                        int dcx = (nwx >> 4) - centerCx;
                        int dcz = (nwz >> 4) - centerCz;
                        if (dcx >= -1 && dcx <= 1 && dcz >= -1 && dcz <= 1) {
                            int gIdx = (dcz + 1) * 3 + (dcx + 1);
                            int sIdx = (nwy >> 4) - chunkMinSec;
                            LevelChunkSection sec;
                            if (gIdx == lastGridIdx && sIdx == lastSecIdx) {
                                sec = lastSec;
                            } else {
                                ChunkAccess c = grid[gIdx];
                                sec = (c != null) ? c.getSection(sIdx) : null;
                                lastGridIdx = gIdx;
                                lastSecIdx = sIdx;
                                lastSec = sec;
                            }
                            ns = (sec == null || sec.hasOnlyAir()) ? airState : sec.getBlockState(nwx & 15, nwy & 15, nwz & 15);
                        }
                    }
                    if (ns == null) {
                        nbPos.set(nwx, nwy, nwz);
                        ns = level.getBlockState(nbPos);
                    }
                    if (ns.isAir()) {
                        continue;
                    }
                    int optDist;
                    if (ns.is(BlockTags.LOGS)) {
                        optDist = 0;
                    } else if (ns.hasProperty(BlockStateProperties.DISTANCE)) {
                        optDist = ns.getValue(BlockStateProperties.DISTANCE);
                    } else {
                        continue;
                    }
                    int newDist = Math.min(optDist, dist + 1);
                    if (newDist < 7) {
                        int nIdx = (nry * zSpan + nrz) * xSpan + nrx;
                        int bit = 1 << newDist;
                        if ((queuedMask[nIdx] & bit) == 0) {
                            queuedMask[nIdx] |= (byte) bit;
                            scratch.push(newDist, (nry << 20) | (nrz << 10) | nrx);
                        }
                        if (newDist < dist) {
                            dist = newDist;
                        }
                    }
                }
            }
        } finally {
            if (grid != null) {
                Arrays.fill(grid, null);
            }
            scratch.inUse = false;
        }
        cir.setReturnValue(shape);
    }
}

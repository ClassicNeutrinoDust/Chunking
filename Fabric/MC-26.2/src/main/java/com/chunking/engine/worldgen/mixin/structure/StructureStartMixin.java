package com.chunking.engine.worldgen.mixin.structure;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.pools.EmptyPoolElement;
import net.minecraft.world.level.levelgen.structure.pools.FeaturePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.LegacySinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.ListPoolElement;
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement;
import net.minecraft.world.level.levelgen.structure.pools.StructurePoolElement;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicInteger;

// Makes StructureStart.references atomic and synchronizes per-piece postProcess across chunk workers.
@Mixin(StructureStart.class)
public abstract class StructureStartMixin {
    @Shadow
    private int references;

    // Initialized in <init> (mixin field)
    @Unique
    private volatile AtomicInteger chunking$referencesAtomic;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void chunking$initAtomicReferences(CallbackInfo ci) {
        this.chunking$referencesAtomic = new AtomicInteger(this.references);
    }

    @Redirect(
            method = {"canBeReferenced", "getReferences", "createTag"},
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/world/level/levelgen/structure/StructureStart;references:I",
                    opcode = Opcodes.GETFIELD
            )
    )
    private int chunking$getAtomicReferences(StructureStart self) {
        return this.chunking$referencesAtomic.get();
    }

    /**
     * @author Chunking
     * @reason Thread-safe atomic increment for StructureStart.references across parallel workers.
     */
    @Overwrite
    public void addReference() {
        this.chunking$referencesAtomic.incrementAndGet();
    }

    @WrapOperation(
            method = "placeInChunk",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/structure/StructurePiece;postProcess(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/chunk/ChunkGenerator;Lnet/minecraft/util/RandomSource;Lnet/minecraft/world/level/levelgen/structure/BoundingBox;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/core/BlockPos;)V"
            )
    )
    private void chunking$syncPiecePostProcess(
            StructurePiece piece,
            WorldGenLevel level,
            StructureManager structureManager,
            ChunkGenerator generator,
            RandomSource random,
            BoundingBox box,
            ChunkPos chunkPos,
            BlockPos pos,
            Operation<Void> original
    ) {
        if (piece.getClass() == PoolElementStructurePiece.class) {
            StructurePoolElement element = ((PoolElementStructurePiece) piece).getElement();
            if (chunking$isImmutablePoolElement(element)) {
                original.call(piece, level, structureManager, generator, random, box, chunkPos, pos);
                return;
            }
        }
        synchronized (piece) {
            original.call(piece, level, structureManager, generator, random, box, chunkPos, pos);
        }
    }

    @Unique
    private static final ClassValue<Boolean> CHUNKING$IMMUTABLE_SINGLE_SUBCLASS = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> cls) {
            if (!SinglePoolElement.class.isAssignableFrom(cls)) {
                return Boolean.FALSE;
            }
            Class<?> cur = cls;
            while (cur != null && cur != SinglePoolElement.class && cur != Object.class) {
                for (Field f : cur.getDeclaredFields()) {
                    int mods = f.getModifiers();
                    if (!Modifier.isStatic(mods) && !Modifier.isFinal(mods)) {
                        return Boolean.FALSE;
                    }
                }
                cur = cur.getSuperclass();
            }
            return Boolean.TRUE;
        }
    };

    @Unique
    private static boolean chunking$isImmutablePoolElement(StructurePoolElement element) {
        if (element == null) {
            return false;
        }
        Class<?> elemCls = element.getClass();
        if (elemCls == SinglePoolElement.class
                || elemCls == LegacySinglePoolElement.class
                || elemCls == EmptyPoolElement.class) {
            return true;
        }
        if (elemCls == ListPoolElement.class) {
            java.util.List<StructurePoolElement> children = ((ListPoolElement) element).getElements();
            for (int i = 0, n = children.size(); i < n; i++) {
                if (!chunking$isImmutablePoolElement(children.get(i))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }
}

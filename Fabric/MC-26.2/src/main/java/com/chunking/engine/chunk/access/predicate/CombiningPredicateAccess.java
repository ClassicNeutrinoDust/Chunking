package com.chunking.engine.chunk.access.predicate;

import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;

import java.util.List;

public interface CombiningPredicateAccess {
    List<BlockPredicate> chunking$predicates();
}

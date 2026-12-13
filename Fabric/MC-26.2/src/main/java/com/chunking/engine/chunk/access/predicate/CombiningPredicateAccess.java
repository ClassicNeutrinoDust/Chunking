package com.chunking.engine.chunk.access.predicate;

import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;

import java.util.List;

// Exposes CombiningPredicate.predicates without reflection or package-visibility issues.
public interface CombiningPredicateAccess {
    List<BlockPredicate> chunking$predicates();
}

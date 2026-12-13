package com.chunking.engine.worldgen.surface.access;

import net.minecraft.world.level.levelgen.SurfaceRules;

import java.util.List;

// Exposes the child SurfaceRules.RuleSource list on SurfaceRules$SequenceRuleSource so nested
// sequences flatten directly without allocating intermediate SurfaceRule wrappers.
public interface SequenceSourceAccess {
    List<SurfaceRules.RuleSource> chunking$sequence();
}

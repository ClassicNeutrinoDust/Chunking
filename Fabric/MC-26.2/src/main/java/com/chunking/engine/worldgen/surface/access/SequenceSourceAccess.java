package com.chunking.engine.worldgen.surface.access;

import net.minecraft.world.level.levelgen.SurfaceRules;

import java.util.List;

public interface SequenceSourceAccess {
    List<SurfaceRules.RuleSource> chunking$sequence();
}

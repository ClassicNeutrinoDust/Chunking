package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.synth.ImprovedNoise;

// Exposes pre-compacted active octaves and pre-multiplied scales from PerlinNoise.
public interface PerlinNoiseAccess {
    ImprovedNoise[] chunking$activeOctaves();

    double[] chunking$activeInputFactors();

    double[] chunking$activeCombinedScales();
}

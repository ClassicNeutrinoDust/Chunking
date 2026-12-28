package com.chunking.engine.noise.access;

import net.minecraft.world.level.levelgen.synth.ImprovedNoise;

// active octaves + premult scales
public interface PerlinNoiseAccess {
    ImprovedNoise[] chunking$activeOctaves();

    double[] chunking$activeInputFactors();

    double[] chunking$activeCombinedScales();
}

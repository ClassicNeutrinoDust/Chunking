package com.chunking.engine.worldgen.noise;

import net.minecraft.core.Direction;

public interface GradientSamplerAccess {
    Direction.Axis chunking$axis();

    float chunking$compute(int coord);
}

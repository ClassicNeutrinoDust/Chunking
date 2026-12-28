package com.chunking.engine.client.mixin.accessor;

import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Particle.class)
public interface ParticlePositionAccessor {
    @Accessor("x")
    double chunking$x();

    @Accessor("y")
    double chunking$y();

    @Accessor("z")
    double chunking$z();
}

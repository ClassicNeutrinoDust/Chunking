package com.chunking.engine.worldgen.mixin.random;

import com.chunking.engine.worldgen.mixin.accessor.random.Xoroshiro128PlusPlusAccessor;
import com.chunking.engine.worldgen.random.XoroshiroAccess;
import net.minecraft.world.level.levelgen.MarsagliaPolarGaussian;
import net.minecraft.world.level.levelgen.RandomSupport;
import net.minecraft.world.level.levelgen.Xoroshiro128PlusPlus;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

// Eliminates Xoroshiro128PlusPlus and Seed128bit allocations in XoroshiroRandomSource.setSeed
// and enables zero-allocation positional RNG resets via XoroshiroAccess.
@Mixin(XoroshiroRandomSource.class)
public abstract class XoroshiroRandomSourceMixin implements XoroshiroAccess {
    @Shadow
    private Xoroshiro128PlusPlus randomNumberGenerator;

    @Shadow
    @Final
    private MarsagliaPolarGaussian gaussianSource;

    @Override
    public void chunking$reset128(long seedLo, long seedHi) {
        if ((seedLo | seedHi) == 0L) {
            seedLo = RandomSupport.GOLDEN_RATIO_64;
            seedHi = RandomSupport.SILVER_RATIO_64;
        }
        Xoroshiro128PlusPlusAccessor acc = (Xoroshiro128PlusPlusAccessor) this.randomNumberGenerator;
        acc.chunking$setSeedLo(seedLo);
        acc.chunking$setSeedHi(seedHi);
        this.gaussianSource.reset();
    }

    /**
     * @author Chunking
     * @reason Reuse the existing Xoroshiro128PlusPlus state and skip Seed128bit record allocation on setSeed.
     */
    @Overwrite
    public void setSeed(long seed) {
        long unmixedLo = seed ^ RandomSupport.SILVER_RATIO_64;
        long unmixedHi = unmixedLo + RandomSupport.GOLDEN_RATIO_64;
        chunking$reset128(RandomSupport.mixStafford13(unmixedLo), RandomSupport.mixStafford13(unmixedHi));
    }
}

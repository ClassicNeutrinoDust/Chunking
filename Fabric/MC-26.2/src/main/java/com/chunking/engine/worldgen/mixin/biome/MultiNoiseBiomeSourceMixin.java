package com.chunking.engine.worldgen.mixin.biome;

import com.chunking.engine.base.config.ModConfig;
import com.chunking.engine.worldgen.biome.access.ClimateParameterListAccess;
import com.chunking.engine.worldgen.biome.access.ClimateRTreeAccess;
import com.chunking.engine.worldgen.biome.access.ClimateSamplerAccess;
import com.chunking.engine.base.compat.ModCompat;
import com.chunking.engine.worldgen.biome.access.MultiNoiseBiomeSourceAccess;
import com.mojang.datafixers.util.Either;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Function;

@Mixin(MultiNoiseBiomeSource.class)
public abstract class MultiNoiseBiomeSourceMixin implements MultiNoiseBiomeSourceAccess {
    @Shadow
    @Final
    private Either<Climate.ParameterList<Holder<Biome>>, Holder<MultiNoiseBiomeSourceParameterList>> parameters;

    @Unique
    private record CachedParams(
            Either<Climate.ParameterList<Holder<Biome>>, Holder<MultiNoiseBiomeSourceParameterList>> either,
            Climate.ParameterList<Holder<Biome>> params
    ) {}

    @Unique
    private volatile CachedParams chunking$cachedParams;

    @Override
    public Climate.ParameterList<Holder<Biome>> chunking$parameters() {
        Either<Climate.ParameterList<Holder<Biome>>, Holder<MultiNoiseBiomeSourceParameterList>> p = this.parameters;
        CachedParams cached = this.chunking$cachedParams;
        if (cached != null && cached.either == p) {
            return cached.params;
        }
        Climate.ParameterList<Holder<Biome>> resolved = p.map(Function.identity(), holder -> holder.value().parameters());
        this.chunking$cachedParams = new CachedParams(p, resolved);
        return resolved;
    }

    @Inject(
            method = "getNoiseBiome(IIILnet/minecraft/world/level/biome/Climate$Sampler;)Lnet/minecraft/core/Holder;",
            at = @At("HEAD"),
            cancellable = true
    )
    @SuppressWarnings("unchecked")
    private void chunking$fastGetNoiseBiome(
            int qx,
            int qy,
            int qz,
            Climate.Sampler sampler,
            CallbackInfoReturnable<Holder<Biome>> cir
    ) {
        if (ModConfig.SIMD_NOISE
                && ModCompat.isVanillaMultiNoiseSource((BiomeSource) (Object) this)
                && (Object) sampler instanceof ClimateSamplerAccess sAcc) {
            Climate.ParameterList<Holder<Biome>> params = this.chunking$parameters();
            if (ModCompat.isVanillaMultiNoiseParams(params)
                    && (Object) params instanceof ClimateParameterListAccess<?> plAcc) {
                ClimateRTreeAccess<Holder<Biome>> rtree =
                        ((ClimateParameterListAccess<Holder<Biome>>) plAcc).chunking$index();
                if (rtree != null) {
                    Holder<Biome> res = sAcc.chunking$sampleAndSearchRaw(qx, qy, qz, rtree);
                    if (res != null) {
                        cir.setReturnValue(res);
                        return;
                    }
                }
            } else if (ModCompat.isTerraBlenderInitializedParams(params)) {
                Climate.ParameterList<?> tlParams = ModCompat.threadLocalTerraBlenderParams(params);
                Holder<Biome> res = sAcc.chunking$sampleAndSearchTerraBlenderRaw(qx, qy, qz, tlParams);
                if (res != null) {
                    cir.setReturnValue(res);
                    return;
                }
            }
        }
    }
}

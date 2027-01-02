package com.chunking.engine.worldgen.surface;

import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.util.Mth;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.material.MaterialRuleContext;
import net.minecraft.world.level.levelgen.material.condition.AbovePreliminarySurfaceCondition;
import net.minecraft.world.level.levelgen.material.condition.BiomeCondition;
import net.minecraft.world.level.levelgen.material.condition.ConditionEvaluator;
import net.minecraft.world.level.levelgen.material.condition.MaterialCondition;
import net.minecraft.world.level.levelgen.material.condition.StoneDepthCondition;
import net.minecraft.world.level.levelgen.material.condition.VerticalGradientCondition;
import net.minecraft.world.level.levelgen.material.condition.YCondition;
import net.minecraft.world.level.levelgen.material.rule.BlockRule;
import net.minecraft.world.level.levelgen.material.rule.ConditionRule;
import net.minecraft.world.level.levelgen.material.rule.MaterialRule;
import net.minecraft.world.level.levelgen.material.rule.OreVeinRule;
import net.minecraft.world.level.levelgen.material.rule.RuleEvaluator;
import net.minecraft.world.level.levelgen.material.rule.SequenceRule;
import net.minecraft.world.level.levelgen.placement.CaveSurface;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// flattened concrete RuleEvaluator hierarchy with constant-condition
public final class FastMaterialRules {
    private FastMaterialRules() {}

    public static final RuleEvaluator NOOP = new NoopRule();
    public static final ConditionEvaluator ALWAYS_TRUE = new ConstCondition(true);
    public static final ConditionEvaluator ALWAYS_FALSE = new ConstCondition(false);

    private static final Object NOT_CONST = new Object();
    private static final int CONST_CACHE_MAX = 4096;
    private static final ConcurrentHashMap<ConstSecKey, Object> CONST_BLOCK_CACHE = new ConcurrentHashMap<>(512);
    private static final ConcurrentHashMap<BlockState, SectionSpec> CONST_SPEC_CACHE = new ConcurrentHashMap<>(64);

    private static final class ConstSecKey {
        MaterialRule rule;
        Holder<Biome> biome;
        int secMinY;
        int hash;

        ConstSecKey(MaterialRule rule, Holder<Biome> biome, int secMinY) {
            set(rule, biome, secMinY);
        }

        ConstSecKey set(MaterialRule rule, Holder<Biome> biome, int secMinY) {
            this.rule = rule;
            this.biome = biome;
            this.secMinY = secMinY;
            int h = System.identityHashCode(rule);
            h = 31 * h + System.identityHashCode(biome);
            h = 31 * h + secMinY;
            this.hash = h;
            return this;
        }

        @Override
        public int hashCode() {
            return this.hash;
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof ConstSecKey o)) return false;
            return this.secMinY == o.secMinY && this.rule == o.rule && this.biome == o.biome;
        }
    }

    private static final ThreadLocal<ConstSecKey> LOOKUP_KEY_TL =
            ThreadLocal.withInitial(() -> new ConstSecKey(null, null, 0));

    public static Object lookupConstSectionBlock(MaterialRule root, Holder<Biome> singleBiome, int secMinY, boolean belowPrelim) {
        int keyY = (secMinY << 1) | (belowPrelim ? 1 : 0);
        ConstSecKey key = LOOKUP_KEY_TL.get().set(root, singleBiome, keyY);
        try {
            return CONST_BLOCK_CACHE.get(key);
        } finally {
            key.rule = null;
            key.biome = null;
        }
    }

    public static void recordConstSectionBlock(MaterialRule root, Holder<Biome> singleBiome, int secMinY, boolean belowPrelim, BlockState constBlock) {
        if (CONST_BLOCK_CACHE.size() >= CONST_CACHE_MAX) {
            CONST_BLOCK_CACHE.clear();
        }
        int keyY = (secMinY << 1) | (belowPrelim ? 1 : 0);
        CONST_BLOCK_CACHE.putIfAbsent(new ConstSecKey(root, singleBiome, keyY), constBlock != null ? constBlock : NOT_CONST);
    }

    public static SectionSpec constSectionSpec(BlockState block) {
        SectionSpec cached = CONST_SPEC_CACHE.get(block);
        if (cached != null) {
            return cached;
        }
        SectionSpec created = new SectionSpec(
                new BlockRule(block), null, null,
                -1, -1, 0, -1, false,
                false, false, false, false,
                block, block, Integer.MIN_VALUE, Integer.MAX_VALUE
        );
        SectionSpec prev = CONST_SPEC_CACHE.putIfAbsent(block, created);
        return prev != null ? prev : created;
    }

    private static final class CompileTracker {
        boolean hasStoneDepth;
        boolean hasWater;
        int maxFloorNoSurf = -1;
        int maxFloorWithSurf = -1;
        int maxFloorSecRange = 0;
        int maxFloorSecOffset = -1;
        boolean floorSecWithSurf;
        int vgCount;
        int vgTrueY = Integer.MIN_VALUE;
        int vgFalseY = Integer.MAX_VALUE;

        boolean hasAnyFloorCondition() {
            return this.maxFloorNoSurf >= 0 || this.maxFloorWithSurf >= 0 || this.maxFloorSecRange > 0;
        }

        void mergeFrom(CompileTracker other) {
            if (other.hasStoneDepth) this.hasStoneDepth = true;
            if (other.hasWater) this.hasWater = true;
            if (other.maxFloorNoSurf > this.maxFloorNoSurf) this.maxFloorNoSurf = other.maxFloorNoSurf;
            if (other.maxFloorWithSurf > this.maxFloorWithSurf) this.maxFloorWithSurf = other.maxFloorWithSurf;
            if (other.maxFloorSecRange > this.maxFloorSecRange) this.maxFloorSecRange = other.maxFloorSecRange;
            if (other.maxFloorSecOffset > this.maxFloorSecOffset) this.maxFloorSecOffset = other.maxFloorSecOffset;
            if (other.floorSecWithSurf) this.floorSecWithSurf = true;
            if (other.vgCount > 0) {
                if (this.vgCount == 0) {
                    this.vgTrueY = other.vgTrueY;
                    this.vgFalseY = other.vgFalseY;
                }
                this.vgCount += other.vgCount;
            }
        }
    }

    public static final class SectionSpec {
        public final RuleEvaluator rule;
        public final RuleEvaluator belowPrelimRule;
        public final RuleEvaluator deepRule;
        public final int maxFloorNoSurf;
        public final int maxFloorWithSurf;
        public final int maxFloorSecRange;
        public final int maxFloorSecOffset;
        public final boolean floorSecWithSurf;
        public final boolean hasStoneDepth;
        public final boolean belowPrelimHasStoneDepth;
        public final boolean deepHasStoneDepth;
        public final boolean hasWater;
        public final BlockState constBlock;
        public final BlockState belowPrelimConstBlock;
        public final int vgTrueY;
        public final int vgFalseY;

        public SectionSpec(
                RuleEvaluator rule,
                RuleEvaluator belowPrelimRule,
                RuleEvaluator deepRule,
                int maxFloorNoSurf,
                int maxFloorWithSurf,
                int maxFloorSecRange,
                int maxFloorSecOffset,
                boolean floorSecWithSurf,
                boolean hasStoneDepth,
                boolean belowPrelimHasStoneDepth,
                boolean deepHasStoneDepth,
                boolean hasWater,
                BlockState constBlock,
                BlockState belowPrelimConstBlock,
                int vgTrueY,
                int vgFalseY
        ) {
            this.rule = rule;
            this.belowPrelimRule = belowPrelimRule;
            this.deepRule = deepRule;
            this.maxFloorNoSurf = maxFloorNoSurf;
            this.maxFloorWithSurf = maxFloorWithSurf;
            this.maxFloorSecRange = maxFloorSecRange;
            this.maxFloorSecOffset = maxFloorSecOffset;
            this.floorSecWithSurf = floorSecWithSurf;
            this.hasStoneDepth = hasStoneDepth;
            this.belowPrelimHasStoneDepth = belowPrelimHasStoneDepth;
            this.deepHasStoneDepth = deepHasStoneDepth;
            this.hasWater = hasWater;
            this.constBlock = constBlock;
            this.belowPrelimConstBlock = belowPrelimConstBlock;
            this.vgTrueY = vgTrueY;
            this.vgFalseY = vgFalseY;
        }

        public boolean hasSingleVerticalGradient() {
            return this.vgTrueY != Integer.MIN_VALUE && this.vgFalseY != Integer.MAX_VALUE;
        }

        public int computeFastDeepThreshold(MaterialRuleContext ctx) {
            int best = this.maxFloorNoSurf >= 0 ? this.maxFloorNoSurf : Integer.MIN_VALUE / 2;
            if (this.maxFloorWithSurf >= 0) {
                int ws = this.maxFloorWithSurf + ctx.surfaceDepth();
                if (ws > best) best = ws;
            }
            return best + 2;
        }

        public int computeDeepThreshold(MaterialRuleContext ctx) {
            int best = this.maxFloorNoSurf >= 0 ? this.maxFloorNoSurf : Integer.MIN_VALUE / 2;
            if (this.maxFloorWithSurf >= 0) {
                int ws = this.maxFloorWithSurf + ctx.surfaceDepth();
                if (ws > best) best = ws;
            }
            if (this.maxFloorSecRange > 0) {
                int sec = (int) Math.ceil(Mth.map(ctx.getSurfaceSecondary(), -1.0D, 1.0D, 0.0D, (double) this.maxFloorSecRange));
                if (sec < 0) sec = 0;
                int sLim = this.maxFloorSecOffset + (this.floorSecWithSurf ? Math.max(0, ctx.surfaceDepth()) : 0) + sec;
                if (sLim > best) best = sLim;
            }
            return best + 2;
        }
    }

    public static SectionSpec specializeForSection(
            MaterialRule root,
            MaterialRuleContext ctx,
            int secMinY,
            int secMaxY,
            boolean belowPrelimSurface,
            Map<OreVeinRule, RuleEvaluator> sharedOreRules
    ) {
        return specializeForSection(root, ctx, secMinY, secMaxY, belowPrelimSurface, sharedOreRules, null);
    }

    public static SectionSpec specializeForSection(
            MaterialRule root,
            MaterialRuleContext ctx,
            int secMinY,
            int secMaxY,
            boolean belowPrelimSurface,
            Map<OreVeinRule, RuleEvaluator> sharedOreRules,
            Set<Holder<Biome>> secBiomes
    ) {
        CompileTracker tracker = new CompileTracker();
        RuleEvaluator rule = compileRuleForSection(root, ctx, secMinY, secMaxY, belowPrelimSurface, false, sharedOreRules, secBiomes, tracker);
        if (rule == null) {
            rule = NOOP;
        }
        RuleEvaluator belowRule = null;
        boolean belowHasStoneDepth = false;
        RuleEvaluator deepRule = null;
        boolean deepHasStoneDepth = false;
        if (!belowPrelimSurface) {
            CompileTracker belowTracker = new CompileTracker();
            RuleEvaluator br = compileRuleForSection(root, ctx, secMinY, secMaxY, true, false, sharedOreRules, secBiomes, belowTracker);
            belowRule = br != null ? br : NOOP;
            belowHasStoneDepth = belowTracker.hasStoneDepth;
            if (tracker.hasAnyFloorCondition()) {
                CompileTracker deepTracker = new CompileTracker();
                RuleEvaluator dr = compileRuleForSection(root, ctx, secMinY, secMaxY, false, true, sharedOreRules, secBiomes, deepTracker);
                dr = dr != null ? dr : NOOP;
                if (dr != rule) {
                    deepRule = dr;
                    deepHasStoneDepth = deepTracker.hasStoneDepth;
                }
            }
        }
        BlockState constBlock = (rule instanceof BlockRule br) ? br.resultState() : null;
        BlockState belowPrelimConstBlock = belowPrelimSurface
                ? constBlock
                : (belowRule instanceof BlockRule br ? br.resultState() : null);
        int vgTrueY = (tracker.vgCount == 1) ? tracker.vgTrueY : Integer.MIN_VALUE;
        int vgFalseY = (tracker.vgCount == 1) ? tracker.vgFalseY : Integer.MAX_VALUE;
        return new SectionSpec(
                rule, belowRule, deepRule,
                tracker.maxFloorNoSurf, tracker.maxFloorWithSurf,
                tracker.maxFloorSecRange, tracker.maxFloorSecOffset, tracker.floorSecWithSurf,
                tracker.hasStoneDepth, belowHasStoneDepth, deepHasStoneDepth, tracker.hasWater,
                constBlock, belowPrelimConstBlock, vgTrueY, vgFalseY
        );
    }

    public static SectionSpec pruneEmptyOre(SectionSpec spec, int secMinY, int secMaxY) {
        RuleEvaluator pruned = pruneEmptyOreForSection(spec.rule, secMinY, secMaxY);
        RuleEvaluator prunedBelow = spec.belowPrelimRule != null
                ? pruneEmptyOreForSection(spec.belowPrelimRule, secMinY, secMaxY) : null;
        RuleEvaluator prunedDeep = spec.deepRule != null
                ? pruneEmptyOreForSection(spec.deepRule, secMinY, secMaxY) : null;
        if (pruned == spec.rule && prunedBelow == spec.belowPrelimRule && prunedDeep == spec.deepRule) {
            return spec;
        }
        BlockState constBlock = (pruned instanceof BlockRule br) ? br.resultState() : null;
        BlockState belowPrelimConstBlock = (prunedBelow != null)
                ? (prunedBelow instanceof BlockRule br ? br.resultState() : null)
                : constBlock;
        return new SectionSpec(
                pruned, prunedBelow, prunedDeep,
                spec.maxFloorNoSurf, spec.maxFloorWithSurf,
                spec.maxFloorSecRange, spec.maxFloorSecOffset, spec.floorSecWithSurf,
                spec.hasStoneDepth, spec.belowPrelimHasStoneDepth, spec.deepHasStoneDepth, spec.hasWater,
                constBlock, belowPrelimConstBlock, spec.vgTrueY, spec.vgFalseY
        );
    }

    private static RuleEvaluator pruneEmptyOreForSection(RuleEvaluator r, int secMinY, int secMaxY) {
        if (r == null || r == NOOP) {
            return NOOP;
        }
        if (r instanceof OreVeinRuleAccess ov) {
            // Only prune if both bottom and top Y of this 16-block section land in empty slabs
            boolean sameSlab = (secMinY >>> 4) == (secMaxY >>> 4);
            if (ov.chunking$isSlabEmptyAtY(secMinY) && (sameSlab || ov.chunking$isSlabEmptyAtY(secMaxY))) {
                return NOOP;
            }
            return r;
        }
        if (r instanceof Seq2 s2) {
            RuleEvaluator r0 = pruneEmptyOreForSection(s2.r0, secMinY, secMaxY);
            if (r0 instanceof BlockRule) return r0;
            RuleEvaluator r1 = pruneEmptyOreForSection(s2.r1, secMinY, secMaxY);
            if (r0 == NOOP) return r1;
            if (r1 == NOOP) return r0;
            return (r0 == s2.r0 && r1 == s2.r1) ? r : new Seq2(r0, r1);
        }
        if (r instanceof Seq3 s3) {
            ArrayList<RuleEvaluator> list = new ArrayList<>(3);
            if (appendPruned(list, s3.r0, secMinY, secMaxY)
                    || appendPruned(list, s3.r1, secMinY, secMaxY)
                    || appendPruned(list, s3.r2, secMinY, secMaxY)) {
                return flattenSequence(list);
            }
            return flattenSequence(list);
        }
        if (r instanceof Seq4 s4) {
            ArrayList<RuleEvaluator> list = new ArrayList<>(4);
            if (appendPruned(list, s4.r0, secMinY, secMaxY)
                    || appendPruned(list, s4.r1, secMinY, secMaxY)
                    || appendPruned(list, s4.r2, secMinY, secMaxY)
                    || appendPruned(list, s4.r3, secMinY, secMaxY)) {
                return flattenSequence(list);
            }
            return flattenSequence(list);
        }
        if (r instanceof FlatSeq fs) {
            ArrayList<RuleEvaluator> list = new ArrayList<>(fs.rules.length);
            for (int i = 0; i < fs.rules.length; i++) {
                if (appendPruned(list, fs.rules[i], secMinY, secMaxY)) {
                    break;
                }
            }
            return flattenSequence(list);
        }
        return r;
    }

    private static boolean appendPruned(ArrayList<RuleEvaluator> out, RuleEvaluator r, int secMinY, int secMaxY) {
        RuleEvaluator p = pruneEmptyOreForSection(r, secMinY, secMaxY);
        if (p != NOOP) {
            out.add(p);
            return p instanceof BlockRule;
        }
        return false;
    }

    private static RuleEvaluator compileRuleForSection(
            MaterialRule rule,
            MaterialRuleContext ctx,
            int secMinY,
            int secMaxY,
            boolean belowPrelimSurface,
            boolean deepFloor,
            Map<OreVeinRule, RuleEvaluator> sharedOreRules,
            Set<Holder<Biome>> secBiomes,
            CompileTracker tracker
    ) {
        while (rule instanceof MaterialRule.HolderHolder hh) {
            rule = hh.holder().value();
        }
        if (rule instanceof BlockRule br) {
            return br;
        }
        if (rule instanceof OreVeinRule ov) {
            RuleEvaluator existing = sharedOreRules.get(ov);
            if (existing == null) {
                existing = ov.compile(ctx);
                sharedOreRules.put(ov, existing);
            }
            return existing;
        }
        if (rule instanceof ConditionRule cr) {
            CompileTracker condTracker = new CompileTracker();
            ConditionEvaluator cond = compileCondForSection(cr.ifTrue(), ctx, secMinY, secMaxY, belowPrelimSurface, deepFloor, secBiomes, condTracker);
            if (cond == ALWAYS_FALSE) {
                return NOOP;
            }
            CompileTracker thenTracker = new CompileTracker();
            RuleEvaluator then = compileRuleForSection(cr.thenRun(), ctx, secMinY, secMaxY, belowPrelimSurface, deepFloor, sharedOreRules, secBiomes, thenTracker);
            if (then == null || then == NOOP) {
                return NOOP;
            }
            tracker.mergeFrom(condTracker);
            tracker.mergeFrom(thenTracker);
            if (cond == ALWAYS_TRUE) {
                return then;
            }
            return conditional(cond, then);
        }
        if (rule instanceof SequenceRule sr) {
            List<MaterialRule> seq = sr.sequence();
            int n = seq.size();
            if (n == 0) {
                return NOOP;
            }
            ArrayList<RuleEvaluator> compiled = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                MaterialRule child = seq.get(i);
                RuleEvaluator ev = compileRuleForSection(child, ctx, secMinY, secMaxY, belowPrelimSurface, deepFloor, sharedOreRules, secBiomes, tracker);
                if (ev != null && ev != NOOP) {
                    compiled.add(ev);
                    if (ev instanceof BlockRule) {
                        break;
                    }
                }
            }
            return flattenSequence(compiled);
        }
        return rule.compile(ctx);
    }

    private static ConditionEvaluator compileCondForSection(
            MaterialCondition cond,
            MaterialRuleContext ctx,
            int secMinY,
            int secMaxY,
            boolean belowPrelimSurface,
            boolean deepFloor,
            Set<Holder<Biome>> secBiomes,
            CompileTracker tracker
    ) {
        while (cond instanceof MaterialCondition.HolderHolder hh) {
            cond = hh.holder().value();
        }
        if (cond instanceof AbovePreliminarySurfaceCondition) {
            return belowPrelimSurface ? ALWAYS_FALSE : cond.compile(ctx);
        }
        if (cond instanceof VerticalGradientCondition vg) {
            int trueY = ctx.resolveAnchorY(vg.trueAtAndBelow());
            int falseY = ctx.resolveAnchorY(vg.falseAtAndAbove());
            if (secMinY >= falseY) {
                return ALWAYS_FALSE;
            }
            if (secMaxY <= trueY) {
                return ALWAYS_TRUE;
            }
            if (tracker.vgCount == 0) {
                tracker.vgTrueY = trueY;
                tracker.vgFalseY = falseY;
            }
            tracker.vgCount++;
            return vg.compile(ctx);
        }
        if (cond instanceof YCondition yc) {
            if (yc.surfaceDepthMultiplier() == 0 && !yc.addStoneDepth()) {
                int anchorY = ctx.resolveAnchorY(yc.anchor());
                if (secMaxY < anchorY) {
                    return ALWAYS_FALSE;
                }
                if (secMinY >= anchorY) {
                    return ALWAYS_TRUE;
                }
            } else if (yc.addStoneDepth()) {
                tracker.hasStoneDepth = true;
            }
            return yc.compile(ctx);
        }
        if (cond instanceof StoneDepthCondition sdc) {
            tracker.hasStoneDepth = true;
            if (sdc.surfaceType() == CaveSurface.FLOOR) {
                if (deepFloor) {
                    return ALWAYS_FALSE;
                }
                if (sdc.secondaryDepthRange() == 0) {
                    if (sdc.addSurfaceDepth()) {
                        if (sdc.offset() > tracker.maxFloorWithSurf) tracker.maxFloorWithSurf = sdc.offset();
                    } else {
                        if (sdc.offset() > tracker.maxFloorNoSurf) tracker.maxFloorNoSurf = sdc.offset();
                    }
                } else {
                    if (sdc.secondaryDepthRange() > tracker.maxFloorSecRange) tracker.maxFloorSecRange = sdc.secondaryDepthRange();
                    if (sdc.offset() > tracker.maxFloorSecOffset) tracker.maxFloorSecOffset = sdc.offset();
                    if (sdc.addSurfaceDepth()) tracker.floorSecWithSurf = true;
                }
            }
            return sdc.compile(ctx);
        }
        if (cond instanceof net.minecraft.world.level.levelgen.material.condition.WaterCondition wc) {
            tracker.hasWater = true;
            if (wc.addStoneDepth()) {
                tracker.hasStoneDepth = true;
            }
            return wc.compile(ctx);
        }
        if (cond instanceof net.minecraft.world.level.levelgen.material.condition.NotCondition nc) {
            return not(compileCondForSection(nc.target(), ctx, secMinY, secMaxY, belowPrelimSurface, deepFloor, secBiomes, tracker));
        }
        if (cond instanceof BiomeCondition bc) {
            Set<Holder<Biome>> biomes = (secBiomes != null) ? secBiomes : ctx.possibleBiomes();
            if (biomes != null && !biomes.isEmpty()) {
                HolderSet<Biome> target = bc.biomes();
                boolean anyMatch = false;
                boolean allMatch = true;
                for (Holder<Biome> b : biomes) {
                    if (target.contains(b)) {
                        anyMatch = true;
                    } else {
                        allMatch = false;
                    }
                    if (anyMatch && !allMatch) {
                        break;
                    }
                }
                if (!anyMatch) {
                    return ALWAYS_FALSE;
                }
                if (allMatch) {
                    return ALWAYS_TRUE;
                }
            }
            return bc.compile(ctx);
        }
        return cond.compile(ctx);
    }

    private static final class ConstCondition implements ConditionEvaluator {
        final boolean value;

        ConstCondition(boolean value) {
            this.value = value;
        }

        @Override
        public boolean test() {
            return this.value;
        }
    }

    private static final class NoopRule implements RuleEvaluator {
        @Override
        public BlockState tryApply(int x, int y, int z) {
            return null;
        }
    }

    public static RuleEvaluator flattenSequence(List<RuleEvaluator> compiled) {
        int n = compiled.size();
        if (n == 0) {
            return NOOP;
        }
        ArrayList<RuleEvaluator> flat = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            RuleEvaluator r = compiled.get(i);
            if (r == null || r == NOOP) {
                continue;
            }
            if (r instanceof FlatSeq fs) {
                for (RuleEvaluator sub : fs.rules) {
                    if (sub != null && sub != NOOP) flat.add(sub);
                }
            } else if (r instanceof Seq2 s2) {
                flat.add(s2.r0);
                flat.add(s2.r1);
            } else if (r instanceof Seq3 s3) {
                flat.add(s3.r0);
                flat.add(s3.r1);
                flat.add(s3.r2);
            } else if (r instanceof Seq4 s4) {
                flat.add(s4.r0);
                flat.add(s4.r1);
                flat.add(s4.r2);
                flat.add(s4.r3);
            } else {
                flat.add(r);
            }
        }
        int sz = flat.size();
        if (sz == 0) return NOOP;
        if (sz == 1) return flat.get(0);
        if (sz == 2) return new Seq2(flat.get(0), flat.get(1));
        if (sz == 3) return new Seq3(flat.get(0), flat.get(1), flat.get(2));
        if (sz == 4) return new Seq4(flat.get(0), flat.get(1), flat.get(2), flat.get(3));
        return new FlatSeq(flat.toArray(new RuleEvaluator[0]));
    }

    public static RuleEvaluator conditional(ConditionEvaluator cond, RuleEvaluator thenRun) {
        if (cond == ALWAYS_FALSE || thenRun == null || thenRun == NOOP) {
            return NOOP;
        }
        if (cond == ALWAYS_TRUE) {
            return thenRun;
        }
        if (thenRun instanceof Cond1 c1) {
            return new Cond2(cond, c1.c0, c1.thenRun);
        }
        if (thenRun instanceof Cond2 c2) {
            return new Cond3(cond, c2.c0, c2.c1, c2.thenRun);
        }
        if (thenRun instanceof Cond3 c3) {
            return new CondN(new ConditionEvaluator[]{cond, c3.c0, c3.c1, c3.c2}, c3.thenRun);
        }
        if (thenRun instanceof CondN cn) {
            ConditionEvaluator[] merged = new ConditionEvaluator[cn.conds.length + 1];
            merged[0] = cond;
            System.arraycopy(cn.conds, 0, merged, 1, cn.conds.length);
            return new CondN(merged, cn.thenRun);
        }
        return new Cond1(cond, thenRun);
    }

    private static final class Seq2 implements RuleEvaluator {
        final RuleEvaluator r0;
        final RuleEvaluator r1;

        Seq2(RuleEvaluator r0, RuleEvaluator r1) {
            this.r0 = r0;
            this.r1 = r1;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            BlockState s = this.r0.tryApply(x, y, z);
            return s != null ? s : this.r1.tryApply(x, y, z);
        }
    }

    private static final class Seq3 implements RuleEvaluator {
        final RuleEvaluator r0;
        final RuleEvaluator r1;
        final RuleEvaluator r2;

        Seq3(RuleEvaluator r0, RuleEvaluator r1, RuleEvaluator r2) {
            this.r0 = r0;
            this.r1 = r1;
            this.r2 = r2;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            BlockState s = this.r0.tryApply(x, y, z);
            if (s != null) return s;
            s = this.r1.tryApply(x, y, z);
            return s != null ? s : this.r2.tryApply(x, y, z);
        }
    }

    private static final class Seq4 implements RuleEvaluator {
        final RuleEvaluator r0;
        final RuleEvaluator r1;
        final RuleEvaluator r2;
        final RuleEvaluator r3;

        Seq4(RuleEvaluator r0, RuleEvaluator r1, RuleEvaluator r2, RuleEvaluator r3) {
            this.r0 = r0;
            this.r1 = r1;
            this.r2 = r2;
            this.r3 = r3;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            BlockState s = this.r0.tryApply(x, y, z);
            if (s != null) return s;
            s = this.r1.tryApply(x, y, z);
            if (s != null) return s;
            s = this.r2.tryApply(x, y, z);
            return s != null ? s : this.r3.tryApply(x, y, z);
        }
    }

    private static final class FlatSeq implements RuleEvaluator {
        final RuleEvaluator[] rules;

        FlatSeq(RuleEvaluator[] rules) {
            this.rules = rules;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            RuleEvaluator[] arr = this.rules;
            for (int i = 0, len = arr.length; i < len; i++) {
                BlockState s = arr[i].tryApply(x, y, z);
                if (s != null) {
                    return s;
                }
            }
            return null;
        }
    }

    public static ConditionEvaluator not(ConditionEvaluator cond) {
        if (cond == ALWAYS_TRUE) {
            return ALWAYS_FALSE;
        }
        if (cond == ALWAYS_FALSE) {
            return ALWAYS_TRUE;
        }
        if (cond instanceof NotCondition nc) {
            return nc.inner;
        }
        return new NotCondition(cond);
    }

    private static final class NotCondition implements ConditionEvaluator {
        final ConditionEvaluator inner;

        NotCondition(ConditionEvaluator inner) {
            this.inner = inner;
        }

        @Override
        public boolean test() {
            return !this.inner.test();
        }
    }

    private static final class Cond1 implements RuleEvaluator {
        final ConditionEvaluator c0;
        final RuleEvaluator thenRun;

        Cond1(ConditionEvaluator c0, RuleEvaluator thenRun) {
            this.c0 = c0;
            this.thenRun = thenRun;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (!this.c0.test()) {
                return null;
            }
            return this.thenRun.tryApply(x, y, z);
        }
    }

    private static final class Cond2 implements RuleEvaluator {
        final ConditionEvaluator c0;
        final ConditionEvaluator c1;
        final RuleEvaluator thenRun;

        Cond2(ConditionEvaluator c0, ConditionEvaluator c1, RuleEvaluator thenRun) {
            this.c0 = c0;
            this.c1 = c1;
            this.thenRun = thenRun;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (!this.c0.test() || !this.c1.test()) {
                return null;
            }
            return this.thenRun.tryApply(x, y, z);
        }
    }

    private static final class Cond3 implements RuleEvaluator {
        final ConditionEvaluator c0;
        final ConditionEvaluator c1;
        final ConditionEvaluator c2;
        final RuleEvaluator thenRun;

        Cond3(ConditionEvaluator c0, ConditionEvaluator c1, ConditionEvaluator c2, RuleEvaluator thenRun) {
            this.c0 = c0;
            this.c1 = c1;
            this.c2 = c2;
            this.thenRun = thenRun;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            if (!this.c0.test() || !this.c1.test() || !this.c2.test()) {
                return null;
            }
            return this.thenRun.tryApply(x, y, z);
        }
    }

    private static final class CondN implements RuleEvaluator {
        final ConditionEvaluator[] conds;
        final RuleEvaluator thenRun;

        CondN(ConditionEvaluator[] conds, RuleEvaluator thenRun) {
            this.conds = conds;
            this.thenRun = thenRun;
        }

        @Override
        public BlockState tryApply(int x, int y, int z) {
            ConditionEvaluator[] arr = this.conds;
            for (int i = 0, len = arr.length; i < len; i++) {
                if (!arr[i].test()) {
                    return null;
                }
            }
            return this.thenRun.tryApply(x, y, z);
        }
    }
}

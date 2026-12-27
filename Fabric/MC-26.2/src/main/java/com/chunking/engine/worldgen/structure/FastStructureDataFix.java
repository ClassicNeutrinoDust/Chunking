package com.chunking.engine.worldgen.structure;

import com.chunking.engine.base.config.ModConfig;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

// Optimizes DataFixTypes.STRUCTURE upgrades on older modded structure templates by:
// 1. Stripping plain "blocks" and "entities" entries that have no "nbt" compound.
// 2. Deduplicating identical "blocks[*].nbt", "entities[*].nbt", "palette[*]", and "palettes[*][*]"
//    entries both within a single template and across templates via bounded ConcurrentHashMaps.
// 3. Normalizing minecraft:jigsaw freeform string fields (name/target, and pool when safe) with a
//    self-verifying placeholder check after DFU runs.
// 4. Bypassing DFU completely when every entry is already cached.
// MC 26.2 References.STRUCTURE schema (V1460) only inspects blocks[*].nbt, entities[*].nbt, palette[*], and palettes[*][*].
public final class FastStructureDataFix {
    private static final int MAX_PALETTE_CACHE = 16384;
    private static final int MAX_BE_CACHE = 16384;
    private static final int MAX_ENTITY_CACHE = 4096;

    private static final String JIGSAW_PLACEHOLDER = "chunking:jigsaw_ph";
    private static final int MIN_JIGSAW_NORM_DV = 2566;
    private static final int MIN_JIGSAW_POOL_DV = 3465;
    private static final Set<String> ALLOWED_JIGSAW_KEYS = Set.of(
            "id", "name", "target", "pool", "joint", "final_state",
            "selection_priority", "placement_priority", "x", "y", "z", "keepPacked"
    );

    private static final CompoundTag REMOVED_NBT_SENTINEL = new CompoundTag();

    private record TagKey(int dataVersion, CompoundTag tag) {}

    private static final ConcurrentHashMap<TagKey, CompoundTag> PALETTE_CACHE =
            new ConcurrentHashMap<>(512);
    private static final ConcurrentHashMap<TagKey, CompoundTag> BLOCK_ENTITY_CACHE =
            new ConcurrentHashMap<>(512);
    private static final ConcurrentHashMap<TagKey, CompoundTag> ENTITY_CACHE =
            new ConcurrentHashMap<>(256);

    private FastStructureDataFix() {}

    public static void clearSessionCaches() {
        PALETTE_CACHE.clear();
        BLOCK_ENTITY_CACHE.clear();
        ENTITY_CACHE.clear();
    }

    public static void clearPaletteCacheForTest() {
        clearSessionCaches();
    }

    public static CompoundTag updateStructureTag(
            CompoundTag tag,
            int dataVersion,
            UnaryOperator<CompoundTag> vanillaUpdater
    ) {
        int currentVersion;
        try {
            currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        } catch (Throwable ignored) {
            return vanillaUpdater.apply(tag);
        }
        return updateStructureTag(tag, dataVersion, currentVersion, vanillaUpdater);
    }

    private record JigsawOrig(String name, String target, String pool) {
        void restoreOnto(CompoundTag nbt) {
            if (this.name != null) nbt.putString("name", this.name);
            if (this.target != null) nbt.putString("target", this.target);
            if (this.pool != null) nbt.putString("pool", this.pool);
        }

        boolean placeholdersIntact(CompoundTag fixed) {
            if (this.name != null && !JIGSAW_PLACEHOLDER.equals(fixed.getStringOr("name", ""))) return false;
            if (this.target != null && !JIGSAW_PLACEHOLDER.equals(fixed.getStringOr("target", ""))) return false;
            if (this.pool != null && !JIGSAW_PLACEHOLDER.equals(fixed.getStringOr("pool", ""))) return false;
            return true;
        }
    }

    private static JigsawOrig tryNormalizeJigsaw(CompoundTag rawNbt, int dataVersion) {
        if (dataVersion < MIN_JIGSAW_NORM_DV || !"minecraft:jigsaw".equals(rawNbt.getStringOr("id", ""))) {
            return null;
        }
        for (String k : rawNbt.keySet()) {
            if (!ALLOWED_JIGSAW_KEYS.contains(k)) {
                return null;
            }
        }
        String name = (rawNbt.get("name") instanceof StringTag ns) ? ns.value() : null;
        String target = (rawNbt.get("target") instanceof StringTag ts) ? ts.value() : null;
        String pool = null;
        if (rawNbt.get("pool") instanceof StringTag ps) {
            String pv = ps.value();
            if (dataVersion >= MIN_JIGSAW_POOL_DV || !pv.startsWith("minecraft:")) {
                pool = pv;
            }
        }
        if (name == null && target == null && pool == null) {
            return null;
        }
        return new JigsawOrig(name, target, pool);
    }

    private static CompoundTag makeNormalizedCopy(CompoundTag rawNbt, JigsawOrig orig) {
        CompoundTag copy = rawNbt.copy();
        if (orig.name != null) copy.putString("name", JIGSAW_PLACEHOLDER);
        if (orig.target != null) copy.putString("target", JIGSAW_PLACEHOLDER);
        if (orig.pool != null) copy.putString("pool", JIGSAW_PLACEHOLDER);
        return copy;
    }

    // Clean self-contained plan type used for blocks, entities, and palette.
    private static final class EntryPlan {
        final String key;
        final ListTag original;
        final ListTag dfuList;
        final int[] missOrigIdx;
        final CompoundTag[] missRawCopies;
        final JigsawOrig[] missJigsaw;
        final int missCount;
        final int[] hitOrigIdx;
        final CompoundTag[] hitValues;
        final JigsawOrig[] hitJigsaw;
        final int hitCount;
        final int[] dupOrigIdx;
        final int[] dupMissSlot;
        final JigsawOrig[] dupJigsaw;
        final int dupCount;
        final boolean modified;

        EntryPlan(
                String key, ListTag original, ListTag dfuList,
                int[] missOrigIdx, CompoundTag[] missRawCopies, JigsawOrig[] missJigsaw, int missCount,
                int[] hitOrigIdx, CompoundTag[] hitValues, JigsawOrig[] hitJigsaw, int hitCount,
                int[] dupOrigIdx, int[] dupMissSlot, JigsawOrig[] dupJigsaw, int dupCount,
                boolean modified
        ) {
            this.key = key;
            this.original = original;
            this.dfuList = dfuList;
            this.missOrigIdx = missOrigIdx;
            this.missRawCopies = missRawCopies;
            this.missJigsaw = missJigsaw;
            this.missCount = missCount;
            this.hitOrigIdx = hitOrigIdx;
            this.hitValues = hitValues;
            this.hitJigsaw = hitJigsaw;
            this.hitCount = hitCount;
            this.dupOrigIdx = dupOrigIdx;
            this.dupMissSlot = dupMissSlot;
            this.dupJigsaw = dupJigsaw;
            this.dupCount = dupCount;
            this.modified = modified;
        }
    }

    private static final EntryPlan ABORT_PLAN = new EntryPlan(
            "", null, null, null, null, null, 0, null, null, null, 0, null, null, null, 0, false);

    private static final class MultiPalettePlan {
        final ListTag original;
        final ListTag dfuList;
        final EntryPlan[] inner;
        final int totalMisses;
        final boolean modified;

        MultiPalettePlan(ListTag original, ListTag dfuList, EntryPlan[] inner, int totalMisses, boolean modified) {
            this.original = original;
            this.dfuList = dfuList;
            this.inner = inner;
            this.totalMisses = totalMisses;
            this.modified = modified;
        }
    }

    private static final MultiPalettePlan ABORT_MULTI_PALETTE = new MultiPalettePlan(null, null, null, 0, false);

    private static int grow(int cap) {
        return cap << 1;
    }

    private static EntryPlan buildSubNbtPlan(
            CompoundTag tag,
            String key,
            int dataVersion,
            ConcurrentHashMap<TagKey, CompoundTag> cache,
            boolean normalizeJigsaw
    ) {
        Optional<ListTag> opt = tag.getList(key);
        if (opt.isEmpty()) {
            return null;
        }
        ListTag original = opt.get();
        int total = original.size();
        if (total == 0) {
            return null;
        }

        ListTag dfuList = new ListTag();
        int[] missOrigIdx = null;
        CompoundTag[] missRawCopies = null;
        JigsawOrig[] missJigsaw = null;
        int missCount = 0;

        int[] hitOrigIdx = null;
        CompoundTag[] hitValues = null;
        JigsawOrig[] hitJigsaw = null;
        int hitCount = 0;

        int[] dupOrigIdx = null;
        int[] dupMissSlot = null;
        JigsawOrig[] dupJigsaw = null;
        int dupCount = 0;

        HashMap<CompoundTag, Integer> localDedup = null;
        boolean modified = false;

        for (int i = 0; i < total; i++) {
            Tag el = original.get(i);
            if (!(el instanceof CompoundTag entry) || !entry.contains("nbt")) {
                modified = true;
                continue;
            }
            Tag rawNbtObj = entry.get("nbt");
            if (!(rawNbtObj instanceof CompoundTag rawNbt)) {
                return ABORT_PLAN;
            }
            JigsawOrig jigsaw = normalizeJigsaw ? tryNormalizeJigsaw(rawNbt, dataVersion) : null;
            CompoundTag lookupTag = (jigsaw != null) ? makeNormalizedCopy(rawNbt, jigsaw) : rawNbt;
            CompoundTag cached = cache.get(new TagKey(dataVersion, lookupTag));
            if (cached != null) {
                modified = true;
                if (hitOrigIdx == null) {
                    int init = Math.min(16, total);
                    hitOrigIdx = new int[init];
                    hitValues = new CompoundTag[init];
                    if (normalizeJigsaw) hitJigsaw = new JigsawOrig[init];
                } else if (hitCount == hitOrigIdx.length) {
                    int nc = grow(hitOrigIdx.length);
                    hitOrigIdx = Arrays.copyOf(hitOrigIdx, nc);
                    hitValues = Arrays.copyOf(hitValues, nc);
                    if (hitJigsaw != null) hitJigsaw = Arrays.copyOf(hitJigsaw, nc);
                }
                hitOrigIdx[hitCount] = i;
                hitValues[hitCount] = cached;
                if (hitJigsaw != null) hitJigsaw[hitCount] = jigsaw;
                hitCount++;
                continue;
            }
            if (localDedup == null) {
                localDedup = new HashMap<>();
            }
            Integer slot = localDedup.get(lookupTag);
            if (slot != null) {
                modified = true;
                if (dupOrigIdx == null) {
                    int init = Math.min(16, total);
                    dupOrigIdx = new int[init];
                    dupMissSlot = new int[init];
                    if (normalizeJigsaw) dupJigsaw = new JigsawOrig[init];
                } else if (dupCount == dupOrigIdx.length) {
                    int nc = grow(dupOrigIdx.length);
                    dupOrigIdx = Arrays.copyOf(dupOrigIdx, nc);
                    dupMissSlot = Arrays.copyOf(dupMissSlot, nc);
                    if (dupJigsaw != null) dupJigsaw = Arrays.copyOf(dupJigsaw, nc);
                }
                dupOrigIdx[dupCount] = i;
                dupMissSlot[dupCount] = slot;
                if (dupJigsaw != null) dupJigsaw[dupCount] = jigsaw;
                dupCount++;
                continue;
            }
            if (missOrigIdx == null) {
                int init = Math.min(16, total);
                missOrigIdx = new int[init];
                missRawCopies = new CompoundTag[init];
                if (normalizeJigsaw) missJigsaw = new JigsawOrig[init];
            } else if (missCount == missOrigIdx.length) {
                int nc = grow(missOrigIdx.length);
                missOrigIdx = Arrays.copyOf(missOrigIdx, nc);
                missRawCopies = Arrays.copyOf(missRawCopies, nc);
                if (missJigsaw != null) missJigsaw = Arrays.copyOf(missJigsaw, nc);
            }
            CompoundTag rawCopy = (jigsaw != null) ? lookupTag : rawNbt.copy();
            missOrigIdx[missCount] = i;
            missRawCopies[missCount] = rawCopy;
            if (missJigsaw != null) missJigsaw[missCount] = jigsaw;
            localDedup.put(rawCopy, missCount);
            missCount++;
            if (jigsaw != null) {
                modified = true;
                CompoundTag dfuEntry = entry.copy();
                dfuEntry.put("nbt", rawCopy.copy());
                dfuList.add(dfuEntry);
            } else {
                dfuList.add(entry);
            }
        }

        return new EntryPlan(
                key, original, dfuList,
                missOrigIdx, missRawCopies, missJigsaw, missCount,
                hitOrigIdx, hitValues, hitJigsaw, hitCount,
                dupOrigIdx, dupMissSlot, dupJigsaw, dupCount,
                modified
        );
    }

    private static EntryPlan buildPalettePlan(CompoundTag tag, int dataVersion) {
        Optional<ListTag> opt = tag.getList("palette");
        if (opt.isEmpty()) {
            return null;
        }
        return buildPaletteListPlan(opt.get(), dataVersion, "palette");
    }

    private static MultiPalettePlan buildMultiPalettePlan(CompoundTag tag, int dataVersion) {
        Optional<ListTag> opt = tag.getList("palettes");
        if (opt.isEmpty()) {
            return null;
        }
        ListTag original = opt.get();
        int n = original.size();
        if (n == 0) {
            return null;
        }
        EntryPlan[] inner = new EntryPlan[n];
        ListTag dfuList = new ListTag();
        int totalMisses = 0;
        boolean modified = false;
        for (int i = 0; i < n; i++) {
            Tag el = original.get(i);
            if (!(el instanceof ListTag pal)) {
                return ABORT_MULTI_PALETTE;
            }
            EntryPlan ep = buildPaletteListPlan(pal, dataVersion, "palettes");
            if (ep == ABORT_PLAN) {
                return ABORT_MULTI_PALETTE;
            }
            inner[i] = ep;
            if (ep != null) {
                totalMisses += ep.missCount;
                if (ep.modified) modified = true;
                dfuList.add(ep.dfuList);
            } else {
                dfuList.add(pal);
            }
        }
        return new MultiPalettePlan(original, dfuList, inner, totalMisses, modified);
    }

    private static EntryPlan buildPaletteListPlan(ListTag original, int dataVersion, String key) {
        int total = original.size();
        if (total == 0) {
            return null;
        }

        ListTag dfuList = new ListTag();
        int[] missOrigIdx = null;
        CompoundTag[] missRawCopies = null;
        int missCount = 0;

        int[] hitOrigIdx = null;
        CompoundTag[] hitValues = null;
        int hitCount = 0;

        int[] dupOrigIdx = null;
        int[] dupMissSlot = null;
        int dupCount = 0;

        HashMap<CompoundTag, Integer> localDedup = null;
        boolean modified = false;

        for (int i = 0; i < total; i++) {
            Tag el = original.get(i);
            if (!(el instanceof CompoundTag st)) {
                return ABORT_PLAN;
            }
            CompoundTag cached = PALETTE_CACHE.get(new TagKey(dataVersion, st));
            if (cached != null) {
                modified = true;
                if (hitOrigIdx == null) {
                    hitOrigIdx = new int[total];
                    hitValues = new CompoundTag[total];
                }
                hitOrigIdx[hitCount] = i;
                hitValues[hitCount] = cached;
                hitCount++;
                continue;
            }
            if (localDedup == null) {
                localDedup = new HashMap<>(Math.max(16, total));
            }
            Integer slot = localDedup.get(st);
            if (slot != null) {
                modified = true;
                if (dupOrigIdx == null) {
                    dupOrigIdx = new int[Math.min(16, total)];
                    dupMissSlot = new int[Math.min(16, total)];
                } else if (dupCount == dupOrigIdx.length) {
                    int nc = grow(dupOrigIdx.length);
                    dupOrigIdx = Arrays.copyOf(dupOrigIdx, nc);
                    dupMissSlot = Arrays.copyOf(dupMissSlot, nc);
                }
                dupOrigIdx[dupCount] = i;
                dupMissSlot[dupCount] = slot;
                dupCount++;
                continue;
            }
            if (missOrigIdx == null) {
                missOrigIdx = new int[total];
                missRawCopies = new CompoundTag[total];
            }
            CompoundTag rawCopy = st.copy();
            missOrigIdx[missCount] = i;
            missRawCopies[missCount] = rawCopy;
            localDedup.put(rawCopy, missCount);
            missCount++;
            dfuList.add(st);
        }

        return new EntryPlan(
                key, original, dfuList,
                missOrigIdx, missRawCopies, null, missCount,
                hitOrigIdx, hitValues, null, hitCount,
                dupOrigIdx, dupMissSlot, null, dupCount,
                modified
        );
    }

    private static void applySubNbtHits(EntryPlan plan) {
        if (plan == null || plan.hitCount == 0) {
            return;
        }
        ListTag orig = plan.original;
        JigsawOrig[] hj = plan.hitJigsaw;
        for (int h = 0; h < plan.hitCount; h++) {
            CompoundTag entry = (CompoundTag) orig.get(plan.hitOrigIdx[h]);
            CompoundTag val = plan.hitValues[h];
            if (val == REMOVED_NBT_SENTINEL) {
                entry.remove("nbt");
            } else {
                CompoundTag copy = val.copy();
                if (hj != null && hj[h] != null) {
                    hj[h].restoreOnto(copy);
                }
                entry.put("nbt", copy);
            }
        }
    }

    private static void applyPaletteHits(EntryPlan plan) {
        if (plan == null || plan.hitCount == 0) {
            return;
        }
        ListTag orig = plan.original;
        for (int h = 0; h < plan.hitCount; h++) {
            orig.set(plan.hitOrigIdx[h], plan.hitValues[h].copy());
        }
    }

    // Returns false if a normalized jigsaw placeholder was mutated by DFU (caller must fallback).
    private static boolean verifyJigsawPlaceholders(EntryPlan plan, ListTag fixedList) {
        if (plan == null || plan.missJigsaw == null) {
            return true;
        }
        for (int u = 0; u < plan.missCount; u++) {
            JigsawOrig jg = plan.missJigsaw[u];
            if (jg == null) {
                continue;
            }
            Tag fixedEl = fixedList.get(u);
            if (!(fixedEl instanceof CompoundTag fb) || !(fb.get("nbt") instanceof CompoundTag sub)) {
                return false;
            }
            if (!jg.placeholdersIntact(sub)) {
                return false;
            }
        }
        return true;
    }

    private static void applySubNbtResultAndCache(
            EntryPlan plan,
            ListTag fixedList,
            int dataVersion,
            ConcurrentHashMap<TagKey, CompoundTag> cache,
            int maxCacheSize
    ) {
        if (plan == null) {
            return;
        }
        ListTag orig = plan.original;
        boolean canCache = cache.size() < maxCacheSize;
        JigsawOrig[] mj = plan.missJigsaw;
        JigsawOrig[] dj = plan.dupJigsaw;
        CompoundTag[] resolvedMisses = plan.dupCount > 0 ? new CompoundTag[plan.missCount] : null;
        for (int u = 0; u < plan.missCount; u++) {
            Tag fixedEl = fixedList.get(u);
            CompoundTag fixedNbtVal = REMOVED_NBT_SENTINEL;
            JigsawOrig jg = mj != null ? mj[u] : null;
            if (fixedEl instanceof CompoundTag fb) {
                Tag sub = fb.get("nbt");
                if (sub instanceof CompoundTag subTag) {
                    fixedNbtVal = subTag;
                    if (jg != null) {
                        if (canCache && cache.size() < maxCacheSize) {
                            cache.putIfAbsent(new TagKey(dataVersion, plan.missRawCopies[u]), fixedNbtVal.copy());
                        }
                        if (resolvedMisses != null) {
                            resolvedMisses[u] = fixedNbtVal.copy();
                        }
                        jg.restoreOnto(subTag);
                        orig.set(plan.missOrigIdx[u], fb);
                        continue;
                    }
                }
                orig.set(plan.missOrigIdx[u], fb);
            }
            if (resolvedMisses != null) {
                resolvedMisses[u] = fixedNbtVal;
            }
            if (canCache && cache.size() < maxCacheSize) {
                cache.putIfAbsent(
                        new TagKey(dataVersion, plan.missRawCopies[u]),
                        fixedNbtVal == REMOVED_NBT_SENTINEL ? REMOVED_NBT_SENTINEL : fixedNbtVal.copy()
                );
            }
        }
        for (int d = 0; d < plan.dupCount; d++) {
            CompoundTag entry = (CompoundTag) orig.get(plan.dupOrigIdx[d]);
            CompoundTag val = resolvedMisses[plan.dupMissSlot[d]];
            if (val == REMOVED_NBT_SENTINEL) {
                entry.remove("nbt");
            } else {
                CompoundTag copy = val.copy();
                if (dj != null && dj[d] != null) {
                    dj[d].restoreOnto(copy);
                }
                entry.put("nbt", copy);
            }
        }
        applySubNbtHits(plan);
    }

    private static void applyPaletteResultAndCache(EntryPlan plan, ListTag fixedList, int dataVersion) {
        if (plan == null) {
            return;
        }
        ListTag orig = plan.original;
        boolean canCache = PALETTE_CACHE.size() < MAX_PALETTE_CACHE;
        CompoundTag[] resolvedMisses = plan.dupCount > 0 ? new CompoundTag[plan.missCount] : null;
        for (int u = 0; u < plan.missCount; u++) {
            Tag fixedEl = fixedList.get(u);
            orig.set(plan.missOrigIdx[u], fixedEl);
            if (fixedEl instanceof CompoundTag fixedSt) {
                if (resolvedMisses != null) {
                    resolvedMisses[u] = fixedSt;
                }
                if (canCache && PALETTE_CACHE.size() < MAX_PALETTE_CACHE) {
                    PALETTE_CACHE.putIfAbsent(new TagKey(dataVersion, plan.missRawCopies[u]), fixedSt.copy());
                }
            }
        }
        for (int d = 0; d < plan.dupCount; d++) {
            CompoundTag val = resolvedMisses[plan.dupMissSlot[d]];
            if (val != null) {
                orig.set(plan.dupOrigIdx[d], val.copy());
            }
        }
        applyPaletteHits(plan);
    }

    private static void restoreOriginals(
            CompoundTag tag,
            EntryPlan blocks,
            EntryPlan entities,
            EntryPlan palette,
            MultiPalettePlan multiPalettes
    ) {
        if (blocks != null && blocks.modified) {
            tag.put("blocks", blocks.original);
        }
        if (entities != null && entities.modified) {
            tag.put("entities", entities.original);
        }
        if (palette != null && palette.modified) {
            tag.put("palette", palette.original);
        }
        if (multiPalettes != null && multiPalettes.modified) {
            tag.put("palettes", multiPalettes.original);
        }
    }

    public static CompoundTag updateStructureTag(
            CompoundTag tag,
            int dataVersion,
            int currentVersion,
            UnaryOperator<CompoundTag> vanillaUpdater
    ) {
        if (!ModConfig.PARALLEL_STATUS_TASKS || tag == null || dataVersion < 1460 || dataVersion >= currentVersion) {
            return vanillaUpdater.apply(tag);
        }

        EntryPlan blocks = buildSubNbtPlan(tag, "blocks", dataVersion, BLOCK_ENTITY_CACHE, true);
        if (blocks == ABORT_PLAN) {
            return vanillaUpdater.apply(tag);
        }
        EntryPlan entities = buildSubNbtPlan(tag, "entities", dataVersion, ENTITY_CACHE, false);
        if (entities == ABORT_PLAN) {
            return vanillaUpdater.apply(tag);
        }
        EntryPlan palette = buildPalettePlan(tag, dataVersion);
        if (palette == ABORT_PLAN) {
            return vanillaUpdater.apply(tag);
        }
        MultiPalettePlan multiPalettes = buildMultiPalettePlan(tag, dataVersion);
        if (multiPalettes == ABORT_MULTI_PALETTE) {
            return vanillaUpdater.apply(tag);
        }

        int totalMisses = (blocks != null ? blocks.missCount : 0)
                + (entities != null ? entities.missCount : 0)
                + (palette != null ? palette.missCount : 0)
                + (multiPalettes != null ? multiPalettes.totalMisses : 0);

        // Zero-DFU fast bypass when every entry is already cached.
        if (totalMisses == 0) {
            applySubNbtHits(blocks);
            applySubNbtHits(entities);
            applyPaletteHits(palette);
            if (multiPalettes != null) {
                for (EntryPlan ep : multiPalettes.inner) {
                    applyPaletteHits(ep);
                }
            }
            return tag;
        }

        boolean anyModified = (blocks != null && blocks.modified)
                || (entities != null && entities.modified)
                || (palette != null && palette.modified)
                || (multiPalettes != null && multiPalettes.modified);

        if (anyModified) {
            if (blocks != null && blocks.modified) {
                tag.put("blocks", blocks.dfuList);
            }
            if (entities != null && entities.modified) {
                tag.put("entities", entities.dfuList);
            }
            if (palette != null && palette.modified) {
                tag.put("palette", palette.dfuList);
            }
            if (multiPalettes != null && multiPalettes.modified) {
                tag.put("palettes", multiPalettes.dfuList);
            }
        }

        CompoundTag fixed;
        try {
            fixed = vanillaUpdater.apply(tag);
        } catch (Throwable t) {
            restoreOriginals(tag, blocks, entities, palette, multiPalettes);
            throw t;
        }

        ListTag fixedBlocks = blocks != null ? fixed.getListOrEmpty("blocks") : null;
        ListTag fixedEntities = entities != null ? fixed.getListOrEmpty("entities") : null;
        ListTag fixedPalette = palette != null ? fixed.getListOrEmpty("palette") : null;
        ListTag fixedMulti = multiPalettes != null ? fixed.getListOrEmpty("palettes") : null;

        boolean sizeMismatch = (blocks != null && blocks.modified && fixedBlocks.size() != blocks.missCount)
                || (entities != null && entities.modified && fixedEntities.size() != entities.missCount)
                || (palette != null && palette.modified && fixedPalette.size() != palette.missCount)
                || (multiPalettes != null && fixedMulti.size() != multiPalettes.inner.length);
        if (!sizeMismatch && multiPalettes != null) {
            for (int i = 0; i < multiPalettes.inner.length; i++) {
                EntryPlan ep = multiPalettes.inner[i];
                if (ep != null && ep.modified) {
                    Tag el = fixedMulti.get(i);
                    if (!(el instanceof ListTag fl) || fl.size() != ep.missCount) {
                        sizeMismatch = true;
                        break;
                    }
                }
            }
        }
        if (sizeMismatch || !verifyJigsawPlaceholders(blocks, fixedBlocks)) {
            restoreOriginals(tag, blocks, entities, palette, multiPalettes);
            return vanillaUpdater.apply(tag);
        }

        if (blocks != null && fixedBlocks.size() == blocks.missCount) {
            applySubNbtResultAndCache(blocks, fixedBlocks, dataVersion, BLOCK_ENTITY_CACHE, MAX_BE_CACHE);
            if (blocks.modified) {
                fixed.put("blocks", blocks.original);
            }
        }
        if (entities != null && fixedEntities.size() == entities.missCount) {
            applySubNbtResultAndCache(entities, fixedEntities, dataVersion, ENTITY_CACHE, MAX_ENTITY_CACHE);
            if (entities.modified) {
                fixed.put("entities", entities.original);
            }
        }
        if (palette != null && fixedPalette.size() == palette.missCount) {
            applyPaletteResultAndCache(palette, fixedPalette, dataVersion);
            if (palette.modified) {
                fixed.put("palette", palette.original);
            }
        }
        if (multiPalettes != null) {
            for (int i = 0; i < multiPalettes.inner.length; i++) {
                EntryPlan ep = multiPalettes.inner[i];
                if (ep != null && fixedMulti.get(i) instanceof ListTag fl && fl.size() == ep.missCount) {
                    applyPaletteResultAndCache(ep, fl, dataVersion);
                }
            }
            if (multiPalettes.modified) {
                fixed.put("palettes", multiPalettes.original);
            }
        }
        return fixed;
    }
}

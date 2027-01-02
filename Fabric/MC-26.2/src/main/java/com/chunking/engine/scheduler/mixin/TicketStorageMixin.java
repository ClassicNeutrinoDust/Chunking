package com.chunking.engine.scheduler.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.Ticket;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

// Maintains timed-ticket chunk index so purgeStaleTickets skips non-expiring player tickets.
@Mixin(TicketStorage.class)
public abstract class TicketStorageMixin {
    @Shadow
    @Final
    private Long2ObjectOpenHashMap<List<Ticket>> tickets;

    @Shadow
    private TicketStorage.ChunkUpdated loadingChunkUpdatedListener;

    @Shadow
    private TicketStorage.ChunkUpdated simulationChunkUpdatedListener;

    @Shadow
    private boolean canTicketExpire(ChunkMap chunkMap, Ticket ticket, long pos) {
        throw new AssertionError();
    }

    @Unique
    private LongOpenHashSet chunking$timedTicketChunks;

    @Unique
    private boolean chunking$timedIndexValid;

    @Unique
    private LongOpenHashSet chunking$timedSet() {
        LongOpenHashSet set = this.chunking$timedTicketChunks;
        if (set == null) {
            set = new LongOpenHashSet(64);
            this.chunking$timedTicketChunks = set;
        }
        if (!this.chunking$timedIndexValid) {
            set.clear();
            var it = this.tickets.long2ObjectEntrySet().fastIterator();
            while (it.hasNext()) {
                var e = it.next();
                List<Ticket> list = e.getValue();
                if (list != null) {
                    for (int i = 0, n = list.size(); i < n; i++) {
                        if (list.get(i).getType().hasTimeout()) {
                            set.add(e.getLongKey());
                            break;
                        }
                    }
                }
            }
            this.chunking$timedIndexValid = true;
        }
        return set;
    }

    @Inject(method = "addTicket(JLnet/minecraft/server/level/Ticket;)Z", at = @At("HEAD"))
    private void chunking$trackTimedTicketOnAdd(long pos, Ticket ticket, CallbackInfoReturnable<Boolean> cir) {
        if (this.chunking$timedIndexValid && ticket != null && ticket.getType().hasTimeout()) {
            this.chunking$timedTicketChunks.add(pos);
        }
    }

    @Inject(method = "activateAllDeactivatedTickets", at = @At("TAIL"))
    private void chunking$invalidateTimedIndexOnActivate(CallbackInfo ci) {
        this.chunking$timedIndexValid = false;
    }

    @Inject(method = "removeTicketIf", at = @At("TAIL"))
    private void chunking$invalidateTimedIndexOnBulkRemove(CallbackInfo ci) {
        if (!this.chunking$inTimedPurge) {
            this.chunking$timedIndexValid = false;
        }
    }

    @Unique
    private boolean chunking$inTimedPurge;

    /**
     * @author Chunking
     * @reason Iterate only chunks with timeout tickets instead of scanning all player tickets every tick.
     */
    @Overwrite
    public void purgeStaleTickets(ChunkMap chunkMap) {
        LongOpenHashSet timed = this.chunking$timedSet();
        if (timed.isEmpty()) {
            ((net.minecraft.world.level.saveddata.SavedData) (Object) this).setDirty();
            return;
        }
        this.chunking$inTimedPurge = true;
        try {
            LongIterator keyIt = timed.iterator();
            while (keyIt.hasNext()) {
                long pos = keyIt.nextLong();
                List<Ticket> list = this.tickets.get(pos);
                if (list == null || list.isEmpty()) {
                    keyIt.remove();
                    continue;
                }
                int oldLoading = chunking$getTicketLevelIndexed(list, false);
                int oldSim = chunking$getTicketLevelIndexed(list, true);
                boolean hasTimedLeft = false;
                boolean removedHere = false;
                for (int i = list.size() - 1; i >= 0; i--) {
                    Ticket t = list.get(i);
                    if (this.canTicketExpire(chunkMap, t, pos)) {
                        t.decreaseTicksLeft();
                        if (t.isTimedOut()) {
                            list.remove(i);
                            removedHere = true;
                            continue;
                        }
                    }
                    if (t.getType().hasTimeout()) {
                        hasTimedLeft = true;
                    }
                }
                if (!hasTimedLeft) {
                    keyIt.remove();
                }
                if (removedHere) {
                    if (list.isEmpty()) {
                        this.tickets.remove(pos);
                    }
                    int newLoading = list.isEmpty() ? (net.minecraft.server.level.ChunkLevel.MAX_LEVEL + 1) : chunking$getTicketLevelIndexed(list, false);
                    int newSim = list.isEmpty() ? (net.minecraft.server.level.ChunkLevel.MAX_LEVEL + 1) : chunking$getTicketLevelIndexed(list, true);
                    if (newLoading != oldLoading && this.loadingChunkUpdatedListener != null) {
                        this.loadingChunkUpdatedListener.update(pos, newLoading, false);
                    }
                    if (newSim != oldSim && this.simulationChunkUpdatedListener != null) {
                        this.simulationChunkUpdatedListener.update(pos, newSim, false);
                    }
                }
            }
            ((net.minecraft.world.level.saveddata.SavedData) (Object) this).setDirty();
        } finally {
            this.chunking$inTimedPurge = false;
        }
    }

    @Unique
    private static int chunking$getTicketLevelIndexed(List<Ticket> list, boolean simulation) {
        int best = net.minecraft.server.level.ChunkLevel.MAX_LEVEL + 1;
        for (int i = 0, n = list.size(); i < n; i++) {
            Ticket t = list.get(i);
            if (simulation ? t.getType().doesSimulate() : t.getType().doesLoad()) {
                int lvl = t.getTicketLevel();
                if (lvl < best) {
                    best = lvl;
                }
            }
        }
        return best;
    }

    /**
     * @author Chunking
     * @reason Indexed loop eliminates Iterator allocation on every ticket level query.
     */
    @Overwrite
    private static Ticket getLowestTicket(List<Ticket> tickets, boolean simulation) {
        Ticket best = null;
        int bestLvl = Integer.MAX_VALUE;
        for (int i = 0, n = tickets.size(); i < n; i++) {
            Ticket t = tickets.get(i);
            if (simulation ? t.getType().doesSimulate() : t.getType().doesLoad()) {
                int lvl = t.getTicketLevel();
                if (lvl < bestLvl) {
                    bestLvl = lvl;
                    best = t;
                }
            }
        }
        return best;
    }
}

/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.container.me.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.BatchCraftingPlan;
import ae2.crafting.CraftingPlanDisplaySource;
import ae2.crafting.TemporaryProviderCarrier;
import ae2.util.CollectionLoops;
import com.google.common.collect.ImmutableList;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.ObjectSets;
import net.minecraft.network.PacketBuffer;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

public record CraftingPlanSummary(long usedBytes, boolean simulation, List<CraftingPlanSummaryEntry> entries) {
    private static final int MAX_ENTRY_COUNT = 4096;
    private static final int MIN_ENTRY_BYTES = 8;

    public static CraftingPlanSummary read(PacketBuffer buffer) {
        long bytesUsed = buffer.readVarLong();
        if (bytesUsed < 0) {
            throw new IllegalArgumentException("Crafting plan summary contains negative byte usage");
        }

        boolean simulation = buffer.readBoolean();
        int entryCount = buffer.readVarInt();
        if (entryCount < 0 || entryCount > MAX_ENTRY_COUNT || entryCount > buffer.readableBytes() / MIN_ENTRY_BYTES) {
            throw new IllegalArgumentException("Invalid crafting plan summary entry count: " + entryCount);
        }

        ImmutableList.Builder<CraftingPlanSummaryEntry> entries = ImmutableList.builder();
        for (int i = 0; i < entryCount; i++) {
            entries.add(CraftingPlanSummaryEntry.read(buffer));
        }
        return new CraftingPlanSummary(bytesUsed, simulation, entries.build());
    }

    public static CraftingPlanSummary fromJob(IGrid grid, ICraftingPlan job) {
        Object2ObjectMap<AEKey, KeyStats> plan = new Object2ObjectOpenHashMap<>();
        var placeholders = getTemporaryPatterns(job);
        var finalOutput = job.finalOutput().what();
        var batchTargets = getBatchTargets(job);

        job.usedItems().forEach((entryKey, entryAmount) -> mapping(plan, entryKey).stored += entryAmount);
        job.missingItems().forEach((entryKey, entryAmount) -> mapping(plan, entryKey).missing += entryAmount);
        job.emittedItems().forEach((entryKey, entryAmount) -> {
            var entry = mapping(plan, entryKey);
            entry.stored += entryAmount;
            entry.crafting += entryAmount;
        });
        for (var it = Object2LongMaps.fastIterator(job.patternTimes()); it.hasNext(); ) {
            var entry = it.next();
            var pattern = entry.getKey();
            long crafts = entry.getLongValue();
            if (placeholders.contains(pattern)) {
                // Only this task's secondary outputs are virtual. Other tasks may actually craft the same keys.
                var stats = mapping(plan, finalOutput);
                stats.requests = LongMath.saturatedAdd(stats.requests, crafts);
                continue;
            }
            var outputs = pattern.getOutputs();
            if (outputs instanceof ObjectArrayList<?> list) {
                Object[] items = list.elements();
                for (int i = 0, size = list.size(); i < size; i++) addOutput(plan, (GenericStack) items[i], crafts);
            } else if (outputs instanceof RandomAccess) {
                for (int i = 0, size = outputs.size(); i < size; i++) addOutput(plan, outputs.get(i), crafts);
            } else {
                for (var out : outputs) addOutput(plan, out, crafts);
            }
        }

        List<CraftingPlanSummaryEntry> entries = new ObjectArrayList<>(plan.size());
        var cachedInventory = grid.getStorageService().getCachedInventory();
        for (var it = Object2ObjectMaps.fastIterator(plan); it.hasNext(); ) {
            var out = it.next();
            long missingAmount = out.getValue().missing;
            long storedAmount = out.getValue().stored;
            long craftAmount = out.getValue().crafting;
            long requestCount = out.getValue().requests;
            long intermediateCraftAmount = 0;
            long inventoryAmount = cachedInventory.get(out.getKey());
            boolean finalOutputEntry = out.getKey().equals(finalOutput);
            if (finalOutputEntry) {
                // A rejected recipe can leave just the requested output in the missing list.
                // The request itself is not evidence that any craft was scheduled.
                if (missingAmount == 0 || requestCount > 0 || craftAmount > 0) craftAmount = job.finalOutput().amount();
                intermediateCraftAmount = job.intermediateFinalOutputAmount();
            }
            entries.add(new CraftingPlanSummaryEntry(out.getKey(), missingAmount, storedAmount, craftAmount,
                requestCount, intermediateCraftAmount, inventoryAmount, finalOutputEntry,
                batchTargets.contains(out.getKey()), missingAmount > 0 && job instanceof CraftingPlanDisplaySource source
                    ? source.missingReason(out.getKey()) : null));
        }

        Collections.sort(entries);
        return new CraftingPlanSummary(job.bytes(), job.simulation(), entries);
    }

    private static void addOutput(Object2ObjectMap<AEKey, KeyStats> plan, GenericStack out, long crafts) {
        var stats = mapping(plan, out.what());
        stats.crafting = LongMath.saturatedAdd(stats.crafting, LongMath.saturatedMultiply(out.amount(), crafts));
        stats.requests = LongMath.saturatedAdd(stats.requests, crafts);
    }

    private static ObjectSet<IPatternDetails> getTemporaryPatterns(ICraftingPlan job) {
        if (!(job instanceof TemporaryProviderCarrier carrier) || carrier.temporaryProviders().isEmpty()) {
            return ObjectSets.emptySet();
        }
        var patterns = new ObjectOpenHashSet<IPatternDetails>();
        CollectionLoops.forEach(carrier.temporaryProviders(), provider -> patterns.addAll(provider.getAvailablePatterns()));
        return patterns;
    }

    private static ObjectSet<AEKey> getBatchTargets(ICraftingPlan job) {
        if (!(job instanceof BatchCraftingPlan batch)) return ObjectSets.emptySet();
        var targets = new ObjectOpenHashSet<AEKey>(batch.batchTargets().size());
        CollectionLoops.forEach(batch.batchTargets(), target -> targets.add(target.what()));
        return targets;
    }

    private static KeyStats mapping(Object2ObjectMap<AEKey, KeyStats> plan, AEKey key) {
        Objects.requireNonNull(key, "Key may not be null");
        return plan.computeIfAbsent(key, ignored -> new KeyStats());
    }

    /**
     * True if this plan orders materials on behalf of the player, as a batch order of the crafting terminal does. The
     * reported output of such a plan is only a placeholder, so the ordered materials are the ones worth marking.
     */
    public boolean hasBatchTargets() {
        if (this.entries instanceof RandomAccess) {
            for (int i = 0, size = this.entries.size(); i < size; i++) {
                if (this.entries.get(i).batchTarget()) {
                    return true;
                }
            }
        } else {
            for (var entry : this.entries) {
                if (entry.batchTarget()) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean hasMissingEntries() {
        if (this.entries instanceof RandomAccess) {
            for (int i = 0, size = this.entries.size(); i < size; i++) {
                if (this.entries.get(i).missingAmount() > 0) {
                    return true;
                }
            }
        } else {
            for (var entry : this.entries) {
                if (entry.missingAmount() > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    public void write(PacketBuffer buffer) {
        buffer.writeVarLong(this.usedBytes);
        buffer.writeBoolean(this.simulation);
        buffer.writeVarInt(this.entries.size());
        if (this.entries instanceof RandomAccess) {
            for (int i = 0, size = this.entries.size(); i < size; i++) {
                this.entries.get(i).write(buffer);
            }
        } else {
            for (CraftingPlanSummaryEntry entry : this.entries) {
                entry.write(buffer);
            }
        }
    }

    private static class KeyStats {
        private long stored;
        private long missing;
        private long crafting;
        private long requests;
    }
}

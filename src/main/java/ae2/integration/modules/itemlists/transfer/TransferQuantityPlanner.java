/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2026, TeamAppliedEnergistics, All rights reserved.
 */

package ae2.integration.modules.itemlists.transfer;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongLists;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectIterator;

import java.util.List;
import java.util.Objects;

/**
 * Pure planning for JEI/HEI transfer quantities.
 *
 * <p>The planner only describes quantities. It never extracts a stack, writes a slot, or submits a crafting job. The
 * executor must still validate the target and settle the plan using the amount accepted by normal input.</p>
 */
public final class TransferQuantityPlanner {
    private TransferQuantityPlanner() {
    }

    /**
     * Plans quantities for one recipe transfer. A demand's {@code amountPerSet} is the actual recipe amount, so a
     * request for three planks remains three planks rather than being normalized to one item per slot.
     */
    public static Plan plan(List<Demand> demands, AEKey2LongMap available, Request request) {
        Objects.requireNonNull(demands, "demands");
        Objects.requireNonNull(available, "available");
        Objects.requireNonNull(request, "request");

        ObjectIterator<Object2LongMap.Entry<AEKey>> availableIterator = Object2LongMaps.fastIterator(available);
        while (availableIterator.hasNext()) {
            var entry = availableIterator.next();
            Objects.requireNonNull(entry.getKey(), "available key");
            if (entry.getLongValue() < 0) {
                throw new IllegalArgumentException("Available amounts must not be negative");
            }
        }

        int count = demands.size();
        Object[] slots = demands instanceof ObjectArrayList<Demand> list ? list.elements() : demands.toArray();
        var groups = new Object2ObjectOpenHashMap<AEKey, IntArrayList>(count);
        long completeSets = count == 0 ? 0 : Long.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            var demand = (Demand) slots[i];
            groups.computeIfAbsent(demand.key(), ignored -> new IntArrayList(1)).add(i);
            completeSets = Math.min(completeSets, demand.slotCapacity() / demand.amountPerSet());
        }

        var missing = new AEKey2LongMap.SaturatingOpenHashMap(groups.size());
        var transfer = new AEKey2LongMap.SaturatingOpenHashMap(groups.size());
        var amounts = new long[count];
        boolean independent = request.maxTransfer() && !request.requireCompleteSets();
        for (var it = Object2ObjectMaps.fastIterator(groups); it.hasNext(); ) {
            var entry = it.next();
            var key = entry.getKey();
            var indices = entry.getValue();
            int[] ids = indices.elements();
            int size = indices.size();
            long stock = available.getLong(key);
            long remaining = stock;
            long rounds = 0;
            for (int i = 0; i < size; i++) {
                var demand = (Demand) slots[ids[i]];
                long required = demand.remainingAmount();
                long supplied = Math.min(remaining, required);
                remaining -= supplied;
                if (supplied < required) missing.addTo(key, required - supplied);
                if (!request.maxTransfer()) {
                    amounts[ids[i]] = request.craftMissing() || supplied == required ? supplied : 0;
                }
                rounds = Math.max(rounds, Math.ceilDiv(demand.slotCapacity(), demand.amountPerSet()));
            }

            // Surplus already in one slot cannot be used to fill another slot with the same ingredient.
            long sets = affordableRounds(slots, ids, size, stock, independent ? rounds : completeSets);
            completeSets = Math.min(completeSets, sets);
            if (independent) {
                // Fill equal rounds first, then share the final partial round in recipe order.
                for (int i = 0; i < size; i++) {
                    int id = ids[i];
                    amounts[id] = ((Demand) slots[id]).neededFor(sets);
                    stock -= amounts[id];
                }
                for (int i = 0; i < size && stock > 0 && sets < rounds; i++) {
                    int id = ids[i];
                    long extra = Math.min(stock, ((Demand) slots[id]).neededFor(sets + 1) - amounts[id]);
                    amounts[id] += extra;
                    stock -= extra;
                }
            }
        }

        boolean fillOne = request.maxTransfer() && request.requireCompleteSets() && completeSets == 0
            && request.craftMissing();
        for (int i = 0; i < count; i++) {
            var demand = (Demand) slots[i];
            var key = demand.key();
            if (request.maxTransfer() && request.requireCompleteSets()) {
                amounts[i] = fillOne
                    ? Math.min(demand.remainingAmount(), available.getLong(key) - transfer.getLong(key))
                    : demand.neededFor(completeSets);
            }
            amounts[i] = Math.min(amounts[i], Math.max(0, demand.slotCapacity() - demand.existingAmount()));
            if (amounts[i] > 0) transfer.addTo(key, amounts[i]);
        }
        return new Plan(transfer, missing, LongArrayList.wrap(amounts), completeSets, completeSets > 0);
    }

    private static long affordableRounds(Object[] slots, int[] ids, int size, long stock, long limit) {
        if (size == 1) {
            var demand = (Demand) slots[ids[0]];
            long total = Math.min(stock, Long.MAX_VALUE - demand.existingAmount()) + demand.existingAmount();
            return total >= demand.slotCapacity() ? limit : Math.min(limit, total / demand.amountPerSet());
        }
        long low = 0;
        long high = limit;
        while (low < high) {
            long mid = high - (high - low) / 2;
            long remaining = stock;
            for (int i = 0; i < size; i++) {
                long needed = ((Demand) slots[ids[i]]).neededFor(mid);
                if (needed > remaining) {
                    high = mid - 1;
                    break;
                }
                remaining -= needed;
            }
            if (high >= mid) low = mid;
        }
        return low;
    }

    public record Demand(AEKey key, long amountPerSet, long existingAmount, long slotCapacity) {
        public Demand {
            Objects.requireNonNull(key, "key");
            if (amountPerSet <= 0 || existingAmount < 0 || slotCapacity < 0) {
                throw new IllegalArgumentException("Demand and capacity must be positive");
            }
        }

        public Demand(AEKey key, long amountPerSet, long slotCapacity) {
            this(key, amountPerSet, 0, slotCapacity);
        }

        private long neededFor(long sets) {
            long target = sets > slotCapacity / amountPerSet ? slotCapacity : amountPerSet * sets;
            return Math.max(0, target - existingAmount);
        }

        public long remainingAmount() {
            return Math.max(0, amountPerSet - existingAmount);
        }
    }

    public record Request(boolean maxTransfer, boolean craftMissing, boolean requireCompleteSets) {
    }

    public record Plan(AEKey2LongMap transferAmounts,
                       AEKey2LongMap missingForOneSet,
                       LongList transferAmountsPerDemand,
                       long completeSets,
                       boolean complete) {
        public Plan {
            validateNonNegative(transferAmounts);
            validateNonNegative(missingForOneSet);
            validateNonNegative(transferAmountsPerDemand);
            transferAmounts = immutable(transferAmounts);
            missingForOneSet = immutable(missingForOneSet);
            transferAmountsPerDemand = LongLists.unmodifiable(transferAmountsPerDemand);
            if (completeSets < 0) {
                throw new IllegalArgumentException("completeSets must not be negative");
            }
        }

        private static void validateNonNegative(AEKey2LongMap values) {
            Objects.requireNonNull(values, "map");
            ObjectIterator<Object2LongMap.Entry<AEKey>> iterator = Object2LongMaps.fastIterator(values);
            while (iterator.hasNext()) {
                var entry = iterator.next();
                Objects.requireNonNull(entry.getKey(), "map key");
                long value = entry.getLongValue();
                if (value < 0) {
                    throw new IllegalArgumentException("Transfer amounts must not be negative");
                }
            }
        }

        private static void validateNonNegative(LongList values) {
            Objects.requireNonNull(values, "transferAmountsPerDemand");
            for (int i = 0, size = values.size(); i < size; i++) {
                if (values.getLong(i) < 0) {
                    throw new IllegalArgumentException("Transfer amounts must not be negative");
                }
            }
        }

        private static AEKey2LongMap immutable(AEKey2LongMap values) {
            if (values instanceof AEKey2LongMap.UnmodifiableMap) {
                return values;
            }
            if (values instanceof AEKey2LongMap.LinkdOpenHashMap linked) {
                return new AEKey2LongMap.UnmodifiableMap(linked);
            }
            if (values instanceof AEKey2LongMap.SaturatingOpenHashMap saturating) {
                return new AEKey2LongMap.UnmodifiableMap(saturating);
            }
            var copy = new AEKey2LongMap.LinkdOpenHashMap();
            ObjectIterator<Object2LongMap.Entry<AEKey>> iterator = Object2LongMaps.fastIterator(values);
            while (iterator.hasNext()) {
                var entry = iterator.next();
                copy.addTo(entry.getKey(), entry.getLongValue());
            }
            return new AEKey2LongMap.UnmodifiableMap(copy);
        }
    }
}

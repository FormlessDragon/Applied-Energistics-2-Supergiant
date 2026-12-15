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

package ae2.crafting.inv;

import ae2.crafting.matching.MatchingMetrics;
import ae2.api.config.Actionable;
import com.google.common.collect.Iterables;
import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.CraftingPlan;
import ae2.crafting.graph.CraftingGraphDisplaySnapshot;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import java.util.IdentityHashMap;
import java.util.ArrayList;
import java.util.Iterator;
import com.google.common.collect.AbstractIterator;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.ObjLongConsumer;

public abstract class CraftingSimulationState implements ICraftingSimulationState {
    /**
     * Partial cache of the parent's items, never modified.
     */
    private final KeyCounter unmodifiedCache;
    /**
     * Partial cache of the parent's items, but modifiable. The different between this cache and the unmodified cache is
     * the items that were injected/extracted.
     */
    private final KeyCounter modifiableCache;
    /**
     * Shared cursor and replayable prefix per primary key.
     */
    private final IdentityHashMap<Object, VariantGroup> groups;
    private final Set<AEKey> loadedExactKeys = new HashSet<>();
    private final Object2LongOpenHashMap<IPatternDetails> crafts = new Object2LongOpenHashMap<>(0);
    /**
     * List of items to emit.
     */
    private final KeyCounter emittedItems;
    /**
     * Virtual outputs produced by pseudo patterns during planning. They may satisfy later pseudo-pattern inputs, but do
     * not count as real simulated inventory or as network extraction requirements.
     */
    private final KeyCounter pseudoItems;
    /**
     * Inputs supplied by graph boundaries while previewing a local compatibility unit.
     */
    private final KeyCounter boundaryItems;
    private final KeyCounter boundaryRequests;
    /**
     * Minimum amount of each item that needs to be extracted from the network. This is the maximum of (unmodified -
     * modifiable).
     */
    private final KeyCounter requiredExtract;
    private @Nullable Set<AEKey> recordedReads;
    /**
     * Byte count.
     */
    private double bytes = 0;

    protected CraftingSimulationState() {
        this.unmodifiedCache = KeyCounter.checked();
        this.modifiableCache = KeyCounter.checked();
        this.groups = new IdentityHashMap<>(1);
        this.emittedItems = KeyCounter.checked();
        this.pseudoItems = KeyCounter.checked();
        this.boundaryItems = KeyCounter.checked();
        this.boundaryRequests = KeyCounter.checked();
        this.requiredExtract = KeyCounter.checked();
        this.crafts.defaultReturnValue(0);
    }

    public static CraftingPlan buildCraftingPlan(CraftingSimulationState state,
                                                 CraftingCalculation calculation, long calculatedAmount) {
        return buildCraftingPlan(state, calculation, calculatedAmount, null);
    }

    public static CraftingPlan buildCraftingPlan(CraftingSimulationState state,
                                                 CraftingCalculation calculation, long calculatedAmount,
                                                 @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder) {
        return new CraftingPlan(
            new GenericStack(calculation.getOutput(), calculatedAmount),
            (long) Math.ceil(state.bytes),
            calculation.isSimulation(),
            calculation.hasMultiplePaths(),
            state.requiredExtract,
            state.emittedItems,
            calculation.getMissingItems(),
            calculation.getIntermediateFinalOutputAmount(),
            state.crafts,
            calculation.getTemporaryProviders(),
            graphDisplayBuilder,
            calculation.getAttemptMetrics(),
            calculation);
    }

    protected abstract long simulateExtractParent(AEKey what);

    protected abstract Iterable<AEKey> findFuzzyParent(AEKey input);

    private void cacheExact(AEKey key) {
        if (!loadedExactKeys.add(key)) return;
        var group = groups.get(key.getPrimaryKey());
        if (group != null && group.exhausted) return;
        MatchingMetrics.exact();
        inherit(key, simulateExtractParent(key));
    }

    private void inherit(AEKey key, long amount) {
        // Preserve zero balances so memoized misses are invalidated by later inserts.
        unmodifiedCache.set(key, amount);
        if (amount > 0) modifiableCache.set(key, amount);
    }

    /** Readers replay a stable prefix. Only the leading reader consumes the parent cursor. */
    private final class VariantGroup implements Iterable<AEKey> {
        final Iterator<AEKey> source;
        boolean exhausted;
        java.util.WeakHashMap<CraftingSimulationState, Boolean> observers;

        void observe(CraftingSimulationState child) {
            if (observers == null) observers = new java.util.WeakHashMap<>();
            observers.put(child, Boolean.TRUE);
        }
        final ArrayList<AEKey> prefix = new ArrayList<>();
        final Set<AEKey> seen = new HashSet<>();

        VariantGroup(AEKey probe) {
            MatchingMetrics.group();
            var parent = findFuzzyParent(probe);
            if (parent instanceof VariantGroup group) group.observe(CraftingSimulationState.this);
            var probes = List.of(probe);
            source = Iterables.concat(modifiableCache.snapshot(probes).variants(probe),
                boundaryItems.snapshot(probes).variants(probe), parent).iterator();
        }

        void include(AEKey key) {
            if (seen.add(key)) prefix.add(key);
        }

        boolean advance() {
            if (exhausted) return false;
            while (source.hasNext()) {
                var key = source.next();
                MatchingMetrics.variant();
                if (!seen.add(key)) continue;
                cacheExact(key);
                prefix.add(key);
                return true;
            }
            exhausted = true;
            return false;
        }

        @Override public Iterator<AEKey> iterator() {
            return new AbstractIterator<>() {
                int index;
                @Override protected AEKey computeNext() {
                    while (index < prefix.size() || advance()) {
                        var key = prefix.get(index++);
                        if (modifiableCache.get(key) > 0 || boundaryItems.get(key) > 0) return key;
                    }
                    return endOfData();
                }
            };
        }
    }

    /** Preserve only changed balances for children with a partially consumed parent cursor. */
    private void beforeWrite(AEKey key) {
        var group = groups.get(key.getPrimaryKey());
        if (group == null || group.observers == null) return;
        for (var child : group.observers.keySet()) {
            var reader = child.groups.get(key.getPrimaryKey());
            if (reader == null || reader.exhausted) continue;
            child.cacheExact(key);
            reader.include(key);
        }
    }

    private void includeLocal(AEKey key) {
        var group = groups.get(key.getPrimaryKey());
        if (group != null) group.include(key);
    }

    @Override
    public void insert(AEKey what, long amount, Actionable mode) {
        cacheExact(what);

        if (mode == Actionable.MODULATE) {
            beforeWrite(what);
            modifiableCache.add(what, amount);
            includeLocal(what);
        }
    }

    private void updateRequiredExtract(AEKey key, long delta) {
        if (delta > 0) {
            long max = Math.max(delta, this.requiredExtract.get(key));
            this.requiredExtract.set(key, max);
        }
    }

    @Override
    public long extract(AEKey what, long amount, Actionable mode) {
        if (mode == Actionable.MODULATE) beforeWrite(what);
        long boundaryExtracted = Math.min(this.boundaryItems.get(what), amount);
        if (mode == Actionable.MODULATE && boundaryExtracted > 0) {
            this.boundaryItems.remove(what, boundaryExtracted);
        }
        if (boundaryExtracted == amount) {
            return boundaryExtracted;
        }

        cacheExact(what);

        var cachedAmount = modifiableCache.get(what);
        if (cachedAmount == 0)
            return boundaryExtracted;

        long extracted = Math.min(cachedAmount, amount - boundaryExtracted);
        if (mode == Actionable.MODULATE) {
            modifiableCache.remove(what, extracted);
        }

        if (mode == Actionable.MODULATE) {
            updateRequiredExtract(what, unmodifiedCache.get(what) - modifiableCache.get(what));
        }

        return boundaryExtracted + extracted;
    }

    @Nullable
    @Override
    public Iterable<AEKey> findFuzzyTemplates(AEKey input) {
        if (input == null)
            return Collections.emptyList();
        if (recordedReads != null) recordedReads.add(input);
        return groups.computeIfAbsent(input.getPrimaryKey(), ignored -> new VariantGroup(input));
    }

    @Override
    public void emitItems(AEKey what, long amount) {
        this.emittedItems.add(what, amount);
    }

    public void insertPseudo(AEKey what, long amount, Actionable mode) {
        if (mode == Actionable.MODULATE) {
            this.pseudoItems.add(what, amount);
        }
    }

    public void insertBoundary(AEKey what, long amount) {
        if (amount > 0) {
            beforeWrite(what);
            this.boundaryItems.add(what, amount);
            includeLocal(what);
        }
    }

    public void recordBoundaryRequest(AEKey key, long amount) {
        if (amount > 0) this.boundaryRequests.add(key, amount);
    }

    public KeyCounter getBoundaryDemands() {
        var result = KeyCounter.checked();
        result.addAll(this.boundaryRequests);
        return result;
    }

    /**
     * Extracts virtual pseudo outputs. This intentionally does not update requiredExtract because pseudo outputs are
     * never pulled from network storage.
     */
    public long extractPseudo(AEKey what, long amount, Actionable mode) {
        var available = this.pseudoItems.get(what);
        if (available == 0) {
            return 0;
        }

        long extracted = Math.min(available, amount);
        if (mode == Actionable.MODULATE) {
            this.pseudoItems.remove(what, extracted);
        }
        return extracted;
    }

    public double getBytes() {
        return bytes;
    }

    @Override
    public void addBytes(double bytes) {
        this.bytes += bytes;
    }

    @Override
    public void addCrafting(IPatternDetails details, long crafts) {
        if (crafts == 0) return;
        addCrafting(details, details.getPrimaryOutput().what(), crafts);
    }

    /** Indexed execution has already resolved the exact output key for overflow checks. */
    public void addCrafting(IPatternDetails details, AEKey output, long crafts) {
        long previous = this.crafts.addTo(details, crafts);
        try {
            KeyAmounts.add(output, previous, crafts);
        } catch (ArithmeticException overflow) {
            this.crafts.put(details, previous);
            throw overflow;
        }
    }

    public void prepareCraftingCapacity(int expected) {
        this.crafts.ensureCapacity(expected);
    }

    public long getOriginalAmount(AEKey what) {
        cacheExact(what);
        return this.unmodifiedCache.get(what);
    }

    /**
     * Start before using an isolated state whose result may be memoized.
     */
    public void recordInventoryReads() {
        this.recordedReads = new HashSet<>();
    }

    public InventorySnapshot snapshotInventoryReads() {
        // A reusable negative proof must account for the unvisited suffix as well.
        for (var probe : Objects.requireNonNull(recordedReads)) {
            var group = groups.get(probe.getPrimaryKey());
            while (group.advance()) { }
        }
        var amounts = KeyCounter.checked();
        amounts.addAll(this.unmodifiedCache);
        return new InventorySnapshot(amounts, List.copyOf(Objects.requireNonNull(this.recordedReads)));
    }

    public void applyDiff(CraftingSimulationState parent) {
        // Check all exact-key changes before modifying the parent. An immediate child commit needs neither a
        // frozen diff nor another inventory/variant index just to hold its deltas.
        this.modifiableCache.forEach((ObjLongConsumer<? super AEKey>) (key1, amount1) -> {
            long delta = amount1 - this.unmodifiedCache.get(key1);
            if (delta < 0 && parent.extract(key1, -delta, Actionable.SIMULATE) != -delta) {
                throw new IllegalStateException("Crafting simulation diff cannot be applied to parent");
            }
        });
        parent.applyRequiredExtract(this.requiredExtract);
        this.modifiableCache.forEach((ObjLongConsumer<? super AEKey>) (key, amount) ->
            parent.applyInventoryDelta(key, amount - this.unmodifiedCache.get(key)));
        parent.boundaryRequests.addAll(this.boundaryRequests);
        parent.applyAdditionalChanges(this.emittedItems, this.pseudoItems, this.crafts, this.bytes);
    }

    public long getRequiredExtractAmount(AEKey what) {
        return this.requiredExtract.get(what);
    }

    /** Numeric attempts own their read set; only balances written back need entries in the variant cache. */
    public final long indexedBalance(AEKey key) {
        var group = groups.get(key.getPrimaryKey());
        if (loadedExactKeys.contains(key) || group != null && group.exhausted)
            return getAvailableAmount(key);
        return LongMath.saturatedAdd(boundaryItems.get(key), indexedParent(key));
    }

    protected long indexedParent(AEKey key) { return simulateExtractParent(key); }

    public long getAvailableAmount(AEKey what) {
        cacheExact(what);
        return LongMath.saturatedAdd(this.modifiableCache.get(what), this.boundaryItems.get(what));
    }

    /**
     * Commits one exact-array ledger, including its minimum stock requirement, to this simulation.
     */
    public void applyIndexedResult(AEKey key, long initial, long remaining, long required) {
        cacheExact(key);
        if (remaining < 0 || required < 0 || required > initial
            || boundaryItems.get(key) != 0 || modifiableCache.get(key) != initial)
            throw new IllegalStateException("Indexed inventory does not match its source");
        // Intermediate items produced and fully consumed inside the numeric ledger need no variant-map entry.
        beforeWrite(key);
        if (remaining != initial) modifiableCache.set(key, remaining);
        includeLocal(key);
        updateRequiredExtract(key, KeyAmounts.add(key, unmodifiedCache.get(key) - initial, required));
    }

    public long getAvailableNonProducedAmount(AEKey what) {
        cacheExact(what);
        return Math.max(0, this.unmodifiedCache.get(what) - this.requiredExtract.get(what));
    }

    public long returnExtractedForReserve(AEKey what, long amount) {
        cacheExact(what);
        long returned = Math.min(amount, this.requiredExtract.get(what));
        if (returned <= 0) {
            return 0;
        }

        this.requiredExtract.remove(what, returned);
        beforeWrite(what);
        this.modifiableCache.add(what, returned);
        includeLocal(what);
        return returned;
    }

    /**
     * Amount of the key the planned crafts produce beyond what they consume themselves. A catalyst a pattern gives back
     * is not produced: it has to exist before the first craft.
     */
    public long getNetCraftedAmount(AEKey what) {
        long amount = 0;
        for (var entryIterator = Object2LongMaps.fastIterator(this.crafts); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            var pattern = entry.getKey();
            long net = 0;
            for (var output : pattern.getOutputs()) {
                if (what.matches(output)) {
                    net = KeyAmounts.add(what, net, output.amount());
                }
            }
            if (net <= 0) {
                continue;
            }
            for (var input : pattern.getInputs()) {
                var possibleInputs = input.possibleInputs();
                if (possibleInputs.length > 0 && what.matches(possibleInputs[0])) {
                    net = KeyAmounts.subtract(what, net,
                        KeyAmounts.multiply(what, possibleInputs[0].amount(), input.getMultiplier()));
                }
            }
            if (net > 0) {
                amount = KeyAmounts.add(what, amount, KeyAmounts.multiply(what, net, entry.getLongValue()));
            }
        }
        return amount;
    }

    public void ignore(AEKey stack) {
        cacheExact(stack);
        beforeWrite(stack);
        unmodifiedCache.set(stack, 0);
        modifiableCache.set(stack, 0);
    }

    /**
     * How much of each key this state holds more or less than its parent.
     */
    public KeyCounter getInventoryDelta() {
        var inventoryDelta = KeyCounter.checked();
        modifiableCache.forEach((ObjLongConsumer<? super AEKey>) (key, amount) -> {
            long delta = amount - unmodifiedCache.get(key);
            if (delta != 0) {
                inventoryDelta.add(key, delta);
            }
        });
        return inventoryDelta;
    }

    public CraftingSimulationDiff freezeDiff() {
        return new CraftingSimulationDiff(requiredExtract, getInventoryDelta(), emittedItems, pseudoItems, crafts,
            bytes);
    }

    void applyDiff(CraftingSimulationDiff diff) {
        applyRequiredExtract(diff.requiredExtract);
        diff.inventoryDelta.forEach(this::applyInventoryDelta);
        applyAdditionalChanges(diff.emittedItems, diff.pseudoItems, diff.crafts, diff.bytes);
    }

    private void applyRequiredExtract(KeyCounter required) {
        // It's important to apply this here to ensure that the extract below doesn't make us count some stacks twice.
        // To compute the new parent max difference during the processing of the child's queries:
        // Take current parent difference, and add required extract (= max difference observed in the child).
        required.forEach((ObjLongConsumer<? super AEKey>) (key, amount) -> {
            // To compute the new parent max difference during the processing of the child's queries:
            // Take current parent difference, and add required extract (= max difference observed in the child).
            long delta = KeyAmounts.add(key, this.unmodifiedCache.get(key) - this.modifiableCache.get(key), amount);
            this.updateRequiredExtract(key, delta);
        });
    }

    private void applyInventoryDelta(AEKey key, long delta) {
        if (delta > 0) {
            this.insert(key, delta, Actionable.MODULATE);
        } else if (delta < 0) {
            if (this.extract(key, -delta, Actionable.MODULATE) != -delta) {
                throw new IllegalStateException("Failed to extract from parent. This is a bug!");
            }
        }
    }

    private void applyAdditionalChanges(KeyCounter emitted, KeyCounter pseudo,
                                        Object2LongMap<IPatternDetails> addedCrafts, double addedBytes) {
        emitted.forEach(this::emitItems);

        pseudo.forEach((entryKey, entryAmount) -> this.insertPseudo(entryKey, entryAmount, Actionable.MODULATE));

        this.addBytes(addedBytes);

        for (var entryIterator = Object2LongMaps.fastIterator(addedCrafts); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            this.addCrafting(entry.getKey(), entry.getLongValue());
        }
    }

    public Object2LongMap<IPatternDetails> getCrafts() {
        return crafts;
    }

    public KeyCounter getExtractedItems() {
        return requiredExtract;
    }

    // 新增 getter：供 MemoRecorder 录制副作用
    public KeyCounter getEmittedItems() {
        return emittedItems;
    }

    public KeyCounter getPseudoItems() {
        return pseudoItems;
    }

    public KeyCounter getModifiableCache() {
        return modifiableCache;
    }

    /**
     * Inventory assumptions, including absent keys and newly appearing fuzzy variants.
     */
    public static final class InventorySnapshot {
        private final KeyCounter amounts;
        private final List<AEKey> probes;

        private InventorySnapshot(KeyCounter amounts, List<AEKey> probes) {
            this.amounts = amounts;
            this.probes = probes;
        }

        public boolean matches(CraftingSimulationState inventory) {
            for (var entry : this.amounts) {
                if (inventory.getAvailableAmount(entry.getKey()) != entry.getLongValue()) return false;
            }
            for (int i = 0, iLimit = this.probes.size(); i < iLimit; i++) {
                var probe = this.probes.get(i);
                for (var key : Objects.requireNonNull(inventory.findFuzzyTemplates(probe))) {
                    if (inventory.getAvailableAmount(key) != this.amounts.get(key)) return false;
                }
            }
            return true;
        }
    }
}

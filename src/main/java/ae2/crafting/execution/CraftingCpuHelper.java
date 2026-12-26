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

package ae2.crafting.execution;

import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingAssemblerDispatch;
import ae2.crafting.CraftingAssemblerSimulation;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.inv.ListCraftingInventory;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.patternprovider.PatternProviderLogic.InputFilter;
import ae2.helpers.patternprovider.PseudoPatternDetails;
import ae2.util.CollectionLoops;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.UUID;
import java.util.function.ObjLongConsumer;

/**
 * Helper functions used by the CPU.
 */
public class CraftingCpuHelper {
    private CraftingCpuHelper() {
    }

    /**
     * Extracts everything currently available for the plan and returns what is still missing at submission time.
     */
    public static KeyCounter extractInitialItems(ICraftingPlan plan, IGrid grid,
                                                 ListCraftingInventory cpuInventory, IActionSource src) {
        var usedItems = plan.usedItems();
        var missingItems = plan.missingItems();
        var storage = grid.getStorageService().getInventory();
        var remainingMissing = new KeyCounter();

        ObjLongConsumer<AEKey> extract = (what, toExtract) -> {
            var extracted = storage.extract(what, toExtract, Actionable.MODULATE, src);
            cpuInventory.insert(what, extracted, Actionable.MODULATE);

            if (extracted < toExtract) {
                remainingMissing.add(what, toExtract - extracted);
            }
        };
        usedItems.forEach(extract);
        missingItems.forEach(extract);

        return remainingMissing;
    }

    public static NBTTagCompound generateLinkData(UUID craftId, boolean standalone, boolean req) {
        final NBTTagCompound tag = new NBTTagCompound();

        tag.setUniqueId("craftId", craftId);
        tag.setBoolean("canceled", false);
        tag.setBoolean("done", false);
        tag.setBoolean("standalone", standalone);
        tag.setBoolean("req", req);

        return tag;
    }

    public static double calculatePatternPower(KeyCounter[] craftingContainer) {
        var power = new PatternPower();
        for (var slot : craftingContainer) slot.forEach(power);
        return power.sum;
    }

    private static final class PatternPower implements ObjLongConsumer<AEKey> {
        double sum;

        @Override
        public void accept(AEKey key, long amount) {
            sum += (double) amount / key.getAmountPerOperation();
        }
    }

    public static double calculatePatternPower(IPatternDetails details, int multiplier) {
        double sum = 0;
        for (var input : details.getInputs()) {
            double slotPower = 0;
            for (var possibleInput : input.possibleInputs()) {
                slotPower = Math.max(slotPower,
                    ((double) possibleInput.amount()) / possibleInput.what().getAmountPerOperation());
            }
            sum += slotPower * input.getMultiplier() * multiplier;
        }
        return sum;
    }

    @Nullable
    public static KeyCounter @Nullable [] extractPatternInputs(
        IPatternDetails details,
        ICraftingInventory sourceInv,
        World level,
        KeyCounter expectedOutputs,
        KeyCounter expectedContainerItems,
        int multiplier) {

        return extractPatternInputs(details, sourceInv, level, expectedOutputs, expectedContainerItems, multiplier, null);
    }

    static KeyCounter @Nullable [] extractPatternInputs(IPatternDetails details, ICraftingInventory sourceInv,
                                                        World level, KeyCounter expectedOutputs,
                                                        KeyCounter expectedContainerItems, int multiplier,
                                                        KeyCounter @Nullable [] selected) {
        if (multiplier <= 0) return null;
        if (details instanceof IAssemblerPattern assembler) {
            return CraftingAssemblerSimulation.extractInputs(assembler, sourceInv, level, expectedOutputs, expectedContainerItems, multiplier);
        }

        // Extract inputs into the container.
        var inputs = details.getInputs();
        KeyCounter[] inputHolder = new KeyCounter[inputs.length];
        boolean found = true;
        boolean exact = isNativeProcessingPattern(details);

        for (int x = 0; x < inputs.length; x++) {
            var list = inputHolder[x] = new KeyCounter();
            long unit = inputs[x].getMultiplier();
            if (unit > Long.MAX_VALUE / multiplier) {
                found = false;
                break;
            }
            long remainingMultiplier = unit * multiplier;
            if (exact) {
                var key = inputs[x].possibleInputs()[0].what();
                if (sourceInv.extract(key, remainingMultiplier, Actionable.SIMULATE) < remainingMultiplier) {
                    found = false;
                    break;
                }
                long taken = sourceInv.extract(key, remainingMultiplier, Actionable.MODULATE);
                if (taken > 0) list.add(key, taken);
                if (taken != remainingMultiplier) {
                    found = false;
                    break;
                }
                continue;
            }
            // Extraction can remove the last stack of a key and rehash the backing fuzzy inventory index.
            // Finish traversing that index before mutating it, including unsuccessful partial extractions.
            var templates = new ObjectArrayList<>(getValidItemTemplates(sourceInv, inputs[x], level).iterator());
            Object[] elements = templates.elements();
            for (int i = 0, size = templates.size(); i < size; i++) {
                var template = (InputTemplate) elements[i];
                long wanted = remainingMultiplier;
                if (selected != null) {
                    long amount = selected[x].get(template.key()) * multiplier - list.get(template.key());
                    if (amount < template.amount()) continue;
                    wanted = Math.min(wanted, amount / template.amount());
                }
                long extracted = extractTemplates(sourceInv, template, wanted);
                if (extracted <= 0) {
                    continue;
                }

                list.add(template.key(), KeyAmounts.multiply(template.key(), extracted, template.amount()));

                // Container items!
                var containerItem = inputs[x].getRemainingKey(template.key());
                if (containerItem != null) {
                    expectedContainerItems.add(containerItem, extracted);
                }

                remainingMultiplier -= extracted;
                if (remainingMultiplier == 0)
                    break;
            }

            if (remainingMultiplier > 0) {
                found = false;
                break;
            }
        }

        // Failed to extract everything, put it back!
        if (!found) {
            // put stuff back.
            reinjectPatternInputs(sourceInv, inputHolder);
            return null;
        }

        CollectionLoops.forEach(details.getOutputs(), output ->
            expectedOutputs.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), multiplier)));
        return inputHolder;
    }

    static boolean isNativeProcessingPattern(IPatternDetails pattern) {
        return PseudoPatternDetails.unwrap(pattern).getClass() == AEProcessingPattern.class;
    }

    static KeyCounter @Nullable [] previewInputs(IPatternDetails pattern, ICraftingInventory source, World level,
                                                 InputFilter accepts) {
        var inputs = pattern.getInputs();
        var slots = new KeyCounter[inputs.length];
        var preview = new SimulatedExtractionInventory(source);
        // Reserve fixed slots first. An earlier alternative must not consume the only available
        // ingredient for a later fixed slot. Keep the machine's original slot order in the result.
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < inputs.length; ++i) {
                if ((inputs[i].possibleInputs().length > 1) != (pass == 1)) continue;
                slots[i] = new KeyCounter();
                if (!simulateInput(inputs[i], preview, level, 1, i, slots[i], accepts)) return null;
            }
        }
        return slots;
    }

    private static int availableCopies(ICraftingInventory source, AEKey key, long unit, int limit) {
        long request = unit > Long.MAX_VALUE / limit ? Long.MAX_VALUE : unit * limit;
        return (int) (source.extract(key, request, Actionable.SIMULATE) / unit);
    }

    static int availableCopies(KeyCounter[] inputs, ICraftingInventory source, int limit) {
        var totals = new AEKey2LongMap.CheckedOpenHashMap(inputs.length);
        for (var slot : inputs) slot.forEach(totals::addTo);
        for (var it = Object2LongMaps.fastIterator(totals); it.hasNext(); ) {
            var entry = it.next();
            limit = availableCopies(source, entry.getKey(), entry.getLongValue(), limit);
            if (limit == 0) break;
        }
        return limit;
    }

    public static int getMaxExtractablePatternMultiplier(IPatternDetails details, ICraftingInventory sourceInv,
                                                         World level, int maxMultiplier) {
        if (maxMultiplier <= 0) {
            return 0;
        }
        if (details instanceof IAssemblerPattern assembler) {
            return CraftingAssemblerDispatch.maximumCopies(assembler, sourceInv, level, maxMultiplier);
        }

        // Native processing patterns already condense each exact key into a single input. A read of
        // the protected inventory per key gives the precise limit, even for partially stocked batches.
        if (isNativeProcessingPattern(details)) {
            for (var input : details.getInputs()) {
                maxMultiplier = availableCopies(sourceInv, input.possibleInputs()[0].what(), input.getMultiplier(), maxMultiplier);
                if (maxMultiplier == 0) break;
            }
            return maxMultiplier;
        }

        if (!canExtractPatternInputs(details, sourceInv, level, 1)) {
            return 0;
        }
        if (maxMultiplier == 1) {
            return 1;
        }
        if (canExtractPatternInputs(details, sourceInv, level, maxMultiplier)) {
            return maxMultiplier;
        }

        int low = 1;
        int high = maxMultiplier;
        while (low + 1 < high) {
            int mid = low + (high - low) / 2;
            if (canExtractPatternInputs(details, sourceInv, level, mid)) {
                low = mid;
            } else {
                high = mid;
            }
        }
        return low;
    }

    private static boolean canExtractPatternInputs(IPatternDetails details, ICraftingInventory sourceInv,
                                                   World level, int multiplier) {
        var simulatedInv = new SimulatedExtractionInventory(sourceInv);
        var inputs = details.getInputs();
        for (int i = 0; i < inputs.length; ++i) {
            if (!simulateInput(inputs[i], simulatedInv, level, multiplier, i, null, null)) return false;
        }
        return true;
    }

    private static boolean simulateInput(IPatternDetails.IInput input, SimulatedExtractionInventory source,
                                         World level, int multiplier, int slot, @Nullable KeyCounter selected,
                                         @Nullable InputFilter accepts) {
        long unitCount = input.getMultiplier();
        if (unitCount > Long.MAX_VALUE / multiplier) return false;
        long remaining = unitCount * multiplier;
        if (remaining == 0) return true;
        for (var template : getValidItemTemplates(source, input, level)) {
            var key = template.key();
            long unit = template.amount();
            if (unit <= 0) continue;
            long request = unit > Long.MAX_VALUE / remaining ? Long.MAX_VALUE : unit * remaining;
            long copies = source.extract(key, request, Actionable.SIMULATE) / unit;
            if (copies == 0) continue;
            long amount = copies * unit;
            if (accepts != null && !accepts.test(slot, key, amount)) continue;
            source.reserved.add(key, amount);
            if (selected != null) selected.add(key, amount);
            remaining -= copies;
            if (remaining == 0) return true;
        }
        return false;
    }

    public static void reinjectPatternInputs(ICraftingInventory sourceInv,
                                             KeyCounter[] inputHolder) {
        for (var list : inputHolder) {
            // List may be null if we failed to extract some of the pattern's inputs.
            if (list != null) {
                list.forEach((entryKey, entryAmount) -> sourceInv.insert(entryKey, entryAmount, Actionable.MODULATE));
            }
        }
    }

    /**
     * Get all potential input templates that count as "1" ingredient according to the given inputs for a pattern slot,
     * and which are available.
     */
    public static Iterable<InputTemplate> getValidItemTemplates(ICraftingInventory inv,
                                                                IPatternDetails.IInput input, World level) {
        return () -> new Iterator<>() {
            private final GenericStack[] possibleInputs = input.possibleInputs();
            private final Set<FuzzyInputKey> checkedInputs = possibleInputs.length > 1
                ? new ObjectOpenHashSet<>(possibleInputs.length) : null;
            private int possibleInputIndex;
            private Iterator<AEKey> fuzzyIterator;
            private long fuzzyAmount;
            private InputTemplate next;

            @Override
            public boolean hasNext() {
                if (next != null) {
                    return true;
                }

                next = findNext();
                return next != null;
            }

            @Override
            public InputTemplate next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }

                var result = next;
                next = null;
                return result;
            }

            private InputTemplate findNext() {
                while (true) {
                    while (fuzzyIterator != null && fuzzyIterator.hasNext()) {
                        var fuzz = fuzzyIterator.next();
                        if (input.isValid(fuzz, level)) {
                            return new InputTemplate(fuzz, fuzzyAmount);
                        }
                    }

                    fuzzyIterator = null;
                    if (!advancePossibleInput()) {
                        return null;
                    }
                }
            }

            private boolean advancePossibleInput() {
                while (possibleInputIndex < possibleInputs.length) {
                    var stack = possibleInputs[possibleInputIndex++];
                    if (checkedInputs != null && !checkedInputs.add(new FuzzyInputKey(stack.what(), stack.amount()))) {
                        continue;
                    }

                    fuzzyAmount = stack.amount();
                    fuzzyIterator = inv.findFuzzyTemplates(stack.what()).iterator();
                    return true;
                }
                return false;
            }
        };
    }

    /**
     * Extract a whole number of templates, and return how many were extracted.
     */
    public static long extractTemplates(ICraftingInventory inv, InputTemplate template, long multiplier) {
        long maxTotal = KeyAmounts.multiply(template.key(), template.amount(), multiplier);
        // Extract as much as possible.
        var extracted = inv.extract(template.key(), maxTotal, Actionable.SIMULATE);
        if (extracted == 0)
            return 0;
        // Adjust to have a whole number of templates.
        multiplier = extracted / template.amount();
        maxTotal = KeyAmounts.multiply(template.key(), template.amount(), multiplier);
        if (maxTotal == 0)
            return 0;
        extracted = inv.extract(template.key(), maxTotal, Actionable.MODULATE);
        if (extracted != maxTotal) {
            throw new IllegalStateException("Failed to correctly extract whole number. Invalid simulation!");
        }
        return multiplier;
    }

    private record FuzzyInputKey(Object primaryKey, long amount) {
        private FuzzyInputKey(AEKey key, long amount) {
            this(key.getPrimaryKey(), amount);
        }
    }

    private static final class SimulatedExtractionInventory implements ICraftingInventory {
        private final ICraftingInventory parent;
        private final KeyCounter reserved = new KeyCounter();

        private SimulatedExtractionInventory(ICraftingInventory parent) {
            this.parent = parent;
        }

        @Override
        public void insert(AEKey what, long amount, Actionable mode) {
            if (mode == Actionable.MODULATE) {
                // Only point lookups on this counter matter. Zero balances need no global cleanup.
                reserved.remove(what, amount);
            }
        }

        @Override
        public long extract(AEKey what, long amount, Actionable mode) {
            long reservedAmount = reserved.get(what);
            long requested = Long.MAX_VALUE - reservedAmount < amount ? Long.MAX_VALUE : amount + reservedAmount;
            long available = Math.max(0, parent.extract(what, requested, Actionable.SIMULATE) - reservedAmount);
            long extracted = Math.min(available, amount);
            if (mode == Actionable.MODULATE && extracted > 0) {
                reserved.add(what, extracted);
            }
            return extracted;
        }

        @Override
        public Iterable<AEKey> findFuzzyTemplates(AEKey input) {
            return parent.findFuzzyTemplates(input);
        }
    }
}

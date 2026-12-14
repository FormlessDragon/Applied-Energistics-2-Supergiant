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

import ae2.crafting.matching.MatchingMetrics;
import ae2.crafting.matching.InputMatching;
import ae2.api.config.Actionable;
import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.CraftingAssemblerSimulation;
import ae2.crafting.inv.ICraftingInventory;
import ae2.crafting.inv.ListCraftingInventory;
import java.util.ArrayDeque;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.Iterator;
import java.util.NoSuchElementException;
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
        // Calculate power.
        double sum = 0;

        for (var itemHolder : craftingContainer) {
            for (var anInput : itemHolder) {
                sum += ((double) anInput.getLongValue()) / ((double) anInput.getKey().getType().getAmountPerOperation());
            }
        }

        return sum;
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

        if (details instanceof IAssemblerPattern assembler) {
            return CraftingAssemblerSimulation.extractInputs(assembler, sourceInv, level, expectedOutputs, expectedContainerItems, multiplier);
        }

        var assignment = allocate(details.getInputs(), sourceInv, level, multiplier);
        if (assignment == null) return null;
        var inputHolder = new KeyCounter[details.getInputs().length];
        for (int i = 0; i < inputHolder.length; i++) inputHolder[i] = new KeyCounter();
        var containers = KeyCounter.checked();
        for (var frame : assignment) {
            var key = frame.stack.what();
            long amount = frame.units * frame.stack.amount();
            long extracted = sourceInv.extract(key, amount, Actionable.MODULATE);
            inputHolder[frame.slot].add(key, extracted);
            if (extracted != amount) {
                reinjectPatternInputs(sourceInv, inputHolder);
                return null;
            }
            var container = frame.input.getRemainingKey(key);
            if (container != null) containers.add(container, frame.units);
        }
        expectedContainerItems.addAll(containers);

        // Add pattern outputs.
        for (var output : details.getOutputs()) {
            expectedOutputs.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), multiplier));
        }

        return inputHolder;
    }

    public static int getMaxExtractablePatternMultiplier(IPatternDetails details, ICraftingInventory sourceInv,
                                                         World level, int maxMultiplier) {
        if (maxMultiplier <= 0) {
            return 0;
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
        if (details instanceof IAssemblerPattern assembler) {
            return CraftingAssemblerSimulation.extractInputs(assembler, simulatedInv, level, new KeyCounter(), new KeyCounter(), multiplier) != null;
        }
        return allocate(details.getInputs(), sourceInv, level, multiplier) != null;
    }

    public static boolean simulateInputs(IPatternDetails.IInput[] inputs, ICraftingInventory inventory, World level,
                                         ae2.api.stacks.AEKey2LongMap keys, ae2.api.stacks.AEKey2LongMap returns) {
        var assignment = allocate(inputs, inventory, level, 1);
        if (assignment == null) return false;
        for (var frame : assignment) {
            var key = frame.stack.what();
            keys.addTo(key, Math.multiplyExact(frame.units, frame.stack.amount()));
            var returned = frame.input.getRemainingKey(key);
            if (returned != null) returns.addTo(returned, frame.units);
        }
        return true;
    }

    private static ArrayDeque<Reservation> allocate(IPatternDetails.IInput[] inputs, ICraftingInventory inventory,
                                                     World level, int multiplier) {
        var result = search(inputs, inventory, level, multiplier, false);
        if (result != null) return result;
        for (var input : inputs) if (input.match() == IPatternDetails.IInput.Match.FUZZY)
            return search(inputs, inventory, level, multiplier, true);
        return null;
    }

    /** Keep the source unchanged while iterating its variant index. Commit only a complete allocation. */
    private static ArrayDeque<Reservation> search(IPatternDetails.IInput[] inputs, ICraftingInventory inventory,
                                                  World level, int multiplier, boolean dynamic) {
        var frames = new ArrayDeque<Reservation>();
        if (inputs.length == 0) return frames;
        var reserved = KeyCounter.checked();
        frames.push(new Reservation(inputs, 0, multiplier, inventory, dynamic));
        while (!frames.isEmpty()) {
            var frame = frames.peek();
            if (frame.units > 0) {
                reserved.remove(frame.stack.what(), frame.units * frame.stack.amount());
                frame.units = 0;
            }
            if (!frame.cursor.hasNext()) {
                frames.pop();
                continue;
            }
            var stack = frame.cursor.next();
            var key = stack.what();
            MatchingMetrics.check();
            if (!frame.input.isValid(key, level)) continue;
            long available = inventory.extract(key, Long.MAX_VALUE, Actionable.SIMULATE) - reserved.get(key);
            if (available < stack.amount()) continue;
            frame.stack = stack;
            frame.units = Math.min(frame.required, available / stack.amount());
            reserved.add(key, frame.units * stack.amount());
            if (frame.units < frame.required) frames.push(new Reservation(frame));
            else if (frame.slot + 1 == inputs.length) return frames;
            else frames.push(new Reservation(inputs, frame.slot + 1, multiplier, inventory, dynamic));
        }
        return null;
    }

    private static final class Reservation {
        final IPatternDetails.IInput input;
        final int slot;
        final long required;
        final Iterator<GenericStack> cursor;
        GenericStack stack;
        long units;

        Reservation(IPatternDetails.IInput[] inputs, int slot, int multiplier, ICraftingInventory inventory, boolean dynamic) {
            this.slot = slot;
            input = inputs[slot];
            required = Math.multiplyExact(input.getMultiplier(), multiplier);
            cursor = InputMatching.candidates(input, dynamic ? inventory::findFuzzyTemplates : null).iterator();
        }

        Reservation(Reservation previous) {
            slot = previous.slot;
            input = previous.input;
            required = previous.required - previous.units;
            cursor = previous.cursor;
        }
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
        var candidates = InputMatching.candidates(input, key -> inv.findFuzzyTemplates(key));
        return () -> new Iterator<>() {
            final Iterator<GenericStack> cursor = candidates.iterator();
            InputTemplate next;

            @Override public boolean hasNext() {
                while (next == null && cursor.hasNext()) {
                    var stack = cursor.next();
                    if (input.isValid(stack.what(), level)) next = new InputTemplate(stack.what(), stack.amount());
                }
                return next != null;
            }

            @Override public InputTemplate next() {
                if (!hasNext()) throw new NoSuchElementException();
                var result = next;
                next = null;
                return result;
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

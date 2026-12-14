/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2013 - 2014, AlgorithmX2, All rights reserved.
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

package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.graph.DemandPropagation;
import com.google.common.math.LongMath;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;
import java.util.Collection;
import java.util.Collections;
import java.util.RandomAccess;
import java.util.Set;

/** Checked quantities and inventory deltas used by the graph and local planners. */
final class PlanningAmounts {
    private PlanningAmounts() {}

    static long computePatternOutputCount(IPatternDetails pattern, AEKey what) {
        long total = 0;
        var outputs = pattern.getOutputs();
        if (outputs instanceof RandomAccess) {
            for (int i = 0, size = outputs.size(); i < size; i++) {
                var output = outputs.get(i);
                if (what.matches(output)) {
                    total = KeyAmounts.add(what, total, output.amount());
                }
            }
        } else {
            for (var output : outputs) {
                if (what.matches(output)) {
                    total = KeyAmounts.add(what, total, output.amount());
                }
            }
        }
        return total;
    }

    static long computePatternInputCount(IPatternDetails pattern, AEKey what) {
        long total = 0;
        for (var input : pattern.getInputs()) {
            var possibleInputs = input.possibleInputs();
            for (var possibleInput : possibleInputs) {
                if (what.matches(possibleInput)) {
                    total = KeyAmounts.add(what, total,
                        KeyAmounts.multiply(what, possibleInput.amount(), input.getMultiplier()));
                    break;
                }
            }
        }
        return total;
    }

    static void accumulatePatternNet(KeyCounter netByKey, IPatternDetails pattern) {
        accumulatePatternNet(netByKey, pattern, 1);
    }

    static void accumulatePatternNet(KeyCounter netByKey, IPatternDetails pattern, long times) {
        accumulatePatternNet(netByKey, null, pattern, times);
    }

    static void accumulatePatternNet(KeyCounter netByKey, @Nullable Collection<AEKey> inputKeys,
                                             IPatternDetails pattern, long times) {
        var outputs = pattern.getOutputs();
        if (outputs instanceof RandomAccess) {
            for (int i = 0, size = outputs.size(); i < size; i++) {
                var output = outputs.get(i);
                netByKey.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
            }
        } else {
            for (var output : outputs) {
                netByKey.add(output.what(), KeyAmounts.multiply(output.what(), output.amount(), times));
            }
        }

        for (var input : pattern.getInputs()) {
            var possibleInputs = input.possibleInputs();
            if (possibleInputs.length == 0) {
                continue;
            }
            var primaryInput = possibleInputs[0];
            var inputKey = primaryInput.what();
            long inputAmount = KeyAmounts.multiply(inputKey, primaryInput.amount(),
                KeyAmounts.multiply(inputKey, input.getMultiplier(), times));
            netByKey.add(inputKey, KeyAmounts.subtract(inputKey, 0, inputAmount));
            if (inputKeys != null) {
                inputKeys.add(inputKey);
            }
        }
    }

    static long divideCeil(long dividend, long divisor) {
        long quotient = dividend / divisor;
        if (dividend % divisor == 0) {
            return quotient;
        }
        return quotient + 1;
    }

    static Set<AEKey> keysOf(KeyCounter counter) {
        var result = new ObjectOpenHashSet<AEKey>();
        counter.forEach((entryKey, entryAmount) -> result.add(entryKey));
        return result;
    }

    static <T> Set<T> snapshotSet(Set<T> source) {
        // Backtracking mutates the source. Non-empty markers must remain detached; empty ones need no allocation.
        return source.isEmpty() ? Set.of() : Collections.unmodifiableSet(new ObjectOpenHashSet<>(source));
    }

    static <T> Set<T> setDelta(Set<T> before, Set<T> after) {
        Set<T> result = null;
        for (var key : after) {
            if (!before.contains(key)) {
                if (result == null) result = new ObjectOpenHashSet<>(Math.min(4, after.size()));
                result.add(key);
            }
        }
        return result == null ? Set.of() : Collections.unmodifiableSet(result);
    }

    static KeyCounter positiveCounterDelta(KeyCounter before, KeyCounter after) {
        var result = KeyCounter.checked();
        after.forEach((entryKey, entryAmount) -> {
            long delta = entryAmount - before.get(entryKey);
            if (delta > 0) {
                result.add(entryKey, delta);
            }
        });
        return result;
    }

    static KeyCounter increasedCounterTargets(KeyCounter before, KeyCounter after) {
        var result = KeyCounter.checked();
        after.forEach((entryKey, entryAmount) -> {
            if (entryAmount > before.get(entryKey)) {
                result.add(entryKey, entryAmount);
            }
        });
        return result;
    }

    static void mergeCounterMaximum(KeyCounter target, KeyCounter additions) {
        additions.forEach((entryKey, entryAmount) -> {
            long current = target.get(entryKey);
            if (entryAmount > current) {
                target.add(entryKey, entryAmount - current);
            }
        });
    }

    /**
     * Whether a cycle of several patterns is more than a ring the graph plans natively, see
     * DemandPropagation component classification.
     */

    static long totalAmount(KeyCounter counter) {
        long total = 0;
        for (var entry : counter) {
            total = LongMath.saturatedAdd(total, entry.getLongValue());
        }
        return total;
    }
}

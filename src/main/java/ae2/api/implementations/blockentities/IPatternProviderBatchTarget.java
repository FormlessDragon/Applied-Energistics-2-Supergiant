package ae2.api.implementations.blockentities;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.KeyCounter;
import net.minecraft.util.EnumFacing;

/**
 * Optional extension for crafting machines that can receive multiple identical pattern pushes from a pattern provider
 * in one operation.
 */
public interface IPatternProviderBatchTarget {
    /**
     * Returns how many copies of {@code patternDetails} can currently be accepted from {@code ejectionDirection}.
     * The counters in {@code inputs} contain exactly one copy, grouped by pattern input slot.
     * This is a read-only probe. It can be repeated, abandoned, or followed by a smaller batch.
     * Implementations must return a value in the range {@code 0..maxMultiplier} without reserving resources.
     * The subsequent {@link ICraftingMachine#pushPattern} receives the total inputs for all accepted copies.
     */
    int getMaxPatternPushMultiplier(IPatternDetails patternDetails, KeyCounter[] inputs, int maxMultiplier,
                                    EnumFacing ejectionDirection);
}

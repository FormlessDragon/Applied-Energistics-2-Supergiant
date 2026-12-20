/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2013 AlgorithmX2
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package ae2.api.networking.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.networking.IGridNodeService;
import ae2.api.networking.IManagedGridNode;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;

import java.util.List;
import java.util.Set;

/**
 * Allows a node to provide crafting patterns and emitable items to the network.
 *
 * <p>Registration records the provider without reading its contents until a consumer first requests the network's
 * pattern index. Content and priority getters are called synchronously on the server thread, both at initialization
 * and when this provider changes. They must return complete, non-null snapshots and must not reenter index loading
 * or mutate provider registration. Pattern objects may subsequently be read by calculation workers and must remain
 * stable for those readers. Runtime execution methods continue to run on the server thread.</p>
 *
 * <p>After initialization, call {@link #requestUpdate} for pattern edits, priority changes and actual availability
 * changes. Temporary grid booting must not remove otherwise powered, channel-qualified patterns. Moving between
 * grids unregisters only this provider; it does not invalidate unrelated providers.</p>
 */
public interface ICraftingProvider extends IGridNodeService {
    /**
     * This convenience method can be used when the crafting options or emitable items have changed to request an update
     * of the crafting service's cache.This only works if the given managed grid node provides this service.
     */
    static void requestUpdate(IManagedGridNode managedNode) {
        var node = managedNode.getNode();
        if (node != null) {
            node.grid().getCraftingService().refreshNodeCraftingProvider(node);
        }
    }

    /**
     * Return the patterns offered by this provider. {@link #pushPattern} will be called if they need to be crafted.
     */
    List<? extends IPatternDetails> getAvailablePatterns();

    /**
     * Return the priority for the patterns offered by this provider. The crafting calculation will prioritize patterns
     * with the highest priority.
     */
    default int getPatternPriority() {
        return 0;
    }

    /**
     * Instruct a provider to craft one of the patterns.
     *
     * @param patternDetails details
     * @param inputHolder    the total stacks for all copies, grouped by pattern input slot
     * @param multiplier     the number of pattern pushes merged into this request
     * @return true if this provider has taken responsibility for every input in the batch.
     *         Returning false tells the CPU to reclaim the entire batch and requires zero side effects.
     */
    boolean pushPattern(IPatternDetails patternDetails, KeyCounter[] inputHolder, int multiplier);

    /**
     * Return true if this provider wants to use the merged pattern push path for the given pattern.
     * Returning false does not mean the pattern cannot be pushed; it means the crafting CPU must use the normal
     * one-pattern push path instead.
     */
    default boolean canMergePatternPush(IPatternDetails patternDetails) {
        return false;
    }

    /**
     * Return the maximum number of pattern pushes that can currently be merged for the given pattern.
     * This method may only be called after {@link #canMergePatternPush(IPatternDetails)} returned true for the same
     * pattern. Returning 0 means this provider is currently unavailable for this pattern and no normal one-pattern
     * fallback should be attempted for this provider in the current pass.
     */
    default int getMaxPatternPushMultiplier(IPatternDetails patternDetails, int maxMultiplier) {
        return 0;
    }

    /**
     * @return if this is true, the crafting engine will refuse to send patterns to this provider.
     */
    boolean isBusy();

    /**
     * Return the emitable items offered by this provider. They should be crafted and inserted into the network when
     * {@link ICraftingService#isRequesting} is true.
     */
    default Set<AEKey> getEmitableItems() {
        return Set.of();
    }

    /**
     * Provides the machine group used by {@link ae2.crafting.CraftingTreeProcess#getMachineGroup}
     * for patterns handled by this crafting provider.
     *
     * @return the machine group displayed in crafting tree
     */
    default PatternContainerGroup getTerminalGroup() {
        return PatternContainerGroup.nothing();
    }
}

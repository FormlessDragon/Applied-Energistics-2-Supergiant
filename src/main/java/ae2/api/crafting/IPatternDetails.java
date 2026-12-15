/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021 TeamAppliedEnergistics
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

package ae2.api.crafting;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import net.minecraft.client.util.ITooltipFlag;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public interface IPatternDetails {
    interface DemandAware extends IPatternDetails {
        boolean atomicAttempt(long executions);
        IPatternDetails sourcePattern();
        IPatternDetails forDemand(AEKey target, long remaining);
    }

    static IPatternDetails sourceOf(IPatternDetails pattern) {
        return pattern instanceof DemandAware scalable ? scalable.sourcePattern() : pattern;
    }



    /**
     * Opts into reuse of exact execution proofs. Inputs, outputs, validity and remainder keys must be
     * immutable for this pattern instance and independent of world state or callback history.
     */
    default boolean supportsStaticExecution() {
        return false;
    }

    AEItemKey getDefinition();

    /**
     * Whether the encoded definition may be copied. Existing implementations opt out by default.
     */
    default boolean canCopy() {
        return false;
    }

    /**
     * Resource consumed for each copy, in the key type's smallest storage unit.
     * Copyable patterns must return a non-null key. This does not include the original encoded pattern.
     */
    @Nullable
    default AEKey getCopyMaterial() {
        return null;
    }

    /**
     * Returns the encoded copy to deliver. Override to customize copying, or return null to cancel it.
     */
    @Nullable
    default AEItemKey copy() {
        return getDefinition();
    }

    IInput[] getInputs();

    default GenericStack getPrimaryOutput() {
        return getOutputs().getFirst();
    }

    List<GenericStack> getOutputs();

    default boolean supportsPushInputsToExternalInventory() {
        return true;
    }

    default void pushInputsToExternalInventory(KeyCounter[] inputHolder, PatternInputSink inputSink) {
        for (var inputList : inputHolder) {
            inputList.forEach(inputSink::pushInput);
        }
    }

    default PatternDetailsTooltip getTooltip(World level, ITooltipFlag flags) {
        var tooltip = new PatternDetailsTooltip(PatternDetailsTooltip.OUTPUT_TEXT_PRODUCES);
        tooltip.addInputsAndOutputs(this);
        return tooltip;
    }

    interface IInput {
        enum Match { EXACT, EXPLICIT, FUZZY }

        /** EXACT uses only the encoded first stack. FUZZY extends the declared list on demand. */
        default Match match() { return Match.EXACT; }

        GenericStack[] possibleInputs();

        long getMultiplier();

        boolean isValid(AEKey input, World level);

        @Nullable
        AEKey getRemainingKey(AEKey template);
    }

    /**
     * All outputs and exact input slots can be read concurrently without world access.
     * Each slot has one positive choice, a positive multiplier and no remainder.
     */
    default boolean supportsSnapshotRead() { return false; }

    interface PatternInputSink {
        void pushInput(AEKey key, long amount);
    }
}

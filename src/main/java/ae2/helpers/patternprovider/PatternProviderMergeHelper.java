package ae2.helpers.patternprovider;

import ae2.api.config.Actionable;
import ae2.api.config.PatternProviderInsertionMode;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.util.EnumFacing;
import org.jetbrains.annotations.Nullable;

import java.util.function.Predicate;

final class PatternProviderMergeHelper {
    private PatternProviderMergeHelper() {
    }

    @Nullable
    static TargetMatch findSinglePushTarget(ObjectArrayList<ExternalTarget> targets, KeyCounter[] inputHolder,
                                            PatternProviderInsertionMode insertionMode,
                                            Predicate<ExternalTarget> isUnavailable) {
        Object[] elements = targets.elements();
        for (int i = 0, size = targets.size(); i < size; i++) {
            var target = (ExternalTarget) elements[i];
            if (!isUnavailable.test(target) && acceptsAnyForEveryInput(target.target(), inputHolder, insertionMode)) {
                return new TargetMatch(target, i, 1);
            }
        }
        return null;
    }

    @Nullable
    static TargetMatch findMergedSinglePushTarget(ObjectArrayList<ExternalTarget> targets, KeyCounter[] inputHolder,
                                                  int maxMultiplier,
                                                  PatternProviderInsertionMode insertionMode,
                                                  Predicate<ExternalTarget> isUnavailable) {
        Object[] elements = targets.elements();
        for (int i = 0, size = targets.size(); i < size; i++) {
            var target = (ExternalTarget) elements[i];
            if (isUnavailable.test(target)) {
                continue;
            }

            int multiplier = findMaxExternalMultiplier(target.target(), inputHolder, maxMultiplier, insertionMode);
            if (multiplier > 0) {
                return new TargetMatch(target, i, multiplier);
            }
        }
        return null;
    }

    static int findMaxExternalMultiplier(PatternProviderTarget target, KeyCounter[] inputHolder, int maxMultiplier,
                                         PatternProviderInsertionMode insertionMode) {
        if (maxMultiplier <= 0) {
            return 0;
        }
        if (!acceptsAllFully(target, inputHolder, 1, insertionMode)) {
            return 0;
        }

        int low = 1;
        int high = 1;
        while (high < maxMultiplier) {
            int next = (int) Math.min(maxMultiplier, (long) high * 2);
            if (!acceptsAllFully(target, inputHolder, next, insertionMode)) {
                break;
            }
            low = next;
            high = next;
        }
        if (high == maxMultiplier) {
            return high;
        }

        int upper = (int) Math.min(maxMultiplier, (long) high * 2);
        while (low + 1 < upper) {
            int mid = low + (upper - low) / 2;
            if (acceptsAllFully(target, inputHolder, mid, insertionMode)) {
                low = mid;
            } else {
                upper = mid;
            }
        }
        return low;
    }

    static boolean acceptsAllFully(PatternProviderTarget target, KeyCounter[] inputHolder, int multiplier,
                                   PatternProviderInsertionMode insertionMode) {
        if (multiplier <= 0) {
            return false;
        }
        long maxInputAmount = Long.MAX_VALUE / multiplier;
        for (KeyCounter inputList : inputHolder) {
            for (Object2LongMap.Entry<AEKey> input : inputList) {
                long inputAmount = input.getLongValue();
                if (inputAmount < 0 || inputAmount > maxInputAmount) {
                    return false;
                }
                if (inputAmount == 0) {
                    continue;
                }
                long amount = inputAmount * multiplier;
                long inserted = target.insert(input.getKey(), amount, Actionable.SIMULATE, insertionMode);
                if (inserted < amount) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean acceptsAnyForEveryInput(PatternProviderTarget target, KeyCounter[] inputHolder,
                                           PatternProviderInsertionMode insertionMode) {
        for (KeyCounter inputList : inputHolder) {
            for (Object2LongMap.Entry<AEKey> input : inputList) {
                if (target.insert(input.getKey(), input.getLongValue(), Actionable.SIMULATE, insertionMode) == 0) {
                    return false;
                }
            }
        }
        return true;
    }

    record ExternalTarget(EnumFacing direction, PatternProviderTarget target) {
    }

    record TargetMatch(ExternalTarget target, int matchedTargetIndex, int multiplier) {
    }
}

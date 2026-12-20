package ae2.helpers.patternprovider;

import ae2.api.config.Actionable;
import ae2.api.config.PatternProviderInsertionMode;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MergeMultiplierBoundsTest {
    @Test
    void fullCapacityAndOverflowClampingTakeOneProbePerKey() {
        Bootstrap.register();
        var key = AEItemKey.of(Items.APPLE);
        var inputs = new KeyCounter();
        inputs.add(key, 1);
        var target = new AcceptingTarget();
        var mode = PatternProviderInsertionMode.DEFAULT;
        assertEquals(Integer.MAX_VALUE, PatternProviderMergeHelper.findMaxExternalMultiplier(
            target, new KeyCounter[]{inputs}, Integer.MAX_VALUE, mode));
        assertEquals(1, target.calls);
        inputs.set(key, Long.MAX_VALUE / 2 + 1);
        target.calls = 0;
        assertEquals(1, PatternProviderMergeHelper.findMaxExternalMultiplier(
            target, new KeyCounter[]{inputs}, Integer.MAX_VALUE, mode));
        assertEquals(1, target.calls);
    }

    @Test
    void onePartialReceiptBoundsTheBatchUsingTheCombinedDemand() {
        Bootstrap.register();
        var key = AEItemKey.of(Items.APPLE);
        var first = new KeyCounter();
        var second = new KeyCounter();
        first.add(key, 2);
        second.add(key, 1);
        var target = new AcceptingTarget();
        target.capacity = 64;
        assertEquals(21, PatternProviderMergeHelper.findMaxExternalMultiplier(
            target, new KeyCounter[]{first, second}, 50, PatternProviderInsertionMode.DEFAULT));
        assertEquals(1, target.calls);
    }

    @Test
    void handlersRejectingOversizedRequestsCanStillReceiveSmallerBatches() {
        Bootstrap.register();
        var inputs = new KeyCounter();
        inputs.add(AEItemKey.of(Items.APPLE), 3);
        var target = new AcceptingTarget();
        target.maxRequest = 64;
        assertEquals(21, PatternProviderMergeHelper.findMaxExternalMultiplier(
            target, new KeyCounter[]{inputs}, Integer.MAX_VALUE, PatternProviderInsertionMode.DEFAULT));
        assertTrue(target.calls <= 33);
        target.calls = 0;
        target.maxRequest = 0;
        assertEquals(0, PatternProviderMergeHelper.findMaxExternalMultiplier(
            target, new KeyCounter[]{inputs}, Integer.MAX_VALUE, PatternProviderInsertionMode.DEFAULT));
        assertEquals(2, target.calls);
    }

    private static final class AcceptingTarget implements PatternProviderTarget {
        int calls;
        long capacity = Long.MAX_VALUE;
        long maxRequest = Long.MAX_VALUE;

        public long insert(AEKey what, long amount, Actionable mode) {
            assertTrue(amount > 0);
            assertEquals(Actionable.SIMULATE, mode);
            calls++;
            return amount > maxRequest ? 0 : Math.min(capacity, amount);
        }

        public long insert(AEKey what, long amount, Actionable mode, PatternProviderInsertionMode insertionMode) {
            return insert(what, amount, mode);
        }

        public boolean containsPatternInput(Set<AEKey> input) {
            return false;
        }

        public boolean containsAnyStack() {
            return false;
        }

        public boolean hasEmptySlots() {
            return true;
        }
    }
}

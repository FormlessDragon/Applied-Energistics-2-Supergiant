package ae2.crafting;

import ae2.api.config.Actionable;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.crafting.PlanningPolicy;
import ae2.api.networking.security.IActionSource;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import ae2.api.crafting.IPatternDetails.IInput;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.execution.CraftingCpuHelper;
import ae2.crafting.inv.ChildCraftingSimulationState;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import net.minecraft.world.World;
import org.junit.jupiter.api.Test;

import static ae2.crafting.CraftingRemainderFixtures.charge;
import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InputMatchingTest extends CraftingPlanningTestSupport {
    static final class Inventory extends NetworkCraftingSimulationState {
        int groups;
        int reads;
        Inventory(KeyCounter source) { super(source); }
        @Override protected long simulateExtractParent(AEKey key) {
            reads++;
            return super.simulateExtractParent(key);
        }
        @Override protected Iterable<AEKey> findFuzzyParent(AEKey key) {
            groups++;
            return super.findFuzzyParent(key);
        }
    }

    @Test void requestCountersCoverDefaultExactExplicitAndStockedFuzzy() throws Exception {
        for (var mode : IInput.Match.values()) {
            var net = new CraftingTestNetwork();
            var a = key("ingredient@1");
            var b = key("ingredient@2");
            var exact = new IInput() {
                public GenericStack[] possibleInputs() {
                    return new GenericStack[]{new GenericStack(a, 1), new GenericStack(b, 1)};
                }
                public long getMultiplier() { return 1; }
                public boolean isValid(AEKey key, World world) { return true; }
                public AEKey getRemainingKey(AEKey key) { return null; }
            };
            assertEquals(IInput.Match.EXACT, exact.match());
            var slot = mode == IInput.Match.EXACT ? exact : new IInput() {
                public Match match() { return mode; }
                public GenericStack[] possibleInputs() { return exact.possibleInputs(); }
                public long getMultiplier() { return 1; }
                public boolean isValid(AEKey key, World world) { return true; }
                public AEKey getRemainingKey(AEKey key) { return null; }
            };
            net.pattern("source", new IInput[]{slot}, of("part", 1));
            net.pattern("finish", of("part", 1), of("product", 1));
            net.store(mode == IInput.Match.EXPLICIT ? b : a, 1);
            var report = new CompletableFuture<PlanningPolicy.MatchingReport>();
            var policy = new PlanningPolicy() {
                @Override public void matching(UUID id, MatchingReport value) { report.complete(value); }
            };
            var request = new ICraftingSimulationRequester() {
                public IActionSource getActionSource() { return null; }
                public PlanningPolicy planningPolicy() { return policy; }
            };
            var plan = net.plan(key("product"), 1, CalculationStrategy.REPORT_MISSING_ITEMS, request);
            assertFalse(plan.simulation());
            materials(plan.usedItems(), mode == IInput.Match.EXPLICIT ? b : a, 1);
            var stats = report.get(10, TimeUnit.SECONDS);
            assertTrue(stats.exactReads() > 0);
            assertEquals(0, stats.fuzzyLoads());
            assertEquals(0, stats.variants());
            assertTrue(stats.snapshotNanos() > 0 && stats.planningNanos() > 0);
        }
    }

    @Test void protectedConfigurationCannotBeReplacedByAnotherDeclaredKey() {
        var net = new CraftingTestNetwork();
        var first = key("protected@1");
        var second = key("protected@2");
        ae2.api.crafting.CraftingKeyMatching.requireExact(candidate -> candidate.equals(first) || candidate.equals(second));
        var slot = net.input(1, "protected@1", "protected@2");
        var pattern = net.pattern("protected", new IInput[]{slot}, of("result", 1));
        net.store(second, 1);
        var plan = net.plan("result", 1);
        assertTrue(plan.simulation());
        materials(plan.missingItems(), first, 1);
        var inventory = new Inventory(net.stock);
        org.junit.jupiter.api.Assertions.assertNull(CraftingCpuHelper.extractPatternInputs(pattern, inventory,
            CraftingTestNetwork.world(), KeyCounter.checked(), KeyCounter.checked(), 1));
        assertEquals(0, inventory.groups);
        assertEquals(1, inventory.getAvailableAmount(second));
    }

    @Test void openChildCursorRetainsUnvisitedBalancesAcrossParentWrites() {
        var source = KeyCounter.checked();
        for (int i = 0; i < 8; i++) source.set(charge(i), 3);
        var parent = new Inventory(source);
        var child = new ChildCraftingSimulationState(parent);
        var cursor = child.findFuzzyTemplates(charge(0)).iterator();
        var first = cursor.next();
        var other = first.equals(charge(0)) ? charge(1) : charge(0);
        parent.extract(other, 3, Actionable.MODULATE);
        parent.insert(charge(8), 4, Actionable.MODULATE);
        assertEquals(3, child.getAvailableAmount(other));
        assertEquals(0, child.getAvailableAmount(charge(8)));
        var seen = new java.util.HashSet<AEKey>();
        seen.add(first);
        while (cursor.hasNext()) assertTrue(seen.add(cursor.next()));
        assertEquals(8, seen.size());
        assertTrue(seen.contains(other));
    }

    @Test void firstVariantLoadsOnlyOneBalanceAndReplaysAcrossReaders() {
        var source = KeyCounter.checked();
        for (int i = 0; i < 10000; i++) source.set(charge(i), 3);
        var parent = new Inventory(source);
        var child = new ChildCraftingSimulationState(parent);
        var variants = child.findFuzzyTemplates(charge(0));
        assertEquals(0, parent.reads);
        var cursor = variants.iterator();
        var first = cursor.next();
        assertEquals(first, variants.iterator().next());
        assertEquals(1, parent.reads);
        source.set(first, 7);
        var second = source.snapshot(null);
        source.remove(first);
        assertEquals(7, second.get(first));
        assertEquals(3, child.extract(first, 3, Actionable.MODULATE));
        assertEquals(cursor.next(), variants.iterator().next());
        assertEquals(2, parent.reads);
    }

    @Test void exactAndFuzzyLoadsPreserveLocalChangesAndIsolation() {
        var source = KeyCounter.checked();
        for (int i = 0; i < 10000; i++) source.set(charge(i), 3);
        var a = charge(1);
        var b = charge(2);
        var extra = charge(10000);
        var parent = new Inventory(source);
        var child = new ChildCraftingSimulationState(parent);
        child.recordInventoryReads();
        assertEquals(2, child.extract(a, 2, Actionable.MODULATE));
        assertEquals(1, child.getAvailableAmount(a));
        assertEquals(1, parent.reads);
        assertEquals(0, parent.groups);
        source.set(b, 99);
        child.insert(extra, 4, Actionable.MODULATE);
        child.findFuzzyTemplates(a);
        assertEquals(1, parent.groups);
        assertEquals(1, child.getAvailableAmount(a));
        assertEquals(3, child.extract(b, 9, Actionable.MODULATE));
        assertEquals(4, child.getAvailableAmount(extra));
        assertTrue(child.snapshotInventoryReads().matches(parent));
        child.applyDiff(parent);
        assertEquals(1, parent.getAvailableAmount(a));
        assertEquals(0, parent.getAvailableAmount(b));
        assertEquals(4, parent.getAvailableAmount(extra));
    }

    @Test void missesAndBoundaryOnlyStock() {
        var parent = new Inventory(KeyCounter.checked());
        var a = key("boundary@a");
        var child = new ChildCraftingSimulationState(parent);
        child.recordInventoryReads();
        assertEquals(0, child.getAvailableAmount(a));
        assertEquals(0, child.getAvailableAmount(a));
        assertEquals(1, parent.reads);
        var reads = child.snapshotInventoryReads();
        parent.insertBoundary(a, 1);
        assertFalse(reads.matches(parent));
        assertEquals(0, parent.groups);
        var fresh = new ChildCraftingSimulationState(parent);
        assertTrue(fresh.findFuzzyTemplates(a).iterator().hasNext());
        assertEquals(1, fresh.getAvailableAmount(a));
    }

    @Test void planningAndExecutionRetryEarlierSlots() {
        for (boolean dynamic : new boolean[]{false, true}) {
            var net = new CraftingTestNetwork();
            var a = key("slot@a");
            var b = key("slot@b");
            var flexible = new IInput() {
                public Match match() { return dynamic ? Match.FUZZY : Match.EXPLICIT; }
                public GenericStack[] possibleInputs() {
                    return dynamic ? new GenericStack[]{new GenericStack(a, 1)}
                        : new GenericStack[]{new GenericStack(a, 1), new GenericStack(b, 1)};
                }
                public long getMultiplier() { return 1; }
                public boolean isValid(AEKey key, World world) { return key.equals(a) || key.equals(b); }
                public AEKey getRemainingKey(AEKey key) { return null; }
            };
            var pattern = net.pattern("shared", new IInput[]{flexible, net.input(1, "slot@a")}, of("result", 1));
            net.store("slot@a", 1);
            net.store("slot@b", 1);
            var plan = net.plan("result", 1);
            assertFalse(plan.simulation(), () -> "dynamic=" + dynamic + " missing=" + amounts(plan.missingItems()));
            materials(plan.usedItems(), a, 1, b, 1);
            var inventory = new Inventory(plan.usedItems());
            var taken = CraftingCpuHelper.extractPatternInputs(pattern, inventory, CraftingTestNetwork.world(),
                KeyCounter.checked(), KeyCounter.checked(), 1);
            assertNotNull(taken);
            materials(taken[0], b, 1);
            materials(taken[1], a, 1);
            assertEquals(dynamic ? 1 : 0, inventory.groups);
        }
    }
}

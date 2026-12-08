package ae2.api.stacks;

import ae2.api.config.Actionable;
import ae2.api.config.FuzzyMode;
import ae2.crafting.inv.NetworkCraftingSimulationState;
import ae2.util.CollectionLoops;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import static ae2.api.stacks.InventoryCopyFixtures.amounts;
import static ae2.api.stacks.InventoryCopyFixtures.variant;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingInventoryCopyTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    private static KeyCounter counter(KeyCounter.OverflowPolicy policy) {
        return switch (policy) {
            case WRAP -> new KeyCounter();
            case SATURATE -> KeyCounter.saturating();
            case REJECT -> KeyCounter.checked();
        };
    }

    private static Map<AEKey, Long> fuzzyAmounts(KeyCounter counter, AEKey probe, FuzzyMode fuzzy) {
        var result = new HashMap<AEKey, Long>();
        for (var entry : counter.findFuzzy(probe, fuzzy)) result.put(entry.getKey(), entry.getLongValue());
        return result;
    }

    @ParameterizedTest
    @EnumSource(KeyCounter.OverflowPolicy.class)
    void copiesKeepSignedAmountsFuzzyQueriesAndIndependentMutableViews(KeyCounter.OverflowPolicy policy) {
        var source = InventoryCopyFixtures.mixed();
        var expected = amounts(source);
        var copy = counter(policy);
        copy.addAll(source);
        assertEquals(expected, amounts(copy));
        for (var probe : expected.keySet()) {
            for (var fuzzy : FuzzyMode.values()) {
                assertEquals(fuzzyAmounts(source, probe, fuzzy), fuzzyAmounts(copy, probe, fuzzy));
            }
        }
        var paper = variant(Items.PAPER, "paper-20", 0);
        for (var entry : copy.findFuzzy(paper, FuzzyMode.IGNORE_ALL)) entry.setValue(71);
        assertEquals(expected, amounts(source), "entry views must belong to the copy");
        source.reset();
        assertEquals(71, copy.get(paper));
        copy.clear();
        assertTrue(copy.isEmpty());
        assertNotEquals(amounts(copy), amounts(source), "clearing a copy must retain the source's zero entries");
    }

    @ParameterizedTest
    @EnumSource(KeyCounter.OverflowPolicy.class)
    void copiedGroupsUseTheDestinationOverflowPolicy(KeyCounter.OverflowPolicy policy) {
        var source = InventoryCopyFixtures.mixed();
        var inline = AEItemKey.of(Items.DIAMOND);
        var mapped = variant(Items.PAPER, "paper-20", 0);
        var fuzzy = variant(Items.IRON_PICKAXE, "tool-20", 160);
        for (var key : List.of(inline, mapped, fuzzy)) {
            source.set(key, Long.MAX_VALUE);
            var copy = counter(policy);
            copy.addAll(source);
            if (policy == KeyCounter.OverflowPolicy.REJECT) {
                assertThrows(AmountOverflowException.class, () -> copy.add(key, 1));
                assertEquals(Long.MAX_VALUE, copy.get(key));
            } else {
                copy.add(key, 1);
                assertEquals(policy == KeyCounter.OverflowPolicy.SATURATE ? Long.MAX_VALUE : Long.MIN_VALUE,
                    copy.get(key));
            }
            assertEquals(Long.MAX_VALUE, source.get(key));
        }
    }

    @Test
    void addAllMergesOverlappingGroupsAndRemoveAllKeepsSignedDeltas() {
        var source = InventoryCopyFixtures.mixed();
        var copy = KeyCounter.checked();
        var paper = variant(Items.PAPER, "paper-20", 0);
        var extra = variant(Items.PAPER, "extra", 0);
        copy.set(paper, 10);
        copy.set(extra, 3);
        copy.addAll(source);
        assertEquals(18, copy.get(paper));
        assertEquals(3, copy.get(extra));
        var subtract = new KeyCounter();
        subtract.set(variant(Items.STICK, "negative", 0), -17);
        copy.removeAll(subtract);
        assertEquals(17, copy.get(variant(Items.STICK, "negative", 0)));
        assertEquals(amounts(InventoryCopyFixtures.mixed()), amounts(source));
    }

    @Test
    void networkSnapshotFiltersNonpositiveAmountsBeforeAnyLazyReadsAndIsIsolated() {
        for (var fixture : InventoryCopyFixtures.benchmarkFixtures()) {
            var source = fixture.source();
            var expected = amounts(source);
            var snapshot = new NetworkCraftingSimulationState(source);
            assertEquals(CollectionLoops.count(expected.values(), amount -> amount > 0),
                snapshot.getSnapshotEntryCount(), fixture.name());
            source.forEach((key, amount) -> source.set(key, 42));
            for (var entry : expected.entrySet()) {
                long positive = Math.max(0, entry.getValue());
                assertEquals(positive, snapshot.getAvailableAmount(entry.getKey()), fixture.name());
                assertEquals(positive, snapshot.extract(entry.getKey(), Long.MAX_VALUE, Actionable.MODULATE));
                assertEquals(42, source.get(entry.getKey()), "simulation must not consume live storage");
            }
        }
    }

    @Test
    void denseAndSparseCounterCopiesRetainEveryAmountAndDetachFromLaterChanges() {
        for (var fixture : InventoryCopyFixtures.benchmarkFixtures()) {
            var source = fixture.source();
            var expected = amounts(source);
            var copy = KeyCounter.checked();
            copy.addAll(source);
            assertEquals(expected, amounts(copy), fixture.name());
            source.clear();
            assertEquals(expected, amounts(copy), fixture.name());
            copy.forEach((key, amount) -> copy.set(key, 7));
            assertTrue(CollectionLoops.allMatch(amounts(source).values(), amount -> amount == 0));
        }
    }

    @Test
    void positiveCounterCopiesFilterAmountsAndUseSaturatingAdditionForEveryGroupType() {
        var source = InventoryCopyFixtures.mixed();
        var expected = amounts(source);
        var copy = source.copyPositive();
        var positive = new HashMap<AEKey, Long>();
        expected.forEach((key, amount) -> {
            if (amount > 0) positive.put(key, amount);
        });
        assertEquals(positive, amounts(copy));
        for (var key : positive.keySet()) {
            copy.add(key, Long.MAX_VALUE);
            assertEquals(Long.MAX_VALUE, copy.get(key));
        }
        assertEquals(expected, amounts(source));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void primitiveTableCopiesKeepDefaultValuesNullKeysAndIndependentStorage(boolean sparse) {
        var source = new AEKey2LongMap.OpenHashMap();
        source.defaultReturnValue(77);
        source.put(null, 3);
        for (int i = 0; i < 32; i++) source.put(variant(Items.PAPER, "primitive-" + i, 0), i - 10L);
        if (sparse) source.ensureCapacity(16384);
        var copy = source.copy();
        assertEquals(source, copy);
        var missing = variant(Items.PAPER, "missing", 0);
        assertEquals(77, copy.getLong(missing));
        var positive = source.copyPositive(source.countPositive());
        assertEquals(22, positive.size());
        positive.forEachEntry((key, amount) -> assertTrue(amount > 0));
        source.clear();
        assertEquals(3, copy.getLong(null));
        assertEquals(21, copy.getLong(variant(Items.PAPER, "primitive-31", 0)));
        copy.put(null, 9);
        assertEquals(3, positive.getLong(null));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 8, 32})
    void oversizedTablesKeepExactlyThePositiveEntries(int positive) {
        var source = InventoryCopyFixtures.sparse();
        var keys = CollectionLoops.copy(source.keySet());
        for (int i = 0; i < keys.size(); i++) source.set(keys.get(i), i < positive ? i + 1 : -i);
        var expected = new HashMap<AEKey, Long>();
        amounts(source).forEach((key, amount) -> {
            if (amount > 0) expected.put(key, amount);
        });
        var copy = source.copyPositive();
        assertEquals(expected, amounts(copy));
        source.clear();
        assertEquals(expected, amounts(copy));
    }

    @Test
    void subsetSnapshotDeduplicatesOverlappingFuzzyGroupsAndKeepsExactQueriesExact() {
        var source = InventoryCopyFixtures.mixed();
        var first = variant(Items.PAPER, "paper-20", 0);
        var second = variant(Items.PAPER, "paper-21", 0);
        var exact = variant(Items.STICK, "Aa", 0);
        var snapshot = new NetworkCraftingSimulationState(source, List.of(first, second, exact), Set.of(first, second));
        assertEquals(20, snapshot.getSnapshotEntryCount());
        assertEquals(8, snapshot.getAvailableAmount(first));
        assertEquals(9, snapshot.getAvailableAmount(second));
        assertEquals(6, snapshot.getAvailableAmount(exact));
        assertEquals(0, snapshot.getAvailableAmount(variant(Items.STICK, "BB", 0)));
    }

    @Test
    void randomizedSnapshotsAndCounterCopiesMatchIndependentAmountMaps() {
        var random = new Random(0xAE2C0FFEE12L);
        var keys = CollectionLoops.copy(amounts(InventoryCopyFixtures.mixed()).keySet());
        for (int iteration = 0; iteration < 80; iteration++) {
            var source = new KeyCounter();
            var expected = new HashMap<AEKey, Long>();
            for (var key : keys) {
                if (random.nextBoolean()) {
                    long amount = random.nextInt(21) - 10;
                    source.set(key, amount);
                    expected.put(key, amount);
                }
            }
            var copy = KeyCounter.checked();
            copy.addAll(source);
            assertEquals(expected, amounts(copy));
            var snapshot = new NetworkCraftingSimulationState(source);
            source.clear();
            assertEquals(expected, amounts(copy));
            assertEquals(CollectionLoops.count(expected.values(), amount -> amount > 0),
                snapshot.getSnapshotEntryCount());
            for (var key : keys)
                assertEquals(Math.max(0, expected.getOrDefault(key, 0L)), snapshot.getAvailableAmount(key));
        }
    }
}

package ae2.api.stacks;

import ae2.api.config.FuzzyMode;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Shared inputs for the correctness checks and the before/after allocation benchmark.
 */
final class InventoryCopyFixtures {
    private InventoryCopyFixtures() {
    }

    static AEItemKey variant(Item item, String variant, int damage) {
        var stack = new ItemStack(item, 1, damage);
        var tag = new NBTTagCompound();
        tag.setString("inventory_copy_variant", variant);
        stack.setTagCompound(tag);
        return AEItemKey.of(stack);
    }

    static Map<AEKey, Long> amounts(KeyCounter counter) {
        var result = new HashMap<AEKey, Long>();
        counter.forEach((key, amount) -> result.put(key, amount));
        return result;
    }

    static KeyCounter mixed() {
        var source = new KeyCounter();
        source.set(AEItemKey.of(Items.APPLE), 8);
        source.set(AEItemKey.of(Items.POTATO), 0);
        source.set(AEItemKey.of(Items.CARROT), -4);
        source.set(AEItemKey.of(Items.DIAMOND), Long.MAX_VALUE);
        source.set(AEItemKey.of(Items.EMERALD), Long.MIN_VALUE);
        source.set(AEItemKey.of(Items.BONE), 1);
        // A single variant whose live map has already been exposed must still copy independently.
        source.findFuzzy(AEItemKey.of(Items.BONE), FuzzyMode.IGNORE_ALL);
        for (int i = 0; i < 32; i++) {
            source.set(variant(Items.PAPER, "paper-" + i, 0), i - 12L);
            source.set(variant(Items.IRON_PICKAXE, "tool-" + i, i * 8), i - 12L);
        }
        for (var item : List.of(Items.STICK, Items.WOODEN_PICKAXE)) {
            var first = variant(item, "Aa", 0);
            var second = variant(item, "BB", 0);
            if (first.hashCode() != second.hashCode() || first.equals(second)) {
                throw new AssertionError("fixture must contain distinct keys with the same hash");
            }
            source.set(first, 6);
            source.set(second, 9);
        }
        source.set(AEFluidKey.of(new FluidStack(FluidRegistry.WATER, 1)), 5_000);
        source.set(AEFluidKey.of(new FluidStack(FluidRegistry.LAVA, 1)), -1);
        var empty = AEItemKey.of(Items.COAL);
        source.set(empty, 1);
        source.findFuzzy(empty, FuzzyMode.IGNORE_ALL).clear();
        return source;
    }

    static List<Fixture> benchmarkFixtures() {
        var result = new ArrayList<Fixture>();
        result.add(new Fixture("empty", new KeyCounter()));
        result.add(new Fixture("single-64", singles(64, false)));
        result.add(new Fixture("single-8192", singles(8192, false)));
        result.add(new Fixture("nbt-64x128", variants(64, 128, false, false)));
        result.add(new Fixture("nbt-1x16384", variants(1, 16384, false, false)));
        result.add(new Fixture("fuzzy-2048", variants(1, 2048, true, false)));
        result.add(new Fixture("mixed", mixed()));
        result.add(new Fixture("sparse-nbt-32", sparse()));
        result.add(new Fixture("zero-heavy-nbt", variants(1, 8192, false, true)));
        result.add(new Fixture("zero-heavy-primary", singles(8192, true)));
        result.add(new Fixture("zero-heavy-fuzzy", variants(1, 2048, true, true)));
        var nonpositive = variants(1, 8192, false, true);
        nonpositive.forEach((key, amount) -> nonpositive.set(key, -Math.abs(amount)));
        result.add(new Fixture("nonpositive", nonpositive));
        return result;
    }

    static KeyCounter sparse() {
        var source = variants(1, 32, false, false);
        retainOversizedTable(source);
        return source;
    }

    private static void retainOversizedTable(KeyCounter source) {
        // Iterator removals can eventually shrink a fastutil table after probing wraps around. Set the capacity
        // explicitly so every JVM measures the same sparse input rather than an identity-hash-dependent shape.
        try {
            var field = KeyCounter.class.getDeclaredField("lists");
            field.setAccessible(true);
            var groups = (Map<?, ?>) field.get(source);
            for (var value : groups.values()) {
                ((AEKey2LongMap.OpenHashMap) ((VariantCounter) value).getRecords()).ensureCapacity(16384);
            }
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static KeyCounter singles(int count, boolean mostlyZero) {
        var source = new KeyCounter();
        for (int i = 0; i < count; i++) {
            source.set(AEItemKey.of(new Item()), mostlyZero && i % 128 != 0 ? 0 : i + 1);
        }
        return source;
    }

    private static KeyCounter variants(int groups, int variants, boolean fuzzy, boolean mostlyNonpositive) {
        var source = new KeyCounter();
        for (int group = 0; group < groups; group++) {
            var item = new Item();
            if (fuzzy) item.setMaxDamage(1000);
            for (int i = 0; i < variants; i++) {
                long amount = mostlyNonpositive && i % 8 != 0 ? -(i % 3) : i + 1;
                source.set(variant(item, Integer.toString(i), fuzzy ? i % 1001 : 0), amount);
            }
        }
        return source;
    }

    record Fixture(String name, KeyCounter source) {
    }
}

package ae2.api.stacks;

import ae2.api.config.FuzzyMode;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VariableDurabilityCounterTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    private static AEItemKey key(Item item, int damage, int maximum) {
        var stack = new ItemStack(item, 1, damage);
        var tag = new NBTTagCompound();
        tag.setInteger("maximum", maximum);
        stack.setTagCompound(tag);
        return AEItemKey.of(stack);
    }

    @Test
    void mixedDurabilityAndMetadataUseEachStacksOwnThresholdRegardlessOfInsertionOrder() {
        var item = new VariableTool();
        var plain = key(item, 0, 0);
        var subtype = key(item, 7, 0);
        var half = key(item, 50, 100);
        var worn = key(item, 50, 80);
        var quarter = key(item, 50, 200);
        var keys = new AEItemKey[]{plain, subtype, half, worn, quarter};
        assertTrue(plain.fuzzyEquals(subtype, FuzzyMode.PERCENT_99));
        assertFalse(half.fuzzyEquals(worn, FuzzyMode.PERCENT_50));
        for (int first = 0; first < keys.length; first++) {
            var counter = new KeyCounter();
            counter.add(keys[first], 1);
            var borrowed = counter.findFuzzy(plain, FuzzyMode.PERCENT_50);
            for (int i = 1; i < keys.length; i++) {
                var next = keys[(first + i) % keys.length];
                if (i % 2 == 0) counter.set(next, i + 1);
                else counter.add(next, i + 1);
            }
            var found = new ObjectOpenHashSet<AEKey>();
            for (var entry : borrowed) found.add(entry.getKey());
            assertEquals(Set.of(plain, subtype, half, quarter), found);
            assertEquals(1, counter.findFuzzy(worn, FuzzyMode.PERCENT_50).size());
            found.clear();
            counter.forEachFuzzy(quarter, FuzzyMode.PERCENT_75, (key, amount) -> found.add(key));
            assertEquals(Set.of(plain, subtype, quarter), found);
            assertEquals(5, counter.findFuzzy(worn, FuzzyMode.IGNORE_ALL).size());
            assertEquals(3, counter.copyPositive().findFuzzy(half, FuzzyMode.PERCENT_99).size());
        }
    }

    @Test
    void singletonToolKeepsItsLiveEntryWithoutAllocatingAnIndexOrRequeryingTheItem() {
        var item = new VariableTool();
        var tool = key(item, 40, 100);
        var group = new VariantCounter(KeyCounter.OverflowPolicy.WRAP);
        group.add(tool, 3);
        int reads = item.reads;
        var entry = group.findFuzzy(tool, FuzzyMode.PERCENT_50).iterator().next();
        assertEquals(3, entry.setValue(5));
        assertEquals(5, group.get(tool));
        assertEquals(100, tool.getFuzzySearchMaxValue());
        assertEquals(reads, item.reads);
        assertNull(group.getRecords());
        group.set(key(item, 80, 100), 7);
        assertEquals(5, entry.setValue(9));
        assertEquals(9, group.get(tool));
    }

    private static class VariableTool extends Item {
        int reads;

        @Override
        public int getMaxDamage(ItemStack stack) {
            reads++;
            return stack.hasTagCompound() ? stack.getTagCompound().getInteger("maximum") : 0;
        }
    }
}

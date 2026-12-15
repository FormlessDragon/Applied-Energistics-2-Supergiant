package ae2.crafting.graph;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.me.service.helpers.NetworkCraftingProviders;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Keep output count constant while varying the concentration of NBT variants per primary item. */
@Tag("crafting-benchmark")
class CraftableDistributionBenchmarkTest {
    private record Pattern(AEItemKey key, List<GenericStack> products) implements IPatternDetails {
        @Override public AEItemKey getDefinition() { return key; }
        @Override public IInput[] getInputs() { return new IInput[0]; }
        @Override public List<GenericStack> getOutputs() { return products; }
    }

    private record Provider(List<Pattern> patterns) implements ICraftingProvider {
        @Override public List<Pattern> getAvailablePatterns() { return patterns; }
        @Override public boolean isBusy() { return false; }
        @Override public boolean pushPattern(IPatternDetails pattern, KeyCounter[] inputs, int multiplier) {
            return false;
        }
    }

    @ParameterizedTest
    @ValueSource(ints = { 1, 100, 3000 })
    void indexDistribution(int primaryCount) {
        Bootstrap.register();
        int outputs = 3000;
        var patterns = new ArrayList<Pattern>(outputs);
        for (int i = 0; i < primaryCount; i++) {
            var item = new Item();
            for (int variant = 0; variant < outputs / primaryCount; variant++) {
                var stack = new ItemStack(item);
                if (primaryCount != outputs) {
                    var tag = new NBTTagCompound();
                    tag.setInteger("variant", variant);
                    stack.setTagCompound(tag);
                }
                var key = AEItemKey.of(stack);
                patterns.add(new Pattern(key, List.of(new GenericStack(key, 1))));
            }
        }
        var provider = new Provider(patterns);
        var times = new long[48];
        var first = new long[times.length];
        var query = new long[times.length];
        var removal = new long[times.length];
        var probe = patterns.getFirst().key();
        var target = patterns.get(outputs / primaryCount - 1).key();
        ae2.api.storage.AEKeyFilter filter = target::equals;
        int repetitions = Math.max(32, primaryCount);
        for (int run = -12; run < times.length; run++) {
            var registry = new NetworkCraftingProviders();
            registry.addProvider(provider);
            long start = System.nanoTime();
            registry.ensureInitialized();
            long elapsed = System.nanoTime() - start;
            if (run >= 0) times[run] = elapsed;
            assertEquals(outputs, registry.getCraftableKeys().size());
            start = System.nanoTime();
            var initial = registry.getFuzzyCraftable(probe, filter);
            elapsed = System.nanoTime() - start;
            assertEquals(target, initial);
            if (run >= 0) first[run] = elapsed;
            start = System.nanoTime();
            int matches = 0;
            for (int i = 0; i < repetitions; i++) {
                if (registry.getFuzzyCraftable(probe, filter) == target) matches++;
            }
            elapsed = System.nanoTime() - start;
            assertEquals(repetitions, matches);
            if (run >= 0) query[run] = elapsed / repetitions;
            start = System.nanoTime();
            registry.removeProvider(provider);
            elapsed = System.nanoTime() - start;
            if (run >= 0) removal[run] = elapsed;
            assertEquals(0, registry.getCraftableKeys().size());
        }
        report(primaryCount, "initialize", times);
        report(primaryCount, "firstLastMatch", first);
        report(primaryCount, "cachedLastMatch", query);
        report(primaryCount, "removeProvider", removal);
    }

    private static void report(int primaryCount, String operation, long[] times) {
        Arrays.sort(times);
        System.out.printf("DISTRIBUTION keys=%d operation=%s median=%d p90=%d ns%n", primaryCount, operation,
            (times[times.length / 2 - 1] + times[times.length / 2]) / 2, times[times.length * 9 / 10]);
    }
}

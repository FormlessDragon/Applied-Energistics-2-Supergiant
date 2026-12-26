package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.execution.CraftingCpuTestDriver;
import com.sun.management.ThreadMXBean;
import net.minecraft.init.Items;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.lang.management.ManagementFactory;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Rule;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingRemainderFixtures.remaining;
import static ae2.crafting.CraftingRemainderFixtures.tool;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Measures repeated dispatch from a single CPU job, including real assembly and input extraction. */
@Tag("crafting-benchmark")
class CraftingAssemblerDispatchBenchmarkTest extends CraftingRecipeTestSupport {
    private static final int VARIANTS = 18;
    private static final int ATTEMPTS = 8;
    private static final int BUDGET = 4;
    private static final int WARMUPS = 3;
    private static final int SAMPLES = 5;
    private static final int FIXED_SLOTS = 7;
    // Leave enough stock that every variant still qualifies at the same multiplier after the last push.
    private static final int FIXED_STOCK = FIXED_SLOTS * BUDGET * (ATTEMPTS + 1);
    private static final int VARIANT_STOCK = 2 * BUDGET * (ATTEMPTS + 1);

    @Test
    void measurePlannedNineSlotGridWithUnrelatedVariantsAtDispatch() throws Exception {
        var fixture = new Fixture();
        var slots = new Slot[9];
        Arrays.fill(slots, tool());
        var rule = fixture.jointRule("dispatch_wide", item(Items.CARROT), slots, grid -> {
            for (int i = 0; i < 9; i++) if (grid.getStackInSlot(i).getItemDamage() != 0) return false;
            return true;
        }, CraftingRemainderFixtures::remaining);
        fixture.stock(damage(0), 9 * BUDGET);
        var plan = fixture.net.plan(rule.output.what(), BUDGET);
        var elapsed = new long[SAMPLES];
        var allocated = new long[SAMPLES];
        var calls = new int[SAMPLES];
        var bean = allocationMeter();
        for (int sample = -WARMUPS; sample < SAMPLES; sample++) {
            var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
            var provider = new Provider(rule.pattern, Scenario.CONTINUOUS_MERGED);
            plan.usedItems().forEach(cpu::stock);
            for (int i = 1; i < 4; i++) cpu.stock(damage(i), 9 * BUDGET);
            rule.callbacks.set(0);
            long before = bean == null ? 0 : bean.getCurrentThreadAllocatedBytes();
            long start = System.nanoTime();
            int pushed = cpu.run(provider, BUDGET);
            long nanos = System.nanoTime() - start;
            long bytes = bean == null ? 0 : bean.getCurrentThreadAllocatedBytes() - before;
            assertEquals(BUDGET, pushed);
            assertEquals(1, provider.calls);
            assertEquals(0, cpu.remaining());
            assertEquals(0, cpu.stored(damage(0)));
            assertEquals(BUDGET, cpu.pending(rule.output.what()));
            for (int i = 1; i < 4; i++) assertEquals(9 * BUDGET, cpu.stored(damage(i)));
            if (sample >= 0) {
                elapsed[sample] = nanos;
                allocated[sample] = bytes;
                calls[sample] = rule.callbacks.get();
            }
        }
        Arrays.sort(elapsed);
        Arrays.sort(allocated);
        Arrays.sort(calls);
        System.out.printf(Locale.ROOT,
            "ASSEMBLER_DISPATCH scenario=PLANNED_WIDE attempts=1 variants=4^9 median=%.4f ms/sample allocation=%d B/attempt recipeCallbacks=%d/attempt%n",
            elapsed[SAMPLES / 2] / 1e6, allocated[SAMPLES / 2], calls[SAMPLES / 2]);
    }

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void measureRepeatedCpuDispatch(Scenario scenario) {
        var fixed = item(Items.APPLE);
        var output = item(Items.CARROT);
        var slot = exact(fixed);
        var rule = new Fixture().jointRule("cpu_dispatch", output,
            new Slot[]{slot, slot, slot, slot, slot, slot, slot, tool(), tool()}, grid -> {
                int left = grid.getStackInSlot(7).getItemDamage();
                int right = grid.getStackInSlot(8).getItemDamage();
                // The encoded value 0 allows every individual replacement. With 0 absent from stock,
                // the only valid grid is the pair at the end of the joint candidate set.
                return left == 0 || right == 0 || left == VARIANTS && right == VARIANTS;
            }, grid -> {
                var returned = remaining(grid);
                returned.set(7, grid.getStackInSlot(7).copy());
                returned.set(8, grid.getStackInSlot(8).copy());
                return returned;
            });
        var bean = allocationMeter();
        for (int warmup = 0; warmup < WARMUPS; warmup++) {
            runSample(scenario, rule, fixed, bean);
        }
        var elapsed = new long[SAMPLES];
        var allocated = new long[SAMPLES];
        var callbacks = new int[SAMPLES];
        for (int sample = 0; sample < SAMPLES; sample++) {
            var results = runSample(scenario, rule, fixed, bean);
            elapsed[sample] = results.nanos();
            allocated[sample] = results.bytes();
            callbacks[sample] = results.callbacks();
        }
        Arrays.sort(elapsed);
        Arrays.sort(allocated);
        Arrays.sort(callbacks);
        int median = SAMPLES / 2;
        String allocation = bean == null ? "unavailable"
            : String.format(Locale.ROOT, "%.1f B/attempt", allocated[median] / (double) ATTEMPTS);
        System.out.printf(Locale.ROOT,
            "ASSEMBLER_DISPATCH scenario=%s attempts=%d variants=%d median=%.3f ms/sample allocation=%s recipeCallbacks=%.1f/attempt%n",
            scenario, ATTEMPTS, scenario.stockedVariants(), elapsed[median] / 1e6, allocation,
            callbacks[median] / (double) ATTEMPTS);
    }

    private static Sample runSample(Scenario scenario, Rule rule, AEItemKey fixed, ThreadMXBean bean) {
        int jobSize = ATTEMPTS * BUDGET;
        var cpu = new CraftingCpuTestDriver(rule.pattern, jobSize, CraftingTestNetwork.world());
        var provider = new Provider(rule.pattern, scenario);
        cpu.stock(fixed, FIXED_STOCK);
        for (int variant = 1; variant <= scenario.stockedVariants(); variant++) {
            cpu.stock(damage(variant), VARIANT_STOCK);
        }

        rule.callbacks.set(0);
        int pushed = 0;
        long before = bean == null ? 0 : bean.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            pushed += cpu.run(provider, BUDGET);
        }
        long nanos = System.nanoTime() - start;
        long bytes = bean == null ? 0 : bean.getCurrentThreadAllocatedBytes() - before;
        int callbacks = rule.callbacks.get();

        int expected = ATTEMPTS * scenario.acceptedMultiplier;
        assertEquals(expected, pushed);
        assertEquals(jobSize - expected, cpu.remaining());
        assertEquals(scenario == Scenario.NO_SOLUTION ? 0 : ATTEMPTS, provider.calls);
        assertEquals(expected, cpu.pending(rule.output.what()));
        assertEquals(FIXED_STOCK - FIXED_SLOTS * expected, cpu.stored(fixed));
        assertEquals(2L * expected, cpu.pending(damage(VARIANTS)));
        for (int variant = 1; variant <= scenario.stockedVariants(); variant++) {
            assertEquals(variant == VARIANTS ? VARIANT_STOCK - 2L * expected : VARIANT_STOCK,
                cpu.stored(damage(variant)));
        }
        return new Sample(nanos, bytes, callbacks);
    }

    private static ThreadMXBean allocationMeter() {
        var bean = ManagementFactory.getPlatformMXBean(ThreadMXBean.class);
        if (bean == null || !bean.isThreadAllocatedMemorySupported()) return null;
        if (!bean.isThreadAllocatedMemoryEnabled()) bean.setThreadAllocatedMemoryEnabled(true);
        return bean;
    }

    enum Scenario {
        CONTINUOUS_MERGED(BUDGET),
        NO_SOLUTION(0),
        PROVIDER_REJECTS(0),
        SINGLE_MULTIPLIER(1);

        final int acceptedMultiplier;

        Scenario(int acceptedMultiplier) {
            this.acceptedMultiplier = acceptedMultiplier;
        }

        int stockedVariants() {
            return this == NO_SOLUTION ? VARIANTS - 1 : VARIANTS;
        }
    }

    private record Sample(long nanos, long bytes, int callbacks) {
    }

    private static final class Provider implements ICraftingProvider {
        private final List<IPatternDetails> patterns;
        private final Scenario scenario;
        private int calls;

        Provider(IPatternDetails pattern, Scenario scenario) {
            this.patterns = List.of(pattern);
            this.scenario = scenario;
        }

        @Override
        public List<IPatternDetails> getAvailablePatterns() {
            return patterns;
        }

        @Override
        public boolean isBusy() {
            return false;
        }

        @Override
        public boolean canMergePatternPush(IPatternDetails pattern) {
            return scenario != Scenario.SINGLE_MULTIPLIER;
        }

        @Override
        public int getMaxPatternPushMultiplier(IPatternDetails pattern, int maxMultiplier) {
            return maxMultiplier;
        }

        @Override
        public boolean pushPattern(IPatternDetails pattern, KeyCounter[] inputs, int multiplier) {
            calls++;
            return scenario != Scenario.PROVIDER_REJECTS;
        }
    }
}

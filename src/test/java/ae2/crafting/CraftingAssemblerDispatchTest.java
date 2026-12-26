package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.execution.CraftingCpuTestDriver;
import net.minecraft.init.Items;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

import static ae2.crafting.CraftingRemainderFixtures.Fixture;
import static ae2.crafting.CraftingRemainderFixtures.Slot;
import static ae2.crafting.CraftingRemainderFixtures.at;
import static ae2.crafting.CraftingRemainderFixtures.damage;
import static ae2.crafting.CraftingRemainderFixtures.exact;
import static ae2.crafting.CraftingRemainderFixtures.item;
import static ae2.crafting.CraftingRemainderFixtures.remaining;
import static ae2.crafting.CraftingRemainderFixtures.tool;
import static org.junit.jupiter.api.Assertions.*;

class CraftingAssemblerDispatchTest extends CraftingRecipeTestSupport {
    private static final class Machine implements ICraftingProvider {
        private final IPatternDetails pattern;
        int calls;
        boolean reject;
        int offered = Integer.MAX_VALUE;
        KeyCounter[] last;

        Machine(IPatternDetails pattern) {
            this.pattern = pattern;
        }

        public List<IPatternDetails> getAvailablePatterns() { return List.of(pattern); }
        public boolean isBusy() { return false; }
        public boolean canMergePatternPush(IPatternDetails details) { return true; }
        public int getMaxPatternPushMultiplier(IPatternDetails details, int maximum) { return Math.min(offered, maximum); }

        public boolean pushPattern(IPatternDetails details, KeyCounter[] inputs, int multiplier) {
            calls++;
            last = inputs;
            return !reject;
        }
    }

    @Test
    void encodedPlanDoesNotEnumerateFourToTheNinthWhenOtherJobsSupplyVariants() throws Exception {
        var fixture = new Fixture();
        var slots = new Slot[9];
        Arrays.fill(slots, tool());
        var rule = fixture.jointRule("encoded_wide", item(Items.CARROT), slots,
            grid -> {
                for (int i = 0; i < 9; i++) if (grid.getStackInSlot(i).getItemDamage() != 0) return false;
                return true;
            }, CraftingRemainderFixtures::remaining);
        fixture.stock(damage(0), 72);
        var plan = fixture.net.plan(rule.output.what(), 8);
        assertTrue(plan.missingItems().isEmpty());
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        for (int meta = 1; meta < 4; meta++) cpu.stock(damage(meta), 72);
        rule.callbacks.set(0);
        assertEquals(8, cpu.run(new Machine(rule.pattern), 8));
        assertTrue(rule.callbacks.get() <= 3, "encoded grid is already known, only revalidate live callbacks");
        assertEquals(0, cpu.stored(damage(0)));
        for (int meta = 1; meta < 4; meta++) assertEquals(72, cpu.stored(damage(meta)));
    }

    @Test
    void planningCarriesTheActualSlotOrderButNotStaleRecipeResults() throws Exception {
        var fixture = new Fixture();
        var returnBowl = new AtomicBoolean(false);
        var rule = fixture.jointRule("ordered_pair", item(Items.CARROT), new Slot[]{tool(), tool()}, grid ->
            grid.getStackInSlot(0).getItemDamage() == 7 && grid.getStackInSlot(1).getItemDamage() == 1,
            grid -> returnBowl.get() ? at(grid, 8, item(Items.BOWL)) : remaining(grid));
        fixture.stock(damage(1), 8);
        fixture.stock(damage(7), 8);
        var plan = fixture.net.plan(rule.output.what(), 8);
        assertTrue(plan.missingItems().isEmpty());
        var trace = CraftingGridPlan.forPattern(plan, rule.pattern);
        assertNotNull(trace);
        assertEquals(8, trace.size());
        assertEquals(8, trace.at(0, 8).limit());
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        for (int i = 9; i < 40; i++) cpu.stock(damage(i), 16);
        var machine = new Machine(rule.pattern);
        returnBowl.set(true);
        rule.callbacks.set(0);
        assertEquals(8, cpu.run(machine, 8));
        assertEquals(8, machine.last[0].get(damage(7)));
        assertEquals(8, machine.last[1].get(damage(1)));
        assertEquals(8, cpu.pending(item(Items.BOWL)));
        assertTrue(rule.callbacks.get() <= 3, "validate only the planned pair and the seed reservation");
    }

    @Test
    void mergedJobsKeepTheirOwnGridAndOnlyAdvanceOnAcceptance() throws Exception {
        var fixture = new Fixture();
        var rule = fixture.jointRule("merge_grid", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == grid.getStackInSlot(1).getItemDamage(),
            CraftingRemainderFixtures::remaining);
        fixture.stock(damage(7), 6);
        var first = fixture.net.plan(rule.output.what(), 3);
        fixture.stock(damage(7), 0);
        fixture.stock(damage(1), 8);
        var second = fixture.net.plan(rule.output.what(), 4);
        var cpu = new CraftingCpuTestDriver(first, CraftingTestNetwork.world());
        first.usedItems().forEach(cpu::stock);
        var machine = new Machine(rule.pattern);
        assertEquals(1, cpu.run(machine, 1));
        cpu.merge(second);
        machine.reject = true;
        assertEquals(0, cpu.run(machine, 6));
        assertEquals(6, cpu.remaining());
        machine.reject = false;
        assertEquals(2, cpu.run(machine, 6));
        assertEquals(2, machine.last[0].get(damage(7)));
        assertEquals(4, cpu.run(machine, 6));
        assertEquals(4, machine.last[0].get(damage(1)));
        assertEquals(3, CraftingGridPlan.forPattern(first, rule.pattern).size());
        assertEquals(4, CraftingGridPlan.forPattern(second, rule.pattern).size());
        var batch = BatchCraftingPlan.combine(new GenericStack(rule.output.what(), 7), List.of(first, second), List.of());
        var trace = CraftingGridPlan.forPattern(batch, rule.pattern);
        assertEquals(damage(7), trace.at(2, 8).slots()[0].what());
        assertEquals(damage(1), trace.at(3, 8).slots()[0].what());
    }

    @Test
    void restoringAnUnfinishedSearchRechecksActualInventoryAndUsesCurrentLimit() throws Exception {
        var fixture = new Fixture();
        var rule = fixture.jointRule("restore_pending", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == 40 && grid.getStackInSlot(1).getItemDamage() == 40,
            CraftingRemainderFixtures::remaining);
        var cpu = new CraftingCpuTestDriver(rule.pattern, 8, CraftingTestNetwork.world());
        var machine = new Machine(rule.pattern);
        for (int i = 1; i <= 40; i++) cpu.stock(damage(i), 16);
        assertEquals(0, cpu.run(machine, 8));
        cpu.saveAndRestore();
        int pushed = 0;
        for (int tick = 0; tick < 8 && pushed == 0; tick++) {
            machine.offered = (tick & 1) == 0 ? 8 : 1;
            pushed = cpu.run(machine, 8);
        }
        assertEquals(1, machine.calls);
        assertEquals(machine.offered, pushed);
        assertEquals(16 - 2 * pushed, cpu.stored(damage(40)));
        assertEquals(8 - pushed, cpu.remaining());
    }

    @Test
    void sharedSlotsBoundTheBatchAndAnAlternativeCanSupportALargerBatch() {
        var fixture = new Fixture();
        var rule = fixture.jointRule("largest_pair", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == grid.getStackInSlot(1).getItemDamage(),
            CraftingRemainderFixtures::remaining);
        var cpu = new CraftingCpuTestDriver(rule.pattern, 20, CraftingTestNetwork.world());
        var machine = new Machine(rule.pattern);
        cpu.stock(damage(1), 2);
        cpu.stock(damage(2), 17);
        assertEquals(8, cpu.run(machine, 20));
        assertEquals(1, cpu.stored(damage(2)));
        assertEquals(2, cpu.stored(damage(1)));
        assertEquals(1, cpu.run(machine, 20));
        assertEquals(0, cpu.run(machine, 20));
        assertEquals(2, machine.calls);
    }

    @Test
    void resumesLateJointChoiceAcrossUnrelatedInventoryChanges() {
        var fixture = new Fixture();
        var rule = fixture.jointRule("late_dispatch", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == 40 && grid.getStackInSlot(1).getItemDamage() == 40,
            CraftingRemainderFixtures::remaining);
        var cpu = new CraftingCpuTestDriver(rule.pattern, 1, CraftingTestNetwork.world());
        var machine = new Machine(rule.pattern);
        for (int i = 1; i <= 40; i++) cpu.stock(damage(i), 2);
        assertEquals(0, cpu.run(machine, 1));
        assertEquals(1, cpu.remaining());
        assertEquals(0, machine.calls);
        assertEquals(2, cpu.stored(damage(40)));
        for (int tick = 0; tick < 8 && cpu.remaining() > 0; tick++) {
            cpu.stock(item(Items.STICK), 1);
            cpu.run(machine, 1);
        }
        assertEquals(0, cpu.remaining());
        assertEquals(1, machine.calls);
        assertEquals(0, cpu.stored(damage(40)));
        assertTrue(rule.callbacks.get() < 1650, "a suspended search must not restart on unrelated writes");
    }

    @Test
    void rejectedPushRechecksLiveRecipeAndDoesNotAdvanceTheChosenGrid() {
        var fixture = new Fixture();
        var allowFirst = new AtomicBoolean(true);
        var rule = fixture.jointRule("dynamic_after_reject", item(Items.CARROT), new Slot[]{tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == (allowFirst.get() ? 1 : 2),
            grid -> at(grid, 0, damage(grid.getStackInSlot(0).getItemDamage() + 1)));
        var cpu = new CraftingCpuTestDriver(rule.pattern, 2, CraftingTestNetwork.world());
        var machine = new Machine(rule.pattern);
        cpu.stock(damage(1), 2);
        cpu.stock(damage(2), 2);
        machine.reject = true;
        assertEquals(0, cpu.run(machine, 2));
        assertEquals(2, cpu.stored(damage(1)));
        assertEquals(0, cpu.pending(damage(2)));
        allowFirst.set(false);
        machine.reject = false;
        assertEquals(2, cpu.run(machine, 2));
        assertEquals(2, cpu.stored(damage(1)));
        assertEquals(0, cpu.stored(damage(2)));
        assertEquals(2, cpu.pending(damage(3)));
    }

    @Test
    void completedMissDoesNotSpinAndNewVariantWakesItImmediately() {
        var fixture = new Fixture();
        var rule = fixture.jointRule("waiting_for_variant", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> grid.getStackInSlot(0).getItemDamage() == 15 && grid.getStackInSlot(1).getItemDamage() == 15,
            CraftingRemainderFixtures::remaining);
        var cpu = new CraftingCpuTestDriver(rule.pattern, 1, CraftingTestNetwork.world());
        var machine = new Machine(rule.pattern);
        for (int i = 1; i < 15; i++) cpu.stock(damage(i), 2);
        assertEquals(0, cpu.run(machine, 1));
        int before = rule.callbacks.get();
        for (int i = 0; i < 5; i++) {
            cpu.stock(item(Items.STICK), 1);
            assertEquals(0, cpu.run(machine, 1));
        }
        assertEquals(before, rule.callbacks.get());
        cpu.stock(damage(15), 2);
        assertEquals(1, cpu.run(machine, 1));
        assertEquals(1, machine.calls);
    }

    @Test
    void aCompletedMissDoesNotPermanentlySuppressDynamicRecipeChanges() {
        var fixture = new Fixture();
        var enabled = new AtomicBoolean();
        var rule = fixture.jointRule("dynamic_dispatch", item(Items.CARROT), new Slot[]{tool(), tool()},
            grid -> enabled.get(), CraftingRemainderFixtures::remaining);
        var cpu = new CraftingCpuTestDriver(rule.pattern, 1, CraftingTestNetwork.world());
        var machine = new Machine(rule.pattern);
        for (int i = 1; i <= 10; i++) cpu.stock(damage(i), 2);
        assertEquals(0, cpu.run(machine, 1));
        enabled.set(true);
        for (int tick = 0; tick < 20 && machine.calls == 0; tick++) cpu.run(machine, 1);
        assertEquals(1, machine.calls);
    }

    @Test
    void missingSharedInputNeverCallsTheRecipeUntilItArrives() {
        var fixture = new Fixture();
        AEItemKey apple = item(Items.APPLE);
        var rule = fixture.rule("mandatory_pair", item(Items.CARROT), true,
            new Slot[]{exact(apple), exact(apple), tool()}, CraftingRemainderFixtures::remaining);
        var cpu = new CraftingCpuTestDriver(rule.pattern, 1, CraftingTestNetwork.world());
        var machine = new Machine(rule.pattern);
        cpu.stock(apple, 1);
        for (int i = 1; i <= 40; i++) cpu.stock(damage(i), 1);
        assertEquals(0, cpu.run(machine, 1));
        rule.callbacks.set(0);
        for (int i = 0; i < 40; i++) assertEquals(0, cpu.run(machine, 1));
        assertEquals(0, rule.callbacks.get());
        cpu.stock(apple, 1);
        assertEquals(1, cpu.run(machine, 1));
    }
}

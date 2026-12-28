package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AmountOverflowException;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.container.me.crafting.CraftingPlanSummary;
import ae2.crafting.execution.CraftingCpuTestDriver;
import ae2.crafting.execution.CraftingSubmitResult;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.integration.data.CraftingTreeStackRegistry;
import ae2.integration.data.LiteCraftTreeNode;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The crafting terminal plans its outstanding slot demands together and delivers them through one placeholder task.
 */
class BatchCraftingPlanTest {
    private static AEItemKey mainOutput;
    private static AEItemKey coal;
    private static AEItemKey rawMaterial;
    private static AEItemKey stick;

    @BeforeAll
    static void bootstrapMinecraft() {
        Bootstrap.register();
        // Registered items: unregistered ones share their primary key, which makes KeyCounter entries collide.
        mainOutput = AEItemKey.of(new ItemStack(Items.DIAMOND_PICKAXE));
        coal = AEItemKey.of(new ItemStack(Items.SLIME_BALL));
        rawMaterial = AEItemKey.of(new ItemStack(Items.ENDER_PEARL));
        stick = AEItemKey.of(new ItemStack(Items.SNOWBALL));
    }

    private static KeyCounter counter(AEKey what, long amount) {
        var counter = new KeyCounter();
        counter.add(what, amount);
        return counter;
    }

    @Test
    void combineUnionsSubPlansAndAddsThePlaceholderTask() {
        var coalPattern = new TestPattern();
        var subPlan = new TestPlan(new GenericStack(coal, 1), 100, counter(coal, 1), counter(rawMaterial, 1));
        subPlan.patternTimes.mergeLong(coalPattern, 1, Long::sum);
        var placeholderPattern = new TestPattern();
        var placeholder = new TestProvider(placeholderPattern);

        var plan = BatchCraftingPlan.combine(new GenericStack(mainOutput, 4), List.of(subPlan),
            List.of(placeholder));

        assertEquals(new GenericStack(mainOutput, 4), plan.finalOutput());
        assertFalse(plan.simulation());
        assertEquals(108, plan.bytes(), "the sub-plan bytes plus one more task for the faked output");
        assertEquals(1, plan.patternTimes().getLong(coalPattern), "the material is crafted by the batch");
        assertEquals(1, plan.patternTimes().getLong(placeholderPattern),
            "the faked output must be pushed once, otherwise the job never completes");
        assertEquals(1, plan.usedItems().get(coal), "the material the sub-plan crafts is the job's own demand");
        assertEquals(1, plan.emittedItems().get(rawMaterial));
        assertEquals(List.of(placeholder), plan.temporaryProviders());
    }

    @Test
    void combineMergesRepeatedPatternsAndMaterialsOfSeveralSubPlans() {
        var sharedPattern = new TestPattern();
        var firstPlan = new TestPlan(new GenericStack(coal, 1), 10, counter(coal, 1), counter(rawMaterial, 1));
        var secondPlan = new TestPlan(new GenericStack(stick, 4), 20, counter(stick, 4), counter(rawMaterial, 2));
        firstPlan.patternTimes.mergeLong(sharedPattern, 1, Long::sum);
        secondPlan.patternTimes.mergeLong(sharedPattern, 1, Long::sum);

        var plan = BatchCraftingPlan.combine(new GenericStack(mainOutput, 4), List.of(firstPlan, secondPlan),
            List.of());

        assertEquals(2, plan.patternTimes().getLong(sharedPattern),
            "descendant patterns shared by sub-plans must describe one merged craft in the batch");
        assertEquals(3, plan.emittedItems().get(rawMaterial), "the raw material demand of all sub-plans is summed");
        assertEquals(30 + 8, plan.bytes());
    }

    @Test
    void combineKeepsMissingMaterialsSoTheOrderCanReportThem() {
        var plan = new TestPlan(new GenericStack(coal, 1), 5, counter(coal, 1), new KeyCounter());
        plan.missing.add(rawMaterial, 2);

        var batch = BatchCraftingPlan.combine(new GenericStack(mainOutput, 4), List.of(plan), List.of());

        assertTrue(batch.simulation());
        assertEquals(2, batch.missingItems().get(rawMaterial),
            "a material no sub-plan can supply has to stay visible in the confirmation");
    }

    private static GenericStack target(String name) {
        return new GenericStack(key(name), 1);
    }

    private static BatchCraftingPlan batch(CraftingTestNetwork net, GenericStack... targets) {
        return batch(net, List.of(targets), new GenericStack(key("final"), 4));
    }

    private static BatchCraftingPlan batch(CraftingTestNetwork net, List<GenericStack> targets, GenericStack output) {
        return batch(net, targets, output, BatchCraftingRequest.Mode.PRODUCE);
    }

    private static BatchCraftingPlan batch(CraftingTestNetwork net, List<GenericStack> targets, GenericStack output,
                                           BatchCraftingRequest.Mode mode) {
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, targets, List.of(output));
        var provider = new TemporaryPseudoCraftingProvider(new AEProcessingPattern(AEItemKey.of(encoded)));
        var plan = mode == BatchCraftingRequest.Mode.PRODUCE
            ? net.planBatch(targets, provider) : net.planTransfer(targets, provider);
        assertEquals(mode, plan.mode());
        assertEquals(targets, plan.batchTargets());
        assertEquals(output, plan.finalOutput());
        assertEquals(List.of(provider), plan.temporaryProviders());
        assertEquals(1, plan.patternTimes().getLong(provider.pattern()));
        return plan;
    }

    @Test
    void batchOrdersNewProductionWhileTransferCanUseStock() {
        var net = new CraftingTestNetwork();
        var maker = net.pattern("shell", of("raw", 1), of("shell", 1));
        net.store("raw", 50);
        var targets = List.of(new GenericStack(key("shell"), 50));
        for (int stock : new int[]{30, 50, 80, 0}) {
            net.setStock("shell", stock);
            var plan = batch(net, targets, target("manual"));
            assertFalse(plan.simulation());
            assertEquals(50, plan.patternTimes().getLong(maker));
            assertEquals(50, plan.usedItems().get(key("raw")));
            assertEquals(0, plan.usedItems().get(key("shell")));
            assertNull(CraftingTestNetwork.replay(plan));
            assertEquals(stock, net.stock.get(key("shell")));

            var transfer = batch(net, targets, target("manual"), BatchCraftingRequest.Mode.FILL_SLOTS);
            assertFalse(transfer.simulation());
            assertEquals(Math.max(0, 50 - stock), transfer.patternTimes().getLong(maker));
            assertEquals(Math.min(stock, 50), transfer.usedItems().get(key("shell")));
            assertNull(CraftingTestNetwork.replay(transfer));
        }
    }

    @Test
    void productionSurvivesCpuReloadAndReturnsTheEntireOrderOnTopOfExistingStock() throws Exception {
        var net = new CraftingTestNetwork();
        var maker = net.pattern("shell", of("raw", 1), of("shell", 10));
        net.store("raw", 5);
        net.store("shell", 30);
        var plan = batch(net, new GenericStack(key("shell"), 50));
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        assertEquals(0, cpu.stored(key("shell")));
        var machine = new TestProvider(maker);
        for (int i = 0; i < 5; i++) assertEquals(1, cpu.run(machine, 1));
        assertEquals(50, cpu.pending(key("shell")));
        cpu.saveAndRestore();
        assertEquals(50, cpu.deliver(key("shell"), 50));
        assertEquals(1, cpu.run(machine, 8));
        assertEquals(0, cpu.remaining());
        assertEquals(100, 20 + net.stock.get(key("shell")) + cpu.stored(key("shell")));
    }

    @Test
    void stockedTargetsCannotHideShortagesOrReplaceASharedByproduct() {
        var net = new CraftingTestNetwork();
        var both = net.pattern("both", of("raw", 3), of("first", 2, "second", 1));
        net.store("first", 10);
        net.store("second", 10);
        net.store("unknown", 10);
        net.store("raw", 2);
        var plan = batch(net, target("first"), target("second"), target("unknown"));
        assertTrue(plan.simulation());
        assertEquals(1, plan.patternTimes().getLong(both));
        assertEquals(1, plan.missingItems().get(key("raw")));
        assertEquals(1, plan.missingItems().get(key("unknown")));
        assertEquals(1, plan.usedItems().size());
        assertEquals(2, plan.usedItems().get(key("raw")));
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void oneTargetUsedByAnotherMustStillIncreaseByTheRequestedAmount() {
        var net = new CraftingTestNetwork();
        var make = net.pattern("plate", of("raw", 1), of("plate", 1));
        net.pattern("gear", of("plate", 2), of("gear", 1));
        net.store("plate", 10);
        net.store("raw", 3);
        var plan = batch(net, target("plate"), target("gear"));
        assertFalse(plan.simulation());
        assertEquals(3, plan.patternTimes().getLong(make));
        assertEquals(0, plan.usedItems().get(key("plate")));
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void growingTargetCanBorrowASeedButMustReturnItAfterDelivery() {
        var net = new CraftingTestNetwork();
        var grow = net.pattern("grow", of("cell", 1), of("cell", 2));
        net.store("cell", 20);
        var plan = batch(net, new GenericStack(key("cell"), 5));
        assertEquals(5, plan.patternTimes().getLong(grow));
        assertEquals(1, plan.usedItems().get(key("cell")));
        assertFalse(plan.simulation(), () -> CraftingTestNetwork.names(plan.missingItems()).toString());
        assertNull(CraftingTestNetwork.replay(plan));

        net.setStock("cell", 0);
        var preview = batch(net, new GenericStack(key("cell"), 5));
        assertTrue(preview.simulation());
        assertEquals(1, preview.missingItems().get(key("cell")));
        assertEquals(5, preview.patternTimes().getLong(grow));
    }

    @Test
    void growingRingReplacesItsStartingTargetBeforeDelivery() {
        var net = new CraftingTestNetwork();
        var start = net.pattern("start", of("cell", 1), of("culture", 1));
        var finish = net.pattern("finish", of("culture", 1), of("cell", 2));
        net.store("cell", 20);
        var plan = batch(net, new GenericStack(key("cell"), 5));
        assertFalse(plan.simulation(), () -> CraftingTestNetwork.names(plan.missingItems()).toString());
        assertEquals(5, plan.patternTimes().getLong(start));
        assertEquals(5, plan.patternTimes().getLong(finish));
        assertEquals(1, plan.usedItems().get(key("cell")));
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void batchQuantitiesMustAgreeWithTheCondensedDeliveryPattern() {
        var net = new CraftingTestNetwork();
        net.store("raw", 2);
        var maker = net.pattern("shell", of("raw", 1), of("shell", 1));
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, List.of(new GenericStack(key("shell"), 2)), List.of(target("manual")));
        var provider = new TemporaryPseudoCraftingProvider(new AEProcessingPattern(AEItemKey.of(encoded)));
        var plan = net.planBatch(List.of(target("shell"), target("shell")), provider);
        assertEquals(2, plan.patternTimes().getLong(maker));
        assertThrows(IllegalArgumentException.class, () -> net.planBatch(List.of(target("shell")), provider));
    }

    @Test
    void oneInventoryIsAllocatedOnceAcrossAllTargets() {
        for (int stock = 0; stock <= 6; stock++) {
            var net = new CraftingTestNetwork();
            net.pattern("first", of("raw", 2), of("first", 1));
            net.pattern("second", of("raw", 3), of("second", 1));
            if (stock > 0) net.store("raw", stock);

            var plan = batch(net, target("first"), target("second"));
            assertEquals(Math.min(5, stock), plan.usedItems().get(key("raw")));
            assertEquals(Math.max(5 - stock, 0), plan.missingItems().get(key("raw")));
            assertEquals(stock < 5, plan.simulation());
            assertEquals(stock < 5, CraftingPlanSummary.fromJob(net.grid(), plan).hasMissingEntries());
            assertNull(CraftingTestNetwork.replay(plan));
        }
    }

    @Test
    void oneSmeltSuppliesBothTargetsEvenWhenTheOreIsMissing() {
        for (int stock = 0; stock <= 2; stock++) {
            var net = new CraftingTestNetwork();
            var smelt = net.pattern("smelt", of("ore", 1), of("ingot", 4));
            net.pattern("first", of("ingot", 2), of("first", 1));
            net.pattern("second", of("ingot", 2), of("second", 1));
            if (stock > 0) net.store("ore", stock);

            var plan = batch(net, target("first"), target("second"));
            assertEquals(1, plan.patternTimes().getLong(smelt));
            assertEquals(Math.min(1, stock), plan.usedItems().get(key("ore")));
            assertEquals(stock == 0 ? 1 : 0, plan.missingItems().get(key("ore")));
            assertNull(CraftingTestNetwork.replay(plan));
        }
    }

    @Test
    void oneProducerCanSupplyTwoTargetsAndTheCpuReturnsBothAfterRestoringTheJob() throws Exception {
        var net = new CraftingTestNetwork();
        var both = net.pattern("both", of("raw", 1), of("first", 1, "second", 1));
        net.store("raw", 1);
        var plan = batch(net, target("first"), target("second"));
        assertFalse(plan.simulation());
        assertEquals(1, plan.patternTimes().getLong(both));
        assertEquals(2, plan.patternTimes().size());

        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        var machine = new TestProvider(both);
        assertEquals(1, cpu.run(machine, 8));
        assertEquals(1, cpu.pending(key("first")));
        assertEquals(1, cpu.pending(key("second")));
        assertEquals(1, cpu.deliver(key("first"), 1));
        cpu.saveAndRestore();
        assertEquals(0, cpu.run(machine, 8));
        assertEquals(1, cpu.deliver(key("second"), 1));
        assertEquals(1, cpu.run(machine, 8));
        assertEquals(0, cpu.remaining());
        assertEquals(1, cpu.stored(key("first")));
        assertEquals(1, cpu.stored(key("second")));
        assertEquals(0, cpu.stored(key("final")));
    }

    @Test
    void unavailableTargetDoesNotHideItsSiblingOrExposeThePlanningKey() {
        var net = new CraftingTestNetwork();
        net.pattern("loop", of("loop", 2), of("loop", 1));
        var good = net.pattern("good", of("raw", 1), of("first", 1));
        net.store("raw", 1);
        var plan = batch(net, target("loop"), target("first"), target("unknown"));
        assertTrue(plan.simulation());
        assertEquals(1, plan.patternTimes().getLong(good));
        assertEquals(2, plan.missingItems().size());
        assertEquals(1, plan.missingItems().get(key("loop")));
        assertEquals(1, plan.missingItems().get(key("unknown")));
        assertEquals(1, plan.usedItems().get(key("raw")));
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void orderedConversionsKeepTheirDispatchStepsThroughThePlaceholder() throws Exception {
        var fixture = CraftingFiniteStatePlanningTest.conversionFixture(18);
        var plan = batch(fixture.net, List.of(new GenericStack(fixture.key("result"), 3)),
            new GenericStack(mainOutput, 1));
        assertFalse(plan.simulation());
        assertFalse(plan.dispatchOrder().isEmpty());
        assertNull(CraftingTestNetwork.replay(plan));
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        cpu.saveAndRestore();
        assertTrue(cpu.remaining() > 0);
    }

    @Test
    void alternativeRecipeLeavesTheOnlySharedIngredientToTheOtherTarget() {
        var net = new CraftingTestNetwork();
        var preferred = net.pattern("preferred", 10, of("raw", 1), of("first", 1));
        var alternate = net.pattern("alternate", 0, of("spare", 1), of("first", 1));
        net.pattern("second", of("raw", 1), of("second", 1));
        net.store("raw", 1);
        net.store("spare", 1);

        var plan = batch(net, target("first"), target("second"));
        assertFalse(plan.simulation());
        assertEquals(1, plan.usedItems().get(key("raw")));
        assertEquals(1, plan.usedItems().get(key("spare")));
        assertEquals(0, plan.patternTimes().getLong(preferred));
        assertEquals(1, plan.patternTimes().getLong(alternate));
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void existingOutputStockAndRecipesCannotReplaceTheBatchOrLeakAcrossRequests() {
        var net = new CraftingTestNetwork();
        var normal = net.pattern("ordinary", of("cheap", 1), of("final", 4));
        var first = net.pattern("first", of("raw", 2), of("first", 1));
        var second = net.pattern("second", of("spare", 3), of("second", 1));
        net.store("cheap", 1);
        net.store("final", 40);
        net.store("raw", 2);
        assertEquals(1, net.plan("final", 4).patternTimes().getLong(normal));
        var ordinaryGraph = net.cachedGraph("final");

        var one = batch(net, target("first"));
        assertFalse(one.simulation());
        assertEquals(1, one.patternTimes().getLong(first));
        assertEquals(0, one.patternTimes().getLong(normal));
        assertEquals(2, one.usedItems().get(key("raw")));
        var two = batch(net, new GenericStack(key("second"), 2));
        assertEquals(2, two.patternTimes().getLong(second));
        assertEquals(6, two.missingItems().get(key("spare")));
        assertEquals(0, two.patternTimes().getLong(first));
        assertSame(ordinaryGraph, net.cachedGraph("final"));
        assertEquals(1, net.plan("final", 4).patternTimes().getLong(normal));
    }

    @Test
    void displayedOutputCanItselfBeARealDependency() {
        var net = new CraftingTestNetwork();
        var dependency = net.pattern("dependency", of("raw", 1), of("final", 2));
        net.pattern("first", of("final", 2), of("first", 1));
        net.store("raw", 1);
        var plan = batch(net, target("first"));
        assertFalse(plan.simulation());
        assertEquals(1, plan.patternTimes().getLong(dependency));
        assertEquals(2, plan.intermediateFinalOutputAmount());
        assertEquals(1, plan.usedItems().get(key("raw")));
    }

    @Test
    void aForcedOrEmittedIngredientMatchingTheManualOutputDoesNotCompleteTheJob() throws Exception {
        for (boolean emitted : new boolean[]{false, true}) {
            var net = new CraftingTestNetwork();
            var first = net.pattern("first", of("manual", 1), of("first", 1));
            if (emitted) {
                net.grid().getCraftingService().addGlobalCraftingProvider(new ICraftingProvider() {
                    @Override
                    public List<IPatternDetails> getAvailablePatterns() {
                        return List.of();
                    }

                    @Override
                    public Set<AEKey> getEmitableItems() {
                        return Set.of(key("manual"));
                    }

                    @Override
                    public boolean isBusy() {
                        return false;
                    }

                    @Override
                    public boolean pushPattern(IPatternDetails details, KeyCounter[] inputs, int multiplier) {
                        throw new AssertionError("An emitter has no patterns to push");
                    }
                });
            }
            var plan = batch(net, List.of(target("first")), target("manual"));
            assertEquals(!emitted, plan.simulation());
            assertEquals(1, (emitted ? plan.emittedItems() : plan.missingItems()).get(key("manual")));
            var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
            if (!emitted) cpu.waitForMissing(plan.missingItems());
            cpu.saveAndRestore();
            assertEquals(1, cpu.pending(key("manual")));
            assertEquals(1, cpu.deliver(key("manual"), 1));
            assertEquals(1, cpu.stored(key("manual")));
            assertEquals(1, cpu.run(new TestProvider(first), 8));
            assertEquals(1, cpu.pending(key("first")));
            assertEquals(1, cpu.deliver(key("first"), 1));
            assertEquals(1, cpu.run(new TestProvider(first), 8));
            assertEquals(0, cpu.remaining());
            assertEquals(1, cpu.stored(key("first")));
            assertEquals(0, cpu.stored(key("manual")));
        }
    }

    @Test
    void mergedBatchesKeepIdenticalMachineAndPlaceholderDefinitionsSeparateAfterReload() throws Exception {
        var net = new CraftingTestNetwork();
        net.store("plate", 2);
        var first = batch(net, List.of(target("plate")), target("manual"), BatchCraftingRequest.Mode.FILL_SLOTS);
        var placeholder = first.temporaryProviders().getFirst().getAvailablePatterns().getFirst();
        var real = net.addPattern(new AEProcessingPattern(placeholder.getDefinition()), 0);
        var gear = net.pattern("gear", of("manual", 1), of("gear", 1));
        var second = batch(net, List.of(target("gear")), target("manual"));
        assertEquals(1, second.patternTimes().getLong(real));
        assertEquals(1, second.patternTimes().getLong(gear));

        var cpu = new CraftingCpuTestDriver(first, CraftingTestNetwork.world());
        first.usedItems().forEach(cpu::stock);
        cpu.merge(second);
        cpu.saveAndRestore();
        // Only the first order's placeholder can run while the actual processing machine is offline.
        assertEquals(1, cpu.run(new TestProvider(gear), 8));
        assertEquals(0, cpu.pending(key("manual")));
        assertEquals(1, cpu.run(new TestProvider(real), 8));
        assertEquals(1, cpu.pending(key("manual")));
        assertEquals(1, cpu.deliver(key("manual"), 1));
        assertEquals(1, cpu.run(new TestProvider(gear), 8));
        assertEquals(1, cpu.deliver(key("gear"), 1));
        assertEquals(1, cpu.run(new TestProvider(gear), 8));
        assertEquals(0, cpu.remaining());
        assertEquals(1, cpu.stored(key("plate")));
        assertEquals(1, cpu.stored(key("gear")));
        assertEquals(0, cpu.stored(key("manual")));
    }

    @Test
    void virtualContainerReturnDoesNotHideARealBatchTargetOrDoubleItsQuantity() {
        var net = new CraftingTestNetwork();
        var maker = net.pattern("bucket", of("ingot", 3), of("bucket", 1));
        net.store("ingot", 3);
        var targets = List.of(target("bucket"));
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, targets, List.of(target("meal"), target("bucket"), target("wrapper")));
        var provider = new TemporaryPseudoCraftingProvider(new AEProcessingPattern(AEItemKey.of(encoded)));
        var plan = net.planBatch(targets, provider);
        assertEquals(1, plan.patternTimes().getLong(maker));
        var summary = CraftingPlanSummary.fromJob(net.grid(), plan);
        assertTrue(summary.hasBatchTargets());
        assertEquals(3, summary.entries().size());
        var entries = summary.entries();
        for (int i = 0, size = entries.size(); i < size; i++) {
            var entry = entries.get(i);
            assertFalse(entry.what().equals(key("wrapper")));
            if (entry.batchTarget()) {
                assertEquals(key("bucket"), entry.what());
                assertEquals(1, entry.craftAmount());
                assertEquals(1, entry.requestCount());
            }
        }
    }

    @Test
    void cpuStatusCountsOnlyTheRealContainerAndTheDisplayedOutputAfterRestore() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("bucket", of("ingot", 3), of("bucket", 1));
        net.store("ingot", 3);
        var targets = List.of(target("bucket"));
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, targets, List.of(target("meal"), target("bucket"), target("wrapper")));
        var provider = new TemporaryPseudoCraftingProvider(new AEProcessingPattern(AEItemKey.of(encoded)));
        var plan = net.planBatch(targets, provider);
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        cpu.saveAndRestore();
        assertEquals(1, cpu.scheduled(key("bucket")));
        assertEquals(1, cpu.scheduled(key("meal")));
        assertEquals(0, cpu.scheduled(key("wrapper")));
        assertEquals(2, cpu.remainingWork());
        var items = cpu.visibleItems();
        assertEquals(1, items.get(key("bucket")));
        assertEquals(0, items.get(key("wrapper")));
    }

    @Test
    void fluidWorkUsesTheSameUnitsForNewMergedAndDeliveredOutputs() throws Exception {
        var net = new CraftingTestNetwork();
        var water = AEFluidKey.of(FluidRegistry.WATER);
        var bucket = new GenericStack(water, AEFluidKey.AMOUNT_BUCKET);
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, List.of(target("ice")), List.of(bucket));
        var melt = net.addPattern(new AEProcessingPattern(AEItemKey.of(encoded)), 0);
        net.store("ice", 2);
        net.store(water, AEFluidKey.AMOUNT_BUCKET);
        var plan = batch(net, List.of(bucket), target("manual"));
        assertFalse(plan.simulation());
        assertEquals(0, plan.usedItems().get(water));
        assertEquals(1, plan.patternTimes().getLong(melt));
        var cpu = new CraftingCpuTestDriver(plan, CraftingTestNetwork.world());
        plan.usedItems().forEach(cpu::stock);
        assertEquals(2, cpu.remainingWork());
        cpu.merge(plan);
        assertEquals(4, cpu.remainingWork());
        cpu.saveAndRestore();
        assertEquals(4, cpu.remainingWork());
        var machine = new TestProvider(melt);
        assertEquals(1, cpu.run(machine, 1));
        assertEquals(AEFluidKey.AMOUNT_BUCKET, cpu.deliver(water, AEFluidKey.AMOUNT_BUCKET));
        assertEquals(3, cpu.remainingWork());
        for (int i = 0; i < 4 && cpu.remaining() > 0; i++) {
            cpu.run(machine, 8);
            if (cpu.pending(water) > 0) cpu.deliver(water, AEFluidKey.AMOUNT_BUCKET);
        }
        assertEquals(0, cpu.remaining());
        assertEquals(0, cpu.remainingWork());
        assertEquals(2L * AEFluidKey.AMOUNT_BUCKET, cpu.stored(water));
    }

    @Test
    void sharedGraphDisplaysTheRealRecipeAndTheMaterialShortage() {
        var fixture = new CraftingAdversarialFixtures.Fixture(1);
        fixture.recipe("first", of("raw", 2), of("first", 1));
        fixture.recipe("second", of("raw", 3), of("second", 1));
        fixture.register(false);
        fixture.stock("raw", 3);
        var targets = List.of(new GenericStack(fixture.key("first"), 1), new GenericStack(fixture.key("second"), 1));
        var plan = batch(fixture.net, targets, new GenericStack(mainOutput, 4));
        var root = plan.requestDisplayTree().join();
        assertEquals(plan.finalOutput(), root.output());
        assertEquals(1, root.inputs().size());
        var process = root.inputs().getFirst();
        assertSame(plan.temporaryProviders().getFirst().getAvailablePatterns().getFirst(), process.pattern());
        assertEquals(2, process.inputs().size());
        assertSame(process, process.inputs().getFirst().parent());
        assertSame(process, process.inputs().getLast().parent());
        assertTrue(LiteCraftTreeNode.isMissing(root));

        var stacks = new CraftingTreeStackRegistry();
        var treeData = Unpooled.buffer();
        var stackData = Unpooled.buffer();
        try {
            root.writeToBuffer(treeData, stacks);
            stacks.write(stackData);
            var clientStacks = new CraftingTreeStackRegistry();
            clientStacks.read(stackData);
            var decoded = LiteCraftTreeNode.fromBuffer(treeData, clientStacks, null);
            assertEquals(plan.finalOutput(), decoded.output());
            assertEquals(2, decoded.inputs().getFirst().inputs().size());
            assertTrue(LiteCraftTreeNode.isMissing(decoded));
        } finally {
            treeData.release();
            stackData.release();
        }
    }

    @Test
    void batchConfirmationReportsSharedShortagesAlongsideReadyTargets() {
        var net = new CraftingTestNetwork();
        net.pattern("first", of("raw", 2), of("first", 1));
        net.pattern("second", of("raw", 3), of("second", 1));
        net.pattern("ready", of("stock", 1), of("ready", 1));
        net.store("stock", 1);
        var batch = batch(net, target("ready"), target("first"), target("second"));
        assertTrue(batch.simulation());
        assertEquals(5, batch.missingItems().get(key("raw")));
        assertEquals(1, batch.usedItems().get(key("stock")));
        var summary = CraftingPlanSummary.fromJob(net.grid(), batch);
        assertTrue(summary.simulation());
        assertTrue(summary.hasBatchTargets());
        assertEquals(key("raw"), summary.entries().getFirst().what());
        assertEquals(5, summary.entries().getFirst().missingAmount());

        var service = net.grid().getCraftingService();
        assertEquals(CraftingSubmitResult.INCOMPLETE_PLAN,
            service.submitJob(batch, null, null, true, IActionSource.empty()));
        // Forced start can proceed to CPU selection. The test network has no CPUs.
        assertEquals(CraftingSubmitResult.NO_CPU_FOUND,
            service.submitJob(batch, null, null, true, IActionSource.empty(), true));
    }

    @Test
    void combineRejectsPreviewOnlyPlansWithoutShortagesAndEmptyBatches() {
        var simulation = new TestPlan(new GenericStack(coal, 1), 5, new KeyCounter(), new KeyCounter());
        simulation.simulation = true;

        assertThrows(IllegalArgumentException.class,
            () -> BatchCraftingPlan.combine(new GenericStack(mainOutput, 4), List.of(simulation), List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> BatchCraftingPlan.combine(new GenericStack(mainOutput, 4), List.of(), List.of()));
    }

    @Test
    void combinedMaterialAndPatternCountsMustFitEvenWhenEachSubPlanFits() {
        var first = new TestPlan(new GenericStack(coal, 1), 1, counter(rawMaterial, Long.MAX_VALUE), new KeyCounter());
        var second = new TestPlan(new GenericStack(stick, 1), 1, counter(rawMaterial, 1), new KeyCounter());
        var materialFailure = assertThrows(AmountOverflowException.class,
            () -> BatchCraftingPlan.combine(new GenericStack(mainOutput, 1), List.of(first, second), List.of()));
        assertEquals(rawMaterial, materialFailure.getKey());

        first.usedItems.clear();
        second.usedItems.clear();
        var shared = new TestPattern();
        first.patternTimes.put(shared, Long.MAX_VALUE);
        second.patternTimes.put(shared, 1);
        var patternFailure = assertThrows(AmountOverflowException.class,
            () -> BatchCraftingPlan.combine(new GenericStack(mainOutput, 1), List.of(first, second), List.of()));
        assertEquals(coal, patternFailure.getKey());
    }

    @Test
    void batchTargetsAreTheMaterialsTheOrderCrafts() {
        var first = new TestPlan(new GenericStack(coal, 1), 1, new KeyCounter(), new KeyCounter());
        var second = new TestPlan(new GenericStack(stick, 4), 1, new KeyCounter(), new KeyCounter());

        var plan = BatchCraftingPlan.combine(new GenericStack(mainOutput, 4), List.of(first, second), List.of());

        assertEquals(List.of(new GenericStack(coal, 1), new GenericStack(stick, 4)), plan.batchTargets(),
            "the terminal pins these instead of the placeholder output the job reports");
    }

    @Test
    void displayTreeShowsTheOrderedMaterialsBelowTheFakedOutput() {
        var materialTree = new LiteCraftTreeNode(null, new GenericStack(coal, 1), List.of(), 0);
        var subPlan = new TestPlan(new GenericStack(coal, 1), 1, new KeyCounter(), new KeyCounter());
        subPlan.displayTree = CompletableFuture.completedFuture(materialTree);

        var plan = BatchCraftingPlan.combine(new GenericStack(mainOutput, 4), List.of(subPlan), List.of());

        var root = plan.requestDisplayTree().join();
        assertEquals(new GenericStack(mainOutput, 4), root.output());
        assertEquals(1, root.inputs().size(), "the ordered material is a sub-tree of the batch");
        assertEquals(materialTree, root.inputs().getFirst().inputs().getFirst());
    }

    private static final class TestPlan implements ICraftingPlan, CraftingPlanDisplaySource {
        private final GenericStack finalOutput;
        private final long bytes;
        private final KeyCounter usedItems;
        private final KeyCounter emittedItems;
        private final KeyCounter missing = new KeyCounter();
        private final Object2LongMap<IPatternDetails> patternTimes = new Object2LongLinkedOpenHashMap<>();
        private boolean simulation;
        private CompletableFuture<LiteCraftTreeNode> displayTree;

        private TestPlan(GenericStack finalOutput, long bytes, KeyCounter usedItems, KeyCounter emittedItems) {
            this.finalOutput = finalOutput;
            this.bytes = bytes;
            this.usedItems = usedItems;
            this.emittedItems = emittedItems;
        }

        @Override
        public GenericStack finalOutput() {
            return finalOutput;
        }

        @Override
        public long bytes() {
            return bytes;
        }

        @Override
        public boolean simulation() {
            return simulation;
        }

        @Override
        public boolean multiplePaths() {
            return false;
        }

        @Override
        public KeyCounter usedItems() {
            return usedItems;
        }

        @Override
        public KeyCounter emittedItems() {
            return emittedItems;
        }

        @Override
        public KeyCounter missingItems() {
            return missing;
        }

        @Override
        public long intermediateFinalOutputAmount() {
            return 0;
        }

        @Override
        public Object2LongMap<IPatternDetails> patternTimes() {
            return patternTimes;
        }

        @Override
        public CompletableFuture<LiteCraftTreeNode> requestDisplayTree() {
            if (displayTree == null) {
                throw new UnsupportedOperationException("This test plan has no display tree");
            }
            return displayTree;
        }
    }

    /**
     * A pattern that shares one instance with the map lookups of the test, so repeated sub-plans can be identified.
     */
    private static final class TestPattern implements IPatternDetails {
        @Override
        public AEItemKey getDefinition() {
            return null;
        }

        @Override
        public IInput[] getInputs() {
            return new IInput[0];
        }

        @Override
        public List<GenericStack> getOutputs() {
            return List.of(new GenericStack(coal, 1));
        }

        @Override
        public boolean equals(Object obj) {
            return obj == this;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    private record TestProvider(IPatternDetails pattern) implements ICraftingProvider {

        @Override
            public List<? extends IPatternDetails> getAvailablePatterns() {
                return List.of(pattern);
            }

            @Override
            public boolean pushPattern(IPatternDetails patternDetails, KeyCounter[] inputHolder, int multiplier) {
                return patternDetails.equals(pattern);
            }

            @Override
            public boolean isBusy() {
                return false;
            }
        }
}

package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.PlanningPolicy;
import ae2.crafting.planning.PlanningSlice;
import ae2.crafting.planning.RequestTrace;
import ae2.crafting.planning.SnapshotTrace;
import ae2.crafting.planning.WorkerTrace;
import ae2.me.service.CraftingService;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordingFile;
import java.nio.file.Path;
import org.junit.jupiter.api.io.TempDir;
import ae2.util.IterationTestData;
import ae2.crafting.graph.MaterialClosure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static ae2.crafting.CraftingTestNetwork.crafts;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

class CraftingPlanningCacheTest extends CraftingPlanningTestSupport {
    @Test
    void unrelatedDynamicPatternAllowsIndependentMultiOutputCapture() {
        var net = new CraftingTestNetwork();
        var unrelated = net.pattern("other", of("ore", 1), of("other", 1));
        var root = net.published("root", of("ore", 2), of("result", 1, "slag", 1));
        net.store("ore", 10);
        materials(net.plan("result", 1).usedItems(), "ore", 2);
        assertNotNull(root.reader);
        assertNotSame(Thread.currentThread(), root.reader);
        assertNull(unrelated.reader);
    }

    @Test
    void workerResumesBeyondDynamicMaterial() {
        var net = new CraftingTestNetwork();
        net.published("root", of("part", 1), of("result", 1));
        var dynamic = net.pattern("dynamic", of("link", 2), of("part", 1));
        var link = net.published("link", of("ore", 2), of("link", 1));
        net.store("ore", 10);
        materials(net.plan("result", 1).usedItems(), "ore", 4);
        assertSame(Thread.currentThread(), dynamic.reader);
        assertNotNull(link.reader);
        assertNotSame(Thread.currentThread(), link.reader);
    }

    @Test
    void reachableDynamicPatternResumesOnOwner() {
        var net = new CraftingTestNetwork();
        var root = net.published("root", of("part", 1), of("result", 1));
        var dynamic = net.pattern("dynamic", of("ore", 2), of("part", 1));
        net.store("ore", 10);
        materials(net.plan("result", 1).usedItems(), "ore", 2);
        assertNotNull(root.reader);
        assertNotSame(Thread.currentThread(), root.reader);
        assertSame(Thread.currentThread(), dynamic.reader);
    }

    @Test
    void publishedPatternsAreReadOnTheWorkerAndDetachedFromLaterRegistrations() {
        var net = new CraftingTestNetwork();
        var service = (CraftingService) net.grid().getCraftingService();
        var root = CraftingTestNetwork.key("result");
        var first = net.pattern("one", of("ore", 1), of("result", 1));
        first.staticExecution = first.snapshotRead = true;
        net.store("ore", 10);
        materials(net.plan("result", 1).usedItems(), "ore", 1);
        assertNotNull(first.reader);
        assertNotSame(Thread.currentThread(), first.reader);
        var published = service.publication(root);
        assertNotNull(published);
        var read = new ae2.me.service.helpers.NetworkCraftingProviders.Candidates();
        published.read(root, read);
        assertSame(first, read.patterns.getFirst());
        assertNotNull(read.recipe(first));
        net.removePattern(first);
        assertNull(service.publication(root));
        var replacement = net.published("two", of("ore", 2), of("result", 1));
        materials(net.plan("result", 1).usedItems(), "ore", 2);
        assertNotSame(published, service.publication(root));
        published.read(root, read);
        assertSame(first, read.patterns.getFirst());
        service.publication(root).read(root, read);
        assertSame(replacement, read.patterns.getFirst());
        assertNull(read.recipe(first));
    }

    @Test
    void additionsAndRemovalsPreservePendingInventoryProgress() {
        var stock = ae2.api.stacks.KeyCounter.saturating();
        for (int i = 0; i < 64; i++) stock.set(CraftingTestNetwork.key("item" + i), 2);
        var hot = CraftingTestNetwork.key("hot");
        for (int step = 0; step < 34; step++) {
            if (step % 2 == 0) stock.set(hot, 7);
            else stock.remove(hot);
            var grant = new PlanningSlice(2, Long.MAX_VALUE, () -> false);
            var snapshot = stock.capture(grant::take);
            if (snapshot == null) continue;
            assertEquals(step % 2 == 0 ? 7 : 0, snapshot.get(hot));
            assertEquals(step % 2 == 0 ? 65 : 64, snapshot.indexedKeys());
            return;
        }
        throw new AssertionError("Structural changes starved inventory capture");
    }

    @Test
    void aHotBalanceDoesNotRestartUnrelatedGroups() {
        var stock = ae2.api.stacks.KeyCounter.saturating();
        for (int i = 0; i < 64; i++) stock.set(CraftingTestNetwork.key("cold" + i), 2);
        var hot = CraftingTestNetwork.key("hot");
        stock.set(hot, 1);
        for (int step = 1; step <= 34; step++) {
            stock.set(hot, step);
            var grant = new PlanningSlice(2, Long.MAX_VALUE, () -> false);
            var snapshot = stock.capture(grant::take);
            if (snapshot == null) continue;
            stock.set(hot, step + 1);
            assertEquals(step, snapshot.get(hot));
            assertEquals(65, snapshot.indexedKeys());
            return;
        }
        throw new AssertionError("Capture starved under repeated balance updates");
    }

    @Test
    void partialInventoryCaptureCannotMixGenerations() {
        var stock = ae2.api.stacks.KeyCounter.saturating();
        var first = CraftingTestNetwork.key("first");
        var second = CraftingTestNetwork.key("second");
        stock.set(first, 1);
        stock.set(second, 2);
        var slice = new PlanningSlice(1, Long.MAX_VALUE, () -> false);
        assertNull(stock.capture(slice::take));
        stock.set(first, 5);
        stock.set(second, 6);
        var next = new PlanningSlice(1, Long.MAX_VALUE, () -> false);
        assertNull(stock.capture(next::take));
        var snapshot = stock.capture(() -> true);
        assertSame(snapshot, stock.snapshot(null));
        stock.clear();
        assertEquals(5, snapshot.get(first));
        assertEquals(6, snapshot.get(second));
    }

    @Test
    void quantitiesRetainSeparateProofsUntilSlotsOrInventoryChange() {
        memo(10_000);
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("root", of("ore", 2), of("result", 3));
        net.store("ore", 100);
        var first = (CraftingPlan) net.plan("result", 1);
        materials(net.plan("result", 2).usedItems(), "ore", 2);
        materials(net.plan("result", 12).usedItems(), "ore", 8);
        var again = (CraftingPlan) net.plan("result", 1);
        assertSame(first.patternTimes(), again.patternTimes());
        assertNotEquals(first.receipt.requestId(), again.receipt.requestId());
        pattern.getInputs()[0] = net.input(3, "ore");
        materials(net.plan("result", 12).usedItems(), "ore", 12);
        materials(net.plan("result", 1).usedItems(), "ore", 3);
        net.setStock("ore", 1);
        materials(net.plan("result", 2).missingItems(), "ore", 2);
    }

    @Test
    void weightedCacheEvictsTheLeastRecentlyUsedQuantity() {
        memo(4);
        var net = new CraftingTestNetwork();
        net.pattern("root", of("ore", 1), of("result", 1));
        net.store("ore", 100);
        var one = net.plan("result", 1);
        var two = net.plan("result", 2);
        assertSame(one.patternTimes(), net.plan("result", 1).patternTimes());
        net.plan("result", 3);
        assertSame(one.patternTimes(), net.plan("result", 1).patternTimes());
        assertNotSame(two.patternTimes(), net.plan("result", 2).patternTimes());
    }

    @Test
    void sliceCarriesLimitsAcrossStages() {
        var slice = new PlanningSlice(2, Long.MAX_VALUE, () -> false);
        assertEquals(true, slice.take());
        assertEquals(true, slice.take());
        assertEquals(false, slice.take());
        var expired = new PlanningSlice(3, System.nanoTime() - 1, () -> false);
        assertEquals(false, expired.take());
        assertEquals(false, expired.take());
        assertEquals(false, new PlanningSlice(1, Long.MAX_VALUE, () -> true).take());
    }

    @Test
    void tracedRequestsCoverWorkerCacheAndCancellation(@TempDir Path directory) throws Exception {
        memo(10_000);
        var net = new CraftingTestNetwork();
        var service = (CraftingService) net.grid().getCraftingService();
        service.setPlanningLimits(new PlanningPolicy.Limits(true, true, 3));
        net.pattern("root", of("ore", 1), of("result", 1));
        net.store("ore", 10);
        var file = directory.resolve("requests.jfr");
        try (var recording = new Recording()) {
            recording.enable(RequestTrace.class);
            recording.enable(WorkerTrace.class);
            recording.enable(SnapshotTrace.class);
            recording.enable(SnapshotTrace.IndexWrites.class);
            recording.start();
            var first = net.plan("result", 1);
            var second = net.plan("result", 1);
            assertSame(first.patternTimes(), second.patternTimes());
            var cancelled = service.beginCraftingCalculation(CraftingTestNetwork.world(), net.requester(),
                CraftingTestNetwork.key("result"), 1, CalculationStrategy.REPORT_MISSING_ITEMS);
            cancelled.cancel(false);
            recording.stop();
            recording.dump(file);
        }
        long accounted = 0, worker = 0;
        int workers = 0;
        int providers = 0, occurrences = 0, writes = 0, timedWrites = 0;
        int materials = 0, patterns = 0, inputs = 0, validations = 0, submissions = 0;
        var paths = new java.util.HashSet<String>();
        for (var event : RecordingFile.readAllEvents(file)) {
            if (event.getEventType().getName().equals("ae2.CraftingWorker")) {
                workers++;
                for (String phase : java.util.List.of("setupCpu", "plannerCpu", "graphCpu", "demandCpu", "applyCpu",
                        "balancesCpu", "settlementCpu", "validationCpu", "ledgerCpu", "publicationCpu")) {
                    accounted += event.getLong(phase);
                }
                continue;
            }
            if (event.getEventType().getName().equals("ae2.IndexWrites")) {
                timedWrites += event.getInt("writes");
                continue;
            }
            if (event.getEventType().getName().equals("ae2.SnapshotSlice")) {
                providers += event.getInt("indexProviders");
                occurrences += event.getInt("indexPatterns");
                writes += event.getInt("indexWrites");
                assertEquals(event.getInt("indexSteps"), event.getInt("indexProviders")
                    + event.getInt("indexEmitters") + event.getInt("indexPatterns"));
                assertEquals(event.getLong("indexTime"), event.getLong("providerTime")
                    + event.getLong("emitterTime") + event.getLong("indexPatternTime"));
                materials += event.getInt("materials");
                patterns += event.getInt("patterns");
                inputs += event.getInt("inputs");
                validations += event.getInt("validations");
                if (event.getBoolean("submitted")) submissions++;
                continue;
            }
            if (!event.getEventType().getName().equals("ae2.CraftingRequest")) continue;
            String path = event.getString("path");
            assertEquals(true, paths.add(path));
            assertEquals(path.equals("capture") ? "CANCELLED" : "READY", event.getString("status"));
            if (path.equals("build")) {
                assertEquals(true, event.getBoolean("independent"));
                worker = event.getLong("workerCpu");
            }
            if (path.equals("validatedPlan")) {
                assertEquals(2, event.getLong("validationOperations"));
                // One root, one cache lookup and two validation operations share a three-operation grant.
                assertEquals(2, event.getInt("ticks"));
                assertEquals(0, event.getLong("vmOperations"));
            }
        }
        assertEquals(java.util.Set.of("build", "validatedPlan", "capture"), paths);
        assertEquals(1, workers);
        if (worker >= 0) org.junit.jupiter.api.Assertions.assertTrue(accounted >= 0 && accounted <= worker);
        assertEquals(1, providers);
        assertEquals(1, occurrences);
        assertEquals(1, writes);
        assertEquals(writes, timedWrites);
        assertEquals(2, materials);
        assertEquals(1, patterns);
        assertEquals(1, inputs);
        assertEquals(2, validations);
        assertEquals(1, submissions);
    }

    @Test
    void reverseLinksPreserveDiscoveryOrderAcrossEmptyRows() {
        var net = new CraftingTestNetwork();
        net.pattern("result", of("left", 1, "free", 1, "right", 1), of("result", 1));
        net.pattern("left", of("shared", 1, "shared", 2), of("left", 1));
        net.pattern("free", of(), of("free", 1));
        net.pattern("right", of("shared", 1), of("right", 1));
        net.pattern("shared", of("ore", 1), of("shared", 1));
        net.store("ore", 4);
        net.plan("result", 1);
        var graph = net.cachedGraph("result");
        assertNotNull(graph.definitions());
        assertEquals(java.util.List.of(graph.getNodeFor(CraftingTestNetwork.key("left")),
            graph.getNodeFor(CraftingTestNetwork.key("right"))),
            graph.getNodeFor(CraftingTestNetwork.key("shared")).getParents());
    }

    @Test
    void indexedClosurePrunesCoveredBranchesAndChecksCoalescedLeaves() {
        var net = new CraftingTestNetwork();
        net.pattern("result", of("part", 1, "dust", 2, "dust", 3), of("result", 1));
        net.pattern("part", of("ore", 3), of("part", 2));
        net.store("dust", 10);
        net.store("part", 2);
        net.plan("result", 2);
        var graph = net.cachedGraph("result");
        var closure = MaterialClosure.of(CraftingTestNetwork.key("result"), graph);
        assertEquals(4, closure.keys().size());
        var check = closure.check(2, net.stock);
        assertEquals(3, check.subset().size());
        assertEquals(false, check.guaranteedMissing());
        net.setStock("part", 1);
        assertEquals(true, closure.check(2, net.stock).guaranteedMissing());
        net.store("ore", 3);
        assertEquals(false, closure.check(2, net.stock).guaranteedMissing());
        net.setStock("dust", 9);
        assertEquals(true, closure.check(2, net.stock).guaranteedMissing());
    }

    @Test
    void lastSlotChangeAcrossInputPagesRejectsTheCachedPlan() {
        memo(10_000);
        var net = new CraftingTestNetwork();
        var slots = new IPatternDetails.IInput[257];
        java.util.Arrays.fill(slots, net.input(1, "ore"));
        var root = net.pattern("root", slots, of("result", 1));
        net.store("ore", 1000);
        var first = net.plan("result", 1);
        assertSame(first.patternTimes(), net.plan("result", 1).patternTimes());
        root.getInputs()[slots.length - 1] = net.input(3, "ore");
        materials(net.plan("result", 1).usedItems(), "ore", slots.length + 2);
        materials(first.usedItems(), "ore", slots.length);
    }

    @Test
    void changedQuantityChecksMutableOutputsInsideStaticTree() {
        memo(0);
        var net = new CraftingTestNetwork();
        var root = net.pattern("root", of("part", 2), of("result", 1));
        root.staticExecution = true;
        var child = net.pattern("part", of("ore", 3), of("part", 1));
        net.store("ore", 100);
        var first = net.plan("result", 1);
        var graph = net.cachedGraph("result");
        var program = graph.compiled();
        materials(net.plan("result", 2).usedItems(), "ore", 12);
        assertSame(program, net.cachedGraph("result").compiled());
        child.getOutputs().set(0, new ae2.api.stacks.GenericStack(CraftingTestNetwork.key("part"), 2));
        materials(net.plan("result", 3).usedItems(), "ore", 9);
        assertNotSame(graph, net.cachedGraph("result"));
        materials(first.usedItems(), "ore", 6);
    }

    @Test
    void materialIdsIncludeLeavesAndCoalesceRepeatedSlotsWithoutSharingStock() {
        memo(10_000);
        var net = new CraftingTestNetwork();
        var root = net.pattern("root", of("binder", 2, "part", 1, "binder", 3), of("result", 1));
        var part = net.pattern("part", of("ore", 2), of("part", 1));
        net.store("ore", 10);
        net.store("binder", 10);
        var first = net.plan("result", 2);
        materials(first.usedItems(), "binder", 10, "ore", 4);
        var graph = net.cachedGraph("result");
        var index = graph.definitions();
        assertEquals(4, index.size());
        assertEquals(1, index.dependency(0, 0));
        assertEquals(2, index.dependency(0, 1));
        assertEquals(1, index.dependency(0, 2));
        assertEquals(1, graph.getNodeFor(CraftingTestNetwork.key("part")).getOrdinal());
        assertEquals(part.getPrimaryOutput(), graph.compiled().output(part));
        materials(graph.compiled().inputs(root, 2), "binder", 10, "part", 2);
        var display = ((CraftingPlan) first).graphSnapshot().nodes().getFirst().inputs();
        assertEquals(2, display.size());
        assertEquals(CraftingTestNetwork.key("binder"), display.getFirst().inputKey());
        assertEquals(5, display.getFirst().amountPerCraft());
        assertEquals(10, display.getFirst().extractedExternal());
        assertEquals(1, display.getLast().producerIndex());
        assertEquals(2, display.getLast().allocatedOutput());
        graph.invalidateTopology();
        materials(graph.compiled().inputs(root, 2), "binder", 10, "part", 2);
        net.setStock("part", 1);
        var next = net.plan("result", 2);
        assertSame(graph, net.cachedGraph("result"));
        materials(next.usedItems(), "binder", 10, "part", 1, "ore", 2);
        materials(first.usedItems(), "binder", 10, "ore", 4);
        root.getInputs()[2] = net.input(4, "binder");
        var changed = net.plan("result", 1);
        assertNotSame(graph, net.cachedGraph("result"));
        materials(changed.usedItems(), "binder", 6, "part", 1);
    }

    @Test
    void onlyTheOpenTreeReadsMachineMetadata() {
        memo(10_000);
        var net = new CraftingTestNetwork();
        net.pattern("plate", of("ore", 2), of("plate", 1));
        net.pattern("root", of("plate", 1), of("result", 1));
        net.store("ore", 2);
        net.plan("result", 1);
        var plan = (CraftingPlan) net.plan("result", 1);
        var session = new ae2.crafting.display.TreeMachineSession(net.grid().getService(
            ae2.api.networking.crafting.ICraftingService.class));
        var tree = plan.requestDisplayTree(session);
        assertEquals(0, net.machineReads);
        assertEquals(false, session.advance(0));
        assertEquals(1, net.machineReads);
        assertEquals(true, session.advance(0));
        assertEquals(2, net.machineReads);
        assertNotNull(tree.join());
    }

    @Test
    void mixedStaticRowsKeepSlotOffsetsAcrossPagesAndDynamicInvalidation() {
        var net = new CraftingTestNetwork();
        var slots = new IPatternDetails.IInput[257];
        java.util.Arrays.fill(slots, net.input(2, "ore"));
        net.pattern("packed", slots, of("packed", 1)).staticExecution = true;
        var dynamic = net.pattern("variable", of("dust", 3), of("variable", 1));
        net.pattern("first", of("packed", 1, "variable", 1), of("first", 1));
        net.pattern("second", of("variable", 1, "packed", 1), of("second", 1));
        net.store("ore", 1028);
        net.store("dust", 12);
        materials(net.plan("first", 1).usedItems(), "ore", 514, "dust", 3);
        materials(net.plan("second", 1).usedItems(), "ore", 514, "dust", 3);
        dynamic.getInputs()[0] = net.input(5, "dust");
        materials(net.plan("second", 2).usedItems(), "ore", 1028, "dust", 10);
    }

    @Test
    void backwardDependencyOrdersSharedProducerAfterBothConsumers() {
        var net = new CraftingTestNetwork();
        net.pattern("root", of("base", 1, "branch", 1), of("root", 1));
        net.pattern("base", of("ore", 1), of("base", 1));
        net.pattern("branch", of("base", 2), of("branch", 1));
        net.store("ore", 3);
        materials(net.plan("root", 1).usedItems(), "ore", 3);
        var graph = net.cachedGraph("root");
        assertEquals(java.util.List.of(graph.getRootNode(), graph.getNodeFor(CraftingTestNetwork.key("branch")),
            graph.getNodeFor(CraftingTestNetwork.key("base"))), graph.getTopologicalOrder());
    }

    @Test
    void staticDefinitionsBelongToTheRegisteredSourceNotTheRequestRoot() {
        var net = new CraftingTestNetwork();
        var service = (CraftingService) net.grid().getCraftingService();
        var candidates = new ae2.me.service.helpers.NetworkCraftingProviders.Candidates();
        service.setPlanningLimits(new PlanningPolicy.Limits(true, true, 1));
        var part = net.pattern("part", new IPatternDetails.IInput[]{
            net.input(1, "binder"), net.input(2, "ore"), net.input(1, "binder")
        }, of("part", 1));
        part.staticExecution = true;
        net.pattern("one", of("part", 1), of("one", 1));
        net.pattern("two", of("part", 2), of("two", 1));
        net.store("ore", 10);
        net.store("binder", 4);
        materials(net.plan("one", 1).usedItems(), "ore", 2, "binder", 2);
        service.prepareCandidates(CraftingTestNetwork.key("part"), candidates);
        var row = candidates.recipe(part);
        assertEquals(row.symbol(0), row.symbol(2));
        assertNotEquals(row.symbol(0), row.symbol(1));
        assertNotNull(row);
        materials(net.plan("two", 1).usedItems(), "ore", 4, "binder", 4);
        service.prepareCandidates(CraftingTestNetwork.key("part"), candidates);
        assertSame(row, candidates.recipe(part));
        net.removePattern(part);
        var replacement = net.pattern("replacement", of("ore", 3), of("part", 1));
        service.prepareCandidates(CraftingTestNetwork.key("part"), candidates);
        assertNull(candidates.recipe(part));
        materials(net.plan("two", 1).usedItems(), "ore", 6);
        service.prepareCandidates(CraftingTestNetwork.key("part"), candidates);
        assertNull(candidates.recipe(replacement));
    }

    @Test
    void staticProofIsSharedOnlyWithinTheSameInventoryAndProviderGeneration() {
        memo(10_000);
        var net = new CraftingTestNetwork();
        net.pattern("plate", of("ore", 2), of("plate", 1)).staticExecution = true;
        net.store("ore", 4);
        var cold = (CraftingPlan) net.plan("plate", 2);
        var warm = (CraftingPlan) net.plan("plate", 2);
        assertSame(cold.patternTimes(), warm.patternTimes());
        assertNotEquals(cold.receipt.requestId(), warm.receipt.requestId());
        assertNotSame(cold.requestDisplayTree(null), warm.requestDisplayTree(null));
        net.stock.getFirstEntry().setValue(1L);
        materials(net.plan("plate", 2).missingItems(), "ore", 3);
        net.setStock("ore", 4);
        var restored = net.plan("plate", 2);
        assertNotSame(warm.patternTimes(), restored.patternTimes());
        net.pattern("free", 10, of("ore", 1), of("plate", 2)).staticExecution = true;
        materials(net.plan("plate", 2).usedItems(), "ore", 1);
    }

    @Test
    void aChangedLastSlotInvalidatesTheEntireCachedProof() {
        memo(10_000);
        var net = new CraftingTestNetwork();
        var source = net.pattern("plate", of("ore", 2, "binder", 1), of("plate", 1));
        net.store("ore", 4);
        net.store("binder", 2);
        var cold = (CraftingPlan) net.plan("plate", 2);
        var warm = (CraftingPlan) net.plan("plate", 2);
        assertSame(cold.patternTimes(), warm.patternTimes());
        assertNotEquals(cold.receipt.requestId(), warm.receipt.requestId());
        source.getInputs()[1] = net.input(3, "binder");
        var changed = net.plan("plate", 2);
        assertNotSame(warm.patternTimes(), changed.patternTimes());
        materials(changed.missingItems(), "binder", 4);
        materials(warm.usedItems(), "ore", 4, "binder", 2);
        assertEquals(0, net.machineReads);
    }

    @Test
    void cachedProofRechecksMutableSlotsAndHonorsDisabledMemo() {
        var net = new CraftingTestNetwork();
        var source = net.pattern("plate", of("ore", 2), of("plate", 1));
        net.store("ore", 4);
        memo(10_000);
        var first = net.plan("plate", 1);
        assertSame(first.patternTimes(), net.plan("plate", 1).patternTimes());
        var options = source.getInputs()[0].possibleInputs();
        options[0] = new ae2.api.stacks.GenericStack(options[0].what(), 3);
        materials(net.plan("plate", 1).usedItems(), "ore", 3);
        source.staticExecution = true;
        memo(0);
        assertNotSame(net.plan("plate", 1).patternTimes(), net.plan("plate", 1).patternTimes());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10_000})
    void deferredDisplayKeepsEarlierAmountsAfterTheCachedGraphWasReused(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        net.pattern("plate", of("ore", 2), of("plate", 1));
        net.pattern("root", of("plate", 3), of("result", 1));
        net.store("ore", 100);
        var first = (CraftingPlan) net.plan("result", 2);
        var graph = net.cachedGraph("result");
        assertNotNull(first.graphSnapshot());
        var later = (CraftingPlan) net.plan("result", 7);
        assertSame(graph, net.cachedGraph("result"));
        var firstSnapshot = first.graphSnapshot();
        var laterSnapshot = later.graphSnapshot();
        assertEquals(2, firstSnapshot.nodes().getFirst().demandAmount());
        assertEquals(2, firstSnapshot.nodes().getFirst().craftTimes());
        assertEquals(6, firstSnapshot.nodes().get(1).demandAmount());
        assertEquals(6, firstSnapshot.nodes().get(1).craftTimes());
        assertEquals(7, laterSnapshot.nodes().getFirst().demandAmount());
        assertEquals(21, laterSnapshot.nodes().get(1).craftTimes());
        net.plan("result", 1);
        assertEquals(firstSnapshot, first.graphSnapshot());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10_000})
    void missingMaterialsAreRecomputedAfterReplenishmentAndDepletion(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        var plate = net.pattern("plate", new IPatternDetails.IInput[]{net.input(2, "raw")},
            of("plate", 3, "slag", 1));
        assertAll(IterationTestData.map(new int[]{3, 4, 2, 6}, stock -> (Executable) () -> {
            net.setStock("raw", stock);
            var before = amounts(net.stock);
            var plan = net.plan("plate", 6);
            assertAll("raw stock=" + stock,
                () -> assertEquals(2, crafts(plan, plate)),
                () -> materials(plan.usedItems(), "raw", Math.min(4, stock)),
                () -> materials(plan.missingItems(), "raw", Math.max(0, 4 - stock)),
                () -> assertEquals(before, amounts(net.stock), "planning mutated storage"),
                () -> withinStock(net, plan));
        }));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10_000})
    void newIntermediateStockIsUsedAfterTheRecipeWasCached(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        var plate = net.pattern("plate", of("ore", 2), of("plate", 1, "slag", 1));
        var root = net.pattern("root", new IPatternDetails.IInput[]{net.input(2, "plate")}, of("result", 1));
        net.store("ore", 20);
        assertAll(IterationTestData.map(new int[]{0, 3, 0, 4}, stored -> (Executable) () -> {
            net.setStock("plate", stored);
            var plan = net.plan("result", 2);
            complete(net, plan, "result", 2);
            assertEquals(2, crafts(plan, root));
            assertEquals(4 - stored, crafts(plan, plate), "stored plates=" + stored);
            materials(plan.usedItems(), "plate", stored, "ore", 2 * (4 - stored));
        }));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10_000})
    void alternativesFollowCurrentStockAndCurrentPriority(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        var iron = net.pattern("iron", 10, of("iron", 1), of("rod", 2));
        var copper = net.pattern("copper", 5, of("copper", 2), of("rod", 2));
        net.store("iron", 10);
        net.store("copper", 20);
        var first = net.plan("rod", 5);
        complete(net, first, "rod", 5);
        materials(first.usedItems(), "iron", 3);
        net.setStock("iron", 1);
        var depleted = net.plan("rod", 5);
        complete(net, depleted, "rod", 5);
        assertEquals(1, crafts(depleted, iron));
        assertEquals(2, crafts(depleted, copper));
        materials(depleted.usedItems(), "iron", 1, "copper", 4);
        net.setStock("iron", 10);
        net.priority(copper, 20);
        var reprioritized = net.plan("rod", 5);
        complete(net, reprioritized, "rod", 5);
        materials(reprioritized.usedItems(), "copper", 6);
        assertEquals(0, crafts(reprioritized, iron));
        net.priority(iron, 30);
        materials(net.plan("rod", 5).usedItems(), "iron", 3);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10_000})
    void removingAndReplacingAProducerInvalidatesItsCachedDependencies(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        var old = net.pattern("old", of("old_raw", 1), of("part", 1));
        net.pattern("root", of("part", 3), of("result", 1));
        net.store("old_raw", 100);
        net.store("new_raw", 100);
        complete(net, net.plan("result", 2), "result", 2);
        assertNotNull(net.cachedGraph("result"));
        net.removePattern(old);
        var absent = net.plan("result", 2);
        materials(absent.missingItems(), "part", 6);
        assertEquals(0, crafts(absent, old));
        var replacement = net.pattern("new", of("new_raw", 2), of("part", 1));
        var restored = net.plan("result", 2);
        complete(net, restored, "result", 2);
        materials(restored.usedItems(), "new_raw", 12);
        assertEquals(0, crafts(restored, old));
        assertEquals(6, crafts(restored, replacement));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10_000})
    void inputChoicesDoNotRememberAnUnavailableVariant(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("mix", of("oak|birch", 1), of("pulp", 1, "slag", 1));
        for (int oak : new int[]{5, 0, 2, 5}) {
            net.setStock("oak", oak);
            net.setStock("birch", 5 - oak);
            var plan = net.plan("pulp", 5);
            complete(net, plan, "pulp", 5);
            assertEquals(5, crafts(plan, pattern));
            materials(plan.usedItems(), "oak", oak, "birch", 5 - oak);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 10_000})
    void changedAmountsRoundEachRecipeAtItsOwnOutputSize(int cache) {
        memo(cache);
        var net = new CraftingTestNetwork();
        var wire = net.pattern("wire", of("ore", 1), of("wire", 3, "slag", 1));
        var root = net.pattern("root", of("wire", 2), of("result", 1));
        net.store("ore", 100);
        assertAll(IterationTestData.map(new int[]{4, 1, 5, 7, 4}, amount -> (Executable) () -> {
            var plan = net.plan("result", amount);
            complete(net, plan, "result", amount);
            assertEquals(amount, crafts(plan, root));
            assertEquals((2L * amount + 2) / 3, crafts(plan, wire), "requested result=" + amount);
            materials(plan.usedItems(), "ore", (2 * amount + 2) / 3);
        }));
    }
}

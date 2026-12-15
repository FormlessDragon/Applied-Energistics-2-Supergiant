package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import net.minecraft.world.World;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.CraftingRoute;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.crafting.PlanningPolicy;
import ae2.crafting.execution.CraftingSubmitResult;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import static org.junit.jupiter.api.Assertions.assertThrows;
import ae2.api.networking.security.IActionSource;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;

import static ae2.crafting.CraftingTestNetwork.key;
import static ae2.crafting.CraftingTestNetwork.of;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;

class CraftingStackRequestTest extends CraftingPlanningTestSupport {
    @Test
    void exactGraphConsumesTheCapturedSlotWithoutReopeningThePattern() {
        var net = new CraftingTestNetwork();
        var reads = new AtomicInteger();
        var stacks = new GenericStack[]{new GenericStack(key("raw"), 2)};
        var input = new IPatternDetails.IInput() {
            public GenericStack[] possibleInputs() { reads.incrementAndGet(); return stacks; }
            public long getMultiplier() { return 3; }
            public boolean isValid(AEKey key, World world) { return true; }
            public AEKey getRemainingKey(AEKey template) { return null; }
        };
        net.pattern("fixed", new IPatternDetails.IInput[]{input}, of("result", 1));
        net.store("raw", 12);
        reads.set(0);
        var plan = net.plan("result", 2);
        materials(plan.usedItems(), "raw", 12);
        assertEquals(1, reads.get());
    }

    @Test
    void declaredChoicesYieldAndStopOnCancellation() throws Exception {
        var net = new CraftingTestNetwork();
        var visits = new AtomicInteger();
        var variants = new GenericStack[4096];
        for (int i = 0; i < variants.length; i++) variants[i] = new GenericStack(key("ore-" + i), 1);
        var input = new IPatternDetails.IInput() {
            public Match match() { return Match.EXPLICIT; }
            public GenericStack[] possibleInputs() { return variants; }
            public long getMultiplier() { return 1; }
            public boolean isValid(AEKey input, World world) { return true; }
            public AEKey getRemainingKey(AEKey template) { visits.incrementAndGet(); return null; }
        };
        net.pattern("many", new IPatternDetails.IInput[]{input}, of("result", 1));
        var policy = new PlanningPolicy() {
            public int sliceOperations() { return 1; }
        };
        var request = new ICraftingSimulationRequester() {
            public IActionSource getActionSource() { return null; }
            public PlanningPolicy planningPolicy() { return policy; }
        };
        var future = net.grid().getCraftingService().beginCraftingCalculation(CraftingTestNetwork.world(),
            request, key("result"), 1, CalculationStrategy.REPORT_MISSING_ITEMS);
        for (int i = 0; i < 64 && visits.get() < 3; i++) {
            int previous = visits.get();
            net.tickPlanning();
            assertTrue(visits.get() - previous <= 1);
        }
        assertEquals(3, visits.get());
        assertTrue(future.cancel(false));
        net.tickPlanning();
        assertEquals(3, visits.get());
    }

    @Test
    @org.junit.jupiter.api.Timeout(10)
    void snapshotWorkerRunsWithoutGrantsAndOnlyTheOwnerHandlesCallbacks() throws Exception {
        var job = new CraftingTestNetwork().calculation(key("product"), 1);
        job.manageByRequest();
        job.releaseSnapshotWorker();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var callback = new java.util.concurrent.CompletableFuture<Thread>();
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var worker = executor.submit(() -> job.runScheduled(() -> {
                job.yieldRequest();
                entered.countDown();
                callback.complete(CraftingCalculation.runOnMainThread(Thread::currentThread));
                while (true) job.yieldRequest();
            }));
            try {
                assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
                job.advanceUntil(System.nanoTime());
                assertFalse(callback.isDone());
                while (!callback.isDone() && !worker.isDone()) {
                    job.advanceUntil(System.nanoTime() + 1_000_000);
                    Thread.sleep(1);
                }
                assertEquals(Thread.currentThread(), callback.getNow(null));
            } finally {
                job.cancel();
            }
            assertTrue(assertThrows(ExecutionException.class, worker::get).getCause() instanceof InterruptedException);
        }
    }

    @Test
    void tickCanReturnWhileWorkerIsInsideAnInstruction() throws Exception {
        var net = new CraftingTestNetwork();
        var job = net.calculation(key("product"), 1);
        job.manageByRequest();
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var main = Thread.currentThread();
        try (var executor = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var worker = executor.submit(() -> job.runScheduled(() -> {
                entered.countDown();
                if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    throw new AssertionError("Tick waited for a blocked worker");
                assertEquals(main, CraftingCalculation.runOnMainThread(Thread::currentThread));
                throw new java.util.concurrent.CancellationException();
            }));
            try {
                while (entered.getCount() != 0 && !worker.isDone()) job.advanceUntil(System.nanoTime() + java.util.concurrent.TimeUnit.MICROSECONDS.toNanos(1000));
                assertFalse(worker.isDone());
            } finally {
                release.countDown();
            }
            while (!worker.isDone()) job.advanceUntil(System.nanoTime() + java.util.concurrent.TimeUnit.MICROSECONDS.toNanos(1000));
            var error = assertThrows(ExecutionException.class, worker::get);
            assertTrue(error.getCause() instanceof RuntimeException);
            assertTrue(error.getCause().getCause() instanceof java.util.concurrent.CancellationException);
        }
    }

    @Test
    void firstDisplayUsesPublishedRecipeData() {
        var net = new CraftingTestNetwork();
        var pattern = net.pattern("produce", of("ore", 2), of("ingot", 1));
        net.store("ore", 2);
        var plan = (CraftingPlan) net.plan("ingot", 1);
        pattern.getOutputs().clear();
        pattern.getInputs()[0] = null;
        var tree = plan.requestDisplayTree(null).join();
        assertEquals(new GenericStack(key("ingot"), 1), tree.output());
        assertEquals(new GenericStack(key("ore"), 2), tree.inputs().getFirst().inputs().getFirst().output());
    }

    @Test
    void publishedReplayCannotBeRewritten() {
        var net = new CraftingTestNetwork();
        net.pattern("produce", of("ore", 1), of("ingot", 1));
        net.store("ore", 1);
        var plan = (CraftingPlan) net.plan("ingot", 1);
        assertThrows(IllegalStateException.class, () -> plan.recordDispatchOrder(List.of()));
        assertThrows(IllegalStateException.class, () -> plan.recordInputAllocations(Map.of()));
        assertThrows(IllegalStateException.class, () -> plan.recordRequiredItems(plan.usedItems()));
        assertNull(CraftingTestNetwork.replay(plan));
    }

    @Test
    void concurrentBranchesAndCycles() throws Exception {
        int branches = Integer.getInteger("crafting.branches", 16);
        int requests = Integer.getInteger("crafting.requests", 4);
        var net = new CraftingTestNetwork();
        var inputs = new Object[2 * branches];
        for (int i = 0; i < branches; i++) {
            inputs[2 * i] = "part-" + i;
            inputs[2 * i + 1] = 1;
            net.pattern("make-" + i, of("ore", 1), of("part-" + i, 1));
        }
        net.pattern("assembly", inputs, of("result", 1));
        net.store("ore", branches);
        net.pattern("stone2brick", of("stone", 4), of("brick", 5));
        net.pattern("brick2stone", of("brick", 1), of("stone", 2));
        net.store("stone", 4);
        var jobs = new ArrayList<java.util.concurrent.Future<ae2.api.networking.crafting.ICraftingPlan>>();
        var service = net.grid().getCraftingService();
        long start = System.nanoTime();
        for (int i = 0; i < requests; i++) {
            boolean cycle = i % 2 == 1;
            jobs.add(service.beginCraftingCalculation(CraftingTestNetwork.world(), () -> null,
                key(cycle ? "brick" : "result"), cycle ? 100 : 1, CalculationStrategy.REPORT_MISSING_ITEMS));
        }
        long ticks = 0;
        for (var job : jobs) {
            while (!job.isDone()) {
                if (System.nanoTime() - start > java.util.concurrent.TimeUnit.SECONDS.toNanos(120))
                    throw new AssertionError("Concurrent service request timed out");
                net.tickPlanning();
                ticks++;
            }
        }
        long elapsed = System.nanoTime() - start;
        for (int i = 0; i < requests; i++) {
            var plan = (CraftingPlan) jobs.get(i).get();
            assertFalse(plan.simulation());
            assertNull(CraftingTestNetwork.replay(plan));
            if (i % 2 == 0) materials(plan.usedItems(), "ore", branches);
            else assertTrue(plan.attemptMetrics().nativeSccs() > 0);
        }
        System.out.println("Concurrent branches=" + branches + " requests=" + requests
            + " simulatedTicks=" + ticks + " elapsedMs=" + elapsed / 1e6);
    }

    @Test
    void batchSharesStockAndMergesRepeatedDeliveries() {
        var targets = List.of(new GenericStack(key("left"), 1), new GenericStack(key("right"), 2),
            new GenericStack(key("left"), 1));
        for (int available : new int[]{3, 4}) {
            var net = new CraftingTestNetwork();
            net.pattern("a", 1, of("ore", 1), of("left", 1));
            net.pattern("b", 1, of("ore", 1), of("right", 1));
            net.store("ore", available);
            var plan = (BatchCraftingPlan) net.batch(targets);
            assertEquals(available < 4, plan.simulation());
            assertEquals(List.of(new GenericStack(key("left"), 2), targets.get(1)), plan.batchTargets());
            materials(plan.usedItems(), "ore", available);
            assertEquals(4 - available, plan.missingItems().get(key("ore")));
        }
    }

    @Test
    void lockedRequestRunsThroughTickerWithoutChangingOrdinaryPriority() {
        var net = new CraftingTestNetwork();
        net.pattern("preferred", 10, of("gold", 1), of("result", 1));
        var alternate = net.pattern("alternate", 5, of("copper", 1), of("result", 1));
        net.store("gold", 2);
        net.store("copper", 2);
        var request = new ICraftingSimulationRequester() {
            public IActionSource getActionSource() { return null; }
            public CraftingRoute getRoute() {
                return new CraftingRoute(Map.of(List.of(key("result")), alternate), true);
            }
        };
        var plan = net.plan(key("result"), 2, CalculationStrategy.REPORT_MISSING_ITEMS, request);
        assertFalse(plan.simulation());
        assertEquals(2, plan.finalOutput().amount());
        materials(plan.usedItems(), "copper", 2);
        materials(net.plan("result", 2).usedItems(), "gold", 2);
    }

    @Test
    void differentParentsLockDifferentSourcesForSameKey() {
        var net = new CraftingTestNetwork();
        net.pattern("root", 1, of("B", 1, "C", 1), of("A", 1));
        net.pattern("left", 1, of("D", 1), of("B", 1));
        net.pattern("right", 1, of("D", 1), of("C", 1));
        var first = net.pattern("first", 10, of("gold", 1), of("D", 1));
        var second = net.pattern("second", 1, of("copper", 1), of("D", 1));
        net.store("gold", 2);
        net.store("copper", 2);
        var request = new ICraftingSimulationRequester() {
            public IActionSource getActionSource() { return null; }
            public CraftingRoute getRoute() {
                return new CraftingRoute(Map.of(List.of(key("A"), key("B"), key("D")), first,
                    List.of(key("A"), key("C"), key("D")), second), true);
            }
        };
        var plan = net.plan(key("A"), 1, CalculationStrategy.REPORT_MISSING_ITEMS, request);
        assertFalse(plan.simulation());
        plan.usedItems().clear();
        materials(plan.usedItems(), "gold", 1, "copper", 1);
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
            () -> plan.patternTimes().clear());
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
            () -> plan.patternTimes().object2LongEntrySet().iterator().next().setValue(42L));
        materials(net.plan("A", 1).usedItems(), "gold", 2);
    }
    @Test
    void deepRequestThroughService() {
        int depth = Integer.parseInt(System.getenv().getOrDefault("AE2_STACK_DEPTH", "4096"));
        var net = new CraftingTestNetwork();
        for (int i = 1; i <= depth; i++)
            net.pattern("edge-" + i, of("key-" + (i - 1), 1), of("key-" + i, 1));
        net.store("key-0", 1);
        long start = System.nanoTime();
        var plan = net.plan("key-" + depth, 1);
        assertFalse(plan.simulation());
        materials(plan.usedItems(), "key-0", 1);
        assertEquals(depth, plan.patternTimes().size());
        System.out.println("Service chain depth=" + depth + " elapsedMs=" + (System.nanoTime() - start) / 1e6);
    }

    @Test
    void captureIsBudgetedAndCancellationIsTerminal() throws Exception {
        var net = new CraftingTestNetwork();
        net.pattern("produce", of("raw", 1), of("out", 1));
        var statuses = new ArrayList<String>();
        var policy = new PlanningPolicy() {
            public int sliceOperations() { return 1; }
            public long operationBudget() { return 1; }
            public void finished(UUID id, String status, long operations, int depth, long attempts, long rollbacks) {
                statuses.add(status);
            }
        };
        var requester = new ICraftingSimulationRequester() {
            public IActionSource getActionSource() { return null; }
            public PlanningPolicy planningPolicy() { return policy; }
        };
        var service = net.grid().getCraftingService();
        var cancelled = service.beginCraftingCalculation(CraftingTestNetwork.world(), requester, key("out"), 1,
            CalculationStrategy.REPORT_MISSING_ITEMS);
        var exhausted = service.beginCraftingCalculation(CraftingTestNetwork.world(), requester, key("out"), 1,
            CalculationStrategy.REPORT_MISSING_ITEMS);
        net.tickPlanning();
        assertFalse(cancelled.isDone());
        assertFalse(exhausted.isDone());
        cancelled.cancel(false);
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (!exhausted.isDone() && System.nanoTime() < deadline) net.tickPlanning();
        assertTrue(exhausted.isDone());
        assertEquals(CraftingRequests.BudgetExceeded.class, assertThrows(ExecutionException.class, exhausted::get).getCause().getClass());
        assertEquals(List.of("CANCELLED", "BUDGET_EXHAUSTED"), statuses);
    }

    @Test
    void splitNetworkCannotRedeemAnotherNetworksTicket() {
        var net = new CraftingTestNetwork();
        net.pattern("produce", of("raw", 1), of("out", 1));
        net.store("raw", 1);
        var plan = net.plan("out", 1);
        var other = new CraftingTestNetwork();
        assertEquals(CraftingSubmitResult.NO_CRAFTING_PATTERN,
            other.grid().getCraftingService().submitJob(plan, null, null, false, null, false));
    }
}

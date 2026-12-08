package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.core.AEConfig;
import ae2.crafting.graph.GraphBuilder;
import ae2.hooks.ticking.TickHandler;

import com.google.common.base.Stopwatch;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntMaps;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opt-in replay of an exported recipe/stock snapshot through the real CraftingService.
 */
@EnabledIfEnvironmentVariable(named = "AE2_SNAPSHOT_INPUT", matches = ".+")
class CraftingSnapshotDatasetTest {
    private final Object2ObjectMap<Identity, String> names = new Object2ObjectLinkedOpenHashMap<>();
    private final Object2ObjectMap<AEKey, JsonObject> stacks = new Object2ObjectOpenHashMap<>();
    private final Reference2IntMap<IPatternDetails> indices = new Reference2IntOpenHashMap<>();
    private final JsonArray samples = new JsonArray();
    private CraftingCalculation lastCalculation;

    private static Object field(Object object, String name) throws Exception {
        var field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }

    private JsonObject runtimeDiagnostics(CraftingCalculation job) throws Exception {
        var result = new JsonObject();
        result.addProperty("memoCacheEnabled", (Boolean) field(job, "memoCacheEnabled"));
        result.addProperty("memoReplayEnabled", (Boolean) field(job, "memoReplayEnabled"));
        var cache = (Cache<?, ?>) field(job, "memoCache");
        result.addProperty("memoEntries", cache.size());
        var stats = cache.stats();
        result.addProperty("keyLookups", stats.requestCount());
        result.addProperty("keyHits", stats.hitCount());
        result.addProperty("keyHitRate", stats.hitRate());
        result.addProperty("evictions", stats.evictionCount());
        try {
            var counters = (long[]) field(job, "snapshotProbeCounters");
            var names = List.of("memoLookups", "memoKeyHits", "memoApplied", "memoRejectedQuantity",
                "memoRejectedInventory", "memoStored", "memoRejectedSideEffects", "availabilityProbes", "maximumCraftProbes");
            for (int i = 0, nameCount = names.size(); i < nameCount; i++) result.addProperty(names.get(i), counters[i]);
        } catch (NoSuchFieldException ignored) {
        }
        return result;
    }

    private void sample(CraftingCalculation job, long elapsed) throws Exception {
        this.lastCalculation = job;
        var sample = new JsonObject();
        sample.addProperty("elapsedMillis", elapsed / 1e6);
        sample.addProperty("pauseChecks", (Number) field(job, "limitChecks"));
        for (var name : List.of("requestStack", "availabilityStack")) {
            var keys = new JsonArray();
            for (var key : (List<?>) field(job, name)) keys.add(stack((AEKey) key, 0));
            sample.add(name, keys);
        }
        var processes = new JsonArray();
        for (var process : (List<?>) field(job, "processStack")) {
            var p = (CraftingTreeProcess) process;
            var record = new JsonObject();
            record.addProperty("patternIndex", indices.getInt(p.getDetails()));
            record.addProperty("activeRequestTimes", (Number) field(p, "activeRequestTimes"));
            processes.add(record);
        }
        sample.add("processStack", processes);
        sample.add("metrics", new GsonBuilder().create().toJsonTree(job.getAttemptMetrics().snapshot()));
        sample.add("runtime", runtimeDiagnostics(job));
        samples.add(sample);
        var progressPath = Path.of(System.getenv().getOrDefault("AE2_SNAPSHOT_OUTPUT",
            "build/reports/crafting-snapshot/plansnapshot_tds_result.json") + ".progress.json");
        Files.createDirectories(progressPath.toAbsolutePath().getParent());
        Files.writeString(progressPath, new GsonBuilder().setPrettyPrinting().create().toJson(samples));
        System.out.println("Snapshot progress ms=" + elapsed / 1e6 + " checks=" + sample.get("pauseChecks")
            + " requestDepth=" + sample.getAsJsonArray("requestStack").size());
    }

    private ICraftingPlan calculate(CraftingTestNetwork net, AEKey key, long amount) throws Exception {
        if ("1".equals(System.getenv("AE2_SNAPSHOT_DIRECT"))) {
            var calculation = net.calculation(key, amount);
            this.lastCalculation = calculation;
            var running = CraftingCalculation.class.getDeclaredField("running");
            running.setAccessible(true);
            running.setBoolean(calculation, true);
            var time = CraftingCalculation.class.getDeclaredField("time");
            time.setAccessible(true);
            time.setInt(calculation, Integer.MAX_VALUE);
            ((Stopwatch) field(calculation, "watch")).start();
            var compute = CraftingCalculation.class.getDeclaredMethod("computePlan");
            compute.setAccessible(true);
            var repair = CraftingCalculation.class.getDeclaredMethod("repairPlan", CraftingPlan.class);
            repair.setAccessible(true);
            var computedPlan = (CraftingPlan) compute.invoke(calculation);
            return (CraftingPlan) repair.invoke(calculation, computedPlan);
        }
        var requesterMethod = CraftingTestNetwork.class.getDeclaredMethod("requester");
        requesterMethod.setAccessible(true);
        var requester = (ICraftingSimulationRequester) requesterMethod.invoke(net);
        var service = net.grid().getCraftingService();
        if (field(service, "craftingMemoCache") == null) {
            var memo = service.getClass().getDeclaredField("craftingMemoCache");
            memo.setAccessible(true);
            memo.set(service, CacheBuilder.newBuilder()
                                          .maximumSize(AEConfig.CRAFTING.memoizationCacheSize).recordStats().build());
        }
        var future = net.grid().getCraftingService().beginCraftingCalculation(CraftingTestNetwork.world(),
            requester, key, amount, CalculationStrategy.REPORT_MISSING_ITEMS);
        var tick = TickHandler.instance();
        this.lastCalculation = null;
        var drive = TickHandler.class.getDeclaredMethod("simulateCraftingJobs", World.class);
        drive.setAccessible(true);
        var registry = field(tick, "craftingJobs");
        var snapshot = registry.getClass().getDeclaredMethod("snapshot", World.class);
        snapshot.setAccessible(true);
        long start = System.nanoTime(), nextSample = start + TimeUnit.SECONDS.toNanos(5);
        while (!future.isDone()) {
            if (System.nanoTime() - start > TimeUnit.SECONDS.toNanos(900)) {
                future.cancel(true);
                throw new AssertionError("Snapshot calculation exceeded 900 seconds wall time");
            }
            drive.invoke(tick, CraftingTestNetwork.world());
            if (this.lastCalculation == null) {
                for (var job : (Collection<?>) snapshot.invoke(registry, CraftingTestNetwork.world()))
                    this.lastCalculation = (CraftingCalculation) job;
            }
            if (System.nanoTime() >= nextSample && !future.isDone()) {
                for (var job : (Collection<?>) snapshot.invoke(registry, CraftingTestNetwork.world())) {
                    sample((CraftingCalculation) job, System.nanoTime() - start);
                }
                nextSample = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            }
            Thread.onSpinWait();
        }
        try {
            return future.get();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof Exception cause) throw cause;
            throw failure;
        }
    }

    private String name(JsonObject stack) throws Exception {
        var identity = new Identity(stack.get("id").getAsString(), stack.get("meta").getAsInt(),
            stack.has("nbt") ? JsonToNBT.getTagFromJson(stack.get("nbt").getAsString()) : new NBTTagCompound());
        var name = names.computeIfAbsent(identity, ignored -> "snapshot_" + names.size());
        var template = new JsonParser().parse(stack.toString()).getAsJsonObject();
        template.remove("count");
        stacks.putIfAbsent(CraftingTestNetwork.key(name), template);
        return name;
    }

    private Object[] pairs(JsonArray array) throws Exception {
        var pairs = new ObjectArrayList<Object>();
        for (var element : array) {
            var stack = element.getAsJsonObject();
            pairs.add(name(stack));
            long count = stack.get("count").getAsLong();
            assertTrue(count > 0);
            pairs.add(count);
        }
        return pairs.toArray();
    }

    private JsonObject stack(AEKey key, long count) {
        var result = new JsonParser().parse(stacks.get(key).toString()).getAsJsonObject();
        result.addProperty("count", count);
        return result;
    }

    private JsonArray counter(KeyCounter counter) {
        var entries = new ObjectArrayList<JsonObject>();
        for (var entry : counter) {
            if (entry.getLongValue() != 0) entries.add(stack(entry.getKey(), entry.getLongValue()));
        }
        entries.sort(Comparator.comparing(JsonObject::toString));
        var array = new JsonArray();
        entries.forEach(array::add);
        return array;
    }

    private JsonObject plan(ICraftingPlan plan, long nanos, CraftingTestNetwork net) {
        return plan(plan, nanos, net, true);
    }

    private JsonObject plan(ICraftingPlan plan, long nanos, CraftingTestNetwork net, boolean verify) {
        var result = new JsonObject();
        result.addProperty("elapsedNanos", nanos);
        result.addProperty("elapsedMillis", nanos / 1e6);
        result.addProperty("simulation", plan.simulation());
        result.addProperty("stockSufficient", !plan.simulation() && plan.missingItems().isEmpty());
        result.addProperty("bytes", plan.bytes());
        result.addProperty("multiplePaths", plan.multiplePaths());
        result.add("finalOutput", stack(plan.finalOutput().what(), plan.finalOutput().amount()));
        result.add("usedItems", counter(plan.usedItems()));
        result.add("missingItems", counter(plan.missingItems()));
        result.add("emittedItems", counter(plan.emittedItems()));
        var tasks = new JsonArray();
        BigInteger total = BigInteger.ZERO;
        var orderedPatterns = new ObjectArrayList<IPatternDetails>(indices.size());
        for (var iterator = Reference2IntMaps.fastIterator(indices); iterator.hasNext(); )
            orderedPatterns.add(iterator.next().getKey());
        orderedPatterns.sort(Comparator.comparingInt(indices::getInt));
        Object[] patternElements = orderedPatterns.elements();
        for (int patternPosition = 0, patternCount = orderedPatterns.size(); patternPosition < patternCount; patternPosition++) {
            var pattern = (IPatternDetails) patternElements[patternPosition];
            long times = plan.patternTimes().getLong(pattern);
            if (times == 0) continue;
            var task = new JsonObject();
            task.addProperty("patternIndex", indices.getInt(pattern));
            task.addProperty("crafts", times);
            if (plan instanceof CraftingPlan concrete && concrete.inputAllocations().containsKey(pattern)) {
                task.add("actualInputTotals", counter(concrete.inputAllocations().get(pattern)));
            }
            tasks.add(task);
            total = total.add(BigInteger.valueOf(times));
        }
        result.add("tasks", tasks);
        result.addProperty("taskCount", tasks.size());
        result.addProperty("totalCrafts", total.toString());
        var batches = new JsonArray();
        var stepTable = new JsonArray();
        var stepIndices = new HashMap<CraftingDispatchOrder.Step, Integer>();
        for (var batch : CraftingDispatchOrder.forPlan(plan)) {
            var b = new JsonObject();
            b.addProperty("ordered", batch.ordered());
            b.addProperty("repetitions", batch.repetitions());
            var steps = new JsonArray();
            for (var step : batch.steps()) {
                var index = stepIndices.get(step);
                if (index == null) {
                    index = stepTable.size();
                    stepIndices.put(step, index);
                    var s = new JsonObject();
                    s.addProperty("patternIndex", indices.getInt(step.pattern()));
                    s.addProperty("crafts", step.crafts());
                    stepTable.add(s);
                }
                steps.add(index);
            }
            b.add("steps", steps);
            batches.add(b);
        }
        result.add("dispatchOrder", batches);
        result.add("dispatchStepTable", stepTable);
        result.addProperty("dispatchOrderEncoding", "step-table-v1");
        if (!verify) return result;
        for (var used : plan.usedItems()) assertTrue(used.getLongValue() <= net.stock.get(used.getKey()));
        long replayStart = System.nanoTime();
        BigInteger visits = BigInteger.ZERO;
        for (var batch : CraftingDispatchOrder.forPlan(plan))
            visits = visits.add(
                BigInteger.valueOf(batch.repetitions()).multiply(BigInteger.valueOf(batch.steps().size())));
        String replay;
        if (visits.compareTo(BigInteger.valueOf(1_000_000)) > 0 && lastCalculation != null) {
            int interval = AEConfig.CRAFTING.craftingCalculationPausingInterval;
            AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
            try {
                replay = CraftingOrderReplay.requiredStock(plan, CraftingDispatchOrder.forPlan(plan), lastCalculation)
                    == null ? "compressed certificate failed" : null;
                result.addProperty("replayMethod", "compressed-certificate");
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                AEConfig.CRAFTING.craftingCalculationPausingInterval = interval;
            }
        } else {
            replay = CraftingTestNetwork.replay(plan);
            result.addProperty("replayMethod", "independent-test-replay");
        }
        result.addProperty("replayElapsedMillis", (System.nanoTime() - replayStart) / 1e6);
        result.addProperty("replayPassed", replay == null);
        if (replay != null) result.addProperty("replayFailure", replay);
        if (plan instanceof CraftingPlan concrete) {
            result.addProperty("wholeTreeAllocated", concrete.tree() != null);
            assertNull(concrete.tree(), "snapshot planning must not allocate a whole legacy tree");
            result.add("metrics", new GsonBuilder().create().toJsonTree(concrete.attemptMetrics()));
        }
        return result;
    }

    CraftingTestNetwork loadFixture(JsonObject dataset) throws Exception {
        var net = new CraftingTestNetwork();
        var stock = dataset.getAsJsonArray("stock");
        for (var element : stock) {
            var s = element.getAsJsonObject();
            var key = CraftingTestNetwork.key(name(s));
            net.stock.set(key, Math.addExact(net.stock.get(key), s.get("count").getAsLong()));
        }
        var patterns = dataset.getAsJsonArray("patterns");
        for (int i = 0, patternCount = patterns.size(); i < patternCount; i++) {
            var p = patterns.get(i).getAsJsonObject();
            var inputAmounts = new Object2LongLinkedOpenHashMap<String>();
            for (var element : p.getAsJsonArray("inputs")) {
                var s = element.getAsJsonObject();
                long amount = s.get("count").getAsLong();
                Math.addExact(inputAmounts.addTo(name(s), amount), amount);
            }
            var inputs = new IPatternDetails.IInput[inputAmounts.size()];
            int inputPosition = 0;
            for (var iterator = Object2LongMaps.fastIterator(inputAmounts); iterator.hasNext(); ) {
                var entry = iterator.next();
                inputs[inputPosition++] = net.input(entry.getLongValue(), entry.getKey());
            }
            if (p.has("rawSlots") && p.has("substitutes") && p.get("canSubstitute").getAsBoolean()) {
                var slots = p.getAsJsonArray("rawSlots");
                var alternatives = p.getAsJsonObject("substitutes");
                var exactInputs = new ObjectArrayList<IPatternDetails.IInput>();
                for (int slot = 0, slotCount = slots.size(); slot < slotCount; slot++) {
                    if (slots.get(slot).isJsonNull()) continue;
                    var options = new Object2LongLinkedOpenHashMap<String>();
                    var original = slots.get(slot).getAsJsonObject();
                    options.put(name(original), original.get("count").getAsLong());
                    if (alternatives.has(Integer.toString(slot))) {
                        for (var option : alternatives.getAsJsonArray(Integer.toString(slot))) {
                            var s = option.getAsJsonObject();
                            options.put(name(s), s.get("count").getAsLong());
                        }
                    }
                    var variants = new GenericStack[options.size()];
                    int variantPosition = 0;
                    for (var iterator = Object2LongMaps.fastIterator(options); iterator.hasNext(); ) {
                        var entry = iterator.next();
                        variants[variantPosition++] = new GenericStack(CraftingTestNetwork.key(entry.getKey()), entry.getLongValue());
                    }
                    exactInputs.add(net.input(1, variants));
                }
                inputs = exactInputs.toArray(IPatternDetails.IInput[]::new);
            }
            var outputs = new JsonArray();
            for (var o : p.getAsJsonArray("outputs")) outputs.add(o);
            if (p.has("returns")) for (var r : p.getAsJsonArray("returns")) outputs.add(r);
            var pattern = net.pattern("snapshot_pattern_" + i, inputs, pairs(outputs));
            pattern.staticExecution = true;
            net.priority(pattern, p.get("priority").getAsInt());
            indices.put(pattern, i);
        }
        return net;
    }

    AEKey keyFor(JsonObject stack) throws Exception {
        return CraftingTestNetwork.key(name(stack));
    }

    ObjectArrayList<IPatternDetails> patternsByIndex() {
        var result = new ObjectArrayList<IPatternDetails>(indices.size());
        for (var iterator = Reference2IntMaps.fastIterator(indices); iterator.hasNext(); ) {
            result.add(iterator.next().getKey());
        }
        result.sort(Comparator.comparingInt(indices::getInt));
        return result;
    }

    JsonObject verifiedPlan(CraftingPlan plan, CraftingCalculation calculation, CraftingTestNetwork net) {
        this.lastCalculation = calculation;
        return plan(plan, 0, net);
    }

    @Test
    void calculateSnapshot() throws Exception {
        long start = System.nanoTime();
        var input = Path.of(System.getenv("AE2_SNAPSHOT_INPUT"));
        var output = Path.of(System.getenv().getOrDefault("AE2_SNAPSHOT_OUTPUT",
            "build/reports/crafting-snapshot/plansnapshot_tds_result.json"));
        byte[] bytes = Files.readAllBytes(input);
        var dataset = new JsonParser().parse(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        var result = new JsonObject();
        result.addProperty("sourceSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
        result.addProperty("semantics", "Exact id/meta/parsed-NBT keys; exported returns are additional per-craft outputs, including reusable catalysts; exported rawSlots/substitutes are input alternatives; other inputs are condensed with unit templates and quantity multipliers. No unexported mod mechanics inferred. Equal-priority recipes retain dataset order. Duplicate stock rows summed exactly. patternIndex is zero-based.");
        int originalCacheSize = AEConfig.CRAFTING.memoizationCacheSize;
        if (System.getenv("AE2_SNAPSHOT_CACHE_SIZE") != null) AEConfig.CRAFTING.memoizationCacheSize =
            Integer.parseInt(System.getenv("AE2_SNAPSHOT_CACHE_SIZE"));
        var net = loadFixture(dataset);
        var stock = dataset.getAsJsonArray("stock");
        var patterns = dataset.getAsJsonArray("patterns");
        var root = dataset.getAsJsonObject("root");
        var rootKey = CraftingTestNetwork.key(name(root));
        result.addProperty("fixtureElapsedMillis", (System.nanoTime() - start) / 1e6);
        result.addProperty("stockRows", stock.size());
        result.addProperty("patternCount", patterns.size());
        int originalLimit = AEConfig.CRAFTING.craftingCalculationLimitSeconds;
        AEConfig.CRAFTING.craftingCalculationLimitSeconds = Integer.parseInt(
            System.getenv().getOrDefault("AE2_SNAPSHOT_LIMIT_SECONDS", "30"));
        result.addProperty("calculationLimitSeconds", AEConfig.CRAFTING.craftingCalculationLimitSeconds);
        result.addProperty("memoizationCacheSize", AEConfig.CRAFTING.memoizationCacheSize);
        result.addProperty("javaVersion", System.getProperty("java.version"));
        result.addProperty("maxHeapBytes", Runtime.getRuntime().maxMemory());
        result.addProperty("pausingInterval", AEConfig.CRAFTING.craftingCalculationPausingInterval);
        result.addProperty("recursiveReserveAmount", net.grid().getCraftingService().getRecursiveIngredientReserveAmount());
        result.addProperty("timingMode", "1".equals(System.getenv("AE2_SNAPSHOT_DIRECT"))
            ? "direct-computePlan-plus-repairPlan" : "service-with-tick-driving");
        JsonObject cold = null;
        boolean graphOnly = "1".equals(System.getenv("AE2_SNAPSHOT_GRAPH_ONLY"));
        start = System.nanoTime();
        try {
            if (graphOnly) {
                result.addProperty("status", "graph_inspected");
            } else {
                var plan = calculate(net, rootKey, root.get("count").getAsLong());
                cold = plan(plan, System.nanoTime() - start, net);
                result.add("cold", cold);
                start = System.nanoTime();
                var warmPlan = calculate(net, rootKey, root.get("count").getAsLong());
                result.add("warm", plan(warmPlan, System.nanoTime() - start, net));
                result.addProperty("status", "computed");
            }
        } catch (Throwable failure) {
            result.addProperty("status", "failed");
            result.addProperty("failureElapsedMillis", (System.nanoTime() - start) / 1e6);
            var trace = new StringWriter();
            failure.printStackTrace(new PrintWriter(trace));
            result.addProperty("failure", trace.toString());
        } finally {
            AEConfig.CRAFTING.craftingCalculationLimitSeconds = originalLimit;
            AEConfig.CRAFTING.memoizationCacheSize = originalCacheSize;
        }
        result.add("progressSamples", samples);
        if (lastCalculation != null) result.add("finalRuntimeDiagnostics", runtimeDiagnostics(lastCalculation));
        var cachedGraph = net.cachedGraph(name(root));
        if (graphOnly) {
            int previousInterval = AEConfig.CRAFTING.craftingCalculationPausingInterval;
            AEConfig.CRAFTING.craftingCalculationPausingInterval = Integer.MAX_VALUE;
            try {
                cachedGraph = new GraphBuilder(net.calculation(rootKey,
                    root.get("count").getAsLong())).buildGraph(rootKey, root.get("count").getAsLong());
            } finally {
                AEConfig.CRAFTING.craftingCalculationPausingInterval = previousInterval;
            }
        }
        if (cachedGraph != null) {
            var graph = new JsonObject();
            graph.addProperty("nodes", cachedGraph.getNodeCount());
            graph.addProperty("edges", cachedGraph.getEdgeCount());
            graph.addProperty("requiresLegacyFallback", cachedGraph.requiresLegacyFallback());
            graph.addProperty("hasRecursion", cachedGraph.hasRecursion());
            graph.addProperty("hasAlternatives", cachedGraph.hasAlternatives());
            var localUnits = new JsonArray();
            for (var node : cachedGraph.getAllNodes()) {
                if (!node.isLocalUnit()) continue;
                var n = stack(node.getWhat(), 0);
                n.addProperty("patternIndex", indices.getInt(node.getPattern()));
                n.addProperty("reason", node.getLocalReason());
                var candidates = new JsonArray();
                for (var p : node.getPatternCandidates()) candidates.add(indices.getInt(p));
                n.add("patternCandidates", candidates);
                localUnits.add(n);
            }
            graph.add("localUnits", localUnits);
            var components = new JsonArray();
            for (var component : cachedGraph.getTopology().getComponents()) {
                if (!component.cyclic()) continue;
                var c = new JsonObject();
                c.addProperty("id", component.id());
                var nodes = new JsonArray();
                for (var node : component.nodes()) {
                    var n = stack(node.getWhat(), node.getDemandAmount());
                    n.addProperty("patternIndex", indices.getInt(node.getPattern()));
                    n.addProperty("kind", node.getKind().toString());
                    n.addProperty("localReason", node.getLocalReason());
                    nodes.add(n);
                }
                c.add("nodes", nodes);
                components.add(c);
            }
            graph.add("cyclicComponents", components);
            result.add("graph", graph);
        }
        var keyMapping = new JsonObject();
        for (var iterator = Object2ObjectMaps.fastIterator(stacks); iterator.hasNext(); ) {
            var entry = iterator.next();
            var key = entry.getKey().toString();
            if (keyMapping.has(key)) throw new IllegalStateException("Duplicate key label: " + key);
            keyMapping.add(key, entry.getValue());
        }
        result.add("keyMapping", keyMapping);
        dataset.add("planning", result);
        Files.createDirectories(output.toAbsolutePath().getParent());
        try (var writer = Files.newBufferedWriter(output, StandardCharsets.UTF_8)) {
            new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(dataset, writer);
        }
        System.out.println("Snapshot result: " + output.toAbsolutePath());
        System.out.println(result.get("status") + "; cold=" + (cold == null ? "failed" : cold.get("elapsedMillis")));
        if (!graphOnly) {
            assertEquals("computed", result.get("status").getAsString(), () -> result.get("failure").toString());
            assertTrue(cold.get("replayPassed").getAsBoolean(), "cold replay: " + cold.get("replayFailure"));
            assertTrue(result.getAsJsonObject("warm").get("replayPassed").getAsBoolean(), "warm replay failed");
        }
    }

    private record Identity(String id, int meta, NBTTagCompound nbt) {
    }
}

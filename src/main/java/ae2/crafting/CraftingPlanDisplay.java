package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.crafting.graph.CraftingGraphDisplaySnapshot;
import ae2.integration.data.CraftingGraphDisplayTreeConverter;
import ae2.integration.data.CraftingPlanTree;
import ae2.integration.data.CraftingTreeCycles;
import ae2.integration.data.LiteCraftTreeNode;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

public final class CraftingPlanDisplay {
    private static final VarHandle THREAD_IDS;
    private static final VarHandle TREE;
    private static volatile int threadIds;

    static {
        try {
            var lookup = MethodHandles.lookup();
            THREAD_IDS = lookup.findStaticVarHandle(CraftingPlanDisplay.class, "threadIds", int.class);
            TREE = lookup.findVarHandle(CraftingPlanDisplay.class, "tree", CompletableFuture.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final GenericStack output;
    private final Object2LongMap<IPatternDetails> patternTimes;
    private final KeyCounter usedItems;
    private final KeyCounter emittedItems;
    private final KeyCounter missingItems;
    private final @Nullable CraftingTreeNode legacyTree;
    private final @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder;
    private final CraftingAttemptMetrics attemptMetrics;
    private final @Nullable CraftingCalculation calculation;
    private final Map<IPatternDetails, KeyCounter> inputAllocations;
    private final Map<IPatternDetails, KeyCounter> remainderAllocations;
    @SuppressWarnings("unused")
    private volatile @Nullable CompletableFuture<LiteCraftTreeNode> tree;

    public CraftingPlanDisplay(GenericStack output, Object2LongMap<IPatternDetails> patternTimes,
                               KeyCounter usedItems, KeyCounter missingItems,
                               @Nullable CraftingTreeNode legacyTree,
                               @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder,
                               CraftingAttemptMetrics attemptMetrics,
                               @Nullable CraftingCalculation calculation) {
        this(output, patternTimes, usedItems, new KeyCounter(), missingItems, legacyTree, graphDisplayBuilder,
            attemptMetrics, calculation, Map.of(), Map.of());
    }

    public CraftingPlanDisplay(GenericStack output, Object2LongMap<IPatternDetails> patternTimes,
                               KeyCounter usedItems, KeyCounter emittedItems, KeyCounter missingItems,
                               @Nullable CraftingTreeNode legacyTree,
                               @Nullable CraftingGraphDisplaySnapshot.Builder graphDisplayBuilder,
                               CraftingAttemptMetrics attemptMetrics, @Nullable CraftingCalculation calculation,
                               Map<IPatternDetails, KeyCounter> inputAllocations,
                               Map<IPatternDetails, KeyCounter> remainderAllocations) {
        this.output = output;
        this.patternTimes = patternTimes;
        this.usedItems = usedItems;
        this.emittedItems = emittedItems;
        this.missingItems = missingItems;
        this.legacyTree = legacyTree;
        this.graphDisplayBuilder = graphDisplayBuilder;
        this.attemptMetrics = attemptMetrics;
        this.calculation = calculation;
        this.inputAllocations = inputAllocations;
        this.remainderAllocations = remainderAllocations;
    }

    public CompletableFuture<LiteCraftTreeNode> requestTree() {
        var current = this.tree;
        if (current != null) return current;

        var created = new CompletableFuture<LiteCraftTreeNode>();
        if (!TREE.compareAndSet(this, null, created)) return this.tree;
        try {
            var machines = calculation == null ? null
                : CraftingTreeProcess.snapshotMachines(calculation.craftingService, patternTimes);
            ExecutorHolder.INSTANCE.execute(() -> {
                try {
                    created.complete(materialize(machines));
                } catch (RuntimeException failure) {
                    created.completeExceptionally(failure);
                }
            });
        } catch (RuntimeException failure) {
            created.completeExceptionally(failure);
        }
        return created;
    }

    private LiteCraftTreeNode materialize(@Nullable Function<IPatternDetails, CraftingTreeProcess.MachineInfo> machines) {
        long start = System.nanoTime();
        try {
            if (machines != null) {
                return CraftingPlanTree.buildWithMachines(output, patternTimes, usedItems, emittedItems, missingItems, machines,
                    inputAllocations, remainderAllocations);
            }
            var builder = this.graphDisplayBuilder;
            if (builder != null) {
                return CraftingTreeCycles.annotate(CraftingGraphDisplayTreeConverter.toLiteTree(
                    builder.build(), output.amount(), missingItems));
            }
            if (legacyTree != null) {
                var allocator = new LiteCraftTreeNode.PatternTimesAllocator(patternTimes, usedItems, missingItems);
                var root = LiteCraftTreeNode.of(legacyTree, null, output.amount(), allocator);
                // A repaired plan can craft more than the tree requested, see CraftingPlan#withContents
                var withUnshown = allocator.withUnshownCrafts();
                if (withUnshown != null) {
                    root = LiteCraftTreeNode.of(legacyTree, null, output.amount(), withUnshown);
                }
                return CraftingTreeCycles.annotate(root);
            }
            throw new IllegalStateException("Crafting plan has no display source");
        } finally {
            attemptMetrics.recordDisplayMaterialization(System.nanoTime() - start);
        }
    }

    private static final class ExecutorHolder {
        private static final ThreadPoolExecutor INSTANCE = new ThreadPoolExecutor(
            1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(8), task -> {
            var thread = new Thread(task, "AE2 Crafting Tree Display " + ((int) THREAD_IDS.getAndAdd(1) + 1));
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }
}

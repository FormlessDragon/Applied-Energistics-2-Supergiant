package ae2.me.service.helpers;

import ae2.crafting.planning.PlanningSlice;
import ae2.crafting.planning.StaticRecipe;
import ae2.crafting.planning.SnapshotTrace.Step;
import ae2.crafting.planning.SnapshotTrace.WritePhase;
import it.unimi.dsi.fastutil.objects.ObjectSets;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.storage.AEKeyFilter;
import ae2.core.AELog;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.RandomAccess;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Keeps track of the crafting patterns in the network, and related information.
 */
public class NetworkCraftingProviders {
    private final Object lock = new Object();
    private final Thread ownerThread = Thread.currentThread();
    private final Object network;
    private final Executor indexExecutor;
    /**
     * Tracks state for crafting providers that may be provided without a grid node, such as by other grid services.
     */
    private final Reference2ObjectMap<ICraftingProvider, ProviderState> globalProviders = new Reference2ObjectLinkedOpenHashMap<>();
    /**
     * Tracks the provider state for each grid node that provides auto-crafting to the network.
     */
    private final Reference2ObjectMap<IGridNode, ProviderState> craftingProviders = new Reference2ObjectLinkedOpenHashMap<>();
    private final Object2ObjectMap<IPatternDetails, MediumEntry> craftingMethods = new Object2ObjectOpenHashMap<>();
    private Index index = new Index();
    private final Object2IntOpenHashMap<AEKey> emitableItems = new Object2IntOpenHashMap<>();
    private final Long2ReferenceOpenHashMap<IGridNode> sourceNodes = new Long2ReferenceOpenHashMap<>();
    private final ReferenceLinkedOpenHashSet<IGridNode> deferredNodes = new ReferenceLinkedOpenHashSet<>();
    private final ReferenceLinkedOpenHashSet<ICraftingProvider> deferredProviders = new ReferenceLinkedOpenHashSet<>();
    private final Reference2ObjectLinkedOpenHashMap<Object, Runnable> deferredRebuilds = new Reference2ObjectLinkedOpenHashMap<>();
    private volatile boolean initialized;
    private boolean initializing;
    private boolean collecting;
    private long registrationsRevision;
    private volatile Set<AEKey> craftableKeysSnapshot = Set.of();
    private volatile Set<AEKey> emittableKeysSnapshot = Set.of();
    private boolean keySnapshotsDirty;
    private volatile long revision;
    private long nextProviderOrder = 0;
    private int batchDepth;
    private boolean batchModified;
    private ObjectSet<AEKey> changedStarmapOutputs;

    /** Resolve the worker entry point and index types before the first server slice. */
    public static void initializeRuntime() {
        CompletableFuture.runAsync(() -> {
            var lookup = java.lang.invoke.MethodHandles.lookup();
            try {
                for (var type : List.of(InitialIndex.class, Index.class, ProviderHandle.class, OutputPages.class,
                        CraftableFuzzyIndex.class, Publication.class, Candidates.class, Symbols.class, Step.class)) {
                    lookup.ensureInitialized(type);
                }
            } catch (IllegalAccessException error) {
                throw new ExceptionInInitializerError(error);
            }
        }, ForkJoinPool.commonPool()).join();
    }

    public NetworkCraftingProviders() {
        this("standalone pattern registry");
    }

    public NetworkCraftingProviders(Object network) {
        this(network, ForkJoinPool.commonPool());
    }

    NetworkCraftingProviders(Object network, Executor indexExecutor) {
        this.indexExecutor = Objects.requireNonNull(indexExecutor);
        this.network = Objects.requireNonNull(network);
        this.emitableItems.defaultReturnValue(0);
    }

    /**
     * Initializes the index on its owning server thread, before any asynchronous calculation can read it.
     */
    public void ensureInitialized() {
        while (!initialized) {
            var slice = new PlanningSlice(Integer.MAX_VALUE, Long.MAX_VALUE, () -> false);
            if (advanceInitialization(slice)) return;
        }
    }

    private long observedRevision = -1, failedRevision = -1;
    private PlanningSlice.Forecast backgroundForecast;
    private long backgroundCpu, backgroundWall, longestBackground;
    private int backgroundSlices;
    private final java.util.concurrent.atomic.AtomicLong writerCpu = new java.util.concurrent.atomic.AtomicLong();

    /** Cumulative work, including any superseded generations. CPU is negative when unavailable. */
    public record IndexCost(int slices, long wall, long longest, long ownerCpu, long writerCpu) {}

    public IndexCost initialIndexCost() {
        return new IndexCost(backgroundSlices, backgroundWall, longestBackground, backgroundCpu, writerCpu.get());
    }

    private static final java.lang.management.ThreadMXBean THREADS =
        java.lang.management.ManagementFactory.getThreadMXBean();

    private static long cpu() {
        return THREADS.isCurrentThreadCpuTimeSupported() ? THREADS.getCurrentThreadCpuTime() : -1;
    }

    /** Wait for two matching owner observations. A failed generation retries only on demand or mutation. */
    public void prepareStable(long deadline, int operations) {
        if (initialized || batchDepth != 0 || failedRevision == registrationsRevision
                || craftingProviders.isEmpty() && globalProviders.isEmpty()) return;
        if (observedRevision != registrationsRevision) {
            observedRevision = registrationsRevision;
            return;
        }
        var cursor = pending;
        if (cursor != null && cursor.complete && !cursor.writes.isDone()) return;
        long start = System.nanoTime();
        if (start >= deadline || operations <= 0) return;
        long before = cpu();
        try {
            if (backgroundForecast == null) backgroundForecast = new PlanningSlice.Forecast();
            advanceInitialization(new PlanningSlice(operations, deadline, () -> false, backgroundForecast));
        } catch (RuntimeException failure) {
            // advanceInitialization logs the provider failure and discards all partial state.
            failedRevision = registrationsRevision;
        } finally {
            long after = cpu();
            long duration = System.nanoTime() - start;
            backgroundSlices++;
            backgroundWall += duration;
            longestBackground = Math.max(longestBackground, duration);
            backgroundCpu = before < 0 || after < before || backgroundCpu < 0 ? -1 : backgroundCpu + after - before;
            if (initialized || failedRevision == registrationsRevision) backgroundForecast = null;
        }
    }

    private volatile InitialIndex pending;
    private CompletableFuture<Void> publishedWrites;

    /** A shared cursor keeps provider reads on the owning thread and hides incomplete indexes. */
    public boolean advanceInitialization(PlanningSlice slice) {
        if (initialized) return true;
        if (Thread.currentThread() != ownerThread)
            throw initializationFailure("Uninitialized pattern index read from a worker thread");
        if (initializing) {
            registrationsRevision++;
            throw initializationFailure("Reentrant pattern index initialization");
        }
        initializing = true;
        try {
            slice.beginIndex();
            var cursor = pending;
            if (cursor == null) {
                if (initialized) return true;
                pending = cursor = new InitialIndex();
            }
            while (cursor.complete || cursor.take(slice)) {
                if (!cursor.complete) slice.label(cursor.step());
                boolean complete = cursor.complete || cursor.advance(slice);
                if (cursor.version != registrationsRevision)
                    throw initializationFailure("Provider registrations changed during initialization");
                if (complete) {
                    cursor.complete = true;
                    if (!cursor.finish(slice)) return false;
                    synchronized (lock) {
                        if (!initialized) publishInitial(cursor);
                    }
                    return true;
                }
            }
            return false;
        } catch (RuntimeException | Error failure) {
            discardIndex();
            AELog.error(failure, "Failed to initialize pattern index for network " + network);
            throw failure;
        } finally {
            initializing = false;
            slice.finishIndex();
        }
    }

    /** The detached writer and the owner may race to commit the same completed generation. */
    private void publishInitial(InitialIndex cursor) {
        if (pending != cursor || !cursor.complete || !cursor.writes.isDone())
            throw initializationFailure("Incomplete provider generation");
        cursor.writes.join();
        if (!craftingMethods.isEmpty() || !emitableItems.isEmpty()) markModified();
        publishedWrites = cursor.writes;
        initialized = true;
        pending = null;
    }

    /** Publish only the generation captured by this request. A replaced index must be read by the owner. */
    public Publication publishCompleted(CompletableFuture<Void> writes, AEKey root) {
        synchronized (lock) {
            if (initialized && publishedWrites == writes) return publication(root);
            var cursor = pending;
            if (cursor == null || cursor.writes != writes || !writes.isDone() || !cursor.complete) return null;
            publishInitial(cursor);
            return publication(root);
        }
    }

    private void discardIndex() {
        if (pending == null) return;
        for (var registration : craftingProviders.values()) registration.reset();
        for (var registration : globalProviders.values()) registration.reset();
        pending = null;
        craftingMethods.clear();
        index = new Index();
        emitableItems.clear();
        changedStarmapOutputs = null;
    }

    /** Merge both registration streams by order. Each step opens one provider or mounts one entry. */
    private final class InitialIndex {
        final long version = registrationsRevision;
        final Iterator<ProviderState> nodes = craftingProviders.values().iterator();
        final Iterator<ProviderState> globals = globalProviders.values().iterator();
        ProviderState node = nodes.hasNext() ? nodes.next() : null;
        ProviderState global = globals.hasNext() ? globals.next() : null;
        ProviderState current;
        List<? extends IPatternDetails> available;
        Iterator<? extends IPatternDetails> patterns;
        Iterator<AEKey> emitters;
        int occurrence;
        boolean complete, hasReadable, terminal;
        final Index target = index;
        private static final int PAGE = 256;
        private ProviderHandle[] batch;
        private int count;
        private CompletableFuture<Void> writes = CompletableFuture.completedFuture(null);

        /** Only detached handles enter this chain. A discarded generation cannot modify the live index. */
        private void flush(PlanningSlice slice) {
            if (count == 0) return;
            var items = batch;
            int end = count;
            var grant = slice.indexWorker();
            writes = writes.thenRunAsync(() -> {
                long before = cpu();
                grant.beginIndex();
                try {
                    for (int i = 0; i < end; i++) target.write(items[i], grant);
                } finally {
                    grant.finishIndex();
                    long after = cpu();
                    if (before < 0 || after < before) writerCpu.set(-1);
                    else writerCpu.updateAndGet(total -> total < 0 ? -1 : total + (after - before));
                }
            }, indexExecutor);
            count = 0;
            batch = null;
        }

        boolean finish(PlanningSlice slice) {
            flush(slice);
            if (!writes.isDone() && slice.deadline() != Long.MAX_VALUE && batchDepth == 0) {
                if (hasReadable) slice.awaitIndex(writes);
                return false;
            }
            writes.join();
            return true;
        }

        boolean take(PlanningSlice slice) {
            if (current == null || emitters != null) return slice.take(step());
            int left = current.patterns.length - occurrence;
            return slice.takePattern(terminal ? left : Integer.MAX_VALUE, count + 1 == PAGE || terminal && left == 1);
        }

        Step step() {
            return current == null ? Step.INDEX_PROVIDER : emitters != null ? Step.INDEX_EMITTER : Step.INDEX_PATTERN;
        }

        boolean advance(PlanningSlice slice) {
            if (current == null) {
                if (node == null && global == null) return true;
                current = global == null || node != null && node.order < global.order ? node : global;
                terminal = node == current ? global == null && !nodes.hasNext()
                    : node == null && !globals.hasNext();
                available = current.provider.getAvailablePatterns();
                patterns = available instanceof RandomAccess ? null : available.iterator();
                var emitted = current.provider.getEmitableItems();
                emitters = emitted.isEmpty() ? null : emitted.iterator();
                current.prepare(emitted.size());
                current.patterns = new ProviderHandle[available.size()];
                occurrence = 0;
            } else if (emitters != null) {
                var key = emitters.next();
                if (current.emitableItems.add(key)) emitableItems.addTo(key, 1);
            } else {
                var pattern = patterns == null ? available.get(occurrence) : patterns.next();
                current.capturePattern(occurrence, pattern, null);
                var handle = current.patterns[occurrence++];
                hasReadable |= handle.snapshotReadable;
                if (slice.deadline() == Long.MAX_VALUE && writes.isDone() && count == 0) {
                    writes.join();
                    addPattern(handle, slice);
                } else {
                    outputChanged(handle.primaryOutput);
                    addMedium(handle, slice);
                    if (batch == null) batch = new ProviderHandle[PAGE];
                    batch[count++] = handle;
                    if (count == PAGE) flush(slice);
                }
            }
            if (emitters != null && !emitters.hasNext()) emitters = null;
            if (emitters != null || occurrence < current.patterns.length) return false;
            if (available.size() != occurrence || patterns != null && patterns.hasNext())
                throw initializationFailure("Changed provider size during indexing");
            if (current == node) node = nodes.hasNext() ? nodes.next() : null;
            else global = globals.hasNext() ? globals.next() : null;
            current = null;
            available = null;
            patterns = null;
            return node == null && global == null;
        }
    }

    private IllegalStateException initializationFailure(String message) {
        AELog.error("%s: %s", message, this.network);
        return new IllegalStateException(message + ": " + this.network);
    }

    private ProviderState register(ICraftingProvider provider) {
        this.registrationsRevision++;
        return initialized ? captureProvider(provider, null) : new ProviderState(provider, nextProviderOrder++);
    }

    private void putNodeRegistration(IGridNode node, ProviderState state) {
        craftingProviders.put(node, state);
        sourceNodes.put(state.order, node);
    }

    public void addProvider(IGridNode node) {
        beginMutation();
        var provider = node.getService(ICraftingProvider.class);
        if (provider != null) {
            synchronized (lock) {
                if (craftingProviders.containsKey(node)) {
                    throw new IllegalArgumentException("Duplicate crafting provider registration for node " + node);
                }
            }

            var state = register(provider);
            synchronized (lock) {
                if (craftingProviders.containsKey(node)) {
                    throw new IllegalArgumentException("Duplicate crafting provider registration for node " + node);
                }
                if (state.patterns != null) {
                    state.mount(this);
                }
                putNodeRegistration(node, state);
                if (state.hasContents()) {
                    markModified();
                }
            }
        }
    }

    public void addProvider(ICraftingProvider provider) {
        beginMutation();
        synchronized (lock) {
            ensureGlobalProviderIsNotRegistered(provider);
        }

        var state = register(provider);
        synchronized (lock) {
            ensureGlobalProviderIsNotRegistered(provider);
            if (state.patterns != null) {
                state.mount(this);
            }
            globalProviders.put(provider, state);
            if (state.hasContents()) {
                markModified();
            }
        }
    }

    private void ensureGlobalProviderIsNotRegistered(ICraftingProvider provider) {
        if (globalProviders.containsKey(provider)) {
            throw new IllegalArgumentException("Duplicate crafting provider registration for " + provider);
        }
    }

    public void removeProvider(IGridNode node) {
        beginMutation();
        synchronized (lock) {
            deferredNodes.remove(node);
            var state = craftingProviders.remove(node);
            if (state != null) {
                sourceNodes.remove(state.order);
                this.registrationsRevision++;
                if (state.patterns != null) {
                    state.unmount(this);
                }
                if (state.hasContents()) {
                    markModified();
                }
            }
        }
    }

    public void removeProvider(ICraftingProvider provider) {
        beginMutation();
        synchronized (lock) {
            deferredProviders.remove(provider);
            var state = this.globalProviders.remove(provider);
            if (state != null) {
                this.registrationsRevision++;
                if (state.patterns != null) {
                    state.unmount(this);
                }
                if (state.hasContents()) {
                    markModified();
                }
            }
        }
    }

    /**
     * Refreshes one registration only when its captured contents changed.
     */
    public void refreshProvider(IGridNode node) {
        beginMutation();
        if (batchDepth > 0) {
            deferredNodes.add(node);
            return;
        }
        refreshNodeNow(node);
    }

    private void refreshNodeNow(IGridNode node) {
        var provider = node.getService(ICraftingProvider.class);
        if (provider == null) {
            removeProvider(node);
            return;
        }
        if (!this.initialized) {
            synchronized (lock) {
                var previous = this.craftingProviders.get(node);
                putNodeRegistration(node, new ProviderState(provider,
                    previous == null ? nextProviderOrder++ : previous.order));
                this.registrationsRevision++;
            }
            return;
        }
        var captured = captureProvider(provider, craftingProviders.get(node));
        synchronized (lock) {
            publishProvider(node, provider, captured);
        }
    }

    /**
     * Pure revision query; never initializes or reads providers.
     */
    public long getCraftablesRevision() {
        return this.revision;
    }

    /**
     * Refreshes an existing global provider while preserving an unchanged registration.
     */
    public void refreshProvider(ICraftingProvider provider) {
        beginMutation();
        if (batchDepth > 0) {
            deferredProviders.add(provider);
            return;
        }
        refreshGlobalNow(provider);
    }

    private void refreshGlobalNow(ICraftingProvider provider) {
        if (!this.initialized) {
            synchronized (lock) {
                this.globalProviders.computeIfAbsent(provider,
                    ignored -> new ProviderState(provider, nextProviderOrder++));
                this.registrationsRevision++;
            }
            return;
        }
        var captured = captureProvider(provider, globalProviders.get(provider));
        synchronized (lock) {
            publishProvider(null, provider, captured);
        }
    }

    private void publishProvider(@Nullable IGridNode node, ICraftingProvider provider, ProviderState captured) {
        var previous = node == null ? globalProviders.get(provider) : craftingProviders.get(node);
        if (previous == captured) return;
        captured.replace(this, previous);
        if (node == null) globalProviders.put(provider, captured);
        else putNodeRegistration(node, captured);
        if (captured.hasContents() || previous != null && previous.hasContents()) markModified();
    }

    public Set<AEKey> getCraftables(AEKeyFilter filter) {
        ensureInitialized();
        Set<AEKey> craftableKeys;
        Set<AEKey> emittableKeys;
        synchronized (lock) {
            refreshKeySnapshots();
            craftableKeys = this.craftableKeysSnapshot;
            emittableKeys = this.emittableKeysSnapshot;
        }

        var result = new ObjectOpenHashSet<AEKey>();
        for (var stack : craftableKeys) {
            if (filter.matches(stack)) {
                result.add(stack);
            }
        }
        for (var stack : emittableKeys) {
            if (filter.matches(stack)) {
                result.add(stack);
            }
        }
        return result;
    }

    public Set<AEKey> getCraftableKeys() {
        ensureInitialized();
        synchronized (lock) {
            refreshKeySnapshots();
            return this.craftableKeysSnapshot;
        }
    }

    public Set<AEKey> getEmittableKeys() {
        ensureInitialized();
        synchronized (lock) {
            refreshKeySnapshots();
            return this.emittableKeysSnapshot;
        }
    }

    public boolean isKnownPattern(AEItemKey patternDefinition) {
        ensureInitialized();
        synchronized (lock) {
            return index.knownPatternDefinitions.containsKey(patternDefinition);
        }
    }

    public @Nullable IPatternDetails findPatternDefinition(AEItemKey definition) {
        ensureInitialized();
        synchronized (lock) {
            var first = index.knownPatternDefinitions.get(definition);
            return first == null ? null : first.pattern;
        }
    }

    /** Stable dependency symbols are scoped to one published provider generation. */
    private static final class Symbols {
        final Object token = new Object();
        final Object2IntOpenHashMap<AEKey> ids = new Object2IntOpenHashMap<>();
    }

    private Symbols symbols;
    private Publication publication;

    /** Only final fields of single producers are visible to readers. Groups are opaque owner boundaries. */
    public static final class Publication {
        private final OutputPages<OutputEntry> outputs;
        private final Set<AEKey> emitters;
        private final Symbols symbols;
        public final long revision;

        private Publication(NetworkCraftingProviders network) {
            revision = network.revision;
            outputs = network.index.craftableItems.pin();
            emitters = Set.copyOf(network.emitableItems.keySet());
            if (network.symbols == null) network.symbols = new Symbols();
            symbols = network.symbols;
        }

        /** A missing producer is a leaf. An unsafe producer requires continuation on the owner. */
        public boolean read(AEKey key, Candidates result) {
            var entry = outputs.get(key);
            if (emitters.contains(key) || entry != null && !eligible(entry)) return false;
            result.symbols = symbols;
            result.source = (ProviderHandle) entry;
            result.patterns = entry == null ? List.of() : entry.candidates();
            result.emitter = false;
            return true;
        }

        private static boolean eligible(OutputEntry entry) {
            return entry instanceof ProviderHandle handle && handle.snapshotReadable;
        }
    }

    public @Nullable Publication publication(AEKey root) {
        synchronized (lock) {
            if (!initialized || !Publication.eligible(index.craftableItems.get(root)) || emitableItems.containsKey(root))
                return null;
            if (publication == null) publication = new Publication(this);
            return publication;
        }
    }

    public static final class Candidates {
        private Symbols symbols;

        public Object generation() { return symbols.token; }

        public int symbol(AEKey key) {
            synchronized (symbols) {
                int id = symbols.ids.size();
                int existing = symbols.ids.putIfAbsent(key, id + 1);
                return existing == 0 ? id : existing - 1;
            }
        }

        public List<IPatternDetails> patterns;
        public boolean emitter;
        private ProviderHandle source;

        public boolean owns(IPatternDetails pattern) {
            return source != null && source.pattern == pattern;
        }

        public @Nullable StaticRecipe recipe(IPatternDetails pattern) {
            if (!owns(pattern)) return null;
            var recipe = source.recipe;
            return recipe != null && recipe.generation() == generation() ? recipe : null;
        }

        public void publish(StaticRecipe recipe) {
            if (!owns(recipe.pattern()) || !source.primaryOutput.equals(recipe.output().what()))
                throw new IllegalStateException("Recipe does not belong to this provider slot");
            source.recipe = recipe;
        }
    }

    /** Read both properties from the same registration revision under one lock. */
    public boolean prepareCandidates(AEKey key, Candidates result) {
        synchronized (lock) {
            if (!initialized) throw initializationFailure("Candidate read before publication");
            var group = index.craftableItems.get(key);
            if (group instanceof PatternsForKey multiple && !multiple.prepare()) return false;
            if (symbols == null) symbols = new Symbols();
            result.symbols = symbols;
            result.source = group instanceof ProviderHandle single ? single : null;
            result.patterns = group == null ? List.of() : group.candidates();
            result.emitter = emitableItems.containsKey(key);
            return true;
        }
    }

    public Collection<IPatternDetails> getCraftingFor(AEKey whatToCraft) {
        ensureInitialized();
        synchronized (lock) {
            var patterns = this.index.craftableItems.get(whatToCraft);
            if (patterns != null) {
                return patterns.candidates();
            }
            return ObjectLists.emptyList();
        }
    }

    @Nullable
    public AEKey getFuzzyCraftable(AEKey whatToCraft, AEKeyFilter filter) {
        ensureInitialized();
        List<AEKey> candidates;
        synchronized (lock) {
            candidates = index.fuzzyIndex.snapshot(whatToCraft);
        }
        for (var fuzzy : candidates) {
            if (fuzzy.fuzzyEquals(whatToCraft, ae2.api.config.FuzzyMode.IGNORE_ALL) && filter.matches(fuzzy)) {
                return fuzzy;
            }
        }
        return null;
    }

    public boolean canEmitFor(AEKey someItem) {
        ensureInitialized();
        synchronized (lock) {
            return this.emitableItems.containsKey(someItem);
        }
    }

    public Iterable<ICraftingProvider> getMediums(IPatternDetails key) {
        ensureInitialized();
        synchronized (lock) {
            var mediumList = this.craftingMethods.get(key);
            if (mediumList == null) return ObjectLists.emptyList();
            if (mediumList instanceof CraftingProviderList list) return list;
            // Live iterators must observe removals made from provider callbacks.
            var live = new CraftingProviderList();
            live.add(mediumList.first());
            craftingMethods.put(key, live);
            return live;
        }
    }

    public List<ICraftingProvider> getMediumsSnapshot(IPatternDetails key) {
        ensureInitialized();
        synchronized (lock) {
            var mediumList = this.craftingMethods.get(key);
            return mediumList == null ? List.of() : mediumList.snapshot();
        }
    }

    /**
     * Counts matching pattern occurrences per registered node owner. A single provider object can supply
     * several distinct nodes and can also be registered globally without a node.
     */
    public Reference2IntMap<Object> getSourceCounts(IPatternDetails pattern) {
        ensureInitialized();
        var counts = new Reference2IntOpenHashMap<>();
        synchronized (lock) {
            var list = craftingMethods.get(pattern);
            if (list != null) {
                for (var handle = list.first(); handle != null; handle = handle.next) {
                    var node = sourceNodes.get(handle.order);
                    counts.addTo(node == null ? handle.provider : node.getOwner(), 1);
                }
            }
        }
        return counts;
    }

    public boolean deferPatternRebuild(Object owner, Runnable rebuild) {
        if (batchDepth == 0) return false;
        deferredRebuilds.put(owner, rebuild);
        return true;
    }

    public <T> T batchPatternChanges(Supplier<T> action) {
        beginMutation();
        batchDepth++;
        try {
            return action.get();
        } finally {
            if (batchDepth > 1) batchDepth--;
            else finishBatch();
        }
    }

    private void finishBatch() {
        var commits = new ObjectArrayList<Runnable>();
        try {
            while (!deferredRebuilds.isEmpty()) deferredRebuilds.removeFirst().run();
            for (var node : deferredNodes) {
                var provider = node.getService(ICraftingProvider.class);
                if (provider == null || !initialized) {
                    commits.add(() -> refreshNodeNow(node));
                } else {
                    var captured = captureProvider(provider, craftingProviders.get(node));
                    commits.add(() -> publishProvider(node, provider, captured));
                }
            }
            for (var provider : deferredProviders) {
                if (!initialized) commits.add(() -> refreshGlobalNow(provider));
                else {
                    var captured = captureProvider(provider, globalProviders.get(provider));
                    commits.add(() -> publishProvider(null, provider, captured));
                }
            }
        } finally {
            deferredRebuilds.clear();
            deferredNodes.clear();
            deferredProviders.clear();
            synchronized (lock) {
                try {
                    Object[] actions = commits.elements();
                    for (int i = 0, size = commits.size(); i < size; i++) ((Runnable) actions[i]).run();
                } finally {
                    batchDepth = 0;
                    if (batchModified) {
                        batchModified = false;
                        markModified();
                    }
                }
            }
        }
    }

    /**
     * A null result requires a full snapshot. Only the grid's shared starmap index drains this set.
     */
    public ObjectSet<AEKey> takeStarmapChanges() {
        synchronized (lock) {
            var changes = changedStarmapOutputs;
            changedStarmapOutputs = new ObjectOpenHashSet<>();
            return changes;
        }
    }

    private void outputChanged(AEKey key) {
        if (changedStarmapOutputs != null && changedStarmapOutputs.add(key) && changedStarmapOutputs.size() > 8192) {
            changedStarmapOutputs = null;
        }
    }

    // Writers hold lock; volatile permits revision queries without taking that lock.
    @SuppressWarnings("NonAtomicOperationOnVolatileField")
    private void markModified() {
        publishedWrites = null;
        symbols = null;
        publication = null;
        keySnapshotsDirty = true;
        if (batchDepth > 0) batchModified = true;
        else revision = Math.incrementExact(revision);
    }

    private void refreshKeySnapshots() {
        if (!keySnapshotsDirty) {
            return;
        }
        var keys = index.craftableItems.keys();
        if (!craftableKeysSnapshot.equals(keys)
            || !emittableKeysSnapshot.equals(emitableItems.keySet())) {
            craftableKeysSnapshot = Set.copyOf(keys);
            emittableKeysSnapshot = Set.copyOf(emitableItems.keySet());
        }
        keySnapshotsDirty = false;
    }

    public long getRevision() {
        return revision;
    }

    private void beginMutation() {
        if (Thread.currentThread() != this.ownerThread) {
            throw initializationFailure("Pattern registration changed off the owning server thread");
        }
        if (!initializing && pending != null) {
            synchronized (lock) { discardIndex(); }
        }
        if (this.collecting || initializing) {
            this.registrationsRevision++;
            throw initializationFailure("Reentrant provider mutation while collecting patterns");
        }
    }

    private ProviderState captureProvider(ICraftingProvider provider, @Nullable ProviderState registration) {
        long expected = this.registrationsRevision;
        this.collecting = true;
        try {
            var result = ProviderState.capture(provider, registration,
                registration == null ? nextProviderOrder++ : registration.order);
            if (expected != this.registrationsRevision) {
                throw initializationFailure("Provider registrations changed while collecting patterns");
            }
            return result;
        } catch (RuntimeException | Error exception) {
            AELog.error(exception, "Failed to collect crafting provider for network " + this.network);
            throw exception;
        } finally {
            this.collecting = false;
        }
    }

    /** A registration owns one handle per slot, shared by the output, definition and medium indexes. */
    private static final class ProviderState {
        private final ICraftingProvider provider;
        private final long order;
        private ProviderHandle[] patterns;
        private ObjectSet<AEKey> emitableItems;
        private int priority;
        private int sharedPrefix;

        private ProviderState(ICraftingProvider provider, long order) {
            this.provider = provider;
            this.order = order;
        }

        private void reset() {
            patterns = null;
            emitableItems = null;
        }

        private void prepare(int emissions) {
            priority = provider.getPatternPriority();
            emitableItems = emissions == 0 ? ObjectSets.emptySet() : new ObjectOpenHashSet<>(emissions);
        }

        private void capturePattern(int i, IPatternDetails pattern, @Nullable ProviderHandle[] previous) {
            var prior = previous != null && i < previous.length ? previous[i] : null;
            var definition = Objects.requireNonNull(pattern.getDefinition());
            var output = Objects.requireNonNull(pattern.getPrimaryOutput().what());
            if (prior != null && prior.pattern == pattern && prior.definition.equals(definition)
                && prior.primaryOutput.equals(output)) {
                if (patterns != previous) patterns[i] = prior;
                if (i == sharedPrefix) sharedPrefix++;
            } else {
                if (patterns == previous) patterns = previous.clone();
                patterns[i] = new ProviderHandle(this, i, pattern, definition, output);
            }
        }

        private static ProviderState capture(ICraftingProvider provider, @Nullable ProviderState old, long order) {
            var state = new ProviderState(provider, order);
            var available = provider.getAvailablePatterns();
            var emitted = provider.getEmitableItems();
            state.prepare(emitted.size());
            if (!emitted.isEmpty()) state.emitableItems.addAll(emitted);
            var previous = state.canReuse(old) ? old.patterns : null;
            int size = available.size();
            state.patterns = previous != null && size == previous.length ? previous : new ProviderHandle[size];
            var iterator = available instanceof RandomAccess ? null : available.iterator();
            for (int i = 0; i < state.patterns.length; i++) {
                var pattern = iterator == null ? available.get(i) : iterator.next();
                state.capturePattern(i, pattern, previous);
            }
            return state.patterns == previous ? old : state;
        }

        private boolean canReuse(@Nullable ProviderState old) {
            return old != null && old.provider == provider && old.priority == priority
                && old.emitableItems.equals(emitableItems);
        }

        private boolean hasContents() {
            return patterns != null && (patterns.length != 0 || !emitableItems.isEmpty());
        }

        private void replace(NetworkCraftingProviders methods, @Nullable ProviderState old) {
            if (!canReuse(old)) {
                if (old != null) old.unmount(methods);
                mount(methods);
                return;
            }
            for (int i = sharedPrefix; i < Math.max(patterns.length, old.patterns.length); i++) {
                if (i < patterns.length && i < old.patterns.length && patterns[i] == old.patterns[i]) continue;
                if (i < old.patterns.length) old.removePattern(methods, i);
                if (i < patterns.length) methods.addPattern(patterns[i], null);
            }
        }

        private void mount(NetworkCraftingProviders methods) {
            for (var emitable : emitableItems) {
                methods.emitableItems.addTo(emitable, 1);
            }
            for (int i = 0; i < patterns.length; i++) methods.addPattern(patterns[i], null);
        }

        private void unmount(NetworkCraftingProviders methods) {
            for (var emitable : emitableItems) {
                if (methods.emitableItems.addTo(emitable, -1) <= 1) {
                    methods.emitableItems.removeInt(emitable);
                }
            }
            for (int i = 0; i < patterns.length; i++) removePattern(methods, i);
        }

        private void removePattern(NetworkCraftingProviders methods, int i) {
            var handle = patterns[i];
            var pattern = handle.pattern;
            methods.outputChanged(handle.primaryOutput);
            if (handle.previousDefinition != null) handle.previousDefinition.nextDefinition = handle.nextDefinition;
            else if (handle.nextDefinition == null) methods.index.knownPatternDefinitions.remove(handle.definition);
            else methods.index.knownPatternDefinitions.put(handle.definition, handle.nextDefinition);
            if (handle.nextDefinition != null) handle.nextDefinition.previousDefinition = handle.previousDefinition;
            handle.previousDefinition = handle.nextDefinition = null;

            var output = methods.index.craftableItems.get(handle.primaryOutput);
            if (output instanceof PatternsForKey group) {
                group.remove(handle);
                methods.index.fuzzyIndex.remove(handle, group.patterns.first());
                if (group.patterns.size() == 1) methods.index.craftableItems.put(handle.primaryOutput, group.patterns.first());
            } else {
                methods.index.craftableItems.remove(handle.primaryOutput);
                methods.index.fuzzyIndex.remove(handle, null);
            }

            if (methods.craftingMethods.get(pattern) instanceof CraftingProviderList list) {
                list.remove(handle);
                if (!list.isEmpty()) return;
            }
            methods.craftingMethods.remove(pattern);
        }
    }

    /** Both indexes point at the same slot until the output or the medium needs a group. */
    private void addPattern(ProviderHandle slot, @Nullable PlanningSlice slice) {
        outputChanged(slot.primaryOutput);
        addMedium(slot, slice);
        index.write(slot, slice);
    }

    /** Provider-defined equality and hashing stay on the server thread. */
    private void addMedium(ProviderHandle slot, @Nullable PlanningSlice slice) {
        if (slice != null) slice.indexPhase(WritePhase.INDEX_MEDIUM);
        var medium = craftingMethods.putIfAbsent(slot.pattern, slot);
        if (medium instanceof ProviderHandle first) {
            var list = new CraftingProviderList();
            list.add(first);
            list.add(slot);
            craftingMethods.put(slot.pattern, list);
        } else if (medium instanceof CraftingProviderList list) {
            list.add(slot);
        }

        if (slice != null) slice.indexPhase(null);
    }

    /** An unpublished generation owns its output, fuzzy and definition writes exclusively. */
    private static final class Index {
        final OutputPages<OutputEntry> craftableItems = new OutputPages<>();
        final Object2ObjectOpenHashMap<AEItemKey, ProviderHandle> knownPatternDefinitions = new Object2ObjectOpenHashMap<>();
        final CraftableFuzzyIndex fuzzyIndex = new CraftableFuzzyIndex();

        void write(ProviderHandle slot, @Nullable PlanningSlice slice) {
            if (slice != null) slice.indexPhase(WritePhase.INDEX_OUTPUT);
            var key = slot.primaryOutput;
            var output = craftableItems.putIfAbsent(key, slot);
            if (output instanceof ProviderHandle first) {
                craftableItems.put(key, new PatternsForKey(first, slot));
            } else if (output instanceof PatternsForKey group) {
                group.add(slot);
            }

            if (slice != null) slice.indexPhase(WritePhase.INDEX_FUZZY);
            if (output == null) fuzzyIndex.add(slot);

            if (slice != null) slice.indexPhase(WritePhase.INDEX_DEFINITION);
            slot.nextDefinition = knownPatternDefinitions.put(slot.definition, slot);
            if (slot.nextDefinition != null) slot.nextDefinition.previousDefinition = slot;
            if (slice != null) slice.indexPhase(null);
        }
    }

    private sealed interface OutputEntry {
        List<IPatternDetails> candidates();
    }

    private sealed interface MediumEntry {
        ProviderHandle first();
        List<ICraftingProvider> snapshot();
    }

    private static final class ProviderHandle extends CraftableFuzzyIndex.Entry implements OutputEntry, MediumEntry {
        @Override
        AEKey output() { return primaryOutput; }

        private volatile StaticRecipe recipe;
        private volatile List<IPatternDetails> candidates;
        private final boolean snapshotReadable;
        private List<ICraftingProvider> snapshot;

        @Override
        public List<IPatternDetails> candidates() {
            if (candidates == null) candidates = List.of(pattern);
            return candidates;
        }

        @Override
        public ProviderHandle first() { return this; }

        @Override
        public List<ICraftingProvider> snapshot() {
            if (snapshot == null) snapshot = List.of(provider);
            return snapshot;
        }

        private static final Comparator<ProviderHandle> ORDER = Comparator
            .comparingLong((ProviderHandle handle) -> handle.order)
            .thenComparingInt(handle -> handle.occurrence);
        private final AEItemKey definition;
        private final AEKey primaryOutput;
        private final int priority;
        private final ICraftingProvider provider;
        private final long order;
        private final int occurrence;
        private final IPatternDetails pattern;
        private ProviderHandle previousDefinition, nextDefinition;
        @Nullable
        private ProviderHandle previous;
        @Nullable
        private ProviderHandle next;

        private ProviderHandle(ProviderState state, int occurrence, IPatternDetails pattern,
                               AEItemKey definition, AEKey primaryOutput) {
            this.provider = state.provider;
            this.order = state.order;
            this.priority = state.priority;
            this.occurrence = occurrence;
            this.pattern = pattern;
            snapshotReadable = !(pattern instanceof IPatternDetails.DemandAware)
                && !(pattern instanceof ae2.api.crafting.IAssemblerPattern) && pattern.supportsSnapshotRead();
            this.definition = definition;
            this.primaryOutput = primaryOutput;
        }
    }

    /** Multiple registrations are ordered by priority and stable registration position. */
    private static final class PatternsForKey implements OutputEntry {
        private static final Comparator<ProviderHandle> ORDER = Comparator
            .comparingInt((ProviderHandle h) -> h.priority).reversed().thenComparing(ProviderHandle.ORDER);
        private final java.util.TreeSet<ProviderHandle> patterns = new java.util.TreeSet<>(ORDER);

        private PatternsForKey(ProviderHandle first, ProviderHandle second) {
            patterns.add(first);
            add(second);
        }

        private void add(ProviderHandle occurrence) {
            patterns.add(occurrence);
            invalidate();
        }

        private void remove(ProviderHandle occurrence) {
            patterns.remove(occurrence);
            invalidate();
        }

        private List<IPatternDetails> sortedPatterns = ObjectLists.emptyList();
        private boolean needsSorting = false;

        private java.util.Iterator<ProviderHandle> cursor;
        private ObjectOpenHashSet<IPatternDetails> seen;
        private ObjectArrayList<IPatternDetails> building;

        private void invalidate() {
            needsSorting = true;
            sortedPatterns = List.of();
            cursor = null;
            seen = null;
            building = null;
        }

        /** Each transition consumes at most one registration, including duplicates. */
        private boolean prepare() {
            if (!needsSorting) return true;
            if (cursor == null) {
                cursor = patterns.iterator();
                seen = new ObjectOpenHashSet<>();
                building = new ObjectArrayList<>();
            }
            var pattern = cursor.next().pattern;
            if (seen.add(pattern)) building.add(pattern);
            if (cursor.hasNext()) return false;
            sortedPatterns = ObjectLists.unmodifiable(building);
            cursor = null;
            seen = null;
            building = null;
            needsSorting = false;
            return true;
        }

        @Override
        public List<IPatternDetails> candidates() {
            while (!prepare()) { }
            return sortedPatterns;
        }
    }

    private final class CraftingProviderList implements Iterable<ICraftingProvider>, MediumEntry {
        @Override
        public ProviderHandle first() { return first; }

        @Nullable
        private ProviderHandle first;
        @Nullable
        private ProviderHandle last;
        @Nullable
        private ProviderHandle nextProvider;
        private volatile List<ICraftingProvider> snapshot = List.of();
        private int size;
        private boolean snapshotDirty;
        private boolean orderDirty;

        private void add(ProviderHandle handle) {
            handle.previous = last;
            if (last == null) {
                first = handle;
            } else {
                orderDirty |= ProviderHandle.ORDER.compare(last, handle) > 0;
                last.next = handle;
            }
            last = handle;
            size++;
            changed();
        }

        private void remove(ProviderHandle handle) {
            if (handle.previous == null) {
                first = handle.next;
            } else {
                handle.previous.next = handle.next;
            }
            if (handle.next == null) {
                last = handle.previous;
            } else {
                handle.next.previous = handle.previous;
            }
            handle.previous = null;
            handle.next = null;
            size--;
            changed();
        }

        private void changed() {
            nextProvider = first;
            snapshotDirty = true;
            snapshot = List.of();
        }

        @Override
        @SuppressWarnings("ReturnOfInnerClass")
        public @NotNull Iterator<ICraftingProvider> iterator() {
            synchronized (lock) {
                ensureOrder();
                return new Iterator<>() {
                    private int remaining = size;

                    @Override
                    public boolean hasNext() {
                        synchronized (lock) {
                            return remaining > 0 && first != null;
                        }
                    }

                    @Override
                    public ICraftingProvider next() {
                        synchronized (lock) {
                            if (remaining <= 0 || first == null) {
                                throw new NoSuchElementException();
                            }

                            var result = nextProvider == null ? first : nextProvider;
                            nextProvider = result.next == null ? first : result.next;
                            remaining--;
                            return result.provider;
                        }
                    }
                };
            }
        }

        @Override
        public List<ICraftingProvider> snapshot() {
            if (snapshotDirty) {
                ensureOrder();
                var newSnapshot = new ObjectArrayList<ICraftingProvider>(size);
                var handle = first;
                while (handle != null) {
                    newSnapshot.add(handle.provider);
                    handle = handle.next;
                }
                snapshot = ObjectLists.unmodifiable(newSnapshot);
                snapshotDirty = false;
            }
            return snapshot;
        }

        private void ensureOrder() {
            if (!orderDirty) {
                return;
            }
            var handles = new ProviderHandle[size];
            int index = 0;
            for (var handle = first; handle != null; handle = handle.next) {
                handles[index++] = handle;
            }
            Arrays.sort(handles, ProviderHandle.ORDER);
            first = size == 0 ? null : handles[0];
            last = size == 0 ? null : handles[size - 1];
            for (int i = 0; i < size; i++) {
                handles[i].previous = i == 0 ? null : handles[i - 1];
                handles[i].next = i + 1 == size ? null : handles[i + 1];
            }
            nextProvider = first;
            orderDirty = false;
        }

        private boolean isEmpty() {
            return size == 0;
        }
    }
}

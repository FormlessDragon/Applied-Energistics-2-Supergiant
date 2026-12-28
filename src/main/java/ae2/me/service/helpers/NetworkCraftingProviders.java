package ae2.me.service.helpers;

import ae2.api.config.FuzzyMode;
import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyCounter;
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
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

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
    /**
     * Tracks state for crafting providers that may be provided without a grid node, such as by other grid services.
     */
    private final Reference2ObjectMap<ICraftingProvider, ProviderState> globalProviders = new Reference2ObjectOpenHashMap<>();
    /**
     * Tracks the provider state for each grid node that provides auto-crafting to the network.
     */
    private final Reference2ObjectMap<IGridNode, ProviderState> craftingProviders = new Reference2ObjectOpenHashMap<>();
    private final Object2ObjectMap<IPatternDetails, CraftingProviderList> craftingMethods = new Object2ObjectOpenHashMap<>();
    private final Object2ObjectMap<AEKey, PatternsForKey> craftableItems = new Object2ObjectOpenHashMap<>();
    private final Object2ObjectOpenHashMap<AEItemKey, ProviderHandle> knownPatternDefinitions = new Object2ObjectOpenHashMap<>();
    /**
     * Used for looking up craftable alternatives using fuzzy search (i.e. ignore NBT).
     */
    private final KeyCounter craftableItemsList = new KeyCounter();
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

    public NetworkCraftingProviders() {
        this("standalone pattern registry");
    }

    public NetworkCraftingProviders(Object network) {
        this.network = Objects.requireNonNull(network);
        this.emitableItems.defaultReturnValue(0);
    }

    /**
     * Initializes the index on its owning server thread, before any asynchronous calculation can read it.
     */
    public void ensureInitialized() {
        if (this.initialized) {
            return;
        }
        if (Thread.currentThread() != this.ownerThread) {
            throw initializationFailure("Uninitialized pattern index read from a worker thread");
        }
        ObjectArrayList<ProviderState> registrations;
        long expectedRevision;
        synchronized (lock) {
            if (this.initializing) {
                this.registrationsRevision++;
                throw initializationFailure("Reentrant pattern index initialization");
            }
            this.initializing = true;
            expectedRevision = this.registrationsRevision;
            registrations = new ObjectArrayList<>(this.craftingProviders.size() + this.globalProviders.size());
            registrations.addAll(this.craftingProviders.values());
            registrations.addAll(this.globalProviders.values());
        }
        try {
            registrations.sort(Comparator.comparingLong(state -> state.order));
            var captured = new ProviderState[registrations.size()];
            Object[] registered = registrations.elements();
            for (int i = 0; i < captured.length; i++) {
                var registration = (ProviderState) registered[i];
                captured[i] = ProviderState.capture(registration.provider, null).withOrder(registration.order);
            }
            synchronized (lock) {
                if (this.registrationsRevision != expectedRevision) {
                    throw initializationFailure("Provider registrations changed during initialization");
                }
                try {
                    for (var state : captured) {
                        state.mount(this);
                    }
                    if (this.registrationsRevision != expectedRevision) {
                        throw initializationFailure("Provider registrations changed while publishing patterns");
                    }
                } catch (RuntimeException | Error exception) {
                    this.craftingMethods.clear();
                    this.craftableItems.clear();
                    this.knownPatternDefinitions.clear();
                    this.craftableItemsList.clear();
                    this.craftableItemsList.removeEmptySubmaps();
                    this.emitableItems.clear();
                    throw exception;
                }
                for (int i = 0; i < captured.length; i++) {
                    ((ProviderState) registered[i]).captured = captured[i];
                }
                if (!this.craftingMethods.isEmpty() || !this.emitableItems.isEmpty()) {
                    markModified();
                }
                this.initialized = true;
            }
        } catch (RuntimeException | Error exception) {
            AELog.error(exception, "Failed to initialize pattern index for network " + this.network);
            throw exception;
        } finally {
            synchronized (lock) {
                this.initializing = false;
            }
        }
    }

    private IllegalStateException initializationFailure(String message) {
        AELog.error("%s: %s", message, this.network);
        return new IllegalStateException(message + ": " + this.network);
    }

    private ProviderState register(ICraftingProvider provider) {
        this.registrationsRevision++;
        var registration = new ProviderState(provider, null, null, 0, this.nextProviderOrder++);
        if (this.initialized) {
            registration.captured = captureProvider(provider, null).withOrder(registration.order);
        }
        return registration;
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
                if (state.captured != null) {
                    state.captured.mount(this);
                }
                putNodeRegistration(node, state);
                if (state.captured != null && state.captured.hasContents()) {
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
            if (state.captured != null) {
                state.captured.mount(this);
            }
            globalProviders.put(provider, state);
            if (state.captured != null && state.captured.hasContents()) {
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
                if (state.captured != null) {
                    state.captured.unmount(this);
                }
                if (state.captured != null && state.captured.hasContents()) {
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
                if (state.captured != null) {
                    state.captured.unmount(this);
                }
                if (state.captured != null && state.captured.hasContents()) {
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
                putNodeRegistration(node, new ProviderState(provider, null, null, 0,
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
                    ignored -> new ProviderState(provider, null, null, 0, nextProviderOrder++));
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
        if (previous != null && previous.captured == captured) return;
        var replacement = new ProviderState(provider, null, null, 0, previous == null ? nextProviderOrder++ : previous.order);
        replacement.captured = captured.withOrder(replacement.order);
        replacement.captured.replace(this, previous == null ? null : previous.captured);
        if (node == null) globalProviders.put(provider, replacement);
        else putNodeRegistration(node, replacement);
        if (captured.hasContents() || previous != null && previous.captured != null && previous.captured.hasContents())
            markModified();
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
            return knownPatternDefinitions.containsKey(patternDefinition);
        }
    }

    public @Nullable IPatternDetails findPatternDefinition(AEItemKey definition) {
        ensureInitialized();
        return findCachedPatternDefinition(definition);
    }

    /** Inventory edits must not trigger the initial scan of all providers. */
    public @Nullable IPatternDetails findCachedPatternDefinition(AEItemKey definition) {
        if (!initialized) return null;
        synchronized (lock) {
            var first = knownPatternDefinitions.get(definition);
            return first == null ? null : first.pattern;
        }
    }

    public Collection<IPatternDetails> getCraftingFor(AEKey whatToCraft) {
        ensureInitialized();
        synchronized (lock) {
            var patterns = this.craftableItems.get(whatToCraft);
            if (patterns != null) {
                return patterns.getSortedPatterns();
            }
            return ObjectLists.emptyList();
        }
    }

    /** Compare the registered priorities used for sorting, without calling live providers on a worker. */
    public boolean hasTopPriority(AEKey output, IPatternDetails candidate) {
        ensureInitialized();
        synchronized (lock) {
            var patterns = craftableItems.get(output);
            if (patterns == null) return false;
            var sorted = patterns.getSortedPatterns();
            for (int i = 0, count = patterns.topPriorityCount; i < count; i++) {
                if (sorted.get(i) == candidate) return true;
            }
            return false;
        }
    }

    @Nullable
    public AEKey getFuzzyCraftable(AEKey whatToCraft, AEKeyFilter filter) {
        var fuzzyCandidates = getFuzzyCraftables(whatToCraft);
        for (int i = 0, size = fuzzyCandidates.size(); i < size; i++) {
            var fuzzy = fuzzyCandidates.get(i);
            if (filter.matches(fuzzy)) return fuzzy;
        }
        return null;
    }

    /** Snapshot a single family so recipe callbacks and producer trials run outside the provider lock. */
    public List<AEKey> getFuzzyCraftables(AEKey whatToCraft) {
        ensureInitialized();
        var fuzzyCandidates = new ObjectArrayList<AEKey>();
        synchronized (lock) {
            craftableItemsList.forEachFuzzy(whatToCraft, FuzzyMode.IGNORE_ALL,
                (key, _) -> fuzzyCandidates.add(key));
        }
        return fuzzyCandidates;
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
            return Objects.requireNonNullElse(mediumList, ObjectLists.emptyList());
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
                for (var handle = list.first; handle != null; handle = handle.next) {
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
        keySnapshotsDirty = true;
        if (batchDepth > 0) batchModified = true;
        else revision = Math.incrementExact(revision);
    }

    private void refreshKeySnapshots() {
        if (!keySnapshotsDirty) {
            return;
        }
        if (!craftableKeysSnapshot.equals(craftableItems.keySet())
            || !emittableKeysSnapshot.equals(emitableItems.keySet())) {
            craftableKeysSnapshot = Set.copyOf(craftableItems.keySet());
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
        if (this.collecting) {
            this.registrationsRevision++;
            throw initializationFailure("Reentrant provider mutation while collecting patterns");
        }
    }

    private ProviderState captureProvider(ICraftingProvider provider, @Nullable ProviderState registration) {
        long expected = this.registrationsRevision;
        this.collecting = true;
        try {
            var result = ProviderState.capture(provider, registration == null ? null : registration.captured);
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

    private static class ProviderState {
        private final PatternOccurrence[] patterns;
        private final ICraftingProvider provider;
        private final ObjectSet<AEKey> emitableItems;
        private final int priority;
        private final long order;
        @Nullable
        private ProviderState captured;
        private ObjectArrayList<ProviderHandle> handles;
        private int sharedPrefix;

        private ProviderState(ICraftingProvider provider, ObjectSet<AEKey> emitableItems,
                              PatternOccurrence[] patterns, int priority, long order) {
            this.provider = provider;
            this.emitableItems = emitableItems;
            this.patterns = patterns;
            this.priority = priority;
            this.order = order;
        }

        private static ProviderState capture(ICraftingProvider provider, @Nullable ProviderState old) {
            var emitableItems = new ObjectOpenHashSet<>(provider.getEmitableItems());
            var available = provider.getAvailablePatterns();
            int size = available.size();
            int prefix = 0;
            var previous = old == null ? null : old.patterns;
            var patterns = previous == null ? new PatternOccurrence[size]
                : previous.length == size ? previous : Arrays.copyOf(previous, size);
            var iterator = available instanceof RandomAccess ? null : available.iterator();
            for (int i = 0; i < size; i++) {
                var pattern = iterator == null ? available.get(i) : iterator.next();
                var definition = Objects.requireNonNull(pattern.getDefinition());
                var output = Objects.requireNonNull(pattern.getPrimaryOutput().what());
                var prior = patterns[i];
                if (prior != null && prior.pattern == pattern && prior.definition.equals(definition) && prior.primaryOutput.equals(output)) {
                    if (i == prefix) prefix++;
                } else {
                    if (patterns == previous) patterns = previous.clone();
                    patterns[i] = new PatternOccurrence(pattern, definition, output);
                }
            }
            int priority = provider.getPatternPriority();
            if (old != null && previous != null && prefix == size && size == previous.length && old.provider == provider
                && old.priority == priority && old.emitableItems.equals(emitableItems)) return old;
            var state = new ProviderState(provider, emitableItems, patterns, priority, -1);
            state.sharedPrefix = prefix;
            return state;
        }

        private boolean hasContents() {
            return this.patterns.length != 0 || !this.emitableItems.isEmpty();
        }

        private ProviderState withOrder(long order) {
            var state = new ProviderState(provider, emitableItems, patterns, priority, order);
            state.sharedPrefix = sharedPrefix;
            return state;
        }

        private void replace(NetworkCraftingProviders methods, @Nullable ProviderState old) {
            if (old == null || old.provider != provider || old.priority != priority || !old.emitableItems.equals(emitableItems)) {
                if (old != null) old.unmount(methods);
                mount(methods);
                return;
            }
            handles = old.handles;
            for (int i = sharedPrefix; i < Math.max(patterns.length, old.patterns.length); i++) {
                if (i < patterns.length && i < old.patterns.length && patterns[i] == old.patterns[i]) continue;
                if (i < old.patterns.length) old.removePattern(methods, i);
                if (i < patterns.length) addPattern(methods, i);
            }
            handles.size(patterns.length);
        }

        private void mount(NetworkCraftingProviders methods) {
            this.handles = new ObjectArrayList<>(patterns.length);
            for (var emitable : emitableItems) {
                methods.emitableItems.addTo(emitable, 1);
            }
            for (int i = 0; i < patterns.length; i++) addPattern(methods, i);
        }

        private void addPattern(NetworkCraftingProviders methods, int i) {
            var occurrence = patterns[i];
            methods.outputChanged(occurrence.primaryOutput);
            var pattern = occurrence.pattern;

            methods.craftableItemsList.add(occurrence.primaryOutput, 1);

            var patternsForKey = methods.craftableItems.computeIfAbsent(occurrence.primaryOutput,
                ignored -> new PatternsForKey());
            patternsForKey.patterns.add(new PatternInfo(pattern, priority, order, i));
            patternsForKey.needsSorting = true;
            patternsForKey.sortedPatterns = List.of();

            var handle = methods.craftingMethods.computeIfAbsent(pattern, ignored -> methods.new CraftingProviderList())
                                                .add(provider, this.order, i, pattern);
            handle.nextDefinition = methods.knownPatternDefinitions.put(occurrence.definition, handle);
            if (handle.nextDefinition != null) handle.nextDefinition.previousDefinition = handle;
            if (i < handles.size()) handles.set(i, handle);
            else handles.add(handle);
        }

        private void unmount(NetworkCraftingProviders methods) {
            for (var emitable : emitableItems) {
                if (methods.emitableItems.addTo(emitable, -1) <= 1) {
                    methods.emitableItems.removeInt(emitable);
                }
            }
            for (int i = 0; i < patterns.length; i++) removePattern(methods, i);
            handles.clear();
        }

        private void removePattern(NetworkCraftingProviders methods, int i) {
            var occurrence = patterns[i];
            var pattern = occurrence.pattern;
            var handle = handles.get(i);
            methods.outputChanged(occurrence.primaryOutput);
            if (handle.previousDefinition != null) handle.previousDefinition.nextDefinition = handle.nextDefinition;
            else if (handle.nextDefinition == null) methods.knownPatternDefinitions.remove(occurrence.definition);
            else methods.knownPatternDefinitions.put(occurrence.definition, handle.nextDefinition);
            if (handle.nextDefinition != null) handle.nextDefinition.previousDefinition = handle.previousDefinition;
            handle.previousDefinition = handle.nextDefinition = null;

            methods.craftableItemsList.remove(occurrence.primaryOutput, 1);

            methods.craftableItems.computeIfPresent(occurrence.primaryOutput, (ignored, patternsForKey) -> {
                patternsForKey.patterns.remove(new PatternInfo(pattern, priority, order, i));
                patternsForKey.needsSorting = true;
                patternsForKey.sortedPatterns = List.of();
                return patternsForKey.patterns.isEmpty() ? null : patternsForKey;
            });

            methods.craftingMethods.computeIfPresent(pattern, (ignored, list) -> {
                list.remove(handle);
                return list.isEmpty() ? null : list;
            });
        }
    }

    private static final class ProviderHandle {
        private static final Comparator<ProviderHandle> ORDER = Comparator
            .comparingLong((ProviderHandle handle) -> handle.order)
            .thenComparingInt(handle -> handle.occurrence);
        private final NetworkCraftingProviders.CraftingProviderList owner;
        private final ICraftingProvider provider;
        private final long order;
        private final int occurrence;
        private final IPatternDetails pattern;
        private ProviderHandle previousDefinition, nextDefinition;
        @Nullable
        private ProviderHandle previous;
        @Nullable
        private ProviderHandle next;
        private boolean linked = true;

        private ProviderHandle(NetworkCraftingProviders.CraftingProviderList owner, ICraftingProvider provider,
                               @Nullable ProviderHandle previous, long order, int occurrence, IPatternDetails pattern) {
            this.owner = owner;
            this.provider = provider;
            this.previous = previous;
            this.order = order;
            this.occurrence = occurrence;
            this.pattern = pattern;
        }
    }

    private record PatternOccurrence(IPatternDetails pattern, AEItemKey definition, AEKey primaryOutput) {
    }

    private static class PatternsForKey {
        private final ObjectSet<PatternInfo> patterns = new ObjectOpenHashSet<>();
        private List<IPatternDetails> sortedPatterns = ObjectLists.emptyList();
        private int topPriorityCount;
        private boolean needsSorting = false;

        private void sortPatterns() {
            if (patterns.size() == 1) {
                sortedPatterns = ObjectLists.singleton(patterns.iterator().next().pattern());
                topPriorityCount = 1;
                needsSorting = false;
                return;
            }
            var order = Comparator
                .comparingInt(PatternInfo::priority).reversed()
                .thenComparingLong(PatternInfo::order)
                .thenComparingInt(PatternInfo::occurrence);
            var bestOccurrences = new Object2ObjectOpenHashMap<IPatternDetails, PatternInfo>();
            for (var occurrence : this.patterns) {
                var previous = bestOccurrences.get(occurrence.pattern());
                if (previous == null || order.compare(occurrence, previous) < 0) {
                    bestOccurrences.put(occurrence.pattern(), occurrence);
                }
            }
            var sortedPatternInfos = new ObjectArrayList<>(bestOccurrences.values());
            sortedPatternInfos.sort(order);

            var deduplicatedPatterns = new ObjectArrayList<IPatternDetails>(sortedPatternInfos.size());
            Object[] sorted = sortedPatternInfos.elements();
            topPriorityCount = 0;
            for (int i = 0, size = sortedPatternInfos.size(); i < size; i++) {
                var patternInfo = (PatternInfo) sorted[i];
                if (patternInfo.priority() == ((PatternInfo) sorted[0]).priority()) topPriorityCount++;
                var pattern = patternInfo.pattern();
                deduplicatedPatterns.add(pattern);
            }

            sortedPatterns = ObjectLists.unmodifiable(deduplicatedPatterns);
            needsSorting = false;
        }

        private List<IPatternDetails> getSortedPatterns() {
            if (needsSorting) {
                sortPatterns();
            }
            return sortedPatterns;
        }
    }

    private record PatternInfo(IPatternDetails pattern, int priority, long order, int occurrence) {
    }

    private final class CraftingProviderList implements Iterable<ICraftingProvider> {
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

        private ProviderHandle add(ICraftingProvider provider, long order, int occurrence, IPatternDetails pattern) {
            var handle = new ProviderHandle(this, provider, last, order, occurrence, pattern);
            if (last == null) {
                first = handle;
            } else {
                orderDirty |= ProviderHandle.ORDER.compare(last, handle) > 0;
                last.next = handle;
            }
            last = handle;
            size++;
            changed();
            return handle;
        }

        private void remove(ProviderHandle handle) {
            if (handle.owner != this || !handle.linked) {
                throw new IllegalStateException("Crafting provider handle is not mounted in this list");
            }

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
            handle.linked = false;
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

        private List<ICraftingProvider> snapshot() {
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

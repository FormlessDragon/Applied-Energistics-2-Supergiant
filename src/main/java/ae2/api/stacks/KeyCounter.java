/*
 * The MIT License (MIT)
 *
 * Copyright (c) 2021 TeamAppliedEnergistics
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of
 * this software and associated documentation files (the "Software"), to deal in
 * the Software without restriction, including without limitation the rights to
 * use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of
 * the Software, and to permit persons to whom the Software is furnished to do so,
 * subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS
 * FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER
 * IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN
 * CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */

package ae2.api.stacks;

import ae2.api.config.FuzzyMode;

import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

/**
 * Associates a generic Value of type T with AE keys and makes key/Value pairs searchable with fuzzy mode semantics.
 */
public final class KeyCounter implements Iterable<Object2LongMap.Entry<AEKey>> {
    private static final Reference2ObjectMap<Object, VariantCounter> EMPTY_LISTS = Reference2ObjectMaps.emptyMap();
    private final OverflowPolicy overflowPolicy;
    // First map contains a mapping from AEKey#primaryKey
    private Reference2ObjectMap<Object, VariantCounter> lists;

    public KeyCounter() {
        this(OverflowPolicy.WRAP);
    }

    private KeyCounter(OverflowPolicy overflowPolicy) {
        this.overflowPolicy = overflowPolicy;
        this.lists = EMPTY_LISTS;
    }

    private KeyCounter(OverflowPolicy overflowPolicy, int expectedKeys) {
        this.overflowPolicy = overflowPolicy;
        this.lists = new Reference2ObjectOpenHashMap<>(expectedKeys);
    }

    /**
     * Creates a counter that clamps additions to the signed long range.
     */
    public static KeyCounter saturating() {
        return new KeyCounter(OverflowPolicy.SATURATE);
    }

    /**
     * Creates a counter that clamps additions to the signed long range, pre-sized for the given key count so bulk
     * copies avoid rehashing while they fill.
     */
    public static KeyCounter saturating(int expectedKeys) {
        return new KeyCounter(OverflowPolicy.SATURATE, expectedKeys);
    }

    /**
     * Creates a material counter that reports the exact key and quantity instead of wrapping or clamping.
     */
    public static KeyCounter checked() {
        return new KeyCounter(OverflowPolicy.REJECT);
    }

    public Collection<Object2LongMap.Entry<AEKey>> findFuzzy(AEKey key, FuzzyMode fuzzy) {
        Objects.requireNonNull(key, "key");
        var subIndex = getSubIndexOrNull(key);
        return subIndex == null ? List.of() : writable(key.getPrimaryKey(), subIndex).findFuzzy(key, fuzzy);
    }

    /**
     * Visits entries in iterator order without constructing the counter's iterator chain. Like the fast iterator,
     * this traversal may reuse an entry object, so consume it inside the callback. Existing amounts may be updated,
     * but the callback must not add or remove keys.
     */
    @Override
    public void forEach(Consumer<? super Object2LongMap.Entry<AEKey>> action) {
        detachGroups();
        Objects.requireNonNull(action, "action");
        if (lists.isEmpty()) return;
        lists.values().forEach(list -> list.forEach(action));
    }

    /**
     * Visits keys and primitive amounts in iterator order without entry wrappers or boxed amounts. Existing amounts
     * may be updated, but the callback must not add or remove keys.
     */
    public void forEach(ObjLongConsumer<? super AEKey> action) {
        Objects.requireNonNull(action, "action");
        if (lists.isEmpty()) return;
        lists.values().forEach(list -> list.forEachEntry(action));
    }

    @ApiStatus.Internal
    @FunctionalInterface
    public interface EntryPredicate {
        boolean test(AEKey key, long amount);
    }

    /** Stops on the first match in iteration order. The predicate must not add or remove keys. */
    @ApiStatus.Internal
    public boolean anyMatch(EntryPredicate test) {
        Objects.requireNonNull(test, "test");
        for (var it = Reference2ObjectMaps.fastIterator(lists); it.hasNext(); ) {
            if (it.next().getValue().anyMatch(test)) return true;
        }
        return false;
    }

    /**
     * Same keys, amounts and order as findFuzzy, without constructing an iterable pipeline.
     */
    public void forEachFuzzy(AEKey key, FuzzyMode fuzzy, ObjLongConsumer<? super AEKey> action) {
        Objects.requireNonNull(key, "key");
        var subIndex = getSubIndexOrNull(key);
        if (subIndex != null) subIndex.forEachFuzzy(key, fuzzy, action);
    }

    public void removeZeros() {
        detachGroups();
        if (lists.isEmpty()) return;
        var iterator = Reference2ObjectMaps.fastIterator(lists);
        while (iterator.hasNext()) {
            var variantList = iterator.next().getValue();
            variantList.removeZeros();
            if (variantList.isEmpty()) {
                iterator.remove();
            }
        }
    }

    public void removeEmptySubmaps() {
        if (lists.isEmpty()) return;
        invalidateSnapshot();
        lists.values().removeIf(VariantCounter::isEmpty);
    }

    public void addAll(KeyCounter other) {
        if (other.lists.isEmpty()) return;
        ensureLists(other.lists.size());
        Reference2ObjectMaps.fastForEach(other.lists, entry -> {
            var primaryKey = entry.getKey();
            var variants = entry.getValue();
            var ourSubIndex = writable(primaryKey, lists.get(primaryKey));
            if (ourSubIndex == null) {
                lists.put(primaryKey, variants.copy(overflowPolicy));
            } else {
                ourSubIndex.addAll(variants);
            }
        });
    }

    /**
     * Creates an independent, saturating inventory snapshot containing only strictly positive amounts. Keys are
     * shared, while every mutable variant index belongs to the snapshot.
     */
    public KeyCounter copyPositive() {
        var result = KeyCounter.saturating();
        int expectedGroups = lists.size();
        for (var iterator = Reference2ObjectMaps.fastIterator(lists); iterator.hasNext(); ) {
            if (!iterator.next().getValue().isPositiveSingle()) {
                expectedGroups = 1;
                break;
            }
        }
        int initialGroups = expectedGroups;
        Reference2ObjectMaps.fastForEach(lists, entry -> {
            var copied = entry.getValue().copyPositive(OverflowPolicy.SATURATE);
            if (copied != null) {
                // Pre-size plain positive inventories; otherwise grow with the groups actually retained.
                result.ensureLists(initialGroups);
                result.lists.put(entry.getKey(), copied);
            }
        });
        return result;
    }

    public void removeAll(KeyCounter other) {
        if (other.lists.isEmpty()) return;
        ensureLists(other.lists.size());
        Reference2ObjectMaps.fastForEach(other.lists, entry -> {
            var primaryKey = entry.getKey();
            var variants = entry.getValue();
            var ourSubIndex = writable(primaryKey, lists.get(primaryKey));
            if (ourSubIndex == null) {
                var copied = variants.copy(overflowPolicy);
                copied.invert();
                lists.put(primaryKey, copied);
            } else {
                ourSubIndex.removeAll(variants);
            }
        });
    }

    public void add(AEKey key, long amount) {
        Objects.requireNonNull(key, "key");
        getSubIndex(key).add(key, amount);
    }

    /**
     * Subtracts the given amount from the Value associated with the given key.
     */
    public void remove(AEKey key, long amount) {
        if (amount == Long.MIN_VALUE) {
            if (overflowPolicy == OverflowPolicy.REJECT) KeyAmounts.subtract(key, 0, amount);
            add(key, Long.MAX_VALUE);
        } else {
            add(key, -amount);
        }
    }

    /**
     * Removes the given key from this counter, and returns the old Value (or 0).
     */
    public void remove(AEKey key) {
        var subIndex = writable(key.getPrimaryKey(), getSubIndexOrNull(key));
        if (subIndex == null) return;
        subIndex.remove(key);
        if (subIndex.isEmpty()) {
            structureChanged(key.getPrimaryKey());
            lists.remove(key.getPrimaryKey());
        }
    }

    public void set(AEKey key, long amount) {
        getSubIndex(key).set(key, amount);
    }

    public long get(AEKey key) {
        Objects.requireNonNull(key);
        var subIndex = lists.get(key.getPrimaryKey());
        if (subIndex == null) {
            return 0;
        }
        return subIndex.get(key);
    }

    public void reset() {
        detachGroups();
        lists.values().forEach(VariantCounter::reset);
    }

    public void clear() {
        invalidateSnapshot();
        lists.values().removeIf(group -> group.shared);
        lists.values().forEach(VariantCounter::clear);
    }

    /**
     * Takes the prepared counter's contents without copying its variant indexes. The source becomes empty;
     * previously borrowed entries and fuzzy views must not be used across this replacement.
     */
    public void moveFrom(KeyCounter prepared) {
        Objects.requireNonNull(prepared, "prepared");
        if (prepared == this) {
            return;
        }
        if (this.overflowPolicy != prepared.overflowPolicy) {
            throw new IllegalArgumentException("Cannot move counters with different overflow policies");
        }
        var previous = this.lists;
        invalidateSnapshot();
        prepared.invalidateSnapshot();
        this.lists = prepared.lists;
        prepared.pinned |= pinned;
        pinned = prepared.pinned;
        prepared.lists = previous;
        prepared.clear();
    }

    public boolean isEmpty() {
        for (var iterator = Reference2ObjectMaps.fastIterator(lists); iterator.hasNext(); ) {
            if (!iterator.next().getValue().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    public int size() {
        int tot = 0;
        for (var iterator = Reference2ObjectMaps.fastIterator(lists); iterator.hasNext(); ) {
            tot += iterator.next().getValue().size();
        }
        return tot;
    }

    @Override
    public @NotNull Iterator<Object2LongMap.Entry<AEKey>> iterator() {
        detachGroups();
        if (lists.isEmpty()) return Collections.emptyIterator();
        return new Iterator<>() {
            private final ObjectIterator<Reference2ObjectMap.Entry<Object, VariantCounter>> groups = Reference2ObjectMaps.fastIterator(lists);
            private Iterator<Object2LongMap.Entry<AEKey>> current = Collections.emptyIterator();
            private Iterator<Object2LongMap.Entry<AEKey>> lastReturned;

            @Override
            public boolean hasNext() {
                while (!current.hasNext() && groups.hasNext()) current = groups.next().getValue().iterator();
                return current.hasNext();
            }

            @Override
            public Object2LongMap.Entry<AEKey> next() {
                if (!hasNext()) throw new NoSuchElementException();
                var entry = current.next();
                lastReturned = current;
                return entry;
            }

            @Override
            public void remove() {
                if (lastReturned == null) throw new IllegalStateException();
                // hasNext() may already have advanced to another group.
                lastReturned.remove();
                lastReturned = null;
            }
        };
    }

    /** A read-only group handle. Writers detach before changing a pinned group. */
    public static final class Snapshot {
        // A cache can compare inventory generations without retaining the pinned groups.
        private final Object generation = new Object();

        public Object generation() { return generation; }

        private final Reference2ObjectMap<Object, VariantCounter> groups = new Reference2ObjectOpenHashMap<>();

        public long get(AEKey key) {
            var group = groups.get(key.getPrimaryKey());
            return group == null ? 0 : Math.max(0, group.get(key));
        }

        /** Projects a requester closure from a fixed generation without re-reading live storage. */
        public final class Projection {
            private final Iterator<AEKey> probes;
            private final Snapshot result = new Snapshot();

            public Projection(Iterable<AEKey> keys, AEKey root) {
                probes = keys.iterator();
                include(root);
            }

            private void include(AEKey key) {
                var primary = key.getPrimaryKey();
                var group = groups.get(primary);
                if (group != null) result.groups.put(primary, group);
            }

            public @Nullable Snapshot advance(java.util.function.BooleanSupplier take) {
                while (probes.hasNext()) {
                    if (!take.getAsBoolean()) return null;
                    include(probes.next());
                }
                return result;
            }
        }

        /** Each iterator owns its position and exposes no mutable entries. */
        public Iterable<AEKey> variants(AEKey probe) {
            var group = groups.get(probe.getPrimaryKey());
            if (group == null) return List.of();
            return () -> new com.google.common.collect.AbstractIterator<>() {
                private final Iterator<Object2LongMap.Entry<AEKey>> entries = group.readEntries();

                @Override protected AEKey computeNext() {
                    while (entries.hasNext()) {
                        var entry = entries.next();
                        if (entry.getLongValue() > 0 && entry.getKey().fuzzyEquals(probe, FuzzyMode.IGNORE_ALL))
                            return entry.getKey();
                    }
                    return endOfData();
                }
            };
        }

        public int indexedKeys() {
            int count = 0;
            for (var group : groups.values()) count += group.size();
            return count;
        }

        public int size() {
            int count = 0;
            for (var group : groups.values()) {
                for (var it = group.readEntries(); it.hasNext();) if (it.next().getLongValue() > 0) count++;
            }
            return count;
        }

        private void pin(Object primary, VariantCounter group) {
            if (group == null) return;
            // Inline singleton maps can promote on read. Never share that mutable representation.
            if (group.size() <= 1) {
                groups.put(primary, group.copy(OverflowPolicy.SATURATE));
                return;
            }
            group.shared = true;
            groups.put(primary, group);
        }
    }

    /** Mutable entry views borrowed before capture must not be retained across capture. */
    public Snapshot snapshot(@Nullable Iterable<AEKey> probes) {
        if (probes == null) return capture(() -> true);
        pinned = true;
        var result = new Snapshot();
        for (var probe : probes) result.pin(probe.getPrimaryKey(), getSubIndexOrNull(probe));
        return result;
    }

    private VariantCounter writable(Object primary, VariantCounter group) {
        if (group == null) structureChanged(primary);
        else {
            fullSnapshot = null;
            if (building != null && building.groups.containsKey(primary)) {
                if (dirty == null) dirty = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>();
                dirty.add(primary);
            }
        }
        if (group != null && group.shared) {
            group = group.copy(overflowPolicy);
            lists.put(primary, group);
        }
        return group;
    }

    private boolean pinned;
    private Snapshot fullSnapshot;
    private Snapshot building;
    private Iterator<Reference2ObjectMap.Entry<Object, VariantCounter>> pending;

    private it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<Object> dirty;

    private boolean detached;

    /** Freeze the pending key iterator once per capture. Values always come from the current map. */
    private void structureChanged(Object primary) {
        if (lists.size() >= PrimaryPages.PAGE_COUNT && !(lists instanceof PrimaryPages)) {
            var pages = new PrimaryPages();
            pages.putAll(lists);
            lists = pages;
        }
        fullSnapshot = null;
        if (building == null) return;
        if (!detached) {
            if (!(lists instanceof PrimaryPages)) lists = new Reference2ObjectOpenHashMap<>(lists);
            detached = true;
        }
        if (dirty == null) dirty = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>();
        dirty.add(primary);
    }

    private void invalidateSnapshot() {
        if (lists instanceof PrimaryPages pages) pages.release();
        dirty = null;
        fullSnapshot = building = null;
        pending = null;
    }

    /** Consume pending groups and reconcile changes before publishing one inventory generation. */
    @ApiStatus.Internal
    public @Nullable Snapshot capture(java.util.function.BooleanSupplier take) {
        if (fullSnapshot != null) return fullSnapshot;
        if (building == null) {
            pinned = true;
            building = new Snapshot();
            detached = false;
            pending = lists instanceof PrimaryPages pages ? pages.pin() : Reference2ObjectMaps.fastIterator(lists);
        }
        while (pending.hasNext()) {
            if (!take.getAsBoolean()) return null;
            var entry = pending.next();
            building.pin(entry.getKey(), detached ? lists.get(entry.getKey()) : entry.getValue());
        }
        if (dirty != null) {
            for (var it = dirty.iterator(); it.hasNext();) {
                if (!take.getAsBoolean()) return null;
                var primary = it.next();
                var current = lists.get(primary);
                if (current == null) building.groups.remove(primary);
                else building.pin(primary, current);
                it.remove();
            }
            dirty = null;
        }
        if (lists instanceof PrimaryPages pages) pages.release();
        fullSnapshot = building;
        building = null;
        pending = null;
        return fullSnapshot;
    }

    private void detachGroups() {
        invalidateSnapshot();
        if (!pinned) return;
        pinned = false;
        Reference2ObjectMaps.fastForEach(lists, entry -> writable(entry.getKey(), entry.getValue()));
    }

    private VariantCounter getSubIndex(AEKey key) {
        var primaryKey = key.getPrimaryKey();
        var result = lists.get(primaryKey);
        if (result instanceof VariantCounter.UnorderedVariantMap && result.size() >= PagedVariants.PROMOTION_SIZE) {
            result = new PagedVariants(overflowPolicy, result);
            lists.put(primaryKey, result);
        }
        if (result != null) return writable(primaryKey, result);
        structureChanged(primaryKey);
        ensureLists(1);
        result = key.getFuzzySearchMaxValue() > 0 ? new VariantCounter.FuzzyVariantMap(overflowPolicy)
            : new VariantCounter.UnorderedVariantMap(overflowPolicy);
        lists.put(primaryKey, result);
        return result;
    }

    private void ensureLists(int expectedKeys) {
        if (lists == EMPTY_LISTS) lists = new Reference2ObjectOpenHashMap<>(expectedKeys);
    }

    @Nullable
    private VariantCounter getSubIndexOrNull(AEKey key) {
        return lists.get(key.getPrimaryKey());
    }

    @Nullable
    public AEKey getFirstKey() {
        var e = getFirstEntry();
        return e != null ? e.getKey() : null;
    }

    @Nullable
    public <T extends AEKey> T getFirstKey(Class<T> keyClass) {
        var e = getFirstEntry(keyClass);
        return e != null ? keyClass.cast(e.getKey()) : null;
    }

    @Nullable
    public Object2LongMap.Entry<AEKey> getFirstEntry() {
        detachGroups();
        for (var iterator = Reference2ObjectMaps.fastIterator(lists); iterator.hasNext(); ) {
            var it = iterator.next().getValue().iterator();
            if (it.hasNext()) {
                return it.next();
            }
        }
        return null;
    }

    @Nullable
    public <T extends AEKey> Object2LongMap.Entry<AEKey> getFirstEntry(Class<T> keyClass) {
        detachGroups();
        for (var iterator = Reference2ObjectMaps.fastIterator(lists); iterator.hasNext(); ) {
            for (var entry : iterator.next().getValue()) {
                if (keyClass.isInstance(entry.getKey())) {
                    return entry;
                }
            }
        }
        return null;
    }

    public Set<AEKey> keySet() {
        // The exact entry count would require traversing every variant map before this traversal. The primary-map
        // count is a cheap lower bound and lets the set grow naturally for fuzzy variants.
        var keys = new ObjectOpenHashSet<AEKey>(lists.size());
        forEach((key, amount) -> keys.add(key));
        return keys;
    }

    enum OverflowPolicy {WRAP, SATURATE, REJECT}
}

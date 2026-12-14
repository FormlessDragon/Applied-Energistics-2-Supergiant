package ae2.api.stacks;

import ae2.api.config.FuzzyMode;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.AbstractCollection;
import java.util.Collection;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.ObjLongConsumer;

/**
 * Tallies a negative or positive amount for sub-variants of a {@link AEKey}.
 */
abstract class VariantCounter implements Iterable<Object2LongMap.Entry<AEKey>> {
    boolean shared;
    private final KeyCounter.OverflowPolicy overflowPolicy;

    protected VariantCounter(KeyCounter.OverflowPolicy overflowPolicy) {
        this.overflowPolicy = overflowPolicy;
    }

    protected final long sum(AEKey key, long left, long right) {
        if (overflowPolicy == KeyCounter.OverflowPolicy.REJECT) return KeyAmounts.add(key, left, right);
        long result = left + right;
        if (overflowPolicy == KeyCounter.OverflowPolicy.SATURATE && ((left ^ result) & (right ^ result)) < 0) {
            return right < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
        }
        return result;
    }

    public long get(AEKey key) {
        return this.getRecords().getLong(key);
    }

    public void add(AEKey key, long amount) {
        var records = getRecords();
        long previous = records.addTo(key, amount);
        if (overflowPolicy == KeyCounter.OverflowPolicy.WRAP) return;
        long result = previous + amount;
        if (((previous ^ result) & (amount ^ result)) < 0) {
            if (overflowPolicy == KeyCounter.OverflowPolicy.REJECT) {
                // Only an existing key can overflow. Restore its amount before reporting the failure.
                records.put(key, previous);
                KeyAmounts.add(key, previous, amount);
            } else {
                records.put(key, amount < 0 ? Long.MIN_VALUE : Long.MAX_VALUE);
            }
        }
    }

    public void set(AEKey key, long amount) {
        getRecords().put(key, amount);
    }

    public long remove(AEKey key) {
        return getRecords().removeLong(key);
    }

    public void addAll(VariantCounter other) {
        other.forEachEntry(this::add);
    }

    public void removeAll(VariantCounter other) {
        other.forEachEntry((key, amount) -> {
            if (amount == Long.MIN_VALUE) {
                if (overflowPolicy == KeyCounter.OverflowPolicy.REJECT) KeyAmounts.subtract(key, 0, amount);
                add(key, Long.MAX_VALUE);
            } else {
                add(key, -amount);
            }
        });
    }

    public abstract Collection<Object2LongMap.Entry<AEKey>> findFuzzy(AEKey filter, FuzzyMode fuzzy);

    @Override
    public void forEach(Consumer<? super Object2LongMap.Entry<AEKey>> action) {
        Objects.requireNonNull(action, "action");
        var records = getRecords();
        if (!records.isEmpty()) Object2LongMaps.fastForEach(records, action);
    }

    public void forEachEntry(ObjLongConsumer<? super AEKey> action) {
        Objects.requireNonNull(action, "action");
        var records = getRecords();
        if (!records.isEmpty()) records.forEachEntry(action);
    }

    public abstract void forEachFuzzy(AEKey filter, FuzzyMode fuzzy, ObjLongConsumer<? super AEKey> action);

    boolean anyMatch(KeyCounter.EntryPredicate test) {
        for (var it = Object2LongMaps.fastIterator(getRecords()); it.hasNext(); ) {
            var entry = it.next();
            if (test.test(entry.getKey(), entry.getLongValue())) return true;
        }
        return false;
    }

    public int size() {
        return getRecords().size();
    }

    public boolean isEmpty() {
        return getRecords().isEmpty();
    }

    @Override
    public @NotNull Iterator<Object2LongMap.Entry<AEKey>> iterator() {
        return Object2LongMaps.fastIterator(getRecords());
    }

    Iterator<Object2LongMap.Entry<AEKey>> readEntries() { return iterator(); }

    abstract AEKey2LongMap getRecords();

    /**
     * Sets all amounts to zero.
     */
    public void reset() {
        for (var it = Object2LongMaps.fastIterator(getRecords()); it.hasNext(); ) {
            it.next().setValue(0L);
        }
    }

    public void clear() {
        getRecords().clear();
    }

    public abstract VariantCounter copy(KeyCounter.OverflowPolicy overflowPolicy);

    public boolean isPositiveSingle() {
        return false;
    }

    public abstract @Nullable VariantCounter copyPositive(KeyCounter.OverflowPolicy overflowPolicy);

    public void invert() {
        forEachEntry((key, amount) -> set(key, overflowPolicy == KeyCounter.OverflowPolicy.REJECT
            ? KeyAmounts.subtract(key, 0, amount) : amount == Long.MIN_VALUE ? Long.MAX_VALUE : -amount));
    }

    public void removeZeros() {
        var it = Object2LongMaps.fastIterator(getRecords());
        while (it.hasNext()) {
            if (it.next().getLongValue() == 0) {
                it.remove();
            }
        }
    }

    /**
     * This variant list is optimized for items that cannot be damaged and thus do not support querying durability
     * ranges via {@link #findFuzzy}.
     */
    static class UnorderedVariantMap extends VariantCounter {
        // Most temporary crafting counters have one variant per primary key. Keep that pair inline until
        // another variant or a mutable entry view needs the map. Once exposed, retain the map for live views.
        private @Nullable AEKey2LongMap.OpenHashMap records;
        private @Nullable AEKey singleKey;
        private long singleAmount;

        UnorderedVariantMap(KeyCounter.OverflowPolicy overflowPolicy) {
            this(overflowPolicy, 1);
        }

        private UnorderedVariantMap(KeyCounter.OverflowPolicy overflowPolicy, int expected) {
            super(overflowPolicy);
            if (expected > 1) this.records = new AEKey2LongMap.OpenHashMap(expected);
        }

        @Override
        public long get(AEKey key) {
            return records != null ? records.getLong(key) : key.equals(singleKey) ? singleAmount : 0;
        }

        @Override
        public void add(AEKey key, long amount) {
            if (records != null) {
                super.add(key, amount);
            } else if (singleKey == null) {
                singleKey = key;
                singleAmount = amount;
            } else if (singleKey.equals(key)) {
                singleAmount = sum(key, singleAmount, amount);
            } else super.add(key, amount);
        }

        @Override
        public void set(AEKey key, long amount) {
            if (records != null) records.put(key, amount);
            else if (singleKey == null || singleKey.equals(key)) {
                singleKey = key;
                singleAmount = amount;
            } else getRecords().put(key, amount);
        }

        @Override
        public long remove(AEKey key) {
            if (records != null) return records.removeLong(key);
            if (!key.equals(singleKey)) return 0;
            long previous = singleAmount;
            singleKey = null;
            singleAmount = 0;
            return previous;
        }

        @Override
        public void forEachEntry(ObjLongConsumer<? super AEKey> action) {
            Objects.requireNonNull(action, "action");
            if (records != null) records.forEachEntry(action);
            else if (singleKey != null) action.accept(singleKey, singleAmount);
        }

        @Override
        boolean anyMatch(KeyCounter.EntryPredicate test) {
            return records != null ? records.anyMatch(test) : singleKey != null && test.test(singleKey, singleAmount);
        }

        @Override
        public void reset() {
            if (records != null) records.resetAmounts();
            else singleAmount = 0;
        }

        @Override
        public int size() {
            return records != null ? records.size() : singleKey == null ? 0 : 1;
        }

        @Override
        public boolean isEmpty() {
            return records != null ? records.isEmpty() : singleKey == null;
        }

        @Override
        public void clear() {
            if (records != null) records.clear();
            singleKey = null;
            singleAmount = 0;
        }

        @Override
        public void removeZeros() {
            if (records != null) super.removeZeros();
            else if (singleAmount == 0) singleKey = null;
        }

        /**
         * For keys whose primary key does not support fuzzy range lookups, we simply return all records, which amounts
         * to ignoring NBT.
         */
        @Override
        public Collection<Object2LongMap.Entry<AEKey>> findFuzzy(AEKey filter, FuzzyMode fuzzy) {
            return getRecords().object2LongEntrySet();
        }

        @Override
        public void forEachFuzzy(AEKey filter, FuzzyMode fuzzy, ObjLongConsumer<? super AEKey> action) {
            forEachEntry(action);
        }

        @Override
        AEKey2LongMap getRecords() {
            if (records == null) {
                records = new AEKey2LongMap.OpenHashMap(1);
                if (singleKey != null) records.put(singleKey, singleAmount);
                singleKey = null;
                singleAmount = 0;
            }
            return records;
        }

        @Override
        public VariantCounter copy(KeyCounter.OverflowPolicy overflowPolicy) {
            var result = new UnorderedVariantMap(overflowPolicy);
            if (records == null) {
                result.singleKey = singleKey;
                result.singleAmount = singleAmount;
            } else if (records.size() > 1) {
                result.records = records.copy();
            } else {
                forEachEntry(result::set);
            }
            return result;
        }

        @Override
        public boolean isPositiveSingle() {
            return records == null && singleKey != null && singleAmount > 0;
        }

        @Override
        public @Nullable VariantCounter copyPositive(KeyCounter.OverflowPolicy overflowPolicy) {
            if (records == null) return singleKey != null && singleAmount > 0 ? copy(overflowPolicy) : null;
            AEKey2LongMap.OpenHashMap copiedRecords;
            if (records.isOversized()) {
                // Rebuilding is already cheaper than cloning. Filter during that scan instead of counting first.
                copiedRecords = records.copyPositive(records.size());
                if (copiedRecords.isEmpty()) return null;
            } else {
                int positive = records.countPositive();
                if (positive == 0) return null;
                if (positive == records.size()) return copy(overflowPolicy);
                copiedRecords = records.copyPositive(positive);
            }
            var result = new UnorderedVariantMap(overflowPolicy);
            if (copiedRecords.size() > 1) {
                result.records = copiedRecords;
            } else {
                copiedRecords.forEachEntry(result::set);
            }
            return result;
        }
    }

    /**
     * This variant list is optimized for damageable items, and supports selecting durability ranges with
     * {@link #findFuzzy}.
     */
    static class FuzzyVariantMap extends VariantCounter {
        private final AEKey2LongMap.AVLTreeMap records;

        FuzzyVariantMap(KeyCounter.OverflowPolicy overflowPolicy) {
            this(overflowPolicy, FuzzySearch.createMap2Long());
        }

        private FuzzyVariantMap(KeyCounter.OverflowPolicy overflowPolicy, AEKey2LongMap.AVLTreeMap records) {
            super(overflowPolicy);
            this.records = records;
        }

        @Override
        public void forEachFuzzy(AEKey filter, FuzzyMode fuzzy, ObjLongConsumer<? super AEKey> action) {
            records.forEachEntry((key, amount) -> {
                if (key.fuzzyEquals(filter, fuzzy)) action.accept(key, amount);
            });
        }

        @Override
        public Collection<Object2LongMap.Entry<AEKey>> findFuzzy(AEKey key, FuzzyMode fuzzy) {
            // The comparator's range bounds only order by damage. Filter the selected entries with the public fuzzy
            // contract as a final step so equal damage and hash-collision keys cannot be lost at a range boundary.
            return new AbstractCollection<>() {
                @Override
                public int size() {
                    int result = 0;
                    for (var iterator = Object2LongMaps.fastIterator(records); iterator.hasNext(); ) {
                        if (iterator.next().getKey().fuzzyEquals(key, fuzzy)) {
                            result++;
                        }
                    }
                    return result;
                }

                @Override
                public @NotNull Iterator<Object2LongMap.Entry<AEKey>> iterator() {
                    return new Iterator<>() {
                        private Iterator<Object2LongMap.Entry<AEKey>> source = records.object2LongEntrySet().iterator();
                        private Object2LongMap.Entry<AEKey> next;
                        private Object2LongMap.Entry<AEKey> current;
                        private boolean advanced;

                        @Override
                        public boolean hasNext() {
                            if (next != null) {
                                return true;
                            }
                            while (source.hasNext()) {
                                var candidate = source.next();
                                advanced = true;
                                if (candidate.getKey().fuzzyEquals(key, fuzzy)) {
                                    next = candidate;
                                    return true;
                                }
                            }
                            return false;
                        }

                        @Override
                        public Object2LongMap.Entry<AEKey> next() {
                            if (!hasNext()) {
                                throw new NoSuchElementException();
                            }
                            current = next;
                            next = null;
                            advanced = false;
                            return current;
                        }

                        @Override
                        public void remove() {
                            if (current == null) {
                                throw new IllegalStateException();
                            }
                            if (advanced) {
                                // hasNext may have moved past current, including past rejected entries. Remove the
                                // returned key and seek strictly after it so the AVL iterator cannot retain a
                                // deleted predecessor, and a prefetched match is neither skipped nor removed.
                                records.removeLong(current.getKey());
                                source = records.object2LongEntrySet().iterator(current);
                                next = null;
                            } else {
                                source.remove();
                            }
                            current = null;
                        }
                    };
                }
            };
        }

        @Override
        AEKey2LongMap getRecords() {
            return this.records;
        }

        @Override
        public VariantCounter copy(KeyCounter.OverflowPolicy overflowPolicy) {
            return new FuzzyVariantMap(overflowPolicy, records.clone());
        }

        @Override
        public @Nullable VariantCounter copyPositive(KeyCounter.OverflowPolicy overflowPolicy) {
            int positive = 0;
            var iterator = Object2LongMaps.fastIterator(records);
            while (iterator.hasNext()) {
                if (iterator.next().getLongValue() > 0) positive++;
            }
            if (positive == 0) return null;
            if (positive == records.size()) return copy(overflowPolicy);
            var result = new FuzzyVariantMap(overflowPolicy);
            records.forEachEntry((key, amount) -> {
                if (amount > 0) result.records.put(key, amount);
            });
            return result;
        }
    }

}

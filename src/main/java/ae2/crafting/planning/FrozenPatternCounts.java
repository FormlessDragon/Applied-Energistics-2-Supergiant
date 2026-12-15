package ae2.crafting.planning;

import ae2.api.crafting.IPatternDetails;
import it.unimi.dsi.fastutil.objects.AbstractObject2LongMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;

/** Detached entries prevent setValue from mutating the plan through a read-only map view. */
public final class FrozenPatternCounts extends AbstractObject2LongMap<IPatternDetails> {
    private final Object2LongMap<IPatternDetails> counts;

    private FrozenPatternCounts(Object2LongMap<IPatternDetails> owned) {
        counts = owned;
    }

    private static final class Sealed extends Object2LongMaps.UnmodifiableMap<IPatternDetails> {
        private Sealed(Object2LongMap<IPatternDetails> owned) {
            super(new FrozenPatternCounts(owned));
        }
    }

    /** Only the writer sees the mutable table. Sealing transfers it without walking its entries. */
    public static final class Builder {
        private Object2LongLinkedOpenHashMap<IPatternDetails> table;

        public Builder(int size) {
            table = new Object2LongLinkedOpenHashMap<>(size);
        }

        public int size() { return table.size(); }

        public void put(IPatternDetails pattern, long times) {
            if (table == null) throw new IllegalStateException("Counts already frozen");
            table.put(pattern, times);
        }

        public void add(IPatternDetails pattern, long times) {
            if (table == null) throw new IllegalStateException("Counts already frozen");
            put(pattern, Math.addExact(table.getLong(pattern), times));
        }

        public Object2LongMap<IPatternDetails> freeze() {
            if (table == null) throw new IllegalStateException("Counts already frozen");
            var result = new Sealed(table);
            table = null;
            return result;
        }
    }

    public static Object2LongMap<IPatternDetails> copyOf(Object2LongMap<IPatternDetails> source) {
        return source instanceof Sealed ? source : new Sealed(new Object2LongLinkedOpenHashMap<>(source));
    }

    @Override public int size() { return counts.size(); }
    @Override public boolean containsKey(Object key) { return counts.containsKey(key); }
    @Override public long getLong(Object key) { return counts.getLong(key); }

    @Override
    public ObjectSet<Entry<IPatternDetails>> object2LongEntrySet() {
        return new AbstractObjectSet<>() {
            @Override public int size() { return counts.size(); }
            @Override public boolean contains(Object entry) { return counts.object2LongEntrySet().contains(entry); }

            @Override
            public ObjectIterator<Entry<IPatternDetails>> iterator() {
                var cursor = Object2LongMaps.fastIterator(counts);
                return new ObjectIterator<>() {
                    @Override public boolean hasNext() { return cursor.hasNext(); }

                    @Override
                    public Entry<IPatternDetails> next() {
                        var entry = cursor.next();
                        return new BasicEntry<>(entry.getKey(), entry.getLongValue());
                    }
                };
            }
        };
    }
}

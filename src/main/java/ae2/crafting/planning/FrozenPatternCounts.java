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

    private FrozenPatternCounts(Object2LongMap<IPatternDetails> source) {
        counts = new Object2LongLinkedOpenHashMap<>(source);
    }

    public static Object2LongMap<IPatternDetails> copyOf(Object2LongMap<IPatternDetails> source) {
        return Object2LongMaps.unmodifiable(new FrozenPatternCounts(source));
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

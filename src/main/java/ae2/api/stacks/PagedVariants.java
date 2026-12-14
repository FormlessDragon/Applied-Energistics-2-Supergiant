package ae2.api.stacks;

import ae2.api.config.FuzzyMode;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.AbstractObject2LongMap;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;

import java.util.Collection;
import java.util.Iterator;
import java.util.NoSuchElementException;
import java.util.function.ObjLongConsumer;

/** Large NBT groups share a directory of independently writable hash tables across request snapshots. */
final class PagedVariants extends VariantCounter {
    static final int PROMOTION_SIZE = 256;
    private static final int PAGE_COUNT = 64;
    private final Directory records;

    PagedVariants(KeyCounter.OverflowPolicy policy, VariantCounter source) {
        super(policy);
        records = new Directory();
        source.forEachEntry(this::set);
    }

    private PagedVariants(KeyCounter.OverflowPolicy policy, Directory source) {
        super(policy);
        records = new Directory();
        for (int i = 0; i < PAGE_COUNT; i++) {
            records.pages[i] = source.pages[i];
            if (source.pages[i] != null) source.pages[i].shared = true;
        }
    }

    @Override AEKey2LongMap getRecords() { return records; }
    @Override public VariantCounter copy(KeyCounter.OverflowPolicy policy) {
        return new PagedVariants(policy, records);
    }
    @Override public VariantCounter copyPositive(KeyCounter.OverflowPolicy policy) {
        var result = new UnorderedVariantMap(policy);
        forEachEntry((key, amount) -> { if (amount > 0) result.set(key, amount); });
        return result.isEmpty() ? null : result;
    }
    @Override public Collection<Object2LongMap.Entry<AEKey>> findFuzzy(AEKey key, FuzzyMode mode) {
        return records.object2LongEntrySet();
    }
    @Override public void forEachFuzzy(AEKey key, FuzzyMode mode, ObjLongConsumer<? super AEKey> action) {
        forEachEntry(action);
    }
    @Override public void forEachEntry(ObjLongConsumer<? super AEKey> action) {
        for (var page : records.pages) if (page != null) page.values.forEachEntry(action);
    }
    @Override Iterator<Object2LongMap.Entry<AEKey>> readEntries() { return records.cursor(false); }

    private static final class Page {
        final AEKey2LongMap.OpenHashMap values;
        boolean shared;
        Page(Page source) {
            values = source == null ? new AEKey2LongMap.OpenHashMap(1) : source.values.copy();
        }
    }

    private static final class Directory extends AbstractObject2LongMap<AEKey> implements AEKey2LongMap {
        final Page[] pages = new Page[PAGE_COUNT];
        int index(Object key) { return HashCommon.mix(key.hashCode()) & (PAGE_COUNT - 1); }
        Page write(int i) {
            var page = pages[i];
            if (page == null || page.shared) pages[i] = page = new Page(page);
            return page;
        }
        @Override public int size() {
            int count = 0;
            for (var page : pages) if (page != null) count += page.values.size();
            return count;
        }
        @Override public void clear() { java.util.Arrays.fill(pages, null); }
        @Override public long getLong(Object key) {
            var page = pages[index(key)];
            return page == null ? 0 : page.values.getLong(key);
        }
        @Override public long addTo(AEKey key, long delta) { return write(index(key)).values.addTo(key, delta); }
        @Override public long put(AEKey key, long amount) { return write(index(key)).values.put(key, amount); }
        @Override public long removeLong(Object key) {
            int i = index(key);
            return pages[i] == null ? 0 : write(i).values.removeLong(key);
        }
        @Override public ObjectSet<Entry<AEKey>> object2LongEntrySet() {
            return new AbstractObjectSet<>() {
                @Override public int size() { return Directory.this.size(); }
                @Override public ObjectIterator<Entry<AEKey>> iterator() { return cursor(true); }
            };
        }
        ObjectIterator<Entry<AEKey>> cursor(boolean mutable) {
            return new ObjectIterator<>() {
                int index;
                ObjectIterator<Entry<AEKey>> current, previous;
                @Override public boolean hasNext() {
                    while (current == null || !current.hasNext()) {
                        if (index == PAGE_COUNT) return false;
                        int i = index++;
                        if (pages[i] != null)
                            current = (mutable ? write(i) : pages[i]).values.object2LongEntrySet().iterator();
                    }
                    return true;
                }
                @Override public Entry<AEKey> next() {
                    if (!hasNext()) throw new NoSuchElementException();
                    previous = current;
                    return current.next();
                }
                @Override public void remove() {
                    if (!mutable || previous == null) throw new IllegalStateException();
                    previous.remove();
                    previous = null;
                }
            };
        }
    }
}

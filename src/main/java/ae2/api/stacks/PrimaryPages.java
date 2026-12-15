package ae2.api.stacks;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.AbstractObjectSet;
import it.unimi.dsi.fastutil.objects.AbstractReference2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.ObjectSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;

import java.util.NoSuchElementException;

/** Identity-keyed groups. A capture pins the page directory and edits detach only the affected page. */
final class PrimaryPages extends AbstractReference2ObjectMap<Object, VariantCounter> {
    static final int PAGE_COUNT = Long.SIZE;
    private final Reference2ObjectOpenHashMap<Object, VariantCounter>[] pages;
    private long shared;
    private int size;

    @SuppressWarnings("unchecked")
    PrimaryPages() {
        pages = new Reference2ObjectOpenHashMap[PAGE_COUNT];
    }

    private int page(Object key) {
        return HashCommon.mix(System.identityHashCode(key)) >>> (Integer.SIZE - Integer.numberOfTrailingZeros(PAGE_COUNT));
    }

    private Reference2ObjectOpenHashMap<Object, VariantCounter> edit(int i) {
        long bit = 1L << i;
        if (pages[i] == null) pages[i] = new Reference2ObjectOpenHashMap<>();
        else if ((shared & bit) != 0) pages[i] = pages[i].clone();
        shared &= ~bit;
        return pages[i];
    }

    @Override public int size() { return size; }

    @Override public VariantCounter get(Object key) {
        var map = pages[page(key)];
        return map == null ? null : map.get(key);
    }

    @Override public VariantCounter put(Object key, VariantCounter value) {
        var previous = edit(page(key)).put(key, value);
        if (previous == null) size++;
        return previous;
    }

    @Override public VariantCounter remove(Object key) {
        int i = page(key);
        if (pages[i] == null) return null;
        var previous = edit(i).remove(key);
        if (previous != null) size--;
        return previous;
    }

    ObjectIterator<Entry<Object, VariantCounter>> pin() {
        shared = -1L;
        return new Cursor(pages.clone());
    }

    void release() { shared = 0; }

    @Override public ObjectSet<Entry<Object, VariantCounter>> reference2ObjectEntrySet() {
        return new AbstractObjectSet<>() {
            @Override public int size() { return size; }
            @Override public ObjectIterator<Entry<Object, VariantCounter>> iterator() { return new Cursor(pages); }
        };
    }

    private final class Cursor implements ObjectIterator<Entry<Object, VariantCounter>> {
        final Reference2ObjectOpenHashMap<Object, VariantCounter>[] directory;
        int position;
        ObjectIterator<Entry<Object, VariantCounter>> entries, previous;

        Cursor(Reference2ObjectOpenHashMap<Object, VariantCounter>[] directory) { this.directory = directory; }

        public boolean hasNext() {
            while (entries == null || !entries.hasNext()) {
                if (position == directory.length) return false;
                var map = directory[position++];
                if (map != null) entries = map.reference2ObjectEntrySet().fastIterator();
            }
            return true;
        }

        public Entry<Object, VariantCounter> next() {
            if (!hasNext()) throw new NoSuchElementException();
            previous = entries;
            return entries.next();
        }

        public void remove() {
            if (previous == null || directory != pages || shared != 0) throw new IllegalStateException();
            previous.remove();
            previous = null;
            size--;
        }
    }
}

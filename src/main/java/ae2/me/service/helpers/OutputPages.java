package ae2.me.service.helpers;

import ae2.api.stacks.AEKey;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import java.util.Set;

/** Immutable directories share untouched output pages. Mutable multi-producer groups stay owner-only. */
final class OutputPages<V> {
    private static final int PAGES = Long.SIZE;
    private final Object2ObjectOpenHashMap<AEKey, V>[] pages;
    private long shared;

    @SuppressWarnings("unchecked")
    OutputPages() { pages = new Object2ObjectOpenHashMap[PAGES]; }

    private OutputPages(OutputPages<V> source) {
        pages = source.pages.clone();
        source.shared = -1L;
    }

    OutputPages<V> pin() { return new OutputPages<>(this); }

    private int page(AEKey key) { return HashCommon.mix(key.hashCode()) >>> (Integer.SIZE - Long.numberOfTrailingZeros(PAGES)); }

    V get(AEKey key) {
        var map = pages[page(key)];
        return map == null ? null : map.get(key);
    }

    private Object2ObjectOpenHashMap<AEKey, V> edit(AEKey key) {
        int index = page(key);
        long bit = 1L << index;
        var map = pages[index];
        if (map == null) pages[index] = new Object2ObjectOpenHashMap<>();
        else if ((shared & bit) != 0) pages[index] = map.clone();
        shared &= ~bit;
        return pages[index];
    }

    V putIfAbsent(AEKey key, V value) { return edit(key).putIfAbsent(key, value); }
    void put(AEKey key, V value) { edit(key).put(key, value); }
    void remove(AEKey key) { edit(key).remove(key); }

    Set<AEKey> keys() {
        var result = new ObjectOpenHashSet<AEKey>();
        for (var map : pages) if (map != null) result.addAll(map.keySet());
        return result;
    }
}

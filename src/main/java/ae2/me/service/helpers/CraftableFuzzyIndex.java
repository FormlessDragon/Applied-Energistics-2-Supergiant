package ae2.me.service.helpers;

import ae2.api.stacks.AEKey;
import java.util.ArrayList;
import java.util.Collections;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;

import java.util.List;

/**
 * One circular chain per primary key, with one existing provider slot representing each distinct output.
 * The exact index owns uniqueness. Appending a variant never hashes NBT or resizes a variant collection.
 */
final class CraftableFuzzyIndex {
    abstract static class Entry {
        private Entry before, after;
        private List<AEKey> candidates;
        private int variants;
        abstract AEKey output();
    }

    private final Reference2ObjectOpenHashMap<Object, Entry> heads = new Reference2ObjectOpenHashMap<>();

    void add(Entry entry) {
        var head = heads.putIfAbsent(entry.output().getPrimaryKey(), entry);
        if (head == null) {
            entry.before = entry.after = entry;
            entry.variants = 1;
        } else {
            head.candidates = null;
            head.variants++;
            entry.before = head.before;
            entry.after = head;
            head.before.after = entry;
            head.before = entry;
        }
    }

    /** Transfer the position to a surviving producer without changing variant encounter order. */
    void remove(Entry entry, Entry replacement) {
        if (entry.after == null) return;
        var primary = entry.output().getPrimaryKey();
        var head = heads.get(primary);
        head.candidates = null;
        if (replacement == null) head.variants--;
        if (entry.after == entry) {
            if (replacement == null) {
                heads.remove(primary);
            } else {
                replacement.before = replacement.after = replacement;
                replacement.variants = 1;
                heads.put(primary, replacement);
            }
        } else {
            if (replacement == null) {
                entry.before.after = entry.after;
                entry.after.before = entry.before;
            } else {
                replacement.before = entry.before;
                replacement.after = entry.after;
                entry.before.after = entry.after.before = replacement;
            }
            if (head == entry) {
                var successor = replacement == null ? entry.after : replacement;
                successor.variants = head.variants;
                heads.put(primary, successor);
            }
        }
        entry.before = entry.after = null;
    }

    /** Copy keys under the registry lock; callers run arbitrary filters only after releasing it. */
    List<AEKey> snapshot(AEKey probe) {
        var head = heads.get(probe.getPrimaryKey());
        if (head == null) return List.of();
        if (head.after == head) return List.of(head.output());
        if (head.candidates != null) return head.candidates;
        var result = new ArrayList<AEKey>(head.variants);
        var cursor = head;
        do {
            result.add(cursor.output());
            cursor = cursor.after;
        } while (cursor != head);
        return head.candidates = Collections.unmodifiableList(result);
    }

    void clear() {
        heads.clear();
    }
}

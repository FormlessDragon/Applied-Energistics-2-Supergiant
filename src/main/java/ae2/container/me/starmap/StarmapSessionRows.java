package ae2.container.me.starmap;

import ae2.starmap.StarmapWire;
import ae2.util.ListIteration;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.nbt.NBTTagCompound;

import java.util.List;

/**
 * Owned by one open container. Wire IDs are scoped to the current grid connection.
 */
public final class StarmapSessionRows {
    private static final String[] SEARCH_FIELDS = {"searchInputs", "outputs", "providers"};
    private final Int2ObjectLinkedOpenHashMap<NBTTagCompound> active = new Int2ObjectLinkedOpenHashMap<>();
    private final Object2ObjectOpenHashMap<NBTTagCompound, ObjectArrayList<NBTTagCompound>> retired = new Object2ObjectOpenHashMap<>();
    private final ReferenceLinkedOpenHashSet<NBTTagCompound> visible = new ReferenceLinkedOpenHashSet<>();
    private final ReferenceLinkedOpenHashSet<NBTTagCompound> localRows = new ReferenceLinkedOpenHashSet<>();
    private List<NBTTagCompound> snapshot;
    private Change last = new Change(ObjectLists.emptyList(), ObjectLists.emptyList());
    private long revision;

    public Change removeSessionRows(boolean drafts) {
        var removed = new ObjectArrayList<NBTTagCompound>();
        for (var it = localRows.iterator(); it.hasNext(); ) {
            var row = it.next();
            if (drafts || row.getBoolean("inactive")) {
                removed.add(row);
                it.remove();
            }
        }
        for (var row : removed) {
            visible.remove(row);
            if (row.getBoolean("draft") && !row.getBoolean("inactive")) active.remove(row.getInteger("id"));
        }
        retired.clear();
        if (!removed.isEmpty()) {
            snapshot = null;
            revision++;
        }
        last = new Change(removed, ObjectLists.emptyList());
        return last;
    }

    public List<NBTTagCompound> mergeSearch(List<NBTTagCompound> metadata) {
        var updated = new ObjectArrayList<NBTTagCompound>();
        ListIteration.forEach(metadata, data -> {
            var row = active.get(data.getInteger("id"));
            if (row == null || !StarmapWire.sameReference(row.getCompoundTag("definition"), data)) return;
            for (var key : SEARCH_FIELDS) {
                if (data.hasKey(key)) row.setTag(key, data.getTag(key));
                else row.removeTag(key);
            }
            updated.add(row);
        });
        return updated;
    }

    public boolean contains(int id) {
        return active.containsKey(id);
    }

    NBTTagCompound activeRow(int id) {
        return active.get(id);
    }

    IntSet activeIds() {
        return active.keySet();
    }

    public long revision() {
        return revision;
    }

    public Change lastChange() {
        return last;
    }

    public List<NBTTagCompound> rows() {
        if (snapshot == null) snapshot = ObjectLists.unmodifiable(new ObjectArrayList<>(visible));
        return snapshot;
    }

    List<NBTTagCompound> reconcile(List<NBTTagCompound> incoming, boolean full, int[] blocks) {
        var changes = new ObjectArrayList<NBTTagCompound>();
        var missing = full ? new IntOpenHashSet(active.keySet()) : null;
        if (!full && blocks != null) {
            missing = new IntOpenHashSet();
            for (int block : blocks)
                for (int slot = 0; slot < 128; slot++) {
                    int id = (block << 7) | slot;
                    if (active.containsKey(id)) missing.add(id);
                }
        }
        for (var row : incoming) {
            int id = row.getInteger("id");
            if (missing != null) missing.remove(id);
            if (row.equals(active.get(id))) continue;
            changes.add(row);
        }
        if (missing != null) for (int id : missing) {
            var removal = new NBTTagCompound();
            removal.setInteger("id", id);
            removal.setBoolean("replaced", true);
            changes.add(removal);
        }
        return changes;
    }

    void apply(boolean full, List<NBTTagCompound> changes) {
        apply(full, changes, true);
    }

    void apply(boolean full, List<NBTTagCompound> changes, boolean keepRetired) {
        var removed = new ObjectArrayList<NBTTagCompound>();
        var added = new ObjectArrayList<NBTTagCompound>();
        var retiring = new ObjectArrayList<NBTTagCompound>();
        if (full) {
            retiring.addAll(active.values());
            active.clear();
        } else {
            ListIteration.forEach(changes, change -> {
                var old = active.remove(change.getInteger("id"));
                if (old == null) return;
                if (!keepRetired || change.getBoolean("replaced")) {
                    visible.remove(old);
                    removed.add(old);
                } else retiring.add(old);
            });
        }
        var displaced = new Object2ObjectOpenHashMap<NBTTagCompound, ObjectArrayList<NBTTagCompound>>();
        ListIteration.forEach(retiring, old -> {
            visible.remove(old);
            removed.add(old);
            displaced.computeIfAbsent(old.getCompoundTag("definition"), ignored -> new ObjectArrayList<>()).add(old);
        });
        ListIteration.forEach(changes, row -> {
            if (!row.hasKey("definition")) return;
            var definition = row.getCompoundTag("definition");
            var previous = displaced.get(definition);
            if (previous != null) {
                previous.removeLast();
                if (previous.isEmpty()) displaced.remove(definition);
            } else {
                var ghosts = retired.get(definition);
                if (ghosts != null) {
                    var ghost = ghosts.removeLast();
                    if (ghosts.isEmpty()) retired.remove(definition);
                    visible.remove(ghost);
                    removed.add(ghost);
                }
            }
            active.put(row.getInteger("id"), row);
            visible.add(row);
            added.add(row);
        });
        for (var it = Object2ObjectMaps.fastIterator(displaced); it.hasNext(); ) {
            var entry = it.next();
            var ghosts = retired.computeIfAbsent(entry.getKey(), ignored -> new ObjectArrayList<>());
            ListIteration.forEach(entry.getValue(), old -> {
                var ghost = new NBTTagCompound();
                for (var key : old.getKeySet()) ghost.setTag(key, old.getTag(key));
                ghost.setBoolean("inactive", true);
                ghosts.add(ghost);
                visible.add(ghost);
                added.add(ghost);
            });
        }
        if (removed.isEmpty() && added.isEmpty() && !full) return;
        for (var row : removed) localRows.remove(row);
        for (var row : added) if (row.getBoolean("draft") || row.getBoolean("inactive")) localRows.add(row);
        last = new Change(removed, added);
        snapshot = null;
        revision++;
    }

    public record Change(List<NBTTagCompound> removed, List<NBTTagCompound> added) {
    }

    static final class PendingChanges {
        private Change first;
        private ReferenceLinkedOpenHashSet<NBTTagCompound> removed;
        private ReferenceLinkedOpenHashSet<NBTTagCompound> added;

        void add(Change change) {
            if (first == null) {
                first = change;
                return;
            }
            if (added == null) {
                removed = new ReferenceLinkedOpenHashSet<>(first.removed());
                added = new ReferenceLinkedOpenHashSet<>(first.added());
            }
            ListIteration.forEach(change.removed(), row -> {
                if (!added.remove(row)) removed.add(row);
            });
            ListIteration.forEach(change.added(), row -> {
                if (!removed.remove(row)) added.add(row);
            });
        }

        Change drain() {
            var result = added == null ? first : new Change(new ObjectArrayList<>(removed), new ObjectArrayList<>(added));
            first = null;
            removed = null;
            added = null;
            return result;
        }
    }
}

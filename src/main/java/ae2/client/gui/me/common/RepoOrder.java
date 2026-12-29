package ae2.client.gui.me.common;

import ae2.api.config.SortDir;
import ae2.api.config.SortOrder;
import ae2.container.me.common.GridInventoryEntry;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.Collection;
import java.util.Comparator;

/** The live inventory in terminal order. Filtering it preserves the order of ties as well. */
final class RepoOrder {
    private final ObjectArrayList<GridInventoryEntry> sorted = new ObjectArrayList<>();
    private final Long2IntOpenHashMap positions = new Long2IntOpenHashMap();
    private SortOrder order;
    private SortDir direction;

    void clear() {
        order = null;
        sorted.clear();
        positions.clear();
    }

    void replace(GridInventoryEntry previous, GridInventoryEntry next) {
        if (order == null) return;
        if (!previous.what().equals(next.what())
            || order == SortOrder.AMOUNT && previous.storedAmount() != next.storedAmount()) {
            clear();
        } else {
            sorted.set(positions.get(next.serial()), next);
        }
    }

    boolean matches(SortOrder order, SortDir direction) {
        return this.order == order && this.direction == direction;
    }

    void rebuild(Collection<GridInventoryEntry> entries, SortOrder order, SortDir direction,
                 Comparator<? super GridInventoryEntry> comparator) {
        clear();
        sorted.ensureCapacity(entries.size());
        for (var entry : entries) sorted.add(entry);
        sorted.sort(comparator);
        positions.ensureCapacity(sorted.size());
        Object[] elements = sorted.elements();
        for (int i = 0, size = sorted.size(); i < size; i++) {
            positions.put(((GridInventoryEntry) elements[i]).serial(), i);
        }
        this.order = order;
        this.direction = direction;
    }

    Collection<GridInventoryEntry> entries() {
        return sorted;
    }
}

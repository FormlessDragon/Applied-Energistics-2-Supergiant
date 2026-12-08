package ae2.crafting.graph;

import ae2.api.stacks.KeyCounter;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;

/**
 * A changed local allocation asks the graph to supply its new boundary before committing anything.
 */
public final class LocalBoundaryChanged extends RuntimeException {
    private final Object2ObjectMap<CraftingGraphNode, KeyCounter> changes;

    public LocalBoundaryChanged(CraftingGraphNode node, KeyCounter demands) {
        this(Object2ObjectMaps.singleton(node, demands));
    }

    public LocalBoundaryChanged(Object2ObjectMap<CraftingGraphNode, KeyCounter> changes) {
        super("Local crafting boundaries changed", null, false, false);
        var copy = new Object2ObjectLinkedOpenHashMap<CraftingGraphNode, KeyCounter>();
        for (var iterator = Object2ObjectMaps.fastIterator(changes); iterator.hasNext(); ) {
            var entry = iterator.next();
            var counter = KeyCounter.checked();
            counter.addAll(entry.getValue());
            copy.put(entry.getKey(), counter);
        }
        this.changes = Object2ObjectMaps.unmodifiable(copy);
    }

    public Object2ObjectMap<CraftingGraphNode, KeyCounter> changes() {
        return changes;
    }
}

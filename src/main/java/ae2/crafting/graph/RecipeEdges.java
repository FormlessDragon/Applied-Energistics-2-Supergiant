package ae2.crafting.graph;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import com.google.common.math.LongMath;
import ae2.crafting.planning.RecipeDefinitions;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.List;

/** One row per producer in discovery order. Repeated slots share an edge and retain their extraction GCD. */
final class RecipeEdges {
    private final RecipeDefinitions definitions;
    private final List<CraftingGraphNode> nodes;
    final int[] offsets, producers, materials, outputs;
    final long[] amounts;
    private final long[] units;
    final int[] degree;
    private final int[] last, previous;
    private int count, rows;
    private boolean forward = true;
    private int[] discoveryOrder;

    /** Reuse the uncertified prefix as scratch space; published orders are never written again. */
    int[] takeOrderBuffer() {
        var buffer = discoveryOrder;
        discoveryOrder = null;
        return buffer == null ? new int[nodes.size()] : buffer;
    }

    /** Forward edges certify that the smallest ready ordinal is always the next row. */
    int[] certifiedOrder() {
        return forward && rows == nodes.size() ? discoveryOrder : null;
    }

    RecipeEdges(RecipeDefinitions definitions, List<CraftingGraphNode> nodes) {
        this.definitions = definitions;
        this.nodes = nodes;
        int capacity = definitions.inputCount();
        offsets = new int[nodes.size() + 1];
        degree = new int[nodes.size()];
        discoveryOrder = new int[nodes.size()];
        last = new int[nodes.size()];
        previous = new int[capacity];
        outputs = new int[nodes.size()];
        producers = new int[capacity];
        amounts = new long[capacity];
        materials = definitions.distinctInputs() ? null : new int[capacity];
        units = definitions.distinctInputs() ? null : new long[capacity];
    }

    /** One-based reverse links keep zero as the empty row without initializing every slot. */
    ObjectArrayList<CraftingGraphNode> parents(int ordinal) {
        var row = new ObjectArrayList<CraftingGraphNode>(degree[ordinal]);
        for (int link = last[ordinal]; link != 0; link = previous[link - 1]) row.add(nodes.get(ownerOf(link - 1)));
        java.util.Collections.reverse(row);
        return row;
    }

    /** Row offsets already identify owners, including runs of empty rows. Only explicit reverse traversal needs them. */
    private int ownerOf(int edge) {
        int low = 0, high = offsets.length - 1;
        while (low + 1 < high) {
            int mid = (low + high) >>> 1;
            if (offsets[mid] <= edge) low = mid;
            else high = mid;
        }
        return low;
    }

    void add(int id, long amount, long unit, CraftingGraphNode producer) {
        producers[count] = producer == null ? -1 : producer.getOrdinal();
        if (producer != null) {
            int ordinal = producer.getOrdinal();
            forward &= ordinal > rows;
            degree[ordinal]++;
            previous[count] = last[ordinal];
            last[ordinal] = count + 1;
        }
        amounts[count] = amount;
        if (materials != null) {
            materials[count] = id;
            units[count] = unit;
        }
        count++;
    }

    void merge(int edge, long amount, long unit) {
        amounts[edge] = KeyAmounts.add(key(edge), amounts[edge], amount);
        units[edge] = LongMath.gcd(units[edge], unit);
    }

    void finish(CraftingGraphNode node) {
        if (node.getOrdinal() != rows) throw new IllegalStateException("Noncontiguous recipe rows");
        discoveryOrder[rows] = rows;
        rows++;
        outputs[node.getOrdinal()] = node.materialId;
        offsets[node.getOrdinal() + 1] = count;
        node.bindInputs(this);
    }

    int size() { return count; }

    AEKey key(int edge) {
        return definitions.key(materials == null ? definitions.edgeMaterial(edge) : materials[edge]);
    }

    CraftingGraphNode producer(int edge) {
        int id = producers[edge];
        return id < 0 ? null : nodes.get(id);
    }

    /** Only the general planner needs mutable cycle and reservation fields. */
    CraftingGraphEdge planningEdge(CraftingGraphNode owner, int edge) {
        var input = new CraftingGraphEdge(key(edge), amounts[edge], producer(edge), false);
        input.assignOrdinal(edge);
        input.setExtractionUnit(units == null
            ? definitions.inputUnit(owner.materialId, edge) : units[edge]);
        input.attachTo(owner);
        return input;
    }
}

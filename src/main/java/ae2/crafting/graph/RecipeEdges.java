package ae2.crafting.graph;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.KeyAmounts;
import com.google.common.math.LongMath;
import ae2.crafting.planning.RecipeDefinitions;

import java.util.List;

/** One row per producer in discovery order. Repeated slots share an edge and retain their extraction GCD. */
final class RecipeEdges {
    private final RecipeDefinitions definitions;
    private final List<CraftingGraphNode> nodes;
    final int[] offsets, producers, materials, outputs;
    final long[] amounts;
    private final long[] units;
    private int count;

    RecipeEdges(RecipeDefinitions definitions, List<CraftingGraphNode> nodes) {
        this.definitions = definitions;
        this.nodes = nodes;
        int capacity = definitions.inputCount();
        offsets = new int[nodes.size() + 1];
        outputs = new int[nodes.size()];
        producers = new int[capacity];
        amounts = new long[capacity];
        materials = definitions.distinctInputs() ? null : new int[capacity];
        units = definitions.distinctInputs() ? null : new long[capacity];
    }

    void add(int id, long amount, long unit, CraftingGraphNode producer) {
        producers[count] = producer == null ? -1 : producer.getOrdinal();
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
            ? definitions.inputUnit(edge) : units[edge]);
        input.attachTo(owner);
        return input;
    }
}

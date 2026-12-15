package ae2.crafting.graph;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.crafting.planning.ReverseGraphFixture;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Exercise reverse row decoding directly so cached node views cannot hide lookup costs. */
@Tag("crafting-benchmark")
class ReverseEdgesBenchmarkTest {
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void reverseRows(boolean cyclic) {
        Bootstrap.register();
        int size = 3000;
        var keys = new ArrayList<AEKey>(size);
        var nodes = new ArrayList<CraftingGraphNode>(size);
        for (int i = 0; i < size; i++) {
            var key = AEItemKey.of(new Item());
            keys.add(key);
            var node = new CraftingGraphNode(key, null, List.of(), 1);
            node.assignOrdinal(i);
            node.materialId = i;
            nodes.add(node);
        }
        var definitions = ReverseGraphFixture.definitions(keys, cyclic);
        var edges = new RecipeEdges(definitions, nodes);
        for (int i = 0; i < size; i++) {
            for (int slot = 0; slot < definitions.slots(i); slot++) {
                int dependency = definitions.dependency(i, slot);
                edges.add(dependency, 1, 1, nodes.get(dependency));
            }
            edges.finish(nodes.get(i));
        }
        assertEquals(nodes.subList(0, size - 1), edges.parents(size - 1));
        assertEquals(cyclic ? List.of(nodes.getLast()) : List.of(), edges.parents(0));
        for (int i = 1; i < size - 1; i++) assertSame(nodes.get(i - 1), edges.parents(i).getFirst());

        var samples = new long[100];
        for (int round = -20; round < samples.length; round++) {
            long start = System.nanoTime();
            int visited = 0;
            for (int i = 0; i < size; i++) visited += edges.parents(i).size();
            long elapsed = System.nanoTime() - start;
            assertEquals(definitions.inputCount(), visited);
            if (round >= 0) samples[round] = elapsed;
        }
        Arrays.sort(samples);
        System.out.printf("Reverse cyclic=%s edges=%d median=%d ns p90=%d ns%n",
            cyclic, edges.size(), samples[samples.length / 2], samples[samples.length * 9 / 10 - 1]);
    }
}

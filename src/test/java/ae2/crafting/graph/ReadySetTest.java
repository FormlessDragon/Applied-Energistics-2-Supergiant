package ae2.crafting.graph;

import java.util.Random;
import java.util.TreeSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Exercise summary-word boundaries, insertion below the minimum and reuse after draining. */
class ReadySetTest {
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 63, 64, 65, 4096, 4097, 262145})
    void ordersOrdinals(int capacity) {
        var queue = new CraftingGraphTopology.ReadySet(capacity);
        var expected = new TreeSet<Integer>();
        var random = new Random(capacity);
        for (int round = 0; round < 2; round++) {
            assertEquals(true, queue.isEmpty());
            if (capacity == 0) continue;
            queue.add(capacity - 1);
            expected.add(capacity - 1);
            for (int i = 0; i < 4096; i++) {
                int ordinal = random.nextInt(capacity);
                queue.add(ordinal);
                expected.add(ordinal);
                if (random.nextBoolean()) assertEquals(expected.pollFirst(), queue.removeFirst());
            }
            while (!expected.isEmpty()) assertEquals(expected.pollFirst(), queue.removeFirst());
            assertEquals(true, queue.isEmpty());
        }
    }
}

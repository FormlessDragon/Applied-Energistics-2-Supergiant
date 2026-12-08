package ae2.util;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Test;

import java.util.AbstractSequentialList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CollectionLoopsTest {
    @Test
    void arrayBackedTraversalUsesOnlyValidElementsAndReadsSizeOnce() {
        var values = new ObjectArrayList<Integer>(16) {
            int sizeReads;

            @Override
            public int size() {
                if (++sizeReads != 1) throw new AssertionError("Repeated size query");
                return super.size();
            }

            @Override
            public Integer get(int index) {
                throw new AssertionError("Indexed accessor");
            }

            @Override
            public @NotNull ObjectListIterator<Integer> iterator() {
                throw new AssertionError("Iterator allocated");
            }
        };
        values.add(2);
        values.add(3);
        assertEquals(5, CollectionLoops.sumInt(values, Integer::intValue));
    }

    @Test
    void sequentialListUsesItsIteratorAndShortCircuits() {
        var values = new AbstractSequentialList<Integer>() {
            @Override
            public int size() {
                throw new AssertionError("Size traversal");
            }

            @Override
            public Integer get(int index) {
                throw new AssertionError("Sequential indexed access");
            }

            @Override
            public @NotNull ListIterator<Integer> listIterator(int index) {
                return List.of(1, 2, 3).listIterator(index);
            }
        };
        var visited = new ObjectArrayList<Integer>();
        assertTrue(CollectionLoops.anyMatch(values, value -> {
            visited.add(value);
            return value == 2;
        }));
        assertEquals(List.of(1, 2), visited);
        visited.clear();
        assertEquals(List.of(1, 2), CollectionLoops.mapLimited(values, 2, value -> {
            visited.add(value);
            return value;
        }));
        assertEquals(List.of(1, 2), visited);
    }

    @Test
    void zeroLimitDoesNotReadInputAndImmutableResultsRejectMutation() {
        Iterable<Integer> values = () -> new Iterator<>() {
            @Override
            public boolean hasNext() {
                throw new AssertionError("Unexpected input read");
            }

            @Override
            public Integer next() {
                throw new AssertionError("Unexpected input read");
            }
        };
        assertTrue(CollectionLoops.mapLimited(values, 0, value -> value).isEmpty());
        Iterable<Integer> unreadable = () -> {
            throw new AssertionError("Iterator requested");
        };
        assertTrue(CollectionLoops.sortedLimited(unreadable, Comparator.naturalOrder(), 0).isEmpty());
        assertThrows(IllegalArgumentException.class,
            () -> CollectionLoops.sortedLimited(unreadable, Comparator.naturalOrder(), -1));
        var result = CollectionLoops.mapImmutable(List.of(1, 2), value -> value * 2);
        assertEquals(List.of(2, 4), result);
        assertThrows(UnsupportedOperationException.class, () -> result.add(6));
        assertTrue(CollectionLoops.allMatch(List.<Integer>of(), value -> false));
        assertTrue(CollectionLoops.noneMatch(List.<Integer>of(), value -> true));
        assertTrue(CollectionLoops.maxInt(List.of(), Integer::intValue).isEmpty());
    }
}

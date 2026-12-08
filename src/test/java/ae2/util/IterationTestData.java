package ae2.util;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntLists;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.jupiter.params.provider.Arguments;

import java.util.List;
import java.util.OptionalLong;
import java.util.function.IntFunction;

/**
 * Primitive test-data generation without lazy traversal pipelines.
 */
public final class IterationTestData {
    private IterationTestData() {
    }

    public static List<Arguments> cachedSeeds(int count) {
        var cases = new ObjectArrayList<Arguments>(count * 2);
        for (int cache : new int[]{0, 10_000})
            for (int seed = 0; seed < count; seed++) cases.add(Arguments.of(cache, seed));
        return cases;
    }

    public static IntArrayList range(int start, int end) {
        var values = new IntArrayList(Math.max(0, end - start));
        for (int value = start; value < end; value++) values.add(value);
        return values;
    }

    public static IntArrayList rangeClosed(int start, int end) {
        return range(start, Math.addExact(end, 1));
    }

    public static int[] distinctInts(int... source) {
        var seen = new IntOpenHashSet();
        var values = new IntArrayList(source.length);
        for (int value : source) if (seen.add(value)) values.add(value);
        return values.toIntArray();
    }

    public static <T> ObjectArrayList<T> map(IntArrayList source, IntFunction<? extends T> mapper) {
        int size = source.size();
        var result = new ObjectArrayList<T>(size);
        int[] elements = source.elements();
        for (int i = 0; i < size; i++) result.add(mapper.apply(elements[i]));
        return result;
    }

    public static <T> ObjectArrayList<T> map(int[] source, IntFunction<? extends T> mapper) {
        var result = new ObjectArrayList<T>(source.length);
        for (int value : source) result.add(mapper.apply(value));
        return result;
    }

    public static int sum(int[] values) {
        int result = 0;
        for (int value : values) result += value;
        return result;
    }

    public static List<Integer> boxed(int[] values) {
        return IntLists.unmodifiable(new IntArrayList(values));
    }

    public static OptionalLong min(long[] values) {
        if (values.length == 0) return OptionalLong.empty();
        long result = Long.MAX_VALUE;
        for (long value : values) result = Math.min(result, value);
        return OptionalLong.of(result);
    }

    public static OptionalLong max(long[] values) {
        if (values.length == 0) return OptionalLong.empty();
        long result = Long.MIN_VALUE;
        for (long value : values) result = Math.max(result, value);
        return OptionalLong.of(result);
    }
}

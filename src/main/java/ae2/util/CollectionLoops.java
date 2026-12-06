package ae2.util;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.RandomAccess;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

/** Eager, single-pass collection operations with iterator-free traversal of array-backed lists. */
public final class CollectionLoops {
    private CollectionLoops() { }

    @SuppressWarnings("unchecked")
    public static <T> void forEach(Iterable<? extends T> source, Consumer<? super T> action) {
        if (source instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0, size = list.size(); i < size; i++) action.accept((T) elements[i]);
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            for (int i = 0, size = list.size(); i < size; i++) action.accept((T) list.get(i));
        } else {
            var iterator = source.iterator();
            while (iterator.hasNext()) action.accept(iterator.next());
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> boolean matches(Iterable<? extends T> source, Predicate<? super T> test, boolean all) {
        if (source instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0, size = list.size(); i < size; i++) if (test.test((T) elements[i]) != all) return !all;
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            for (int i = 0, size = list.size(); i < size; i++) if (test.test((T) list.get(i)) != all) return !all;
        } else {
            var iterator = source.iterator();
            while (iterator.hasNext()) if (test.test(iterator.next()) != all) return !all;
        }
        return all;
    }

    public static <T> boolean anyMatch(Iterable<? extends T> source, Predicate<? super T> test) {
        return matches(source, test, false);
    }

    public static <T> boolean allMatch(Iterable<? extends T> source, Predicate<? super T> test) {
        return matches(source, test, true);
    }

    public static <T> boolean noneMatch(Iterable<? extends T> source, Predicate<? super T> test) {
        return !matches(source, test, false);
    }

    public static <T> boolean anyMatch(T[] source, Predicate<? super T> test) {
        for (var item : source) if (test.test(item)) return true;
        return false;
    }

    public static <T> boolean allMatch(T[] source, Predicate<? super T> test) {
        for (var item : source) if (!test.test(item)) return false;
        return true;
    }

    public static <T> boolean noneMatch(T[] source, Predicate<? super T> test) {
        return !anyMatch(source, test);
    }

    public static <T> ObjectArrayList<T> copy(Iterable<? extends T> source) {
        var result = new ObjectArrayList<T>();
        forEach(source, result::add);
        return result;
    }

    public static <T, R> ObjectArrayList<R> map(Iterable<? extends T> source, Function<? super T, ? extends R> mapper) {
        var result = new ObjectArrayList<R>();
        forEach(source, item -> result.add(mapper.apply(item)));
        return result;
    }

    public static <T, R> List<R> mapImmutable(Iterable<? extends T> source, Function<? super T, ? extends R> mapper) {
        return ObjectLists.unmodifiable(map(source, mapper));
    }

    @SuppressWarnings("unchecked")
    public static <T, R> ObjectArrayList<R> mapLimited(Iterable<? extends T> source, int limit,
                                                       Function<? super T, ? extends R> mapper) {
        if (limit < 0) throw new IllegalArgumentException("Negative limit");
        var result = new ObjectArrayList<R>();
        if (source instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0, size = Math.min(limit, list.size()); i < size; i++) result.add(mapper.apply((T) elements[i]));
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            for (int i = 0, size = Math.min(limit, list.size()); i < size; i++) result.add(mapper.apply((T) list.get(i)));
        } else {
            var iterator = source.iterator();
            for (int i = 0; i < limit && iterator.hasNext(); i++) result.add(mapper.apply(iterator.next()));
        }
        return result;
    }

    public static <T, R> List<R> mapImmutableLimited(Iterable<? extends T> source, int limit,
                                                    Function<? super T, ? extends R> mapper) {
        return ObjectLists.unmodifiable(mapLimited(source, limit, mapper));
    }

    public static <T> List<T> sortedLimited(Iterable<? extends T> source, Comparator<? super T> comparator, int limit) {
        if (limit < 0) throw new IllegalArgumentException("Negative limit");
        var result = sorted(source, comparator);
        result.size(Math.min(limit, result.size()));
        return ObjectLists.unmodifiable(result);
    }

    @SuppressWarnings("unchecked")
    public static <T> @Nullable T nthOrNull(Iterable<? extends T> source, int index) {
        if (index < 0) return null;
        if (source instanceof ObjectArrayList<?> list) return index < list.size() ? (T) list.elements()[index] : null;
        if (source instanceof List<?> list && source instanceof RandomAccess)
            return index < list.size() ? (T) list.get(index) : null;
        var iterator = source.iterator();
        for (int i = 0; iterator.hasNext(); i++) { var item = iterator.next(); if (i == index) return item; }
        return null;
    }

    @SuppressWarnings("unchecked")
    public static <T> OptionalInt maxInt(Iterable<? extends T> source, ToIntFunction<? super T> value) {
        int result = Integer.MIN_VALUE;
        if (source instanceof ObjectArrayList<?> list) {
            int size = list.size();
            if (size == 0) return OptionalInt.empty();
            Object[] elements = list.elements();
            for (int i = 0; i < size; i++) result = Math.max(result, value.applyAsInt((T) elements[i]));
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            int size = list.size();
            if (size == 0) return OptionalInt.empty();
            for (int i = 0; i < size; i++) result = Math.max(result, value.applyAsInt((T) list.get(i)));
        } else {
            var iterator = source.iterator();
            if (!iterator.hasNext()) return OptionalInt.empty();
            while (iterator.hasNext()) result = Math.max(result, value.applyAsInt(iterator.next()));
        }
        return OptionalInt.of(result);
    }

    public static <T> ObjectArrayList<T> filter(Iterable<? extends T> source, Predicate<? super T> test) {
        var result = new ObjectArrayList<T>();
        forEach(source, item -> { if (test.test(item)) result.add(item); });
        return result;
    }

    public static <T, R> ObjectArrayList<R> filterMap(Iterable<? extends T> source, Predicate<? super T> test,
                                                    Function<? super T, ? extends R> mapper) {
        var result = new ObjectArrayList<R>();
        forEach(source, item -> { if (test.test(item)) result.add(mapper.apply(item)); });
        return result;
    }

    public static <T, R> ObjectArrayList<R> mapNotNull(Iterable<? extends T> source, Function<? super T, ? extends R> mapper) {
        var result = new ObjectArrayList<R>();
        forEach(source, item -> { var mapped = mapper.apply(item); if (mapped != null) result.add(mapped); });
        return result;
    }

    @SuppressWarnings("unchecked")
    public static <T> Optional<T> findFirst(Iterable<? extends T> source, Predicate<? super T> test) {
        if (source instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0, size = list.size(); i < size; i++) {
                var item = (T) elements[i];
                if (test.test(item)) return Optional.of(item);
            }
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            for (int i = 0, size = list.size(); i < size; i++) {
                var item = (T) list.get(i);
                if (test.test(item)) return Optional.of(item);
            }
        } else {
            var iterator = source.iterator();
            while (iterator.hasNext()) { var item = iterator.next(); if (test.test(item)) return Optional.of(item); }
        }
        return Optional.empty();
    }

    public static <T> Optional<T> findFirst(T[] source, Predicate<? super T> test) {
        for (var item : source) if (test.test(item)) return Optional.of(item);
        return Optional.empty();
    }

    public static <T> long sumLong(T[] source, ToLongFunction<? super T> value) {
        long total = 0;
        for (var item : source) total += value.applyAsLong(item);
        return total;
    }

    @SuppressWarnings("unchecked")
    public static <T> long count(Iterable<? extends T> source, Predicate<? super T> test) {
        long total = 0;
        if (source instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0, size = list.size(); i < size; i++) if (test.test((T) elements[i])) total++;
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            for (int i = 0, size = list.size(); i < size; i++) if (test.test((T) list.get(i))) total++;
        } else {
            var iterator = source.iterator();
            while (iterator.hasNext()) if (test.test(iterator.next())) total++;
        }
        return total;
    }

    @SuppressWarnings("unchecked")
    public static <T> long sumLong(Iterable<? extends T> source, ToLongFunction<? super T> value) {
        long total = 0;
        if (source instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0, size = list.size(); i < size; i++) total += value.applyAsLong((T) elements[i]);
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            for (int i = 0, size = list.size(); i < size; i++) total += value.applyAsLong((T) list.get(i));
        } else {
            var iterator = source.iterator();
            while (iterator.hasNext()) total += value.applyAsLong(iterator.next());
        }
        return total;
    }

    @SuppressWarnings("unchecked")
    public static <T> int sumInt(Iterable<? extends T> source, ToIntFunction<? super T> value) {
        int total = 0;
        if (source instanceof ObjectArrayList<?> list) {
            Object[] elements = list.elements();
            for (int i = 0, size = list.size(); i < size; i++) total += value.applyAsInt((T) elements[i]);
        } else if (source instanceof List<?> list && source instanceof RandomAccess) {
            for (int i = 0, size = list.size(); i < size; i++) total += value.applyAsInt((T) list.get(i));
        } else {
            var iterator = source.iterator();
            while (iterator.hasNext()) total += value.applyAsInt(iterator.next());
        }
        return total;
    }

    public static <T> ObjectArrayList<T> sorted(Iterable<? extends T> source, Comparator<? super T> comparator) {
        ObjectArrayList<T> result = copy(source);
        result.sort(comparator);
        return result;
    }

    public static <T> ObjectArrayList<T> distinct(Iterable<? extends T> source) {
        var result = new ObjectArrayList<T>();
        var seen = new ObjectOpenHashSet<T>();
        forEach(source, item -> { if (seen.add(item)) result.add(item); });
        return result;
    }
}

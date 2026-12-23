package ae2.api.stacks;

import ae2.api.config.FuzzyMode;
import it.unimi.dsi.fastutil.objects.Object2LongSortedMap;

import java.util.Comparator;

/** Variants sharing one item may have different NBT-dependent maximum damage, or none at all. */
final class FuzzySearch {
    private static final Comparator<Object> COMPARATOR = FuzzySearch::compare;

    private FuzzySearch() {
    }

    static AEKey2LongMap.AVLTreeMap createMap2Long() {
        return new AEKey2LongMap.AVLTreeMap(COMPARATOR);
    }

    static boolean matchesAll(AEKey filter, FuzzyMode mode) {
        return mode == FuzzyMode.IGNORE_ALL || !filter.supportsFuzzyRangeSearch();
    }

    static boolean matches(AEKey key, AEKey filter, FuzzyMode mode) {
        return matchesAll(filter, mode) || damaged(key, mode) == damaged(filter, mode);
    }

    static boolean damaged(AEKey key, FuzzyMode mode) {
        return fraction(key) > mode.breakPoint;
    }

    private static float fraction(AEKey key) {
        int max = key.getFuzzySearchMaxValue();
        // Non-damageable items can use their metadata for subtypes instead.
        return max > 0 ? (float) key.getFuzzySearchValue() / max : 0;
    }

    /** The split is only a comparison bound. All keys exactly at the threshold belong to the tail. */
    @SuppressWarnings("unchecked")
    static <K> Object2LongSortedMap<K> partition(Object2LongSortedMap<K> map, AEKey filter, FuzzyMode mode) {
        K split = (K) mode;
        return damaged(filter, mode) ? map.headMap(split) : map.tailMap(split);
    }

    private static int compare(Object a, Object b) {
        if (a instanceof FuzzyMode mode) return damaged((AEKey) b, mode) ? 1 : -1;
        if (b instanceof FuzzyMode mode) return damaged((AEKey) a, mode) ? -1 : 1;

        var left = (AEKey) a;
        var right = (AEKey) b;
        if (left == right) return 0;
        int order = Float.compare(fraction(right), fraction(left));
        if (order != 0) return order;
        order = Integer.compare(left.hashCode(), right.hashCode());
        if (order != 0 || left.equals(right)) return order;

        // Equal damage and a colliding hash must not merge distinct NBT variants.
        order = left.toTag().toString().compareTo(right.toTag().toString());
        return order != 0 ? order : Integer.compare(System.identityHashCode(left), System.identityHashCode(right));
    }
}

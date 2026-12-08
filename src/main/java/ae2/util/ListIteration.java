package ae2.util;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.List;
import java.util.RandomAccess;
import java.util.function.Consumer;

public final class ListIteration {
    private ListIteration() {
    }

    /**
     * The action must not structurally modify the list during traversal.
     */
    @SuppressWarnings("unchecked")
    public static <T> void forEach(List<? extends T> list, Consumer<? super T> action) {
        if (list.getClass() == ObjectArrayList.class) {
            Object[] elements = ((ObjectArrayList<?>) list).elements();
            for (int i = 0, size = list.size(); i < size; i++) action.accept((T) elements[i]);
        } else if (list instanceof RandomAccess) {
            for (int i = 0, size = list.size(); i < size; i++) action.accept(list.get(i));
        } else {
            for (var element : list) action.accept(element);
        }
    }
}

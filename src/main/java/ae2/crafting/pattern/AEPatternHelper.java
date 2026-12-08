package ae2.crafting.pattern;

import ae2.api.stacks.AEKey2LongMap;
import ae2.api.stacks.GenericStack;
import it.unimi.dsi.fastutil.objects.Object2LongMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;

import java.util.List;

final class AEPatternHelper {
    private AEPatternHelper() {
    }

    static ObjectArrayList<GenericStack> condenseStacks(List<GenericStack> sparseStacks) {
        AEKey2LongMap.LinkdOpenHashMap totals = new AEKey2LongMap.LinkdOpenHashMap();
        totals.defaultReturnValue(0);
        for (int i = 0, iLimit = sparseStacks.size(); i < iLimit; i++) {
            var stack = sparseStacks.get(i);
            if (stack != null) {
                long amount = stack.amount();
                long previous = totals.addTo(stack.what(), amount);
                if (amount > 0 && previous > Long.MAX_VALUE - amount) {
                    throw new IllegalArgumentException("Combined pattern amount exceeds long range.");
                }
            }
        }

        ObjectArrayList<GenericStack> result = new ObjectArrayList<>(totals.size());
        for (var entryIterator = Object2LongMaps.fastIterator(totals); entryIterator.hasNext(); ) {
            var entry = entryIterator.next();
            result.add(new GenericStack(entry.getKey(), entry.getLongValue()));
        }
        return result;
    }
}

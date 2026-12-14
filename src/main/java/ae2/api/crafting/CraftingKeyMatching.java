package ae2.api.crafting;

import ae2.api.stacks.AEKey;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/** Keys whose metadata encodes identity may only be substituted by an equal key. */
public final class CraftingKeyMatching {
    private static final List<Predicate<AEKey>> EXACT = new CopyOnWriteArrayList<>();

    private CraftingKeyMatching() {}

    public static void requireExact(Predicate<AEKey> predicate) {
        EXACT.add(predicate);
    }

    public static boolean requiresExact(AEKey key) {
        for (var rule : EXACT) if (rule.test(key)) return true;
        return false;
    }

    public static boolean permits(AEKey probe, AEKey candidate) {
        if (probe.equals(candidate)) return true;
        for (var rule : EXACT) {
            if (rule.test(probe) || rule.test(candidate)) return false;
        }
        return true;
    }
}

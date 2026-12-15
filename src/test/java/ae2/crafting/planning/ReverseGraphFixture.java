package ae2.crafting.planning;

import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;

import java.util.List;
import java.util.Map;

/** A fan-in DAG or a ring with an additional shared dependency. */
public final class ReverseGraphFixture {
    public static RecipeDefinitions definitions(List<AEKey> keys, boolean cyclic) {
        var builder = new RecipeDefinitions.Builder();
        for (int i = 0; i < keys.size(); i++) {
            int next = (i + 1) % keys.size();
            if (cyclic || next != 0) builder.input(next, new GenericStack(keys.get(next), 1), 1, false);
            int shared = keys.size() - 1;
            if (i + 1 < shared) builder.input(shared, new GenericStack(keys.get(shared), 1), 1, false);
            builder.finishMaterial(keys.get(i), null, 1);
        }
        return builder.seal(Map.of());
    }

    private ReverseGraphFixture() {}
}

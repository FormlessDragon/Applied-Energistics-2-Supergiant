package ae2.api.networking.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGrid;
import ae2.api.stacks.AEKey;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Each root-to-demand path names one provider-owned source, including for secondary outputs. */
public record CraftingRoute(Map<List<AEKey>, IPatternDetails> choices, boolean locked) {
    public static final CraftingRoute OPEN = new CraftingRoute(Map.of(), false);

    public CraftingRoute {
        var copy = new HashMap<List<AEKey>, IPatternDetails>();
        choices.forEach((path, pattern) -> {
            if (path.isEmpty()) throw new IllegalArgumentException("Empty crafting path");
            copy.put(List.copyOf(path), pattern);
        });
        choices = Map.copyOf(copy);
    }

    public boolean visibleOn(IGrid grid) {
        var service = grid.getCraftingService();
        for (var entry : choices.entrySet()) {
            boolean visible = false;
            for (var pattern : service.getCraftingFor(entry.getKey().getLast())) {
                if (pattern == entry.getValue()) {
                    visible = true;
                    break;
                }
            }
            if (!visible) return false;
        }
        return true;
    }
}

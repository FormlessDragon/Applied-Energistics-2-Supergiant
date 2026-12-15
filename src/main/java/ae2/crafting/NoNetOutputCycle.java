package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEKey;

import java.util.List;

/** A failed cycle retains its path independently of the search stack and provider network. */
public record NoNetOutputCycle(List<AEKey> items, List<IPatternDetails> patterns) {
    public NoNetOutputCycle {
        items = List.copyOf(items);
        patterns = List.copyOf(patterns);
    }
}

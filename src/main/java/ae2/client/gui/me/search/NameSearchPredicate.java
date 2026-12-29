package ae2.client.gui.me.search;

import ae2.api.stacks.AEKey;

import java.util.function.Function;
import java.util.function.Predicate;

record NameSearchPredicate(String term, Function<AEKey, String> searchName) implements Predicate<AEKey> {
    @Override
    public boolean test(AEKey what) {
        return searchName.apply(what).contains(term);
    }
}

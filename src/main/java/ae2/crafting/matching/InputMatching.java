package ae2.crafting.matching;

import ae2.api.crafting.CraftingKeyMatching;
import ae2.api.crafting.IPatternDetails.IInput;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.Function;

/** Declared stacks precede dynamic variants. The cursor never opens a group during declared traversal. */
public final class InputMatching {
    private InputMatching() {}

    /** Each advance examines one raw declaration, including protected alternatives. */
    public static final class Declarations {
        private final GenericStack[] stacks;
        private final int end;
        private int index;

        public Declarations(IInput input) {
            stacks = input.possibleInputs();
            end = stacks.length > 1 && (input.match() == IInput.Match.EXACT
                || CraftingKeyMatching.requiresExact(stacks[0].what())) ? 1 : stacks.length;
        }

        public boolean hasNext() { return index < end; }

        public GenericStack advance() {
            var stack = stacks[index++];
            return index > 1 && CraftingKeyMatching.requiresExact(stack.what()) ? null : stack;
        }
    }

    public static List<GenericStack> declared(IInput input) {
        var stacks = input.possibleInputs();
        if (stacks.length == 0) return List.of();
        var primary = stacks[0].what();
        if (input.match() == IInput.Match.EXACT || CraftingKeyMatching.requiresExact(primary))
            return List.of(stacks[0]);
        List<GenericStack> filtered = null;
        for (int i = 1; i < stacks.length; i++) {
            if (CraftingKeyMatching.requiresExact(stacks[i].what())) {
                if (filtered == null) filtered = new ArrayList<>(Arrays.asList(stacks).subList(0, i));
            } else if (filtered != null) filtered.add(stacks[i]);
        }
        return filtered == null ? Arrays.asList(stacks) : filtered;
    }

    public static boolean dynamic(IInput input, AEKey key) {
        return input.match() == IInput.Match.FUZZY && !CraftingKeyMatching.requiresExact(key);
    }

    public static Iterable<GenericStack> candidates(IInput input, Function<AEKey, Iterable<AEKey>> variants) {
        var declared = declared(input);
        if (input.match() != IInput.Match.FUZZY || variants == null) return declared;
        return () -> new Iterator<>() {
            final HashSet<GenericStack> seen = new HashSet<>();
            final HashSet<Probe> opened = new HashSet<>();
            int index;
            int probe;
            GenericStack current;
            GenericStack next;
            Iterator<AEKey> group = Collections.emptyIterator();

            @Override public boolean hasNext() {
                while (next == null) {
                    if (index < declared.size()) {
                        var stack = declared.get(index++);
                        if (seen.add(stack)) next = stack;
                    } else if (group.hasNext()) {
                        var key = group.next();
                        if (!CraftingKeyMatching.permits(current.what(), key)) continue;
                        var stack = new GenericStack(key, current.amount());
                        if (seen.add(stack)) next = stack;
                    } else if (probe < declared.size()) {
                        current = declared.get(probe++);
                        if (dynamic(input, current.what()) && opened.add(new Probe(current.what().getPrimaryKey(), current.amount())))
                            group = variants.apply(current.what()).iterator();
                    } else return false;
                }
                return true;
            }

            @Override public GenericStack next() {
                if (!hasNext()) throw new NoSuchElementException();
                var result = next;
                next = null;
                return result;
            }
        };
    }

    private record Probe(Object primary, long amount) {
        @Override public boolean equals(Object obj) {
            return obj instanceof Probe other && primary == other.primary && amount == other.amount;
        }
        @Override public int hashCode() {
            return 31 * System.identityHashCode(primary) + Long.hashCode(amount);
        }
    }
}

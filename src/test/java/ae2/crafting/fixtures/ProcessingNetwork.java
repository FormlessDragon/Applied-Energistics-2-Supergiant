package ae2.crafting.fixtures;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.pattern.AEProcessingPattern;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;

import java.util.List;

/** Processing and substitution networks usable by a grid fixture or the in-game tree provider. */
public record ProcessingNetwork(List<IPatternDetails> patterns, AEItemKey seed, AEItemKey fuel, AEItemKey target,
                                int quantity) {
    public static ProcessingNetwork create(boolean cycle) {
        var seed = AEItemKey.of(new ItemStack(Blocks.GRAVEL));
        var fuel = AEItemKey.of(new ItemStack(Blocks.COBBLESTONE));
        var left = AEItemKey.of(new ItemStack(Blocks.CLAY));
        var right = AEItemKey.of(new ItemStack(Blocks.SAND));
        var target = AEItemKey.of(new ItemStack(Blocks.GLASS));
        if (cycle) {
            return new ProcessingNetwork(List.of(
                process(List.of(one(seed), one(fuel)), one(left)),
                process(List.of(one(left)), one(right)),
                process(List.of(one(right)), one(target), new GenericStack(seed, 2))), seed, fuel, target, 4);
        }
        var choice = new IPatternDetails.IInput() {
            public Match match() { return Match.EXPLICIT; }
            public GenericStack[] possibleInputs() { return new GenericStack[]{one(seed), one(fuel)}; }
            public long getMultiplier() { return 1; }
            public boolean isValid(AEKey key, World world) { return key.equals(seed) || key.equals(fuel); }
            public AEKey getRemainingKey(AEKey input) { return null; }
        };
        var locked = process(List.of(one(seed)), one(left));
        var alternative = new IPatternDetails() {
            public AEItemKey getDefinition() { return AEItemKey.of(new ItemStack(Items.BOOK)); }
            public IInput[] getInputs() { return new IInput[]{choice, locked.getInputs()[0]}; }
            public List<GenericStack> getOutputs() { return List.of(one(right)); }
        };
        return new ProcessingNetwork(List.of(alternative, process(List.of(one(right)), one(target))),
            seed, fuel, target, 1);
    }

    /** Every branch in the processing chain returns to the same seed through the final recipe. */
    public static ProcessingNetwork ring(int length) {
        if (length < 2) throw new IllegalArgumentException("Cycle requires at least two patterns");
        var seed = AEItemKey.of(new ItemStack(Blocks.GRAVEL));
        var fuel = AEItemKey.of(new ItemStack(Blocks.COBBLESTONE));
        var target = AEItemKey.of(new ItemStack(Blocks.GLASS));
        var patterns = new java.util.ArrayList<IPatternDetails>(length);
        var previous = seed;
        for (int i = 1; i < length; i++) {
            var stack = new ItemStack(Blocks.CLAY);
            var tag = new net.minecraft.nbt.NBTTagCompound();
            tag.setInteger("step", i);
            stack.setTagCompound(tag);
            var next = AEItemKey.of(stack);
            patterns.add(process(i == 1 ? List.of(one(previous), one(fuel)) : List.of(one(previous)), one(next)));
            previous = next;
        }
        patterns.add(process(List.of(one(previous)), one(target), new GenericStack(seed, 2)));
        return new ProcessingNetwork(List.copyOf(patterns), seed, fuel, target, 4);
    }

    /** A provider-owned recipe separates two stretches of immutable processing definitions. */
    public static ProcessingNetwork mixedRing(int length) {
        var ring = ring(length);
        var patterns = new java.util.ArrayList<>(ring.patterns());
        int middle = length / 2;
        var recipe = patterns.get(middle);
        patterns.set(middle, new IPatternDetails() {
            public AEItemKey getDefinition() { return recipe.getDefinition(); }
            public IInput[] getInputs() { return recipe.getInputs(); }
            public List<GenericStack> getOutputs() { return recipe.getOutputs(); }
        });
        return new ProcessingNetwork(List.copyOf(patterns), ring.seed(), ring.fuel(), ring.target(), ring.quantity());
    }

    private static GenericStack one(AEKey key) { return new GenericStack(key, 1); }

    private static AEProcessingPattern process(List<GenericStack> inputs, GenericStack... outputs) {
        var encoded = new ItemStack(Items.PAPER);
        AEProcessingPattern.encode(encoded, inputs, List.of(outputs));
        return new AEProcessingPattern(AEItemKey.of(encoded));
    }
}

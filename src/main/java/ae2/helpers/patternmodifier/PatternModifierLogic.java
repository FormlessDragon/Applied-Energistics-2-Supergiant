package ae2.helpers.patternmodifier;

import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapEncoders;
import ae2.api.starmap.StarmapPatternForm;
import ae2.core.AELog;
import ae2.core.definitions.AEItems;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import com.google.common.primitives.Ints;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;

public final class PatternModifierLogic {
    private static final int REENCODE_FAILURE_WARNING_LIMIT = 8;
    private static final VarHandle REENCODE_FAILURE_WARNING_COUNT;
    private static volatile int reencodeFailureWarningCount;

    static {
        try {
            REENCODE_FAILURE_WARNING_COUNT = MethodHandles.lookup().findStaticVarHandle(PatternModifierLogic.class,
                "reencodeFailureWarningCount", int.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private PatternModifierLogic() {
    }

    public static ItemStack clearPattern(ItemStack stack) {
        if (PatternDetailsHelper.isEncodedPattern(stack)) {
            return AEItems.BLANK_PATTERN.stack(stack.getCount());
        }
        return stack;
    }

    public static boolean isEncodedPattern(ItemStack stack, World world) {
        return PatternDetailsHelper.decodePattern(stack, world) != null;
    }

    public static ItemStack modifyAmounts(ItemStack stack, World world, int factor, boolean divide) {
        return modifyAmounts(stack, world, (long) factor, divide);
    }

    public static ItemStack modifyAmounts(ItemStack stack, World world, long factor, boolean divide) {
        if (factor <= 1) {
            return stack;
        }

        IPatternDetails details = PatternDetailsHelper.decodePattern(stack, world);
        if (!(details instanceof AEProcessingPattern pattern)) {
            return stack;
        }

        List<GenericStack> inputs = pattern.getSparseInputs();
        List<GenericStack> outputs = pattern.getSparseOutputs();
        if (!canModify(inputs, factor, divide) || !canModify(outputs, factor, divide)) {
            return stack;
        }

        ItemStack newPattern = PatternDetailsHelper.encodeProcessingPattern(
            modifyStacks(inputs, factor, divide),
            modifyStacks(outputs, factor, divide),
            pattern.getRecipeTypeUid());
        return validatedReplacement(stack, newPattern, world);
    }

    public static ItemStack replace(ItemStack stack, World world, ItemStack replacementTarget, ItemStack replacement) {
        return replace(stack, world, replacementTarget, replacement, false);
    }

    public static ItemStack replace(ItemStack stack, World world, ItemStack replacementTarget, ItemStack replacement,
                                    boolean matchAmount) {
        var from = GenericStack.fromItemStack(replacementTarget);
        var to = GenericStack.fromItemStack(replacement);
        if (from == null || (matchAmount ? from.equals(to) : to != null && from.what().equals(to.what()))) return stack;

        var details = PatternDetailsHelper.decodePattern(stack, world);
        List<GenericStack> oldInputs, oldOutputs;
        if (details instanceof AEProcessingPattern pattern) {
            oldInputs = pattern.getSparseInputs();
            oldOutputs = pattern.getSparseOutputs();
        } else if (details instanceof AECraftingPattern pattern) {
            oldInputs = pattern.getSparseInputs();
            oldOutputs = pattern.getSparseOutputs();
        } else {
            return stack;
        }

        var inputs = replaceStacks(oldInputs, from, to, matchAmount);
        var outputs = replaceStacks(oldOutputs, from, to, matchAmount);
        if (inputs == oldInputs && outputs == oldOutputs) return stack;
        try {
            if (details instanceof AEProcessingPattern processing) {
                var updated = PatternDetailsHelper.encodeProcessingPattern(inputs, outputs, processing.getRecipeTypeUid());
                return validatedReplacement(stack, updated, world);
            }

            var encoder = StarmapEncoders.get(StarmapEncoders.CRAFTING);
            var form = encoder.open(details);
            if (outputs.getFirst() == null) return stack;
            var updated = encoder.encode(world, new StarmapPatternForm(form.type(), inputs, outputs, form.options()));
            var decoded = PatternDetailsHelper.decodePattern(updated, world);
            if (!(decoded instanceof AECraftingPattern crafting) || !outputs.getFirst().equals(crafting.getPrimaryOutput())
                || !inputs.equals(crafting.getSparseInputs())) return stack;
            updated.setCount(stack.getCount());
            return updated;
        } catch (RuntimeException exception) {
            warnReencodeFailure("replacing pattern contents", exception);
            return stack;
        }
    }

    public static ItemStack setCraftingProperty(ItemStack stack, World world, CraftingProperty property, boolean value) {
        IPatternDetails details = PatternDetailsHelper.decodePattern(stack, world);
        if (!(details instanceof AECraftingPattern pattern)) {
            return stack;
        }

        boolean substitute = property == CraftingProperty.SUBSTITUTE ? value : pattern.canSubstitute();
        boolean substituteFluids = property == CraftingProperty.FLUID_SUBSTITUTE ? value : pattern.canSubstituteFluids();
        try {
            ItemStack newPattern = PatternDetailsHelper.encodeCraftingPattern(
                pattern.getRecipe(),
                itemize(pattern.getSparseInputs()),
                itemize(pattern.getSparseOutputs().getFirst()),
                substitute,
                substituteFluids);
            return validatedReplacement(stack, newPattern, world);
        } catch (RuntimeException exception) {
            warnReencodeFailure("changing a crafting-pattern property", exception);
            return stack;
        }
    }

    private static boolean canModify(List<GenericStack> stacks, long factor, boolean divide) {
        for (GenericStack stack : stacks) {
            if (stack == null) {
                continue;
            }
            if (divide) {
                if (stack.amount() % factor != 0) {
                    return false;
                }
            } else {
                if (stack.amount() > Long.MAX_VALUE / factor) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<GenericStack> modifyStacks(List<GenericStack> stacks, long factor, boolean divide) {
        List<GenericStack> result = new ObjectArrayList<>(stacks.size());
        for (GenericStack stack : stacks) {
            if (stack == null) {
                result.add(null);
            } else {
                long amount = divide ? stack.amount() / factor : stack.amount() * factor;
                result.add(new GenericStack(stack.what(), amount));
            }
        }
        return result;
    }

    private static List<GenericStack> replaceStacks(List<GenericStack> stacks, GenericStack from,
                                                    @Nullable GenericStack to, boolean matchAmount) {
        var result = stacks;
        for (int i = 0; i < stacks.size(); i++) {
            var value = stacks.get(i);
            if (value == null || !from.what().equals(value.what()) || matchAmount && from.amount() != value.amount()) continue;
            if (result == stacks) result = new ObjectArrayList<>(stacks);
            result.set(i, to == null || matchAmount ? to : new GenericStack(to.what(), value.amount()));
        }
        return result;
    }

    private static ItemStack[] itemize(List<GenericStack> stacks) {
        ItemStack[] items = new ItemStack[stacks.size()];
        for (int i = 0; i < stacks.size(); i++) {
            items[i] = itemize(stacks.get(i));
        }
        return items;
    }

    private static ItemStack itemize(@Nullable GenericStack stack) {
        if (stack != null && stack.what() instanceof AEItemKey itemKey) {
            return itemKey.toStack(Ints.saturatedCast(stack.amount()));
        }
        return ItemStack.EMPTY;
    }

    private static ItemStack validatedReplacement(ItemStack original, ItemStack updated, World world) {
        if (PatternDetailsHelper.decodePattern(updated, world) == null) return original;
        updated.setCount(original.getCount());
        return updated;
    }

    private static void warnReencodeFailure(String operation, RuntimeException exception) {
        int warningIndex;
        while (true) {
            warningIndex = reencodeFailureWarningCount;
            if (warningIndex > REENCODE_FAILURE_WARNING_LIMIT
                || REENCODE_FAILURE_WARNING_COUNT.compareAndSet(warningIndex, warningIndex + 1)) {
                break;
            }
        }
        if (warningIndex < REENCODE_FAILURE_WARNING_LIMIT) {
            AELog.warn(exception, "Failed to re-encode a pattern while %s", operation);
        } else if (warningIndex == REENCODE_FAILURE_WARNING_LIMIT) {
            AELog.warn("Suppressing further pattern re-encoding failure warnings");
        }
    }

    public enum CraftingProperty {
        SUBSTITUTE,
        FLUID_SUBSTITUTE
    }
}

package ae2.crafting.pattern;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.PatternDetailsTooltip;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import ae2.container.ContainerConstants;
import ae2.core.definitions.AEItems;
import ae2.core.localization.GuiText;
import ae2.core.localization.PlayerMessages;
import ae2.crafting.CraftingCalculation;
import ae2.crafting.CraftingEventSimulation;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.client.util.ITooltipFlag;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.util.NonNullList;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import net.minecraftforge.common.crafting.IShapedRecipe;
import net.minecraftforge.common.util.RecipeMatcher;
import net.minecraftforge.oredict.ShapedOreRecipe;
import net.minecraftforge.oredict.ShapelessOreRecipe;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

public class AECraftingPattern implements IAssemblerPattern {
    public static final int CRAFTING_GRID_DIMENSION = 3;
    public static final int CRAFTING_GRID_SLOTS = CRAFTING_GRID_DIMENSION * CRAFTING_GRID_DIMENSION;
    private static final String ENCODED_CRAFTING_PATTERN = "encoded_crafting_pattern";
    private static final String DIRECT_FLUID_INPUTS = "fluidInputs";
    private static final String LEGACY_FLUID_SUBSTITUTION = "canSubstituteFluids";
    private static final String RECIPE_ITEM = "recipeItem";
    private final AEItemKey definition;
    private final boolean canSubstitute;
    private final boolean encodeFluids;
    private final IRecipe recipe;
    private boolean fixedOutputVerified;
    private final List<GenericStack> recipeInputs;
    private final List<GenericStack> sparseInputs;
    private final int[] sparseToCompressed = new int[9];
    private final Input[] inputs;
    private final ItemStack output;
    private final List<GenericStack> outputsArray;

    public AECraftingPattern(AEItemKey definition, World level) {
        this.definition = definition;
        var encoded = getEncodedTag(definition);
        if (encoded == null) {
            throw new IllegalArgumentException("Given item does not encode a crafting pattern: " + definition);
        }

        this.canSubstitute = encoded.getBoolean("canSubstitute");
        boolean legacyFluids = !encoded.hasKey(DIRECT_FLUID_INPUTS) && encoded.getBoolean(LEGACY_FLUID_SUBSTITUTION);
        this.encodeFluids = legacyFluids || encoded.getBoolean(DIRECT_FLUID_INPUTS);
        var inputTags = encoded.getTagList("in", 10);
        if (inputTags.tagCount() != CRAFTING_GRID_SLOTS) {
            throw new IllegalArgumentException("Crafting pattern must contain exactly " + CRAFTING_GRID_SLOTS
                + " input slots.");
        }

        var recipeId = new ResourceLocation(encoded.getString("recipeId"));
        var items = new ItemStack[CRAFTING_GRID_SLOTS];
        for (int i = 0; i < items.length; i++) {
            var tag = inputTags.getCompoundTagAt(i);
            items[i] = new ItemStack(tag.hasKey(RECIPE_ITEM, 10) ? tag.getCompoundTag(RECIPE_ITEM) : tag);
        }
        this.output = new ItemStack(encoded.getCompoundTag("out"));
        if (this.output.isEmpty()) {
            throw new IllegalStateException("The recipe " + recipeId + " produced an empty item stack result.");
        }
        // Resolve against the original grid, including the container item behind each direct fluid input.
        this.recipe = CraftingPatternRecipes.resolve(definition, recipeId, items, output, level, canSubstitute);
        this.recipeInputs = Collections.unmodifiableList(getCraftingInputs(Arrays.asList(items)));
        this.sparseInputs = readInputs(inputTags, items, legacyFluids);
        this.outputsArray = Collections.singletonList(Objects.requireNonNull(GenericStack.fromItemStack(this.output)));

        // A recipe may distinguish equal items by slot, both for substitution and for its remainders. Keep the
        // occupied slots separate; there are at most nine. Merging by item identity loses that recipe information.
        var slotInputs = new ObjectArrayList<Input>();
        var ingredientOrder = canSubstitute ? ingredientOrder(items) : null;
        Arrays.fill(this.sparseToCompressed, -1);
        for (int i = 0; i < 9; ++i) {
            var input = sparseInputs.get(i);
            if (input == null) continue;
            sparseToCompressed[i] = slotInputs.size();
            slotInputs.add(new Input(i, input, ingredientOrder));
        }
        this.inputs = slotInputs.toArray(new Input[0]);
    }

    public static void encode(ItemStack result, IRecipe recipe, ItemStack[] sparseInputs, ItemStack output,
                              boolean allowSubstitutes, boolean encodeFluidInputs) {
        Objects.requireNonNull(recipe, "recipe");
        Objects.requireNonNull(sparseInputs, "sparseInputs");
        Objects.requireNonNull(output, "output");
        Objects.requireNonNull(recipe.getRegistryName(), "recipe not registered");

        var encoded = new NBTTagCompound();
        encoded.setTag("in", writeInputs(recipe, sparseInputs, encodeFluidInputs));
        var outputTag = new NBTTagCompound();
        output.writeToNBT(outputTag);
        encoded.setTag("out", outputTag);
        encoded.setString("recipeId", recipe.getRegistryName().toString());
        encoded.setBoolean("canSubstitute", allowSubstitutes);
        // Keep ordinary item-only definitions byte-for-byte compatible with existing patterns.
        encoded.setBoolean(encodeFluidInputs ? DIRECT_FLUID_INPUTS : LEGACY_FLUID_SUBSTITUTION, encodeFluidInputs);
        result.setTagInfo(ENCODED_CRAFTING_PATTERN, encoded);
    }

    public static PatternDetailsTooltip getInvalidPatternTooltip(ItemStack stack, World ignoredWorld,
                                                                 @Nullable Exception ignoredCause,
                                                                 boolean ignoredFlags) {
        var tooltip = new PatternDetailsTooltip(PatternDetailsTooltip.OUTPUT_TEXT_CRAFTS);

        var tag = stack.getTagCompound();
        var encoded = tag != null && tag.hasKey(ENCODED_CRAFTING_PATTERN, 10) ? tag.getCompoundTag(ENCODED_CRAFTING_PATTERN) : null;
        if (encoded != null) {
            var inputs = encoded.getTagList("in", 10);
            for (int i = 0; i < inputs.tagCount(); i++) {
                var inputTag = inputs.getCompoundTagAt(i);
                var input = inputTag.hasKey(RECIPE_ITEM) ? GenericStack.readTag(inputTag)
                    : GenericStack.fromItemStack(new ItemStack(inputTag));
                if (input != null) tooltip.addInput(input.what(), input.amount());
            }

            var output = new ItemStack(encoded.getCompoundTag("out"));
            if (!output.isEmpty()) {
                tooltip.addOutput(AEItemKey.of(output), output.getCount());
            }

            if (encoded.getBoolean("canSubstitute")) {
                tooltip.addProperty(GuiText.PatternTooltipSubstitutions.text());
            }

            if (encoded.getBoolean(DIRECT_FLUID_INPUTS) || encoded.getBoolean(LEGACY_FLUID_SUBSTITUTION)) {
                tooltip.addProperty(GuiText.PatternTooltipFluidSubstitutions.text());
            }

            if (encoded.hasKey("recipeId", 8)) {
                tooltip.addProperty(GuiText.Recipe.text(),
                    new TextComponentString(encoded.getString("recipeId")));
            }
        }

        return tooltip;
    }

    private static InventoryCrafting createCraftingInventory(int width, int height) {
        return new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, width, height);
    }

    public static List<GenericStack> getCraftingInputs(List<ItemStack> stacks) {
        var result = new GenericStack[stacks.size()];
        for (int x = 0, xLimit = stacks.size(); x < xLimit; ++x) {
            if (!stacks.get(x).isEmpty()) {
                result[x] = GenericStack.fromItemStack(stacks.get(x));
            }
        }
        return Arrays.asList(result);
    }

    @Nullable
    private static NBTTagCompound getEncodedTag(AEItemKey definition) {
        var stack = Objects.requireNonNull(definition.getReadOnlyStack());
        NBTTagCompound tag = stack.getTagCompound();
        if (tag == null || tag.isEmpty()) {
            return null;
        }
        return tag.hasKey(ENCODED_CRAFTING_PATTERN, 10) ? tag.getCompoundTag(ENCODED_CRAFTING_PATTERN) : null;
    }

    private static NBTTagList writeInputs(IRecipe recipe, ItemStack[] stacks, boolean encodeFluids) {
        var list = new NBTTagList();
        var fluids = encodeFluids ? CraftingFluidInputs.find(recipe, stacks, false) : null;
        for (int i = 0; i < stacks.length; i++) {
            var stack = stacks[i];
            var tag = new NBTTagCompound();
            if (stack != null && !stack.isEmpty()) {
                stack.writeToNBT(tag);
                if (fluids != null && fluids[i] != null) {
                    var fluid = GenericStack.writeTag(fluids[i]);
                    fluid.setTag(RECIPE_ITEM, tag);
                    tag = fluid;
                }
            }
            list.appendTag(tag);
        }
        return list;
    }

    // Two recipes can have identical inputs and outputs but return different vessels. During recovery
    // keep looking if the candidate would consume a container that the pattern supplies only virtually.
    static boolean acceptsSavedFluids(AEItemKey definition, IRecipe recipe, ItemStack[] items) {
        var encoded = getEncodedTag(definition);
        if (encoded == null || !encoded.getBoolean(DIRECT_FLUID_INPUTS)) return true;
        var list = encoded.getTagList("in", 10);
        GenericStack[] checked = null;
        for (int i = 0; i < items.length; i++) {
            var tag = list.getCompoundTagAt(i);
            if (!tag.hasKey(RECIPE_ITEM)) continue;
            if (checked == null) checked = CraftingFluidInputs.find(recipe, items, false);
            if (checked[i] == null || !checked[i].equals(GenericStack.readTag(tag))) return false;
        }
        return true;
    }

    private List<GenericStack> readInputs(NBTTagList list, ItemStack[] items, boolean legacyFluids) {
        // Boolean-only patterns used to infer bucket contents on every read. Interpret their
        // original eligible slots as fixed fluid inputs, without mutating the saved definition.
        var checked = legacyFluids ? CraftingFluidInputs.find(recipe, items, true) : null;
        var result = recipeInputs;
        for (int i = 0; i < items.length; i++) {
            var tag = list.getCompoundTagAt(i);
            GenericStack fluid = null;
            if (tag.hasKey(RECIPE_ITEM) || tag.hasKey(GenericStack.AMOUNT_FIELD)) {
                fluid = GenericStack.readTag(tag);
                if (checked == null) checked = CraftingFluidInputs.find(recipe, items, false);
                if (!encodeFluids || legacyFluids || !AEFluidKey.is(fluid) || !fluid.equals(checked[i])) {
                    throw new IllegalArgumentException("Invalid encoded fluid input at slot " + i);
                }
            } else if (legacyFluids) {
                fluid = checked[i];
            }
            if (fluid == null) continue;
            if (result == recipeInputs) result = new ObjectArrayList<>(recipeInputs);
            result.set(i, fluid);
        }
        return result == recipeInputs ? recipeInputs : Collections.unmodifiableList(result);
    }

    @Override
    public boolean canCopy() {
        return true;
    }

    @Override
    public AEKey getCopyMaterial() {
        return AEItemKey.of(AEItems.BLANK_PATTERN.asItem());
    }

    @Override
    public int hashCode() {
        return definition.hashCode();
    }

    @Override
    public boolean equals(Object obj) {
        return obj != null && obj.getClass() == getClass() && ((AECraftingPattern) obj).definition.equals(definition);
    }

    @Override
    public AEItemKey getDefinition() {
        return definition;
    }

    @Override
    public IInput[] getInputs() {
        return inputs;
    }

    @Override
    public List<GenericStack> getOutputs() {
        return outputsArray;
    }

    public ResourceLocation getRecipeId() {
        return Objects.requireNonNull(this.recipe.getRegistryName());
    }

    @Override
    public boolean canSubstitute() {
        return canSubstitute;
    }

    @Override
    public boolean canSubstituteFluids() {
        return false;
    }

    /** Retain the editor setting even if this particular recipe has no convertible containers. */
    public boolean isFluidInputEnabled() {
        return encodeFluids;
    }

    /** The network inputs, including the exact fluid amount for each converted slot. */
    public List<GenericStack> getSparseInputs() {
        return sparseInputs;
    }

    /** The editable item grid expected by the Minecraft recipe, including virtual containers. */
    public List<GenericStack> getRecipeInputs() {
        return recipeInputs;
    }

    public boolean hasFluidInputs() {
        return sparseInputs != recipeInputs;
    }

    /** A merged push is represented by one grid but must pay for every copy of each fluid slot. */
    public boolean acceptsFluidInputs(KeyCounter[] table, int copies) {
        if (!hasFluidInputs()) return true;
        if (table.length != inputs.length || copies <= 0) return false;
        for (int i = 0; i < inputs.length; i++) {
            var fluid = inputs[i].possibleInputs[0];
            if (!AEFluidKey.is(fluid)) continue;
            if (table[i] == null || table[i].size() != 1
                || table[i].get(fluid.what()) != fluid.amount() * copies) return false;
        }
        return true;
    }

    public int getCompressedInputIndex(int sparseIndex) {
        if (sparseIndex < 0 || sparseIndex >= sparseToCompressed.length) {
            return -1;
        }
        return sparseToCompressed[sparseIndex];
    }

    public List<GenericStack> getSparseOutputs() {
        return outputsArray;
    }

    public IRecipe getRecipe() {
        return recipe;
    }

    // The recipe's declaration order can differ from the encoded layout. Match against the item
    // templates, including containers that have already become fixed fluid inputs in the network.
    private int @Nullable [] ingredientOrder(ItemStack[] items) {
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> ingredientOrder(items));
        }
        var ingredients = recipe.getIngredients();
        if (ingredients.isEmpty()) return null;
        if (recipe instanceof ShapelessRecipes || recipe instanceof ShapelessOreRecipe) {
            var occupied = new ObjectArrayList<ItemStack>(items.length);
            for (var item : items) if (!item.isEmpty()) occupied.add(item);
            return RecipeMatcher.findMatches(occupied, ingredients);
        }
        if (!(recipe instanceof IShapedRecipe shaped)) return null;
        int width = shaped.getRecipeWidth();
        int[] order = new int[items.length];
        int count = 0;
        boolean normal = true, mirrored = width > 1 && (recipe instanceof ShapedRecipes || recipe instanceof ShapedOreRecipe);
        for (int slot = 0; slot < items.length; slot++) {
            if (items[slot].isEmpty()) continue;
            int index = getShapedRecipeIngredientIndex(slot, width);
            order[count++] = index;
            if (!mirrored) continue;
            int mirror = index + width - 1 - 2 * (index % width);
            normal &= index >= 0 && index < ingredients.size() && ingredients.get(index).apply(items[slot]);
            mirrored = mirror >= 0 && mirror < ingredients.size() && ingredients.get(mirror).apply(items[slot]);
        }
        if (!normal && mirrored) {
            for (int i = 0; i < count; i++) order[i] += width - 1 - 2 * (order[i] % width);
        }
        return order;
    }

    private int getShapedRecipeIngredientIndex(int slot, int recipeWidth) {
        int topOffset = 0;
        if (sparseInputs.get(0) == null && sparseInputs.get(1) == null && sparseInputs.get(2) == null) {
            topOffset++;
            if (sparseInputs.get(3) == null && sparseInputs.get(4) == null && sparseInputs.get(5) == null) {
                topOffset++;
            }
        }
        int leftOffset = 0;
        if (sparseInputs.get(0) == null && sparseInputs.get(3) == null && sparseInputs.get(6) == null) {
            leftOffset++;
            if (sparseInputs.get(1) == null && sparseInputs.get(4) == null && sparseInputs.get(7) == null) {
                leftOffset++;
            }
        }

        int slotX = slot % CRAFTING_GRID_DIMENSION - leftOffset;
        int slotY = slot / CRAFTING_GRID_DIMENSION - topOffset;
        return slotY * recipeWidth + slotX;
    }

    @Nullable
    public GenericStack getValidFluid(int slot) {
        var input = sparseInputs.get(slot);
        return AEFluidKey.is(input) ? input : null;
    }

    @Override
    public boolean isItemValid(int slot, @Nullable AEItemKey key, World level) {
        if (getValidFluid(slot) != null) return false;
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> isItemValid(slot, key, level));
        }
        if (!canSubstitute) {
            return sparseInputs.get(slot) == null && key == null
                || sparseInputs.get(slot) != null && sparseInputs.get(slot).what().equals(key);
        }

        if (key == null) {
            return sparseInputs.get(slot) == null;
        }

        var testFrame = makeCraftingInventory();
        testFrame.setInventorySlotContents(slot, key.toStack());
        if (!recipe.matches(testFrame, level)) {
            return false;
        }

        var testOutput = recipe.getCraftingResult(testFrame);
        if (RecipeGridConstraints.isStandard(recipe) && matchesOutput(testOutput)) return true;
        try {
            CraftingEventSimulation.processCraftingResult(testOutput, testFrame, level);
        } catch (RuntimeException e) {
            return false;
        }
        return matchesOutput(testOutput);
    }

    private boolean matchesOutput(ItemStack actual) {
        return matchesOutput(output, actual);
    }

    static boolean matchesOutput(ItemStack output, ItemStack actual) {
        if (actual.isEmpty()) return false;
        var expectedTag = output.getTagCompound();
        var actualTag = actual.getTagCompound();
        if ((expectedTag == null) == (actualTag == null)) return ItemStack.areItemStacksEqual(output, actual);
        // A callback can leave an empty compound on an otherwise untagged result. Neither stack is ours to edit.
        return (expectedTag == null ? actualTag : expectedTag).isEmpty()
            && output.getItem() == actual.getItem() && output.itemDamage == actual.itemDamage
            && output.getCount() == actual.getCount() && output.areCapsCompatible(actual);
    }

    @Override
    public boolean isSlotEnabled(int slot) {
        return sparseInputs.get(slot) != null;
    }

    /**
     * Candidate filtering for joint allocation; a single replacement need not match against the encoded grid.
     */
    public boolean isInputCandidate(IInput input, AEKey key) {
        if (key.matches(input.possibleInputs()[0])) return true;
        if (AEFluidKey.is(input.possibleInputs()[0]) || !canSubstitute || !(key instanceof AEItemKey item)) return false;

        // Custom recipes (including subclasses) can implement coupled substitutions in matches().
        if (!RecipeGridConstraints.isStandard(recipe)) {
            return !(input instanceof Input candidate)
                || RecipeGridConstraints.mayMatch(recipe, candidate.slot, sparseToCompressed[candidate.slot], item);
        }
        var ingredients = recipe.getIngredients();
        if (input instanceof Input candidate && recipe instanceof IShapedRecipe shaped) {
            // Only ingredients that can cover this slot, including every offset and horizontal mirror.
            // A metadata variant accepted elsewhere in a 3x3 recipe need not be tried in all nine slots.
            int width = shaped.getRecipeWidth(), height = shaped.getRecipeHeight();
            int x = candidate.slot % CRAFTING_GRID_DIMENSION, y = candidate.slot / CRAFTING_GRID_DIMENSION;
            int lastRow = Math.min(y, height - 1), lastColumn = Math.min(x, width - 1);
            for (int row = Math.max(0, y + height - CRAFTING_GRID_DIMENSION); row <= lastRow; row++) {
                for (int column = Math.max(0, x + width - CRAFTING_GRID_DIMENSION); column <= lastColumn; column++) {
                    int mirror = width - 1 - column;
                    if (item.matches(ingredients.get(row * width + column))
                        || mirror != column && item.matches(ingredients.get(row * width + mirror))) return true;
                }
            }
            return false;
        }
        for (int i = 0, size = ingredients.size(); i < size; i++) {
            var ingredient = ingredients.get(i);
            if (ingredient != Ingredient.EMPTY && item.matches(ingredient)) return true;
        }
        return false;
    }

    /** Called on the tick thread with all candidates, including any undeclared fallback variants. */
    public boolean hasFixedGridReturns(List<List<GenericStack>> choices) {
        return getClass() == AECraftingPattern.class && RecipeGridConstraints.fixedReturns(recipe, choices);
    }

    @Override
    public void fillCraftingGrid(KeyCounter[] table, CraftingGridAccessor gridAccessor) {
        for (int sparseIndex = 0; sparseIndex < CRAFTING_GRID_SLOTS; sparseIndex++) {
            int inputId = sparseToCompressed[sparseIndex];
            if (inputId != -1) {
                var list = table[inputId];

                var validFluid = getValidFluid(sparseIndex);
                if (validFluid != null) {
                    var validFluidKey = validFluid.what();
                    long requiredAmount = validFluid.amount();
                    if (list.size() == 1 && list.get(validFluidKey) >= requiredAmount) {
                        gridAccessor.set(sparseIndex, GenericStack.wrapInItemStack(validFluidKey, requiredAmount));
                        list.remove(validFluidKey, requiredAmount);
                    } else {
                        gridAccessor.set(sparseIndex, ItemStack.EMPTY);
                    }
                    continue;
                }

                for (var entry : list) {
                    if (entry.getLongValue() > 0 && entry.getKey() instanceof AEItemKey itemKey) {
                        gridAccessor.set(sparseIndex, itemKey.toStack());
                        list.remove(itemKey, 1);
                        break;
                    }
                }
            }
        }
    }

    @Override
    public ItemStack assemble(InventoryCrafting input, World level) {
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> assemble(input, level));
        }
        return assembleObserved(input, level, null, false);
    }

    /** Captures the observed rejection without evaluating a recipe or crafting event a second time. */
    public ItemStack assemble(InventoryCrafting input, World level, @Nullable Consumer<AssemblyFailure> diagnostics) {
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> assemble(input, level, diagnostics));
        }
        return assembleObserved(input, level, diagnostics, false);
    }

    /**
     * The simulator owns this scratch grid. Fill it from the selected occupied slots instead
     * of building and immediately draining nine counters. Recipe callbacks may mutate stacks,
     * so reconstruct the original grid before asking for remainders on a successful match.
     */
    public ItemStack assembleSelected(GenericStack[] selected, InventoryCrafting scratch, World level,
                                      @Nullable Consumer<AssemblyFailure> diagnostics) {
        fillSelected(selected, scratch);
        var result = assembleObserved(scratch, level, diagnostics, true);
        if (!result.isEmpty()) fillSelected(selected, scratch);
        return result;
    }

    private void fillSelected(GenericStack[] selected, InventoryCrafting scratch) {
        for (int i = 0; i < CRAFTING_GRID_SLOTS; i++) {
            int slot = sparseToCompressed[i];
            var input = slot < 0 ? null : selected[slot];
            scratch.setInventorySlotContents(i, input == null ? ItemStack.EMPTY :
                input.what() instanceof AEItemKey item ? item.toStack()
                    : GenericStack.wrapInItemStack(input.what(), input.amount()));
        }
    }

    private ItemStack assembleObserved(InventoryCrafting input, World level, @Nullable Consumer<AssemblyFailure> diagnostics,
                                       boolean disposable) {
        if (input.getWidth() != CRAFTING_GRID_DIMENSION || input.getHeight() != CRAFTING_GRID_DIMENSION) {
            return rejectAssembly(diagnostics, PlayerMessages.CraftingGridShapeInvalid, input, ItemStack.EMPTY, null);
        }

        if ((!canSubstitute || hasFluidInputs()) && !matchesFixedPatternInputs(input)) {
            return rejectAssembly(diagnostics, PlayerMessages.CraftingFixedInputsMismatch, input, ItemStack.EMPTY, null);
        }
        // Verify the encoded result of a standard fixed recipe once, on first use. Custom recipes
        // can change matches() or their result with world state even when substitution is disabled.
        if (fixedOutputVerified) return output.copy();
        var adjustedInput = disposable ? input : copyCraftingInventory(input);
        normalizeFluidInputs(adjustedInput);
        if (!recipe.matches(adjustedInput, level)) {
            return rejectAssembly(diagnostics, PlayerMessages.CraftingRecipeRejectedGrid, adjustedInput, ItemStack.EMPTY, null);
        }

        var result = recipe.getCraftingResult(adjustedInput);
        boolean standard = RecipeGridConstraints.isStandard(recipe);
        if ((!canSubstitute || standard) && matchesOutput(result)) {
            fixedOutputVerified = !canSubstitute && standard;
            return output.copy();
        }
        // Some packs encode a result modified by a crafting hook. Only those fixed results need
        // the hook to establish the match. Substituted grids can still change the actual result.
        try {
            CraftingEventSimulation.processCraftingResult(result, adjustedInput, level);
        } catch (RuntimeException e) {
            return rejectAssembly(diagnostics, PlayerMessages.CraftingCraftingEventFailed, adjustedInput, result, e);
        }

        if (canSubstitute && recipe.isDynamic()) {
            if (result.isEmpty()) rejectAssembly(diagnostics, PlayerMessages.CraftingRecipeEmptyOutput, adjustedInput, result, null);
            return result;
        }
        if (result.isEmpty()) {
            return rejectAssembly(diagnostics, PlayerMessages.CraftingRecipeEmptyOutput, adjustedInput, result, null);
        }
        if (!matchesOutput(result)) {
            return rejectAssembly(diagnostics, PlayerMessages.CraftingGridOutputMismatch, adjustedInput, result, null);
        }

        fixedOutputVerified = !canSubstitute && standard;
        return output.copy();
    }

    private ItemStack rejectAssembly(@Nullable Consumer<AssemblyFailure> diagnostics, PlayerMessages reason,
                                     InventoryCrafting grid, ItemStack actualOutput, @Nullable RuntimeException cause) {
        if (diagnostics != null) {
            var observedGrid = new GenericStack[grid.getSizeInventory()];
            for (int slot = 0, size = observedGrid.length; slot < size; slot++)
                observedGrid[slot] = GenericStack.fromItemStack(grid.getStackInSlot(slot));
            diagnostics.accept(new AssemblyFailure(reason, recipe.getRegistryName(), recipe.getClass().getName(),
                GenericStack.fromItemStack(actualOutput), observedGrid, grid.getWidth(), grid.getHeight(), cause));
        }
        return ItemStack.EMPTY;
    }

    public record AssemblyFailure(PlayerMessages reason, ResourceLocation recipeId, String recipeClass,
                                  @Nullable GenericStack actualOutput, GenericStack[] grid, int width, int height,
                                  @Nullable RuntimeException cause) {
    }

    private void normalizeFluidInputs(InventoryCrafting input) {
        if (!hasFluidInputs()) return;

        for (int i = 0; i < input.getSizeInventory(); i++) {
            var validFluid = getValidFluid(i);
            if (validFluid == null) {
                continue;
            }

            var stack = GenericStack.unwrapItemStack(input.getStackInSlot(i));
            if (validFluid.equals(stack)) {
                input.setInventorySlotContents(i, ((AEItemKey) recipeInputs.get(i).what()).toStack());
            }
        }
    }

    private boolean matchesFixedPatternInputs(InventoryCrafting input) {
        for (int i = 0, iLimit = sparseInputs.size(); i < iLimit; i++) {
            var item = input.getStackInSlot(i);
            var validFluid = getValidFluid(i);
            if (validFluid != null) {
                if (item.getCount() != 1 || !validFluid.equals(GenericStack.unwrapItemStack(item))) return false;
                continue;
            }
            if (canSubstitute) continue;
            var key = AEItemKey.of(item);
            var expected = sparseInputs.get(i);
            if ((expected == null) != (key == null)
                || expected != null && !expected.what().equals(key)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public NonNullList<ItemStack> getRemainingItems(InventoryCrafting input) {
        if (CraftingCalculation.isCalculationThread()) {
            return CraftingCalculation.runOnMainThread(() -> getRemainingItems(input));
        }
        if (!hasFluidInputs()) {
            return recipe.getRemainingItems(input);
        }

        var adjustedInput = copyCraftingInventory(input);
        normalizeFluidInputs(adjustedInput);
        var result = recipe.getRemainingItems(adjustedInput);
        for (int i = 0; i < result.size() && i < CRAFTING_GRID_SLOTS; i++) {
            if (getValidFluid(i) != null) result.set(i, ItemStack.EMPTY);
        }
        return result;
    }

    private ItemStack getRecipeRemainder(int slot, AEItemKey key) {
        // The default-input remaining-items result is deterministic. isNativePattern probes every input, so serve it
        // from the cached result instead of rebuilding the inventory and re-running the recipe for each slot.
        var defaultInput = slot >= 0 && slot < sparseInputs.size() ? sparseInputs.get(slot) : null;
        if (defaultInput == null || !key.equals(defaultInput.what())) {
            if (CraftingCalculation.isCalculationThread()) {
                return CraftingCalculation.runOnMainThread(() -> getRecipeRemainder(slot, key));
            }
            // Non-default template: compute from a frame that actually contains the given input.
            var testFrame = makeCraftingInventory();
            testFrame.setInventorySlotContents(slot, key.toStack());
            return remainingItemsAt(testFrame, slot);
        }
        return remainingItemsAt(null, slot);
    }

    private ItemStack remainingItemsAt(@Nullable InventoryCrafting testFrame, int slot) {
        var remainingItems = testFrame == null ? getDefaultRemainingItems()
            : this.recipe.getRemainingItems(testFrame);
        if (slot >= 0 && slot < remainingItems.size()) {
            return remainingItems.get(slot);
        }
        return ItemStack.EMPTY;
    }

    @SuppressWarnings("unused")
    public boolean hasRemainders() {
        var returns = getDefaultRemainingItems();
        for (int i = 0; i < returns.size(); i++) {
            if (!returns.get(i).isEmpty() && getValidFluid(i) == null) return true;
        }
        return false;
    }

    private List<ItemStack> getDefaultRemainingItems() {
        return CraftingCalculation.defaultRemainders(this, () -> this.recipe.getRemainingItems(makeCraftingInventory()));
    }

    @Override
    public PatternDetailsTooltip getTooltip(World level, ITooltipFlag flags) {
        var tooltip = new PatternDetailsTooltip(PatternDetailsTooltip.OUTPUT_TEXT_CRAFTS);
        tooltip.addInputsAndOutputs(this);

        if (canSubstitute) {
            tooltip.addProperty(GuiText.PatternTooltipSubstitutions.text());
        }

        if (encodeFluids) {
            tooltip.addProperty(GuiText.PatternTooltipFluidSubstitutions.text());
        }

        if (recipe.getRegistryName() != null) {
            tooltip.addProperty(GuiText.Recipe.text(),
                new TextComponentString(recipe.getRegistryName().toString()));
        }

        return tooltip;
    }

    private InventoryCrafting makeCraftingInventory() {
        var crafting = createCraftingInventory(CRAFTING_GRID_DIMENSION, CRAFTING_GRID_DIMENSION);
        for (int i = 0, iLimit = recipeInputs.size(); i < iLimit; i++) {
            var stack = recipeInputs.get(i);
            crafting.setInventorySlotContents(i,
                stack != null && stack.what() instanceof AEItemKey itemKey ? itemKey.toStack((int) stack.amount())
                    : ItemStack.EMPTY);
        }
        return crafting;
    }

    private InventoryCrafting copyCraftingInventory(InventoryCrafting input) {
        var crafting = createCraftingInventory(input.getWidth(), input.getHeight());
        for (int i = 0; i < input.getSizeInventory(); i++) {
            crafting.setInventorySlotContents(i, input.getStackInSlot(i).copy());
        }
        return crafting;
    }

    private class Input implements IInput {
        private final int slot;
        private final GenericStack[] possibleInputs;
        private final long multiplier;

        private Input(int slot, GenericStack condensedInput, int @Nullable [] ingredientOrder) {
            this.slot = slot;
            this.multiplier = recipeInputs.get(slot).amount();
            if (!canSubstitute || AEFluidKey.is(condensedInput)) {
                this.possibleInputs = new GenericStack[]{condensedInput};
            } else {
                int occupied = sparseToCompressed[slot];
                int index = ingredientOrder == null ? occupied : ingredientOrder[occupied];
                var ingredients = recipe.getIngredients();
                var ingredient = index >= 0 && index < ingredients.size() ? ingredients.get(index) : Ingredient.EMPTY;
                this.possibleInputs = alternatives(condensedInput, ingredient.getMatchingStacks());
            }
        }

        // Only item slots have alternatives. Keep the exact encoded stack first.
        private static GenericStack[] alternatives(GenericStack first, ItemStack[] matching) {
            ObjectLinkedOpenHashSet<GenericStack> choices = null;
            for (var stack : matching) {
                var candidate = GenericStack.fromItemStack(stack);
                if (candidate == null || candidate.equals(first)) continue;
                if (choices == null) {
                    choices = new ObjectLinkedOpenHashSet<>(matching.length + 1);
                    choices.add(first);
                }
                choices.add(candidate);
            }
            return choices == null ? new GenericStack[]{first} : choices.toArray(new GenericStack[0]);
        }

        @Override
        public GenericStack[] possibleInputs() {
            return possibleInputs;
        }

        @Override
        public long getMultiplier() {
            return multiplier;
        }

        @Override
        public boolean isValid(AEKey input, World level) {
            if (input.matches(possibleInputs[0])) {
                return true;
            }
            return canSubstitute && input instanceof AEItemKey itemKey && AECraftingPattern.this.isItemValid(slot, itemKey, level);
        }

        @Nullable
        @Override
        public AEKey getRemainingKey(AEKey template) {
            if (!AEFluidKey.is(possibleInputs[0]) && template instanceof AEItemKey itemKey) {
                return AEItemKey.of(getRecipeRemainder(slot, itemKey));
            }
            return null;
        }
    }
}

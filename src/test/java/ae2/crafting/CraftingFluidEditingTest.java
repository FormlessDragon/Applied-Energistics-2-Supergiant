package ae2.crafting;

import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapEncoders;
import ae2.api.starmap.StarmapPatternForm;
import ae2.core.definitions.AEItems;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.helpers.IPatternTerminalLogicHost;
import ae2.helpers.patternmodifier.PatternModifierLogic;
import ae2.parts.encoding.EncodingMode;
import ae2.parts.encoding.PatternEncodingLogic;
import ae2.starmap.StarmapGrid;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.util.NonNullList;
import net.minecraft.world.World;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingFluidEditingTest extends CraftingRecipeTestSupport {
    private static final AtomicInteger RECIPE_IDS = new AtomicInteger();
    private static final int BUCKET_SLOT = 4;

    private GenericStack bucket;
    private GenericStack water;
    private ItemStack encoded;

    @BeforeEach
    void encodeWaterBucketRecipe() {
        var patternItem = AEItems.CRAFTING_PATTERN.asItem();
        if (!ForgeRegistries.ITEMS.containsKey(patternItem.getRegistryName())) {
            ForgeRegistries.ITEMS.register(patternItem);
        }

        var output = new ItemStack(Items.CARROT);
        var recipe = new ShapedRecipes("", 1, 1,
            NonNullList.from(Ingredient.EMPTY, Ingredient.fromItems(Items.WATER_BUCKET)), output);
        recipe.setRegistryName("ae2_editing_test", "water_bucket_" + RECIPE_IDS.getAndIncrement());
        ForgeRegistries.RECIPES.register(recipe);

        var grid = new ItemStack[AECraftingPattern.CRAFTING_GRID_SLOTS];
        Arrays.fill(grid, ItemStack.EMPTY);
        grid[BUCKET_SLOT] = new ItemStack(Items.WATER_BUCKET);
        bucket = new GenericStack(AEItemKey.of(Items.WATER_BUCKET), 1);
        water = new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 1000);
        encoded = PatternDetailsHelper.encodeCraftingPattern(recipe, grid, output, true, true);
    }

    @Test
    void starmapEditsTheContainerAndIndexesTheActualInput() {
        var initial = decode(encoded);
        assertInputs(initial, true);
        assertIndexedInput(initial, water.what());

        var form = openStarmapForm(initial, true);
        var disabled = reencodeStarmapForm(form, false);
        assertInputs(disabled, false);
        assertIndexedInput(disabled, bucket.what());

        var reopened = openStarmapForm(disabled, false);
        var enabled = reencodeStarmapForm(reopened, true);
        assertInputs(enabled, true);
        assertIndexedInput(enabled, water.what());
        openStarmapForm(enabled, true);
    }

    @Test
    void patternModifierTogglesFluidEncodingAndTerminalReloadsTheContainer() {
        var terminal = new TestTerminal().getLogic();
        terminal.setMode(EncodingMode.PROCESSING);
        assertTerminalLoads(terminal, encoded, true);

        var disabled = PatternModifierLogic.setCraftingProperty(encoded, CraftingTestNetwork.world(),
            PatternModifierLogic.CraftingProperty.FLUID_SUBSTITUTE, false);
        assertInputs(decode(disabled), false);
        assertTerminalLoads(terminal, disabled, false);

        var enabled = PatternModifierLogic.setCraftingProperty(disabled, CraftingTestNetwork.world(),
            PatternModifierLogic.CraftingProperty.FLUID_SUBSTITUTE, true);
        assertInputs(decode(enabled), true);
        assertTerminalLoads(terminal, enabled, true);
    }

    private static AECraftingPattern decode(ItemStack encoded) {
        return assertInstanceOf(AECraftingPattern.class, PatternDetailsHelper.decodePattern(encoded, CraftingTestNetwork.world()));
    }

    private void assertInputs(AECraftingPattern pattern, boolean fluids) {
        assertEquals(fluids, pattern.isFluidInputEnabled());
        assertFalse(pattern.canSubstituteFluids());
        assertTrue(pattern.canSubstitute());
        assertEquals(bucket, pattern.getRecipeInputs().get(BUCKET_SLOT));
        assertEquals(fluids ? water : bucket, pattern.getSparseInputs().get(BUCKET_SLOT));
        assertEquals(1, pattern.getInputs().length);
    }

    private StarmapPatternForm openStarmapForm(AECraftingPattern pattern, boolean fluids) {
        var form = StarmapEncoders.open(pattern);
        assertNotNull(form);
        assertEquals(fluids, form.options().getBoolean("fluids"));
        assertEquals(bucket, form.inputs().get(BUCKET_SLOT));
        assertNull(form.inputs().getFirst());
        return form;
    }

    private static AECraftingPattern reencodeStarmapForm(StarmapPatternForm form, boolean fluids) {
        var options = form.options();
        options.setBoolean("fluids", fluids);
        var encoder = StarmapEncoders.get(form.type());
        assertNotNull(encoder);
        var updated = new StarmapPatternForm(form.type(), form.inputs(), form.outputs(), options);
        return decode(encoder.encode(CraftingTestNetwork.world(), updated));
    }

    private static void assertIndexedInput(AECraftingPattern pattern, AEKey expected) {
        var row = StarmapGrid.row(pattern, false);
        for (var field : List.of("inputs", "searchInputs")) {
            var keys = row.getTagList(field, 10);
            assertEquals(1, keys.tagCount(), field);
            assertEquals(expected.toTagGeneric(), keys.getCompoundTagAt(0), field);
        }
    }

    private void assertTerminalLoads(PatternEncodingLogic terminal, ItemStack pattern, boolean fluids) {
        terminal.getEncodedPatternInv().setItemDirect(0, pattern);
        assertEquals(EncodingMode.CRAFTING, terminal.getMode());
        assertEquals(fluids, terminal.isFluidSubstitution());
        assertTrue(terminal.isSubstitution());
        assertEquals(bucket, terminal.getEncodedInputInv().getStack(BUCKET_SLOT));
        assertNull(terminal.getEncodedInputInv().getStack(0));
    }

    private static final class TestTerminal implements IPatternTerminalLogicHost {
        private final PatternEncodingLogic logic = new PatternEncodingLogic(this);

        @Override
        public PatternEncodingLogic getLogic() {
            return logic;
        }

        @Override
        public World getLevel() {
            return CraftingTestNetwork.world();
        }

        @Override
        public void markForSave() {
        }
    }
}

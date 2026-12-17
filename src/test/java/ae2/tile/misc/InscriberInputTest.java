package ae2.tile.misc;

import ae2.api.config.Actionable;
import ae2.api.config.PowerUnit;
import ae2.api.config.Settings;
import ae2.api.config.YesNo;
import ae2.api.orientation.RelativeSide;
import ae2.container.slot.RestrictedInputSlot;
import ae2.core.AEConfig;
import ae2.core.definitions.AEItems;
import ae2.recipes.AERecipeTypes;
import ae2.recipes.handlers.InscriberProcessType;
import ae2.recipes.handlers.InscriberRecipe;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.oredict.OreDictionary;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InscriberInputTest {
    private static Object previousSide;
    private static InscriberRecipe[] originalRecipes;

    @BeforeAll
    static void setup() throws Exception {
        var field = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        field.setAccessible(true);
        previousSide = field.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            field.set(FMLCommonHandler.instance(), Proxy.newProxyInstance(
                IFMLSidedHandler.class.getClassLoader(), new Class<?>[]{IFMLSidedHandler.class},
                (proxy, method, args) -> method.getName().equals("getSide") ? Side.SERVER : null));
        }
        Bootstrap.register();
        AEConfig.init();
        originalRecipes = InscriberRecipes.getRecipes().toArray(InscriberRecipe[]::new);
        AERecipeTypes.INSCRIBER.clear();
    }

    @AfterEach
    void clearRecipes() {
        AERecipeTypes.INSCRIBER.clear();
    }

    @AfterAll
    static void restore() throws Exception {
        for (var recipe : originalRecipes) {
            AERecipeTypes.INSCRIBER.register(recipe);
        }
        var field = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        field.setAccessible(true);
        field.set(FMLCommonHandler.instance(), previousSide);
    }

    private static Ingredient ingredient(Item item) {
        return Ingredient.fromStacks(new ItemStack(item));
    }

    private static InscriberRecipe register(Ingredient middle, Ingredient top, Ingredient bottom) {
        var recipe = new InscriberRecipe(middle, new ItemStack(Items.BOOK), top, bottom, InscriberProcessType.PRESS);
        AERecipeTypes.INSCRIBER.register(recipe);
        return recipe;
    }

    @Test
    void everyInsertionOrderWorksWithEitherPlateOrientation() {
        var recipe = register(ingredient(Items.REDSTONE), ingredient(Items.PAPER), ingredient(Items.BRICK));
        int[][] orders = {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};
        for (boolean reversed : new boolean[]{false, true}) {
            ItemStack[] stacks = {new ItemStack(reversed ? Items.BRICK : Items.PAPER),
                new ItemStack(reversed ? Items.PAPER : Items.BRICK), new ItemStack(Items.REDSTONE)};
            for (var order : orders) {
                var tile = new TileInscriber();
                var handler = tile.getExposedItemHandler(EnumFacing.NORTH);
                for (int slot : order) {
                    assertNull(tile.getTask());
                    assertTrue(handler.insertItem(slot, stacks[slot], true).isEmpty());
                    assertTrue(handler.getStackInSlot(slot).isEmpty());
                    assertTrue(handler.insertItem(slot, stacks[slot], false).isEmpty());
                }
                assertSame(recipe, tile.getTask());
                assertTrue(handler.insertItem(2, stacks[2], false).isEmpty());
                assertEquals(2, handler.getStackInSlot(2).getCount());
            }
        }
    }

    @Test
    void guiAndAutomationRequireOneCommonRecipeEvenWhenEveryPairIsValid() {
        register(ingredient(Items.REDSTONE), ingredient(Items.PAPER), ingredient(Items.BRICK));
        register(ingredient(Items.REDSTONE), ingredient(Items.COAL), ingredient(Items.FLINT));
        register(ingredient(Items.GOLD_INGOT), ingredient(Items.PAPER), ingredient(Items.FLINT));
        var tile = new TileInscriber();
        var handler = tile.getExposedItemHandler(EnumFacing.WEST);
        var gui = new RestrictedInputSlot(RestrictedInputSlot.PlacableItemType.INSCRIBER_PLATE, tile.getInternalInventory(), 1);
        assertFalse(InscriberRecipes.isValidOptionalIngredient(ItemStack.EMPTY));
        assertFalse(handler.isItemValid(2, new ItemStack(Items.APPLE)));
        assertFalse(handler.isItemValid(0, new ItemStack(Items.REDSTONE)));
        assertTrue(handler.insertItem(0, new ItemStack(Items.PAPER), false).isEmpty());
        assertFalse(handler.isItemValid(2, new ItemStack(Items.APPLE)));
        assertFalse(handler.isItemValid(1, new ItemStack(Items.COAL)));
        assertTrue(gui.isItemValid(new ItemStack(Items.FLINT)));
        assertTrue(handler.insertItem(2, new ItemStack(Items.REDSTONE), false).isEmpty());
        assertFalse(gui.isItemValid(new ItemStack(Items.FLINT)));
        var invalid = new ItemStack(Items.FLINT);
        assertSame(invalid, handler.insertItem(1, invalid, false));
        assertTrue(gui.isItemValid(new ItemStack(Items.BRICK)));
        assertTrue(handler.getStackInSlot(1).isEmpty());
    }

    @Test
    void singleAndNoPlateRecipesCanRunAndMixedRolesAreAllowed() {
        var single = register(ingredient(Items.PAPER), ingredient(Items.BRICK), Ingredient.EMPTY);
        var plain = register(ingredient(Items.DIAMOND), Ingredient.EMPTY, Ingredient.EMPTY);
        register(ingredient(Items.GOLD_INGOT), ingredient(Items.PAPER), Ingredient.EMPTY);
        var tile = new TileInscriber();
        var inv = tile.getInternalInventory();
        var middle = new RestrictedInputSlot(RestrictedInputSlot.PlacableItemType.INSCRIBER_INPUT, inv, 2);
        assertTrue(inv.insertItem(1, new ItemStack(Items.BRICK), false).isEmpty());
        assertTrue(middle.isItemValid(new ItemStack(Items.PAPER)));
        assertFalse(middle.isItemValid(new ItemStack(Items.DIAMOND)));
        assertTrue(inv.insertItem(2, new ItemStack(Items.PAPER), false).isEmpty());
        assertSame(single, tile.getTask());
        assertFalse(tile.getTickingRequest(null).isSleeping());
        inv.clear();
        assertTrue(inv.insertItem(2, new ItemStack(Items.DIAMOND), false).isEmpty());
        assertSame(plain, tile.getTask());
        assertFalse(tile.getTickingRequest(null).isSleeping());
        assertFalse(inv.isItemValid(0, new ItemStack(Items.BRICK)));
    }

    @Test
    void namingPressAcceptsArbitraryInputAndOnlyAnotherNamingPress() {
        register(ingredient(Items.GOLD_INGOT), ingredient(Items.PAPER), Ingredient.EMPTY);
        var tile = new TileInscriber();
        var inv = tile.getInternalInventory();
        assertTrue(inv.insertItem(1, AEItems.NAME_PRESS.stack().setStackDisplayName("B"), false).isEmpty());
        assertFalse(inv.isItemValid(0, new ItemStack(Items.PAPER)));
        assertTrue(inv.insertItem(2, new ItemStack(Items.APPLE), false).isEmpty());
        assertEquals("B", tile.getTask().getResultItem().getDisplayName());
        assertTrue(inv.insertItem(0, AEItems.NAME_PRESS.stack().setStackDisplayName("A"), false).isEmpty());
        assertEquals("A B", tile.getTask().getResultItem().getDisplayName());
    }

    @Test
    void separatedSidesExposeOnlyTheirOwnSlotsAndAutomationNeverInsertsOutput() {
        register(ingredient(Items.REDSTONE), ingredient(Items.PAPER), Ingredient.EMPTY);
        var tile = new TileInscriber();
        var up = tile.getOrientation().getSide(RelativeSide.TOP);
        var side = tile.getOrientation().getSide(RelativeSide.RIGHT);
        var paper = new ItemStack(Items.PAPER);
        assertEquals(4, tile.getExposedItemHandler(side).getSlots());
        assertFalse(tile.getExposedItemHandler(null).isItemValid(3, paper));
        tile.getConfigManager().putSetting(Settings.INSCRIBER_SEPARATE_SIDES, YesNo.YES);
        assertEquals(1, tile.getExposedItemHandler(up).getSlots());
        assertEquals(1, tile.getExposedItemHandler(up.getOpposite()).getSlots());
        var lateral = tile.getExposedItemHandler(side);
        assertEquals(2, lateral.getSlots());
        assertFalse(lateral.isItemValid(0, paper));
        assertFalse(lateral.isItemValid(1, paper));
        assertTrue(tile.getExposedItemHandler(up).insertItem(0, paper, false).isEmpty());
        assertTrue(lateral.insertItem(0, new ItemStack(Items.REDSTONE), false).isEmpty());
        assertFalse(tile.getExposedItemHandler(up).extractItem(0, 1, false).isEmpty());
    }

    @Test
    void dynamicIngredientsKeepPriorityAndRecheckTagsWithTheSameItem() {
        var tagged = new Ingredient(0) {
            @Override
            public boolean apply(ItemStack stack) {
                return stack.hasDisplayName();
            }
        };
        var first = register(tagged, Ingredient.EMPTY, Ingredient.EMPTY);
        var second = register(ingredient(Items.PAPER), Ingredient.EMPTY, Ingredient.EMPTY);
        var stack = new ItemStack(Items.PAPER);
        assertSame(second, InscriberRecipes.findRecipe(stack, ItemStack.EMPTY, ItemStack.EMPTY, false));
        stack.setStackDisplayName("test");
        assertSame(first, InscriberRecipes.findRecipe(stack, ItemStack.EMPTY, ItemStack.EMPTY, false));
        var other = new ItemStack(Items.APPLE);
        assertFalse(InscriberRecipes.canInsert(other, ItemStack.EMPTY, ItemStack.EMPTY));
        other.setStackDisplayName("test");
        assertTrue(InscriberRecipes.canInsert(other, ItemStack.EMPTY, ItemStack.EMPTY));
    }

    @Test
    void indexAndCachedTaskTrackRegistryChangesEvenIfSizeStaysConstant() {
        var first = register(ingredient(Items.PAPER), Ingredient.EMPTY, Ingredient.EMPTY);
        var tile = new TileInscriber();
        var input = new ItemStack(Items.PAPER);
        assertTrue(tile.getInternalInventory().insertItem(2, input, false).isEmpty());
        assertSame(first, tile.getTask());
        assertTrue(AERecipeTypes.INSCRIBER.remove(first));
        var second = register(ingredient(Items.PAPER), Ingredient.EMPTY, Ingredient.EMPTY);
        assertSame(second, tile.getTask());
        assertEquals(1, AERecipeTypes.INSCRIBER.removeIf(recipe -> recipe == second));
        assertNull(tile.getTask());
        assertFalse(tile.getInternalInventory().isItemValid(2, input));
        register(ingredient(Items.PAPER), Ingredient.EMPTY, Ingredient.EMPTY);
        assertTrue(tile.getInternalInventory().isItemValid(2, input));
        AERecipeTypes.INSCRIBER.clear();
        assertFalse(tile.getInternalInventory().isItemValid(2, input));
    }

    @Test
    void selectivePlateIndexSkipsUnrelatedMiddlePredicates() {
        var unrelated = new Ingredient(0) {
            @Override
            public boolean apply(ItemStack stack) {
                throw new AssertionError("Unrelated recipe was evaluated");
            }
        };
        for (int i = 0; i < 256; i++) {
            register(unrelated, ingredient(Items.COAL), Ingredient.EMPTY);
        }
        var expected = register(ingredient(Items.GOLD_INGOT), ingredient(Items.PAPER), Ingredient.EMPTY);
        var middle = new ItemStack(Items.GOLD_INGOT);
        var press = new ItemStack(Items.PAPER);
        assertTrue(InscriberRecipes.canInsert(middle, ItemStack.EMPTY, press));
        assertSame(expected, InscriberRecipes.findRecipe(middle, press, ItemStack.EMPTY, false));
    }

    @Test
    void combinedAutomationRoutesStacksAndConsumesOnlyTheRequiredSlots() {
        register(ingredient(Items.REDSTONE), ingredient(Items.PAPER), Ingredient.EMPTY);
        var tile = new TileInscriber();
        var inv = tile.getExposedInventoryForSide(EnumFacing.SOUTH);
        assertTrue(inv.addItems(new ItemStack(Items.REDSTONE)).isEmpty());
        assertTrue(inv.addItems(new ItemStack(Items.PAPER)).isEmpty());
        assertSame(Items.PAPER, inv.getStackInSlot(0).getItem());
        assertSame(Items.REDSTONE, inv.getStackInSlot(2).getItem());
        for (int tick = 0; tick < 120; tick++) {
            tile.injectExternalPower(PowerUnit.AE, 100, Actionable.MODULATE);
            tile.tickingRequest(null, 1);
            if (tile.isSmash()) {
                assertFalse(inv.isItemValid(2, new ItemStack(Items.REDSTONE)));
            }
        }
        assertFalse(tile.isSmash());
        assertTrue(inv.getStackInSlot(0).isEmpty());
        assertTrue(inv.getStackInSlot(1).isEmpty());
        assertTrue(inv.getStackInSlot(2).isEmpty());
        assertSame(Items.BOOK, inv.extractItem(3, 1, false).getItem());
    }

    @Test
    void wildcardAndExactMetadataUseTheOriginalIngredientPredicate() {
        var exact = register(Ingredient.fromStacks(new ItemStack(Items.DYE, 1, 4)), Ingredient.EMPTY, Ingredient.EMPTY);
        var wildcard = register(Ingredient.fromStacks(new ItemStack(Items.DYE, 1, OreDictionary.WILDCARD_VALUE)),
            Ingredient.EMPTY, Ingredient.EMPTY);
        assertSame(exact, InscriberRecipes.findRecipe(new ItemStack(Items.DYE, 1, 4), ItemStack.EMPTY, ItemStack.EMPTY, false));
        assertSame(wildcard, InscriberRecipes.findRecipe(new ItemStack(Items.DYE, 1, 3), ItemStack.EMPTY, ItemStack.EMPTY, false));
    }
}

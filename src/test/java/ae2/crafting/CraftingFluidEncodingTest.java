package ae2.crafting;

import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.crafting.pattern.AECraftingPattern;
import net.minecraft.init.Items;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.Ingredient;
import net.minecraft.item.crafting.ShapedRecipes;
import net.minecraft.item.crafting.ShapelessRecipes;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.NonNullList;
import net.minecraftforge.common.capabilities.ICapabilityProvider;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.fluids.capability.templates.FluidHandlerItemStack;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.oredict.OreDictionary;
import net.minecraftforge.oredict.OreIngredient;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class CraftingFluidEncodingTest extends CraftingRecipeTestSupport {
    private static final AtomicInteger IDS = new AtomicInteger();
    private static final String MOD = "ae2_test_fluid_encoding";
    private static Item tank;

    @BeforeAll
    static void registerTank() {
        CraftingTestNetwork.bootstrap();
        tank = new Item() {
            @Override
            public ICapabilityProvider initCapabilities(ItemStack stack, NBTTagCompound nbt) {
                return new FluidHandlerItemStack(stack, 4000) {
                    @Override
                    public FluidStack drain(int maximum, boolean execute) {
                        boolean limited = stack.hasTagCompound() && stack.getTagCompound().getBoolean("limited");
                        return super.drain(limited ? Math.min(maximum, 1000) : maximum, execute);
                    }
                };
            }
        }.setMaxStackSize(1).setRegistryName(MOD, "tank");
        ForgeRegistries.ITEMS.register(tank);
    }

    @Test
    void persistsTheFluidQuantityAndHoldsTheContainerOnlyAsARecipeTemplate() {
        var bucket = new ItemStack(Items.WATER_BUCKET);
        var encoded = encode(bucket, stack -> new ItemStack(Items.BUCKET));
        var stored = input(encoded);
        var expected = new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 1000);
        assertEquals(expected, GenericStack.readTag(stored));
        assertEquals(Items.WATER_BUCKET, new ItemStack(stored.getCompoundTag("recipeItem")).getItem());
        var pattern = reload(encoded);
        assertEquals(expected, pattern.getSparseInputs().get(4));
        assertEquals(GenericStack.fromItemStack(bucket), pattern.getRecipeInputs().get(4));
        assertArrayEquals(new GenericStack[]{expected}, pattern.getInputs()[0].possibleInputs());
        assertEquals(1, pattern.getInputs()[0].getMultiplier());
        assertFalse(pattern.hasRemainders());
        assertFalse(pattern.isItemValid(4, AEItemKey.of(bucket), CraftingTestNetwork.world()));
    }

    @Test
    void booleanOnlyBucketPatternsLoadAsStrictFluidsWithoutRewritingTheDefinition() {
        var bucket = new ItemStack(Items.WATER_BUCKET);
        var encoded = encode(bucket, stack -> new ItemStack(Items.BUCKET));
        var old = tag(encoded);
        old.removeTag("fluidInputs");
        old.setBoolean("canSubstituteFluids", true);
        old.getTagList("in", 10).set(4, bucket.writeToNBT(new NBTTagCompound()));
        var before = old.copy();
        var pattern = reload(encoded);
        var water = new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 1000);
        assertArrayEquals(new GenericStack[]{water}, pattern.getInputs()[0].possibleInputs());
        assertFalse(pattern.getInputs()[0].isValid(AEItemKey.of(bucket), CraftingTestNetwork.world()));
        assertEquals(before, tag(pattern.getDefinition().toStack()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"shaped", "mirrored", "shapeless"})
    void itemSubstitutionRemainsAvailableBesideAFixedFluidSlot(String layout) {
        var ore = "ingotAe2TestFluidAndItem" + layout;
        OreDictionary.registerOre(ore, Items.IRON_INGOT);
        OreDictionary.registerOre(ore, Items.GOLD_INGOT);
        var output = new ItemStack(Items.CARROT);
        var ingredients = NonNullList.from(Ingredient.EMPTY, Ingredient.fromItems(Items.WATER_BUCKET),
            new OreIngredient(ore));
        var recipe = layout.equals("shapeless") ? new ShapelessRecipes("", output, ingredients)
            : new ShapedRecipes("", 2, 1, ingredients, output);
        recipe.setRegistryName(MOD, "fluid_and_ingot_" + layout);
        ForgeRegistries.RECIPES.register(recipe);
        var slots = new ItemStack[9];
        Arrays.fill(slots, ItemStack.EMPTY);
        slots[layout.equals("shaped") ? 3 : 4] = new ItemStack(Items.WATER_BUCKET);
        slots[layout.equals("shaped") ? 4 : 3] = new ItemStack(Items.IRON_INGOT);
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, recipe, slots, output, true, true);
        var net = new CraftingTestNetwork();
        var pattern = net.addPattern(reload(encoded), 0);
        var water = AEFluidKey.of(FluidRegistry.WATER);
        var gold = AEItemKey.of(Items.GOLD_INGOT);
        net.store(gold, 4);
        net.store(water, 3000);
        net.store(AEItemKey.of(Items.WATER_BUCKET), 4);
        var plan = net.plan(AEItemKey.of(output), 3);
        complete(net, plan, AEItemKey.of(output), 3);
        materials(plan.usedItems(), water, 3000, gold, 3);
        assertEquals(3, plan.patternTimes().getLong(pattern));
        materials(net.plan(AEItemKey.of(output), 4).missingItems(), water, 1000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"quantity", "vessel", "type", "disabled"})
    void malformedFluidEntriesNeverFallBackToAContainer(String corruption) {
        var encoded = encode(new ItemStack(Items.WATER_BUCKET), stack -> new ItemStack(Items.BUCKET));
        switch (corruption) {
            case "quantity" -> input(encoded).setLong(GenericStack.AMOUNT_FIELD, 1);
            case "vessel" -> input(encoded).removeTag("recipeItem");
            case "type" -> input(encoded).merge(GenericStack.writeTag(new GenericStack(AEFluidKey.of(FluidRegistry.LAVA), 1000)));
            case "disabled" -> tag(encoded).setBoolean("fluidInputs", false);
        }
        assertThrows(IllegalArgumentException.class, () -> reload(encoded));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void convertsAPartlyFilledTankOnlyWhenTheRecipeReturnsThatExactEmptyTank(boolean limited) {
        var filled = new ItemStack(tank);
        if (limited) {
            filled.setTagCompound(new NBTTagCompound());
            filled.getTagCompound().setBoolean("limited", true);
        }
        var handler = filled.getCapability(CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY, null);
        assertNotNull(handler);
        assertEquals(2500, handler.fill(new FluidStack(FluidRegistry.WATER, 2500), true));
        var before = filled.copy();
        var encoded = encode(filled, stack -> {
            var drain = stack.copy().getCapability(CapabilityFluidHandler.FLUID_HANDLER_ITEM_CAPABILITY, null);
            drain.drain(Integer.MAX_VALUE, true);
            return drain.getContainer();
        });
        var pattern = reload(encoded);
        var expected = new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 2500);
        assertTrue(ItemStack.areItemStacksEqual(before, filled));
        if (limited) {
            assertFalse(input(encoded).hasKey("recipeItem"));
            assertEquals(GenericStack.fromItemStack(filled), pattern.getSparseInputs().get(4));
            assertTrue(pattern.hasRemainders());
            return;
        }
        assertEquals(expected, GenericStack.readTag(input(encoded)));
        assertEquals(expected, pattern.getSparseInputs().get(4));
        assertFalse(pattern.hasRemainders());
        var net = new CraftingTestNetwork();
        net.addPattern(pattern, 0);
        net.store(expected.what(), 5000);
        net.store(AEItemKey.of(filled), 3);
        var output = AEItemKey.of(Items.CARROT);
        var plan = net.plan(output, 2);
        complete(net, plan, output, 2);
        materials(plan.usedItems(), expected.what(), 5000);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aConsumedVesselOrDifferentByproductStaysAnItemEvenWhenTheRecipeLaterChanges(boolean byproduct) {
        var bucket = new ItemStack(Items.WATER_BUCKET);
        var returned = new ItemStack[]{byproduct ? new ItemStack(Items.STICK) : ItemStack.EMPTY};
        var encoded = encode(bucket, stack -> returned[0].copy());
        assertFalse(input(encoded).hasKey("recipeItem"));
        returned[0] = new ItemStack(Items.BUCKET);
        var pattern = reload(encoded);
        assertFalse(pattern.hasFluidInputs());
        assertEquals(GenericStack.fromItemStack(bucket), pattern.getSparseInputs().get(4));
        assertFalse(pattern.getInputs()[0].isValid(AEFluidKey.of(FluidRegistry.WATER), CraftingTestNetwork.world()));
    }

    private static ItemStack encode(ItemStack item, Function<ItemStack, ItemStack> remainder) {
        var output = new ItemStack(Items.CARROT);
        var recipe = new ShapedRecipes("", 1, 1, NonNullList.from(Ingredient.EMPTY,
            Ingredient.fromStacks(item.copy())), output) {
            @Override
            public NonNullList<ItemStack> getRemainingItems(InventoryCrafting grid) {
                var result = NonNullList.withSize(9, ItemStack.EMPTY);
                result.set(4, remainder.apply(grid.getStackInSlot(4)));
                return result;
            }
        };
        recipe.setRegistryName(MOD, "recipe_" + IDS.getAndIncrement());
        ForgeRegistries.RECIPES.register(recipe);
        var inputs = new ItemStack[9];
        Arrays.fill(inputs, ItemStack.EMPTY);
        inputs[4] = item;
        var encoded = new ItemStack(Items.PAPER);
        AECraftingPattern.encode(encoded, recipe, inputs, output, true, true);
        return encoded;
    }

    private static NBTTagCompound tag(ItemStack encoded) {
        return encoded.getTagCompound().getCompoundTag("encoded_crafting_pattern");
    }

    private static NBTTagCompound input(ItemStack encoded) {
        return tag(encoded).getTagList("in", 10).getCompoundTagAt(4);
    }

    private static AECraftingPattern reload(ItemStack encoded) {
        var restored = new ItemStack(encoded.writeToNBT(new NBTTagCompound()));
        return new AECraftingPattern(AEItemKey.of(restored), CraftingTestNetwork.world());
    }
}

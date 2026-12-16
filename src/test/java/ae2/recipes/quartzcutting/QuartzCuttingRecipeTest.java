package ae2.recipes.quartzcutting;

import ae2.core.definitions.AEItems;
import ae2.core.definitions.AEParts;
import ae2.recipes.serializers.JsonRecipeUtils;
import ae2.recipes.serializers.QuartzCuttingRecipeFactory;
import ae2.util.HeightTestWorld;
import com.google.gson.JsonParser;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagString;
import net.minecraftforge.common.crafting.JsonContext;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.oredict.OreDictionary;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QuartzCuttingRecipeTest {
    private static AutoCloseable bootstrap;

    @BeforeAll
    static void setup() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
        ForgeRegistries.ITEMS.register(AEItems.CERTUS_QUARTZ_KNIFE.asItem());
        ForgeRegistries.ITEMS.register(AEItems.NETHER_QUARTZ_KNIFE.asItem());
        ForgeRegistries.ITEMS.register(AEParts.CABLE_ANCHOR.asItem());
        OreDictionary.registerOre("ingotIron", Items.IRON_INGOT);
    }

    @AfterAll
    static void cleanup() throws Exception {
        bootstrap.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cableAnchorsAcceptEveryRemainingDurabilityAndReturnTheDamagedKnife(boolean nether) throws Exception {
        var context = new JsonContext("ae2");
        try (var input = getClass().getResourceAsStream("/assets/ae2/recipes/network/parts/cable_anchor.json")) {
            assertNotNull(input);
            var json = new JsonParser().parse(new String(input.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            var recipe = new QuartzCuttingRecipeFactory().parse(context, json);
            var knife = (nether ? AEItems.NETHER_QUARTZ_KNIFE : AEItems.CERTUS_QUARTZ_KNIFE).stack();
            knife.setTagInfo("test", new NBTTagString("preserve"));
            var grid = new InventoryCrafting(new Container() {
                @Override
                public boolean canInteractWith(@NotNull EntityPlayer player) {
                    return true;
                }
            }, 3, 3);
            for (int damage = 0, max = knife.getMaxDamage(); damage < max; damage++) {
                grid.setInventorySlotContents(7, knife);
                grid.setInventorySlotContents(2, new ItemStack(Items.IRON_INGOT));
                assertTrue(recipe.matches(grid, null), "Knife damage " + damage);
                var result = recipe.getCraftingResult(grid);
                assertTrue(AEParts.CABLE_ANCHOR.is(result));
                assertEquals(4, result.getCount());
                var remaining = recipe.getRemainingItems(grid);
                assertTrue(remaining.get(2).isEmpty());
                var returned = remaining.get(7);
                assertEquals(damage, knife.getItemDamage(), "Recipe must not mutate the input");
                if (damage + 1 == max) assertTrue(returned.isEmpty());
                else {
                    assertEquals(1, returned.getCount());
                    assertEquals(damage + 1, returned.getItemDamage());
                    assertEquals(knife.getTagCompound(), returned.getTagCompound());
                }
                knife = returned;
            }
            grid.setInventorySlotContents(7, knife);
            assertFalse(recipe.matches(grid, null));
            grid.setInventorySlotContents(7, new ItemStack(Items.IRON_SWORD));
            assertFalse(recipe.matches(grid, null));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void knifeTagAlsoPreservesDurabilityMatchingInsideAlternatives(boolean nether) {
        var json = new JsonParser().parse("{\"ingredients\":[[{\"tag\":\"ae2:knife\"}]]}").getAsJsonObject();
        var ingredient = JsonRecipeUtils.readIngredients(json, "ingredients", new JsonContext("ae2")).getFirst();
        var knife = (nether ? AEItems.NETHER_QUARTZ_KNIFE : AEItems.CERTUS_QUARTZ_KNIFE).stack();
        knife.setItemDamage(19);
        assertTrue(ingredient.apply(knife));
        assertFalse(ingredient.apply(new ItemStack(Items.IRON_SWORD)));
    }
}

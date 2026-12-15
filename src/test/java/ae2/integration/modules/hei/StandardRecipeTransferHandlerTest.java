package ae2.integration.modules.hei;

import ae2.client.NetworkAmount;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntSets;
import mezz.jei.api.gui.IGuiIngredient;
import mezz.jei.api.gui.IRecipeLayout;
import mezz.jei.api.recipe.VanillaRecipeCategoryUid;
import mezz.jei.api.recipe.transfer.IRecipeTransferError;
import mezz.jei.config.ServerInfo;
import mezz.jei.transfer.BasicRecipeTransferInfo;
import mezz.jei.transfer.RecipeTransferHandlerHelper;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.inventory.Container;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fml.common.Loader;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Proxy;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class StandardRecipeTransferHandlerTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        Bootstrap.register();
    }

    private static IRecipeLayout unusedLayout() {
        return (IRecipeLayout) Proxy.newProxyInstance(IRecipeLayout.class.getClassLoader(),
            new Class<?>[]{IRecipeLayout.class}, (proxy, method, args) -> {
                throw new AssertionError("Unexpected layout access: " + method.getName());
            });
    }

    @SuppressWarnings("unchecked")
    private static IGuiIngredient<ItemStack> ingredient(boolean input) {
        return (IGuiIngredient<ItemStack>) Proxy.newProxyInstance(IGuiIngredient.class.getClassLoader(),
            new Class<?>[]{IGuiIngredient.class}, (proxy, method, args) -> {
                if (method.getName().equals("isInput")) return input;
                throw new AssertionError("Unexpected ingredient access: " + method.getName());
            });
    }

    @Test
    void bothMapImplementationsKeepHolesAndUseGuiSlotOrder() {
        var slots = new Int2ObjectLinkedOpenHashMap<IGuiIngredient<ItemStack>>();
        slots.put(9, ingredient(true));
        slots.put(2, ingredient(true));
        slots.put(0, ingredient(false));
        slots.put(5, ingredient(true));
        for (var map : java.util.List.of(slots, Map.copyOf(slots))) {
            var ordered = GenericIngredientHelper.orderedSlots(map, true);
            assertEquals(3, ordered.size());
            assertEquals(2, ordered.get(0).index());
            assertEquals(5, ordered.get(1).index());
            assertEquals(9, ordered.get(2).index());
            var outputs = GenericIngredientHelper.orderedSlots(map, false);
            assertEquals(1, outputs.size());
            assertEquals(0, outputs.getFirst().index());
        }
    }

    @Test
    void withoutWirelessOnlyTheInstalledHandlerChecksTheContainer() throws Exception {
        var unsafe = Unsafe.class.getDeclaredField("theUnsafe");
        unsafe.setAccessible(true);
        var player = (EntityPlayerMP) ((Unsafe) unsafe.get(null)).allocateInstance(EntityPlayerMP.class);
        player.inventory = new InventoryPlayer(player);
        player.inventory.mainInventory.set(0, new ItemStack(Items.APPLE));
        player.openContainer = new Container() {
            @Override
            public boolean canInteractWith(@NotNull EntityPlayer player) {
                return true;
            }
        };
        var info = new BasicRecipeTransferInfo<>(Container.class, VanillaRecipeCategoryUid.CRAFTING, 1, 9, 10, 36) {
            int checks;

            @Override
            public boolean canHandle(Container container) {
                checks++;
                return false;
            }
        };
        var handler = new StandardRecipeTransferHandler<>(null, new RecipeTransferHandlerHelper(), info);
        var layout = unusedLayout();
        var namedMods = Loader.class.getDeclaredField("namedMods");
        namedMods.setAccessible(true);
        var loader = Loader.instance();
        var previousMods = namedMods.get(loader);
        boolean onServer = ServerInfo.isJeiOnServer();
        try {
            namedMods.set(loader, Map.of());
            ServerInfo.onConnectedToServer(true);
            for (int flags = 0; flags < 4; flags++) {
                var error = handler.transferRecipe(player.openContainer, layout, player, (flags & 1) != 0, (flags & 2) != 0);
                assertEquals(IRecipeTransferError.Type.INTERNAL, error.getType());
                assertEquals(flags + 1, info.checks);
            }
            assertFalse(NetworkAmount.refreshWirelessTerminals(player));
        } finally {
            ServerInfo.onConnectedToServer(onServer);
            namedMods.set(loader, previousMods);
        }
    }

    @Test
    void clickableHintsFollowTheInstalledTransferButtonProtocol() {
        var layout = unusedLayout();
        var pattern = new PatternRecipeTransferUserError(layout, IntSets.EMPTY_SET, IntSets.EMPTY_SET);
        assertEquals(HeiCompat.isHei() ? "USER_FACING" : "COSMETIC", pattern.getType().name());
        assertEquals(IRecipeTransferError.Type.USER_FACING, RecipeTransferHighlightHelper.transferType(layout, false));
        if (!HeiCompat.isHei()) StandardRecipeTransferHandler.refreshOpenRecipeTransferButtons();
    }
}

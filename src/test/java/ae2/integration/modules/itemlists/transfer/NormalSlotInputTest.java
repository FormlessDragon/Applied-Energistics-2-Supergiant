package ae2.integration.modules.itemlists.transfer;

import ae2.api.stacks.AEItemKey;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.inventory.ClickType;
import net.minecraft.inventory.Container;
import net.minecraft.inventory.IInventory;
import net.minecraft.inventory.InventoryBasic;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NormalSlotInputTest {
    @BeforeAll
    static void bootstrapMinecraft() {
        Bootstrap.register();
    }

    private static ProbePlayer player() throws Exception {
        var player = (ProbePlayer) unsafe().allocateInstance(ProbePlayer.class);
        player.inventory = new InventoryPlayer(player);
        player.uuid = UUID.randomUUID();
        return player;
    }

    private static Unsafe unsafe() throws Exception {
        Field field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (Unsafe) field.get(null);
    }

    @Test
    void localSourceUsesOnlyListedTakeablePlayerSlots() throws Exception {
        var player = player();
        var container = new NormalContainer();
        player.openContainer = container;
        var allowed = container.expose(new Slot(player.inventory, 35, 0, 0));
        var locked = container.expose(new Slot(player.inventory, 4, 0, 0) {
            @Override
            public boolean canTakeStack(@NotNull EntityPlayer player) {
                return false;
            }
        });
        container.expose(new Slot(player.inventory, 9, 0, 0));
        player.inventory.mainInventory.set(35, new ItemStack(Items.APPLE, 3));
        player.inventory.mainInventory.set(4, new ItemStack(Items.APPLE, 7));
        player.inventory.mainInventory.set(9, new ItemStack(Items.APPLE, 5));
        player.inventory.mainInventory.set(12, new ItemStack(Items.APPLE, 11));

        long slots = RecipeTransferSources.playerSlots(player, container, java.util.List.of(allowed, locked));
        assertEquals(1L << 35, slots);
        var key = AEItemKey.of(Items.APPLE);
        var source = RecipeTransferSources.forPlayer(player, null, slots);
        assertEquals(3, source.available(key));
        assertEquals(3, source.extract(key, 20).getCount());
        assertEquals(7, player.inventory.mainInventory.get(4).getCount());
        assertEquals(5, player.inventory.mainInventory.get(9).getCount());

        var unrestricted = RecipeTransferSources.forPlayer(player, null, -1L);
        assertEquals(5, unrestricted.available(key), "server restrictions still apply to an unrestricted request");
        assertEquals(11, player.inventory.mainInventory.get(12).getCount());
    }

    @Test
    void copyingConfigurationSlotDoesNotConsumeTheOfferedItems() throws Exception {
        var player = player();
        var container = new CopyingContainer();
        player.openContainer = container;

        var receipt = NormalSlotInput.insert(container, player, 0, new ItemStack(Items.APPLE, 3));

        assertEquals(0, receipt.accepted());
        assertEquals(InsertionReceipt.Status.REFUSED, receipt.status());
        assertEquals(3, receipt.remainder().getCount());
        assertEquals(3, container.inventory.getStackInSlot(0).getCount(),
            "the target may keep its configuration copy without owning the real input");
        assertTrue(player.inventory.getItemStack().isEmpty(), "the executor restores the player's cursor");
    }

    @Test
    void normalSlotUsesTheActualCarriedStackRemainder() throws Exception {
        var player = player();
        var container = new NormalContainer();
        player.openContainer = container;

        var receipt = NormalSlotInput.insert(container, player, 0, new ItemStack(Items.APPLE, 3));

        assertEquals(3, receipt.accepted());
        assertTrue(receipt.remainder().isEmpty());
        assertEquals(3, container.inventory.getStackInSlot(0).getCount());
    }

    @Test
    void existingCarriedItemsRejectTheOperationBeforeTouchingTheTarget() throws Exception {
        var player = player();
        var container = new NormalContainer();
        player.openContainer = container;
        player.inventory.setItemStack(new ItemStack(Items.CARROT));

        var receipt = NormalSlotInput.insert(container, player, 0, new ItemStack(Items.APPLE, 3));

        assertEquals(0, receipt.accepted());
        assertEquals(1, player.inventory.getItemStack().getCount());
        assertTrue(container.inventory.getStackInSlot(0).isEmpty());
    }

    private static final class ProbePlayer extends EntityPlayerMP {
        private UUID uuid;

        @SuppressWarnings("DataFlowIssue")
        private ProbePlayer() {
            super(null, null, null, null);
        }

        @Override
        public @NotNull UUID getUniqueID() {
            return uuid;
        }
    }

    private static class NormalContainer extends Container {
        final IInventory inventory = new InventoryBasic("test", false, 1);

        Slot expose(Slot slot) {
            return addSlotToContainer(slot);
        }

        protected NormalContainer() {
            addSlotToContainer(new Slot(inventory, 0, 0, 0));
        }

        @Override
        public boolean canInteractWith(@NotNull EntityPlayer player) {
            return true;
        }
    }

    private static final class CopyingContainer extends NormalContainer {
        @Override
        public @NotNull ItemStack slotClick(int slotId, int dragType, @NotNull ClickType clickType,
                                            @NotNull EntityPlayer player) {
            if (slotId == 0 && clickType == ClickType.PICKUP
                && !player.inventory.getItemStack().isEmpty()) {
                inventory.setInventorySlotContents(0, player.inventory.getItemStack().copy());
                return player.inventory.getItemStack().copy();
            }
            return super.slotClick(slotId, dragType, clickType, player);
        }
    }
}

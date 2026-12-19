package ae2.container.me.items;

import ae2.api.config.Actionable;
import ae2.api.networking.energy.IEnergySource;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.MEStorage;
import ae2.container.interfaces.ICraftingGridContainer.GridFill;
import ae2.util.inv.AppEngInternalInventory;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.ITextComponent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Wire format coverage for the crafting grid slots a batch order wants to fill. The terminal reads them on the client
 * to show the ordered materials semi-transparently in their slots, so they have to survive the round trip.
 */
class GridFillSyncTest {
    private static AEItemKey material;
    private static AEItemKey other;

    @BeforeAll
    static void bootstrapMinecraft() {
        Bootstrap.register();
        material = AEItemKey.of(new ItemStack(Items.SLIME_BALL));
        other = AEItemKey.of(new ItemStack(Items.ENDER_PEARL));
    }

    @Test
    void onlyOrderTheShortfallButFillEachSlotToItsOriginalTotalAcrossTicks() {
        var matrix = new AppEngInternalInventory(9);
        matrix.setItemDirect(0, material.toStack(2));
        matrix.setItemDirect(4, material.toStack(1));
        var destinations = new ObjectArrayList<GridFill>();
        var targets = ContainerCraftingTerm.collectBatchTargets(matrix,
            List.of(new GridFill(0, material, 1), new GridFill(4, material, 4)), destinations);
        assertEquals(List.of(new GenericStack(material, 5)), targets);
        assertEquals(List.of(new GridFill(0, material, 3), new GridFill(4, material, 5)), destinations);

        var storage = new IncomingStorage();
        IEnergySource energy = (amount, mode, multiplier) -> amount;
        var source = IActionSource.empty();
        assertFalse(ContainerCraftingTerm.fillAvailableSlots(matrix, destinations, energy, storage, source));
        assertEquals(2, destinations.size());
        storage.available = 2;
        assertTrue(ContainerCraftingTerm.fillAvailableSlots(matrix, destinations, energy, storage, source));
        assertEquals(3, matrix.getStackInSlot(4).getCount());
        assertEquals(2, destinations.size());
        storage.available = 6;
        assertTrue(ContainerCraftingTerm.fillAvailableSlots(matrix, destinations, energy, storage, source));
        assertEquals(3, matrix.getStackInSlot(0).getCount());
        assertEquals(5, matrix.getStackInSlot(4).getCount());
        assertEquals(3, storage.available);
        assertTrue(destinations.isEmpty());
    }

    @Test
    void manualCompletionAndSlotReplacementCancelOnlyTheirOwnDestinations() {
        var matrix = new AppEngInternalInventory(9);
        var fills = ObjectArrayList.of(new GridFill(0, material, 2), new GridFill(1, material, 1),
            new GridFill(2, material, 1));
        matrix.setItemDirect(0, material.toStack(2));
        matrix.setItemDirect(1, other.toStack(1));
        var storage = new IncomingStorage();
        storage.available = 10;
        assertTrue(ContainerCraftingTerm.fillAvailableSlots(matrix, fills, (amount, mode, multiplier) -> amount,
            storage, IActionSource.empty()));
        assertEquals(9, storage.available);
        assertTrue(fills.isEmpty());
        assertEquals(2, matrix.getStackInSlot(0).getCount());
        assertTrue(other.matches(matrix.getStackInSlot(1)));
        assertTrue(material.matches(matrix.getStackInSlot(2)));
    }

    private static final class IncomingStorage implements MEStorage {
        long available;

        @Override
        public long extract(AEKey what, long amount, Actionable mode, IActionSource source) {
            assertEquals(material, what);
            long accepted = Math.min(available, amount);
            if (mode == Actionable.MODULATE) available -= accepted;
            return accepted;
        }

        @Override
        public ITextComponent getDescription() {
            return material.getDisplayName();
        }
    }

    @Test
    void gridFillsRoundTrip() {
        var fills = List.of(new GridFill(0, material, 2), new GridFill(4, other, 1));
        var sync = new ContainerCraftingTerm.GridFillSync(fills);

        ByteBuf encoded = Unpooled.buffer();
        sync.writeToPacket(encoded);
        byte[] written = ByteBufUtil.getBytes(encoded, encoded.readerIndex(), encoded.readableBytes());
        encoded.release();

        var decoded = new ContainerCraftingTerm.GridFillSync(Unpooled.wrappedBuffer(written));

        assertEquals(fills, decoded.fills(), "the client has to read exactly what the server wrote");
    }
}

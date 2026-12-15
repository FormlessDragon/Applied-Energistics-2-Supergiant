package ae2.core.network.serverbound;

import ae2.api.stacks.AEItemKey;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecipeTransferPacketTest {
    @Test
    void limitedPlayerInventorySurvivesRoundTripAndCannotBeTruncatedToAllSlots() {
        Bootstrap.register();
        var input = new RecipeTransferPacket.Input(1, AEItemKey.of(Items.APPLE), 3);
        long slots = 1L << 35 | 1L << 2;
        var packet = new RecipeTransferPacket(4, UUID.randomUUID(), false, true, true, null,
            List.of(), List.of(input), slots);
        var wire = Unpooled.buffer();
        var encoded = Unpooled.buffer();
        try {
            packet.toBytes(wire);
            var decoded = new RecipeTransferPacket();
            decoded.fromBytes(wire.duplicate());
            assertFalse(decoded.isInvalid());
            decoded.toBytes(encoded);
            assertEquals(wire, encoded);
            assertEquals(slots, encoded.getLong(encoded.writerIndex() - Long.BYTES));

            var truncated = new RecipeTransferPacket();
            truncated.fromBytes(wire.slice(0, wire.writerIndex() - Long.BYTES));
            assertTrue(truncated.isInvalid());
            var trailing = new RecipeTransferPacket();
            trailing.fromBytes(wire.duplicate().writeByte(1));
            assertTrue(trailing.isInvalid());
        } finally {
            encoded.release();
            wire.release();
        }
    }

    @Test
    void candidatesKeepFirstEncounterOrderAndRejectOversizedInputsBeforeDeduplication() {
        Bootstrap.register();
        var apple = AEItemKey.of(Items.APPLE);
        var coal = AEItemKey.of(Items.COAL);
        var candidates = ObjectArrayList.of(coal, apple, coal, apple);
        var input = new RecipeTransferPacket.Input(1, 3, candidates);
        candidates.clear();
        assertEquals(List.of(coal, apple), input.candidates());
        assertThrows(UnsupportedOperationException.class, () -> input.candidates().clear());
        assertThrows(IllegalArgumentException.class,
            () -> new RecipeTransferPacket.Input(1, 3, java.util.Collections.nCopies(257, apple)));

        var packet = new RecipeTransferPacket(4, UUID.randomUUID(), false, true, true, List.of(input));
        var wire = Unpooled.buffer();
        var encoded = Unpooled.buffer();
        try {
            packet.toBytes(wire);
            var decoded = new RecipeTransferPacket();
            decoded.fromBytes(wire.duplicate());
            assertFalse(decoded.isInvalid());
            decoded.toBytes(encoded);
            assertEquals(wire, encoded);
        } finally {
            encoded.release();
            wire.release();
        }
    }
}

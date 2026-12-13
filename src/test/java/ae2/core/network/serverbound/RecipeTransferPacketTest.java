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

class RecipeTransferPacketTest {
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

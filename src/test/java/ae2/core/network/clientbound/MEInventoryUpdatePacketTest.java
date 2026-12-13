package ae2.core.network.clientbound;

import ae2.api.stacks.AEItemKey;
import ae2.container.me.common.GridInventoryEntry;
import ae2.container.me.common.IncrementalUpdateHelper;
import io.netty.buffer.Unpooled;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.network.PacketBuffer;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class MEInventoryUpdatePacketTest {
    @Test
    void serialsSurviveFullRefreshButNotRemovalOrReset() {
        Bootstrap.register();
        var a = AEItemKey.of(Items.APPLE);
        var b = AEItemKey.of(Items.BREAD);
        var updates = new IncrementalUpdateHelper();
        updates.addChange(a);
        updates.addChange(b);
        updates.addChange(a);
        var iterator = updates.iterator();
        assertSame(b, iterator.next());
        assertSame(a, iterator.next());
        assertFalse(iterator.hasNext());
        assertEquals(1, updates.getOrAssignSerialLong(a));
        assertEquals(2, updates.getOrAssignSerialLong(b));
        updates.clear();
        assertEquals(1, updates.getOrAssignSerialLong(AEItemKey.of(Items.APPLE)));
        assertSame(a, updates.getBySerial(1L));
        updates.removeSerial(a);
        assertNull(updates.getBySerial(1L));
        assertNull(updates.getSerial(a));
        assertEquals(3, updates.getOrAssignSerialLong(a));
        updates.reset();
        assertNull(updates.getBySerial(2L));
        assertEquals(0, updates.getSerialOrZero(a));
        assertEquals(1, updates.getOrAssignSerialLong(b));
    }

    @Test
    void splitsAtEntryAndByteLimitsWithoutReusingPayloadBytes() {
        var small = new GridInventoryEntry(1, null, 2, 3, false);
        var large = new GridInventoryEntry(Long.MAX_VALUE, null, Long.MAX_VALUE, Long.MAX_VALUE, true);
        verifySplit(small, Short.MAX_VALUE);
        verifySplit(large, 512 * 1024 / 29);
    }

    private static void verifySplit(GridInventoryEntry repeated, int firstCount) {
        var builder = MEInventoryUpdatePacket.builder(true);
        for (int i = 0; i <= firstCount; i++) builder.add(repeated);
        var last = new GridInventoryEntry(37, null, 0, 0, false);
        builder.add(last);
        var packets = builder.build();
        assertEquals(2, packets.size());
        verifyPacket(packets.get(0), true, firstCount, repeated);
        verifyPacket(packets.get(1), false, 1, repeated, last);
    }

    private static void verifyPacket(MEInventoryUpdatePacket packet, boolean full, int count,
                                     GridInventoryEntry repeated, GridInventoryEntry... tail) {
        var wire = new PacketBuffer(Unpooled.buffer());
        try {
            packet.toBytes(wire);
            assertEquals(full, wire.readBoolean());
            assertEquals(count + tail.length, wire.readVarInt());
            boolean compressed = wire.readBoolean();
            int rawLength = wire.readInt();
            byte[] bytes = new byte[wire.readInt()];
            wire.readBytes(bytes);
            assertFalse(wire.isReadable());
            var entries = new PacketBuffer(Unpooled.wrappedBuffer(
                TerminalPayloadCodec.decode(compressed, rawLength, bytes, 512 * 1024)));
            try {
                for (int i = 0; i < count; i++) assertEquals(repeated, MEInventoryUpdatePacket.readEntry(entries));
                for (var expected : tail) assertEquals(expected, MEInventoryUpdatePacket.readEntry(entries));
                assertFalse(entries.isReadable());
            } finally {
                entries.release();
            }
        } finally {
            wire.release();
        }
    }
}

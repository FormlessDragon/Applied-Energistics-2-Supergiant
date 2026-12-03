package ae2.core.network;

import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import org.junit.jupiter.api.Test;

import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapWindowMessageTest {
    @Test
    void largePatternPayloadFitsVanillaRequestsAndReachesTheWindowOnlyOnce() {
        byte[] recipe = new byte[350_000];
        new Random(123).nextBytes(recipe);
        var tag = new NBTTagCompound();
        tag.setByteArray("recipe", recipe);
        var frames = new ObjectArrayList<StarmapWindowMessage>();
        StarmapWindowMessage.send(17, tag, out -> {
            var wire = Unpooled.buffer();
            try {
                out.write(wire);
                assertTrue(wire.readableBytes() < 32767);
                frames.add(StarmapWindowMessage.read(wire));
            } finally {
                wire.release();
            }
        });

        assertTrue(frames.size() > 1);
        var receiver = new StarmapWindowMessage.Assembler();
        for (int i = 0; i < frames.size() - 1; i++) {
            assertEquals(17, frames.get(i).windowId());
            assertNull(receiver.accept(frames.get(i)));
        }
        var result = receiver.accept(frames.getLast());
        assertNotNull(result);
        assertArrayEquals(recipe, result.getByteArray("recipe"));
        assertNull(receiver.accept(frames.getLast()));
        assertNull(new StarmapWindowMessage.Assembler().accept(frames.getLast()));
    }

    @Test
    void incompleteTransferIsReplacedByNextCommand() {
        var large = new NBTTagCompound();
        large.setByteArray("data", new byte[40_000]);
        var previous = new ObjectArrayList<StarmapWindowMessage>();
        StarmapWindowMessage.send(1, large, previous::add);
        var receiver = new StarmapWindowMessage.Assembler();
        assertNull(receiver.accept(previous.getFirst()));

        var next = new NBTTagCompound();
        next.setString("action", "close");
        StarmapWindowMessage.send(1, next, frame -> assertEquals(next, receiver.accept(frame)));
        assertNull(receiver.accept(previous.getLast()));
    }

    @Test
    void rejectsTruncatedFrameBeforeAllocatingForTheAdvertisedSize() {
        var wire = new PacketBuffer(Unpooled.buffer());
        try {
            wire.writeVarInt(1);
            wire.writeInt(1);
            wire.writeVarInt(0);
            wire.writeVarInt(Integer.MAX_VALUE);
            wire.writeByte(1);
            assertThrows(IllegalArgumentException.class, () -> StarmapWindowMessage.read(wire));
        } finally {
            wire.release();
        }
    }
}

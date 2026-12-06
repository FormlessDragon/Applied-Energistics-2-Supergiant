package ae2.core.network;

import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Random;

import static java.util.Objects.requireNonNull;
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
    void graphAndVariantFramesCanOverlapAnEditorReply() {
        var receiver = new StarmapWindowMessage.Assembler(true);
        var streams = new ObjectArrayList<ObjectArrayList<StarmapWindowMessage>>();
        for (int i = 0; i < 3; i++) {
            var payload = new NBTTagCompound();
            payload.setInteger("index", i);
            payload.setByteArray("data", randomData(40_000));
            var stream = new ObjectArrayList<StarmapWindowMessage>();
            StarmapWindowMessage.send(1, payload, stream::add);
            assertNull(receiver.accept(stream.getFirst()));
            streams.add(stream);
        }
        for (int i = 2; i >= 0; i--) {
            assertEquals(i, requireNonNull(receiver.accept(streams.get(i).getLast())).getInteger("index"));
        }
    }

    @Test
    void incompleteTransferIsReplacedByNextCommand() {
        var large = new NBTTagCompound();
        large.setByteArray("data", randomData(40_000));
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
    void gzipReducesRepeatedDataAndPreservesTheCompletePayload() {
        var payload = new NBTTagCompound();
        payload.setByteArray("data", new byte[400_000]);
        var frames = new ObjectArrayList<StarmapWindowMessage>();
        StarmapWindowMessage.send(2, payload, frame -> {
            var wire = Unpooled.buffer();
            try {
                frame.write(wire);
                assertTrue(wire.readableBytes() < 1024);
                frames.add(StarmapWindowMessage.read(wire));
            } finally {
                wire.release();
            }
        });
        assertEquals(1, frames.size());
        assertEquals(payload, new StarmapWindowMessage.Assembler().accept(frames.getFirst()));
    }

    @Test
    void compressedPayloadReassemblesAcrossMultipleFrames() {
        byte[] data = randomData(400_000);
        for (int i = 0; i < data.length; i += 2048) {
            Arrays.fill(data, i, Math.min(i + 1024, data.length), (byte) 0);
        }
        var payload = new NBTTagCompound();
        payload.setByteArray("data", data);
        var frames = new ObjectArrayList<StarmapWindowMessage>();
        int[] bytes = {0};
        StarmapWindowMessage.send(3, payload, frame -> {
            var wire = Unpooled.buffer();
            try {
                frame.write(wire);
                bytes[0] += wire.readableBytes();
                frames.add(StarmapWindowMessage.read(wire));
            } finally {
                wire.release();
            }
        });
        assertTrue(bytes[0] < 300_000 && frames.size() > 1);
        var receiver = new StarmapWindowMessage.Assembler();
        for (int i = 0; i < frames.size() - 1; i++) assertNull(receiver.accept(frames.get(i)));
        assertEquals(payload, receiver.accept(frames.getLast()));
    }

    private static byte[] randomData(int size) {
        byte[] data = new byte[size];
        new Random(247).nextBytes(data);
        return data;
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

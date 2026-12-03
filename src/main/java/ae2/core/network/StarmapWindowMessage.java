package ae2.core.network;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.Unpooled;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTSizeTracker;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** One frame of a starmap command or update. The same limits apply to both sides of the connection. */
public final class StarmapWindowMessage {
    // Client-to-server custom payloads in 1.12 are limited to 32767 bytes including the Forge discriminator.
    private static final int FRAME_BYTES = 24 * 1024;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final AtomicInteger NEXT_TRANSFER = new AtomicInteger();
    private final int windowId;
    private final int transferId;
    private final int index;
    private final int totalBytes;
    private final byte[] data;

    private StarmapWindowMessage(int windowId, int transferId, int index, int totalBytes, byte[] data) {
        this.windowId = windowId;
        this.transferId = transferId;
        this.index = index;
        this.totalBytes = totalBytes;
        this.data = data;
    }

    public int windowId() {
        return windowId;
    }

    public static void send(int windowId, NBTTagCompound payload, Consumer<StarmapWindowMessage> consumer) {
        ByteBuf raw = Unpooled.buffer(256, MAX_BYTES);
        try {
            CompressedStreamTools.write(payload, new ByteBufOutputStream(raw));
            int totalBytes = raw.readableBytes();
            int transferId = NEXT_TRANSFER.incrementAndGet();
            for (int index = 0; raw.isReadable(); index++) {
                byte[] frame = new byte[Math.min(FRAME_BYTES, raw.readableBytes())];
                raw.readBytes(frame);
                consumer.accept(new StarmapWindowMessage(windowId, transferId, index, totalBytes, frame));
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Could not encode starmap message", ex);
        } finally {
            raw.release();
        }
    }

    public static StarmapWindowMessage read(ByteBuf buf) {
        PacketBuffer data = new PacketBuffer(buf);
        int windowId = data.readVarInt();
        int transferId = data.readInt();
        int index = data.readVarInt();
        int totalBytes = data.readVarInt();
        if (totalBytes <= 0 || totalBytes > MAX_BYTES || index < 0 || index > (totalBytes - 1) / FRAME_BYTES
            || data.readableBytes() != Math.min(FRAME_BYTES, totalBytes - index * FRAME_BYTES)) {
            throw new IllegalArgumentException("Invalid starmap frame");
        }
        byte[] frame = new byte[data.readableBytes()];
        data.readBytes(frame);
        return new StarmapWindowMessage(windowId, transferId, index, totalBytes, frame);
    }

    public void write(ByteBuf buf) {
        PacketBuffer data = new PacketBuffer(buf);
        data.writeVarInt(windowId);
        data.writeInt(transferId);
        data.writeVarInt(index);
        data.writeVarInt(totalBytes);
        data.writeBytes(this.data);
    }

    /** Owned by one open menu. Frames arrive in order on the connection's main-thread task queue. */
    public static final class Assembler {
        private byte[][] frames;
        private int transferId;
        private int totalBytes;
        private int nextIndex;

        public @Nullable NBTTagCompound accept(StarmapWindowMessage frame) {
            if (frame.index == 0) {
                this.transferId = frame.transferId;
                this.totalBytes = frame.totalBytes;
                this.nextIndex = 0;
                this.frames = new byte[(frame.totalBytes + FRAME_BYTES - 1) / FRAME_BYTES][];
            }
            if (this.frames == null || frame.transferId != this.transferId || frame.totalBytes != this.totalBytes
                || frame.index != this.nextIndex) {
                return null;
            }
            this.frames[this.nextIndex++] = frame.data;
            if (this.nextIndex < this.frames.length) {
                return null;
            }

            ByteBuf buffer = Unpooled.wrappedBuffer(this.frames.length, this.frames);
            this.frames = null;
            try {
                // NBT's accounting includes object overhead in addition to bytes on the wire.
                var tag = CompressedStreamTools.read(new ByteBufInputStream(buffer), new NBTSizeTracker(4L * MAX_BYTES));
                if (buffer.isReadable()) {
                    throw new IllegalArgumentException("Trailing data in starmap message");
                }
                return tag;
            } catch (IOException ex) {
                throw new IllegalArgumentException("Could not read starmap message", ex);
            } finally {
                buffer.release();
            }
        }
    }
}

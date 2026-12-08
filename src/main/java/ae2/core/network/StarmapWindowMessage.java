package ae2.core.network;

import com.google.common.io.ByteStreams;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufInputStream;
import io.netty.buffer.ByteBufOutputStream;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.Int2ObjectLinkedOpenHashMap;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTSizeTracker;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import org.jetbrains.annotations.Nullable;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * One frame of a starmap command or update. The same limits apply to both sides of the connection.
 */
public final class StarmapWindowMessage {
    // Client-to-server custom payloads in 1.12 are limited to 32767 bytes including the Forge discriminator.
    private static final int FRAME_BYTES = 24 * 1024;
    private static final int MAX_BYTES = 8 * 1024 * 1024;
    private static final AtomicInteger NEXT_TRANSFER = new AtomicInteger();
    private final int windowId;
    private final int transferId;
    private final int index;
    private final int totalBytes;
    private final boolean compressed;
    private final byte[] data;

    private StarmapWindowMessage(int windowId, int transferId, int index, int totalBytes, boolean compressed, byte[] data) {
        this.windowId = windowId;
        this.transferId = transferId;
        this.index = index;
        this.totalBytes = totalBytes;
        this.compressed = compressed;
        this.data = data;
    }

    public static void send(int windowId, NBTTagCompound payload, Consumer<StarmapWindowMessage> consumer) {
        ByteBuf raw = Unpooled.buffer(256, MAX_BYTES);
        ByteBuf zipped = null;
        try {
            CompressedStreamTools.write(payload, new ByteBufOutputStream(raw));
            ByteBuf encoded = raw;
            if (raw.readableBytes() >= 1024) {
                zipped = Unpooled.buffer(256, MAX_BYTES + 65536);
                try (var gzip = new GZIPOutputStream(new ByteBufOutputStream(zipped))) {
                    raw.getBytes(raw.readerIndex(), gzip, raw.readableBytes());
                }
                if (zipped.readableBytes() < raw.readableBytes()) encoded = zipped;
            }
            boolean compressed = encoded == zipped;
            int totalBytes = encoded.readableBytes();
            int transferId = NEXT_TRANSFER.incrementAndGet();
            for (int index = 0; encoded.isReadable(); index++) {
                byte[] frame = new byte[Math.min(FRAME_BYTES, encoded.readableBytes())];
                encoded.readBytes(frame);
                consumer.accept(new StarmapWindowMessage(windowId, transferId, index, totalBytes, compressed, frame));
            }
        } catch (IOException ex) {
            throw new IllegalArgumentException("Could not encode starmap message", ex);
        } finally {
            raw.release();
            if (zipped != null) zipped.release();
        }
    }

    public static StarmapWindowMessage read(ByteBuf buf) {
        PacketBuffer data = new PacketBuffer(buf);
        int windowId = data.readVarInt();
        int transferId = data.readInt();
        int index = data.readVarInt();
        int totalBytes = data.readVarInt();
        boolean compressed = data.readBoolean();
        if (totalBytes <= 0 || totalBytes > MAX_BYTES || index < 0 || index > (totalBytes - 1) / FRAME_BYTES
            || data.readableBytes() != Math.min(FRAME_BYTES, totalBytes - index * FRAME_BYTES)) {
            throw new IllegalArgumentException("Invalid starmap frame");
        }
        byte[] frame = new byte[data.readableBytes()];
        data.readBytes(frame);
        return new StarmapWindowMessage(windowId, transferId, index, totalBytes, compressed, frame);
    }

    public int windowId() {
        return windowId;
    }

    public void write(ByteBuf buf) {
        PacketBuffer data = new PacketBuffer(buf);
        data.writeVarInt(windowId);
        data.writeInt(transferId);
        data.writeVarInt(index);
        data.writeVarInt(totalBytes);
        data.writeBoolean(compressed);
        data.writeBytes(this.data);
    }

    /**
     * Owned by one open menu. Frames arrive in order on the connection's main-thread task queue.
     */
    public static final class Assembler {
        private final Int2ObjectLinkedOpenHashMap<Transfer> pending =
            new Int2ObjectLinkedOpenHashMap<>();

        private final boolean interleaved;

        public Assembler() {
            this(false);
        }

        public Assembler(boolean interleaved) {
            this.interleaved = interleaved;
        }

        private static NBTTagCompound decode(ByteBuf buffer, boolean compressed) {
            try {
                // NBT's accounting includes object overhead in addition to bytes on the wire.
                InputStream source = new ByteBufInputStream(buffer);
                if (compressed) source = new GZIPInputStream(source);
                try (var input = new DataInputStream(ByteStreams.limit(source, MAX_BYTES + 1L))) {
                    var tag = CompressedStreamTools.read(input, new NBTSizeTracker(4L * MAX_BYTES));
                    if (input.read() != -1) {
                        throw new IllegalArgumentException("Trailing data in starmap message");
                    }
                    return tag;
                }
            } catch (IOException ex) {
                throw new IllegalArgumentException("Could not read starmap message", ex);
            } finally {
                buffer.release();
            }
        }

        public @Nullable NBTTagCompound accept(StarmapWindowMessage frame) {
            if (!interleaved && frame.index == 0) pending.clear();
            if (frame.totalBytes <= FRAME_BYTES) return decode(Unpooled.wrappedBuffer(frame.data), frame.compressed);
            Transfer transfer;
            if (frame.index == 0) {
                // Graph pages and variant previews can span ticks while an editor reply is delivered.
                if (pending.size() >= 3) pending.removeFirst();
                transfer = new Transfer(frame.totalBytes, frame.compressed);
                pending.put(frame.transferId, transfer);
            } else transfer = pending.get(frame.transferId);
            if (transfer == null || transfer.bytes != frame.totalBytes || transfer.compressed != frame.compressed || frame.index != transfer.next)
                return null;
            transfer.frames[transfer.next++] = frame.data;
            if (transfer.next != transfer.frames.length) return null;
            pending.remove(frame.transferId);
            return decode(Unpooled.wrappedBuffer(transfer.frames.length, transfer.frames), transfer.compressed);
        }

        private static final class Transfer {
            final byte[][] frames;
            final int bytes;
            final boolean compressed;
            int next;

            Transfer(int bytes, boolean compressed) {
                this.compressed = compressed;
                this.bytes = bytes;
                frames = new byte[(bytes + FRAME_BYTES - 1) / FRAME_BYTES][];
            }
        }
    }
}

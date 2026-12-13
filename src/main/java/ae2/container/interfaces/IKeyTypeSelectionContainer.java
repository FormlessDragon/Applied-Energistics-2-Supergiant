package ae2.container.interfaces;

import ae2.api.stacks.AEKeyType;
import ae2.api.util.KeyTypeSelection;
import ae2.container.guisync.PacketWritable;
import ae2.core.network.InitNetwork;
import ae2.core.network.serverbound.SelectKeyTypePacket;
import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.objects.Object2BooleanLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2BooleanMap;
import it.unimi.dsi.fastutil.objects.Object2BooleanMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.network.PacketBuffer;
import org.jetbrains.annotations.ApiStatus;

import java.util.List;

public interface IKeyTypeSelectionContainer {
    int MAX_SYNCED_KEY_TYPES = 128;
    int MIN_SYNCED_KEY_TYPE_BYTES = 2;

    KeyTypeSelection getServerKeyTypeSelection();

    SyncedKeyTypes getClientKeyTypeSelection();

    @ApiStatus.NonExtendable
    default void selectKeyType(int windowId, AEKeyType keyType, boolean enabled) {
        InitNetwork.sendToServer(new SelectKeyTypePacket(windowId, keyType, enabled));
        getClientKeyTypeSelection().keyTypes().put(keyType, enabled);
    }

    record SyncedKeyTypes(Object2BooleanMap<AEKeyType> keyTypes) implements PacketWritable {
        public SyncedKeyTypes() {
            this(Object2BooleanMaps.emptyMap());
        }

        public SyncedKeyTypes(Object2BooleanMap<AEKeyType> keyTypes) {
            this.keyTypes = new Object2BooleanLinkedOpenHashMap<>(keyTypes);
        }

        public SyncedKeyTypes(ByteBuf buf) {
            this();
            var packetBuffer = new PacketBuffer(buf);
            int size = packetBuffer.readVarInt();
            if (size < 0 || size > MAX_SYNCED_KEY_TYPES
                || size > packetBuffer.readableBytes() / MIN_SYNCED_KEY_TYPE_BYTES) {
                throw new IllegalArgumentException("Invalid synced key type count: " + size);
            }
            for (int i = 0; i < size; i++) {
                var keyType = AEKeyType.fromRawId(packetBuffer.readVarInt());
                var enabled = packetBuffer.readBoolean();
                if (keyType != null) {
                    this.keyTypes.put(keyType, enabled);
                }
            }
        }

        public SyncedKeyTypes updated(KeyTypeSelection selection) {
            return selection.matches(this.keyTypes) ? this : new SyncedKeyTypes(selection.enabled());
        }

        @Override
        public void writeToPacket(ByteBuf buf) {
            var packetBuffer = new PacketBuffer(buf);
            packetBuffer.writeVarInt(this.keyTypes.size());
            for (var it = Object2BooleanMaps.fastIterator(this.keyTypes); it.hasNext(); ) {
                var entry = it.next();
                packetBuffer.writeVarInt(entry.getKey().getRawId());
                packetBuffer.writeBoolean(entry.getBooleanValue());
            }
        }

        public List<AEKeyType> enabledSet() {
            var list = new ObjectArrayList<AEKeyType>(this.keyTypes.size());
            for (var it = Object2BooleanMaps.fastIterator(this.keyTypes); it.hasNext(); ) {
                var typeEntry = it.next();
                if (typeEntry.getBooleanValue()) {
                    list.add(typeEntry.getKey());
                }
            }
            return list;
        }
    }
}

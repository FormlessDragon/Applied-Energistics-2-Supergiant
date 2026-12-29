package ae2.core.network.clientbound;

import ae2.api.stacks.AEItemKey;
import ae2.container.me.patternencode.ProviderDirectoryPage;
import ae2.container.me.patternencode.ProviderPageLimits;
import ae2.core.network.ClientboundPacket;
import ae2.core.network.NetworkPacketHelper;
import ae2.core.worlddata.PatternProviderMappingData;
import ae2.text.TextComponents;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

public final class ProviderDirectoryPagePacket extends ClientboundPacket {
    @Nullable
    private ProviderDirectoryPage page;
    private boolean malformed;

    public ProviderDirectoryPagePacket() {
    }

    public ProviderDirectoryPagePacket(ProviderDirectoryPage page) {
        this.page = Objects.requireNonNull(page, "page");
    }

    private static ProviderDirectoryPage.Entry readEntry(PacketBuffer data) {
        long providerEntryId = data.readVarLong();
        AEItemKey icon = readIcon(data);
        ITextComponent providerName = readName(data);
        boolean matchesMetadata = data.readBoolean();
        int emptySlots = data.readVarInt();
        int recipeTypeCount = data.readVarInt();
        if (recipeTypeCount < 0) {
            throw new IllegalArgumentException("Invalid provider directory recipe type count: " + recipeTypeCount);
        }
        int recipeTypeUidCount = data.readVarInt();
        if (recipeTypeUidCount < 0
            || recipeTypeUidCount > PatternProviderMappingData.DIRECTORY_RECIPE_TYPE_PREVIEW_SIZE
            || recipeTypeUidCount > recipeTypeCount) {
            throw new IllegalArgumentException("Invalid provider directory recipe type UID count: "
                + recipeTypeUidCount);
        }
        List<String> recipeTypeUids = new ObjectArrayList<>(recipeTypeUidCount);
        for (int i = 0; i < recipeTypeUidCount; i++) {
            recipeTypeUids.add(data.readString(PatternProviderMappingData.MAX_RECIPE_TYPE_UID_UTF16_LENGTH));
        }
        boolean acceptsProcessingPatterns = data.readBoolean();
        boolean hasLocation = data.readBoolean();
        int locationDimension = 0;
        long locationPos = 0;
        int locationSide = -1;
        if (hasLocation) {
            locationDimension = data.readInt();
            locationPos = data.readLong();
            locationSide = data.readByte();
        }
        return new ProviderDirectoryPage.Entry(
            providerEntryId,
            icon,
            providerName,
            matchesMetadata,
            emptySlots,
            recipeTypeCount,
            recipeTypeUids,
            acceptsProcessingPatterns,
            hasLocation,
            locationDimension,
            locationPos,
            locationSide);
    }

    private static void writeEntry(PacketBuffer data, ProviderDirectoryPage.Entry entry) {
        data.writeVarLong(entry.providerEntryId());
        writeIcon(data, entry.providerEntryId(), entry.icon());
        writeName(data, entry);
        data.writeBoolean(entry.matchesMetadata());
        data.writeVarInt(entry.emptySlots());
        data.writeVarInt(entry.recipeTypeCount());
        var uids = entry.recipeTypeUids();
        int count = uids.size();
        data.writeVarInt(count);
        for (int i = 0; i < count; i++) data.writeString(uids.get(i));
        data.writeBoolean(entry.acceptsProcessingPatterns());
        data.writeBoolean(entry.hasLocation());
        if (entry.hasLocation()) {
            data.writeInt(entry.locationDimension());
            data.writeLong(entry.locationPos());
            data.writeByte(entry.locationSide());
        }
    }

    private static ITextComponent readName(PacketBuffer data) {
        int size = data.readVarInt();
        if (size <= 0 || size > ProviderPageLimits.MAX_NAME_COMPONENT_BYTES || size > data.readableBytes()) {
            throw new IllegalArgumentException("Invalid provider name length: " + size);
        }
        var field = new PacketBuffer(data.readSlice(size));
        var name = TextComponents.readFromPacket(field);
        if (name == null || field.isReadable()) throw new IllegalArgumentException("Invalid provider name");
        return name;
    }

    private static void writeName(PacketBuffer data, ProviderDirectoryPage.Entry entry) {
        var field = new PacketBuffer(Unpooled.buffer(128, ProviderPageLimits.MAX_NAME_COMPONENT_BYTES));
        try {
            try {
                TextComponents.writeToPacket(field, entry.providerName());
            } catch (RuntimeException e) {
                NetworkPacketHelper.warnFailedPacket(e, "provider-directory-page:name",
                    "Omitting oversized or invalid name for provider %s", entry.providerEntryId());
                field.clear();
                TextComponents.writeToPacket(field, new TextComponentString("#" + entry.providerEntryId()));
            }
            data.writeVarInt(field.readableBytes());
            data.writeBytes(field);
        } finally {
            field.release();
        }
    }

    @Nullable
    private static AEItemKey readIcon(PacketBuffer data) {
        int encodedBytes = data.readVarInt();
        if (encodedBytes < 0 || encodedBytes > ProviderPageLimits.MAX_ICON_BYTES
            || encodedBytes > data.readableBytes()) {
            throw new IllegalArgumentException("Invalid provider directory icon payload length: " + encodedBytes);
        }
        if (encodedBytes == 0) {
            return null;
        }

        byte[] encoded = new byte[encodedBytes];
        data.readBytes(encoded);
        ByteBuf iconBuffer = Unpooled.wrappedBuffer(encoded);
        try {
            PacketBuffer iconData = new PacketBuffer(iconBuffer);
            AEItemKey icon = AEItemKey.fromPacket(iconData);
            if (icon == null) {
                throw new IllegalArgumentException("Provider directory icon decoded to an empty item");
            }
            if (iconData.isReadable()) {
                throw new IllegalArgumentException("Trailing provider directory icon payload bytes: "
                    + iconData.readableBytes());
            }
            return icon;
        } finally {
            iconBuffer.release();
        }
    }

    private static void writeIcon(PacketBuffer data, long providerEntryId, @Nullable AEItemKey icon) {
        byte[] encodedIcon = encodeIcon(providerEntryId, icon);
        if (encodedIcon == null) {
            data.writeVarInt(0);
            return;
        }
        data.writeVarInt(encodedIcon.length);
        data.writeBytes(encodedIcon);
    }

    private static byte @Nullable [] encodeIcon(long providerEntryId, @Nullable AEItemKey icon) {
        if (icon == null) {
            return null;
        }

        ByteBuf iconBuffer = Unpooled.buffer(256, ProviderPageLimits.MAX_ICON_BYTES + 1);
        try {
            icon.writeToPacket(new PacketBuffer(iconBuffer));
            int encodedBytes = iconBuffer.readableBytes();
            if (encodedBytes > ProviderPageLimits.MAX_ICON_BYTES) {
                IllegalArgumentException exception = new IllegalArgumentException(
                    "Provider directory icon exceeds " + ProviderPageLimits.MAX_ICON_BYTES
                        + " bytes: " + encodedBytes);
                warnOmittedIcon(exception, providerEntryId);
                return null;
            }

            byte[] encoded = new byte[encodedBytes];
            iconBuffer.getBytes(iconBuffer.readerIndex(), encoded);
            return encoded;
        } catch (RuntimeException e) {
            warnOmittedIcon(e, providerEntryId);
            return null;
        } finally {
            iconBuffer.release();
        }
    }

    private static void warnOmittedIcon(RuntimeException exception, long providerEntryId) {
        NetworkPacketHelper.warnFailedPacket(
            exception,
            "provider-directory-page:icon",
            "Omitting provider directory icon that could not fit the packet budget for provider %s",
            providerEntryId);
    }

    static void dispatchToReceiver(IProviderSelectionPageReceiver receiver, int openWindowId,
                                   ProviderDirectoryPage page) {
        if (openWindowId == page.windowId()) {
            receiver.receiveProviderDirectoryPage(page);
        }
    }

    @Override
    protected void read(ByteBuf buf) {
        this.page = null;
        this.malformed = false;
        try {
            if (buf.readableBytes() > ProviderPageLimits.MAX_PACKET_BYTES) {
                throw new IllegalArgumentException("Provider directory page packet exceeds "
                    + ProviderPageLimits.MAX_PACKET_BYTES + " bytes: " + buf.readableBytes());
            }

            PacketBuffer data = new PacketBuffer(buf);
            int windowId = data.readVarInt();
            long nonce = data.readVarLong();
            long directoryRevision = data.readVarLong();
            int pageIndex = data.readVarInt();
            int total = data.readVarInt();
            int entryCount = data.readVarInt();
            if (entryCount < 0 || entryCount > ProviderPageLimits.PAGE_SIZE) {
                throw new IllegalArgumentException("Invalid provider directory page entry count: " + entryCount);
            }

            List<ProviderDirectoryPage.Entry> entries = new ObjectArrayList<>(entryCount);
            for (int i = 0; i < entryCount; i++) {
                entries.add(readEntry(data));
            }
            if (data.isReadable()) {
                throw new IllegalArgumentException("Trailing provider directory page packet bytes: "
                    + data.readableBytes());
            }

            this.page = new ProviderDirectoryPage(
                windowId, nonce, directoryRevision, pageIndex, total, entries);
        } catch (RuntimeException e) {
            reject(buf, e);
        }
    }

    @Override
    protected void write(ByteBuf buf) {
        ProviderDirectoryPage currentPage = Objects.requireNonNull(this.page, "page");
        ByteBuf encoded = Unpooled.buffer();
        try {
            PacketBuffer data = new PacketBuffer(encoded);
            data.writeVarInt(currentPage.windowId());
            data.writeVarLong(currentPage.nonce());
            data.writeVarLong(currentPage.directoryRevision());
            data.writeVarInt(currentPage.page());
            data.writeVarInt(currentPage.total());
            var entries = currentPage.entries();
            int count = entries.size();
            data.writeVarInt(count);
            for (int i = 0; i < count; i++) writeEntry(data, entries.get(i));

            int encodedBytes = encoded.readableBytes();
            if (encodedBytes > ProviderPageLimits.MAX_PACKET_BYTES) {
                IllegalArgumentException exception = new IllegalArgumentException(
                    "Provider directory page packet exceeds " + ProviderPageLimits.MAX_PACKET_BYTES
                        + " bytes: " + encodedBytes);
                NetworkPacketHelper.warnFailedPacket(
                    exception,
                    "provider-directory-page:encode-size",
                    "Refusing oversized provider directory page packet");
                throw exception;
            }
            buf.writeBytes(encoded, encoded.readerIndex(), encodedBytes);
        } finally {
            encoded.release();
        }
    }

    private void reject(ByteBuf buf, RuntimeException exception) {
        this.page = null;
        this.malformed = true;
        if (buf.isReadable()) {
            buf.skipBytes(buf.readableBytes());
        }
        NetworkPacketHelper.warnMalformedPacket(
            exception,
            "provider-directory-page",
            "Ignoring malformed provider directory page packet");
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void handleClient(Minecraft minecraft) {
        if (this.malformed || this.page == null || minecraft.player == null
            || minecraft.player.openContainer == null) {
            return;
        }
        if (minecraft.currentScreen instanceof IProviderSelectionPageReceiver receiver) {
            dispatchToReceiver(receiver, minecraft.player.openContainer.windowId, this.page);
        }
    }

    @Nullable
    public ProviderDirectoryPage page() {
        return this.page;
    }

    public boolean isMalformed() {
        return this.malformed;
    }
}

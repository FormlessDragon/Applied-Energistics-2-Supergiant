package ae2.core.network.clientbound;

import ae2.container.me.starmap.ContainerStarmap;
import ae2.core.network.ClientboundPacket;
import ae2.core.network.InitNetwork;
import ae2.core.network.NetworkPacketHelper;
import ae2.core.network.StarmapWindowMessage;
import io.netty.buffer.ByteBuf;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;

public final class StarmapUpdatePacket extends ClientboundPacket {
    private StarmapWindowMessage message;

    public StarmapUpdatePacket() {
    }

    private StarmapUpdatePacket(StarmapWindowMessage message) {
        this.message = message;
    }

    public static void send(EntityPlayerMP player, int windowId, NBTTagCompound payload) {
        StarmapWindowMessage.send(windowId, payload, frame -> sendFrame(player, frame));
    }

    public static void sendFrame(EntityPlayerMP player, StarmapWindowMessage frame) {
        InitNetwork.sendToClient(player, new StarmapUpdatePacket(frame));
    }

    @Override
    protected void read(ByteBuf buf) {
        try {
            this.message = StarmapWindowMessage.read(buf);
        } catch (RuntimeException ex) {
            this.message = null;
            NetworkPacketHelper.warnMalformedPacket(ex, "starmap-update", "Ignoring malformed starmap update");
        }
    }

    @Override
    protected void write(ByteBuf buf) {
        this.message.write(buf);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void handleClient(Minecraft minecraft) {
        if (this.message != null && minecraft.player != null
            && minecraft.player.openContainer instanceof ContainerStarmap menu
            && menu.windowId == this.message.windowId()) {
            try {
                var payload = menu.incomingStarmap.accept(this.message);
                if (payload != null) {
                    menu.receiveUpdate(payload);
                }
            } catch (RuntimeException ex) {
                NetworkPacketHelper.warnMalformedPacket(ex, "starmap-update-payload", "Ignoring malformed starmap update");
            }
        }
    }
}

package ae2.core.network.serverbound;

import ae2.container.me.starmap.ContainerStarmap;
import ae2.core.network.InitNetwork;
import ae2.core.network.ServerboundPacket;
import ae2.core.network.StarmapWindowMessage;
import io.netty.buffer.ByteBuf;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;

public final class StarmapCommandPacket extends ServerboundPacket {
    private StarmapWindowMessage message;

    public StarmapCommandPacket() {
    }

    private StarmapCommandPacket(StarmapWindowMessage message) {
        this.message = message;
    }

    public static void send(int windowId, NBTTagCompound payload) {
        StarmapWindowMessage.send(windowId, payload, frame -> InitNetwork.sendToServer(new StarmapCommandPacket(frame)));
    }

    @Override
    protected void read(ByteBuf buf) {
        this.message = StarmapWindowMessage.read(buf);
    }

    @Override
    protected void write(ByteBuf buf) {
        this.message.write(buf);
    }

    @Override
    public void handleServer(EntityPlayerMP player) {
        if (player.openContainer instanceof ContainerStarmap menu && menu.windowId == this.message.windowId()
            && menu.canInteractWith(player)) {
            var payload = menu.incomingStarmap.accept(this.message);
            if (payload != null) {
                menu.handleCommand(payload);
            }
        }
    }
}

package ae2.core.network.serverbound;

import ae2.api.implementations.items.WirelessTerminalDefinition;
import ae2.container.AEBaseContainer;
import ae2.core.gui.locator.GuiHostLocator;
import ae2.core.gui.locator.ItemGuiHostLocator;
import ae2.core.localization.GuiText;
import ae2.core.network.ServerboundPacket;
import ae2.items.tools.powered.WirelessTerminalRegistry;
import ae2.items.tools.powered.WirelessUniversalTerminalItem;
import ae2.util.CollectionLoops;
import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.EnumHand;
import org.jetbrains.annotations.Nullable;

import java.util.Set;

public class CycleWirelessTerminalPacket extends ServerboundPacket {
    private boolean reverse;

    public CycleWirelessTerminalPacket() {
    }

    public CycleWirelessTerminalPacket(boolean reverse) {
        this.reverse = reverse;
    }

    @Override
    protected void read(ByteBuf buf) {
        PacketBuffer packetBuffer = new PacketBuffer(buf);
        this.reverse = packetBuffer.readBoolean();
        if (packetBuffer.isReadable()) {
            throw new IllegalArgumentException("Trailing cycle wireless terminal packet payload bytes: "
                + packetBuffer.readableBytes());
        }
    }

    @Override
    protected void write(ByteBuf buf) {
        new PacketBuffer(buf).writeBoolean(this.reverse);
    }

    @Override
    public void handleServer(EntityPlayerMP player) {
        if (player.openContainer instanceof AEBaseContainer container) {
            cycleOpenContainer(player, container);
            return;
        }
        if (cycleHeldTerminal(player, EnumHand.MAIN_HAND)) {
            return;
        }
        cycleHeldTerminal(player, EnumHand.OFF_HAND);
    }

    private void cycleOpenContainer(EntityPlayerMP player, AEBaseContainer container) {
        GuiHostLocator locator = container.getLocator();
        if (!(locator instanceof ItemGuiHostLocator itemLocator)) {
            return;
        }

        ItemStack stack = itemLocator.locateItem(player);
        if (!(stack.getItem() instanceof WirelessUniversalTerminalItem universalTerminal)) {
            return;
        }
        var selected = cycleStack(universalTerminal, stack);
        if (selected != null) {
            selected.open(player, itemLocator, stack, true);
        }
    }

    private boolean cycleHeldTerminal(EntityPlayerMP player, EnumHand hand) {
        ItemStack stack = player.getHeldItem(hand);
        if (!(stack.getItem() instanceof WirelessUniversalTerminalItem universalTerminal)) {
            return false;
        }
        var selected = cycleStack(universalTerminal, stack);
        if (selected == null) {
            return false;
        }
        player.sendStatusMessage(GuiText.WirelessTerminalCurrent.text(selected.displayName()), true);
        return true;
    }

    @Nullable
    private WirelessTerminalDefinition cycleStack(WirelessUniversalTerminalItem universalTerminal, ItemStack stack) {
        Set<String> installedIds = universalTerminal.getInstalledTerminalIds(stack);
        if (installedIds.size() < 2) return null;
        var installed = new ObjectArrayList<WirelessTerminalDefinition>();
        CollectionLoops.forEach(WirelessTerminalRegistry.allDefinitions(), definition -> {
            if (installedIds.contains(definition.id())) {
                installed.add(definition);
            }
        });
        int size = installed.size();
        if (size < 2) return null;

        var current = universalTerminal.getCurrentTerminal(stack);
        int index = current == null ? 0 : Math.max(0, installed.indexOf(current.getWirelessTerminalDefinition()));
        var next = installed.get((index + (this.reverse ? size - 1 : 1)) % size);
        return universalTerminal.selectTerminal(stack, next.id()) ? next : null;
    }
}

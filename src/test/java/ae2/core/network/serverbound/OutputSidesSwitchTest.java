package ae2.core.network.serverbound;

import ae2.api.config.Settings;
import ae2.api.config.YesNo;
import ae2.container.AEBaseContainer;
import ae2.container.GuiIds;
import ae2.container.implementations.ContainerOutputSides;
import ae2.core.gui.locator.GuiHostLocator;
import ae2.helpers.IOutputSideConfigHost;
import ae2.tile.misc.TileCrystalAssembler;
import ae2.tile.misc.TileInscriber;
import ae2.util.HeightTestWorld;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.tileentity.TileEntityChest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OutputSidesSwitchTest {
    private static AutoCloseable bootstrap;
    private EntityPlayerMP player;

    @BeforeAll
    static void setup() throws Exception {
        bootstrap = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void restore() throws Exception {
        bootstrap.close();
    }

    @BeforeEach
    void createPlayer() throws Exception {
        player = HeightTestWorld.allocate(EntityPlayerMP.class);
        player.inventory = new InventoryPlayer(player);
    }

    @Test
    void genericContainerUsesLiveExportSetting() {
        var machine = new TileInscriber();
        var source = new AEBaseContainer(player.inventory, machine) {};
        assertFalse(requestsOutputSides(source));
        machine.getConfigManager().putSetting(Settings.AUTO_EXPORT, YesNo.YES);
        assertTrue(requestsOutputSides(source));
        machine.getConfigManager().putSetting(Settings.AUTO_EXPORT, YesNo.NO);
        assertFalse(requestsOutputSides(source));
    }

    @Test
    void customExportModeCanOptInWithoutOpeningNestedSelectors() {
        var machine = new TileCrystalAssembler() {
            @Override
            public boolean canConfigureOutputSides() {
                return true;
            }
        };
        assertTrue(requestsOutputSides(new AEBaseContainer(player.inventory, machine) {}));
        assertFalse(requestsOutputSides(new ContainerOutputSides(player.inventory, machine)));
        assertFalse(requestsOutputSides(new AEBaseContainer(player.inventory, new TileEntityChest()) {}));
    }

    private boolean requestsOutputSides(AEBaseContainer source) {
        class RecordingLocator implements GuiHostLocator {
            boolean requested;

            @Override
            public <T> T locate(EntityPlayer player, Class<T> hostInterface) {
                assertSame(IOutputSideConfigHost.class, hostInterface);
                requested = true;
                return null;
            }
        }
        var locator = new RecordingLocator();
        source.setLocator(locator);
        player.openContainer = source;
        SwitchGuisPacket.openSubGui(GuiIds.GuiKey.OUTPUT_SIDES).handleServer(player);
        return locator.requested;
    }
}

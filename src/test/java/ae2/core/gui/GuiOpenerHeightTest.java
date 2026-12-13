package ae2.core.gui;

import ae2.api.parts.IPartHost;
import ae2.api.util.DimensionalBlockPos;
import ae2.container.GuiIds;
import ae2.core.gui.locator.GuiHostLocators;
import ae2.util.HeightTestWorld;
import io.netty.buffer.Unpooled;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.init.Bootstrap;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;
import sun.misc.Unsafe;

import java.lang.reflect.Proxy;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuiOpenerHeightTest {
    @TempDir
    Path directory;

    @ParameterizedTest
    @CsvSource({"0,255", "-64,319"})
    void positionedGuiUsesBothConfiguredWorldRanges(int minY, int maxY) throws Exception {
        var player = player();
        player.world = HeightTestWorld.create(minY, maxY, minY - 1, directory);
        assertEquals(maxY + 1, player.world.getActualHeight());
        assertEquals((maxY - minY + 1) / 16, player.world.getChunk(0, 0).getBlockStorageArray().length);
        for (int y : new int[]{minY, minY + 1, 63, 255, maxY - 1, maxY}) {
            var pos = new BlockPos(-12345, y, 9981);
            var hit = GuiHostLocators.createItemUseHitResult(pos, EnumFacing.NORTH, 0.2f, 0.6f, 1.0f);
            assertTrue(GuiOpener.openItemGui(player, GuiIds.GuiKey.ADVANCED_MEMORY_CARD,
                GuiHostLocators.forInventorySlot(40, hit), true));
            assertEquals(41, player.y & 0xFF);
            assertEquals(pos, GuiOpener.unpackPosition(player.x, player.z));
            var restored = AEGuiHandler.unpackItemUseHitResult(player.x, player.y, player.z);
            assertNotNull(restored);
            assertEquals(pos, restored.getBlockPos());
            assertEquals(0.6, restored.hitVec.y - y, 1e-6);
        }
    }

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocate(Class<T> type) throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (T) ((Unsafe) field.get(null)).allocateInstance(type);
    }

    private static ProbePlayer player() throws Exception {
        var player = allocate(ProbePlayer.class);
        player.world = allocate(WorldServer.class);
        return player;
    }

    @ParameterizedTest
    @ValueSource(ints = {-2048, -512, -64, -1, 0, 255, 256, 512, 2047})
    void partGuiPreservesPositionSideAndReturnState(int y) throws Exception {
        var player = player();
        var pos = new BlockPos(-30_000_000, y, 29_999_999);
        var host = (IPartHost) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{IPartHost.class},
            (_, method, _) -> {
                if (method.getName().equals("getLocation")) return new DimensionalBlockPos(player.world, pos);
                throw new AssertionError(method);
            });
        for (int index = 0; index <= EnumFacing.VALUES.length; index++) {
            var side = index < EnumFacing.VALUES.length ? EnumFacing.VALUES[index] : null;
            for (boolean returned : new boolean[]{false, true}) {
                GuiOpener.openPartGui(player, GuiIds.GuiKey.CRAFTING_TERMINAL, host, side, returned);
                assertEquals(GuiIds.GuiKey.CRAFTING_TERMINAL, GuiIds.GuiKey.fromId(player.id));
                assertEquals(returned, GuiIds.isReturnedFromSubScreen(player.id));
                assertTrue(GuiIds.hasPackedPosition(player.id));
                var locator = AEGuiHandler.partLocator(player.id, player.x, player.y, player.z);
                assertNotNull(locator);
                var buffer = new PacketBuffer(Unpooled.buffer());
                try {
                    locator.writeToPacket(buffer);
                    assertEquals(pos, buffer.readBlockPos());
                    assertEquals(side != null, buffer.readBoolean());
                    if (side != null) assertEquals(side.ordinal(), buffer.readByte());
                    assertFalse(buffer.isReadable());
                } finally {
                    buffer.release();
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {-2048, -64, 255, 256, 512, 2047})
    void itemGuiPreservesPositionSlotAndHitCoordinates(int y) throws Exception {
        var player = player();
        var pos = new BlockPos(29_999_999, y, -30_000_000);
        for (var key : new GuiIds.GuiKey[]{GuiIds.GuiKey.PATTERN_MODIFIER, GuiIds.GuiKey.ADVANCED_MEMORY_CARD}) {
            for (int slot : new int[]{0, 17, 40}) {
                for (var side : EnumFacing.VALUES) {
                    var hit = GuiHostLocators.createItemUseHitResult(pos, side, 0.2f, 0.6f, 1.0f);
                    assertTrue(GuiOpener.openItemGui(player, key, GuiHostLocators.forInventorySlot(slot, hit), true));
                    assertEquals(key, GuiIds.GuiKey.fromId(player.id));
                    assertEquals(slot + 1, player.y & 0xFF);
                    var restored = AEGuiHandler.unpackItemUseHitResult(player.x, player.y, player.z);
                    assertNotNull(restored);
                    assertEquals(pos, restored.getBlockPos());
                    assertEquals(side, restored.sideHit);
                    assertEquals(0.2, restored.hitVec.x - pos.getX(), 1e-6);
                    assertEquals(0.6, restored.hitVec.y - pos.getY(), 1e-6);
                    assertEquals(1.0, restored.hitVec.z - pos.getZ(), 1e-6);
                }
                GuiOpener.openItemGui(player, GuiIds.GuiKey.NETWORK_STATUS, slot, pos, false);
                assertEquals(slot, player.y);
                assertEquals(pos, GuiOpener.unpackPosition(player.x, player.z));
            }
        }
    }

    private static final class ProbePlayer extends EntityPlayerMP {
        int id, x, y, z;

        private ProbePlayer() {
            super(null, null, null, null);
        }

        @Override
        public void openGui(Object mod, int guiId, World world, int x, int y, int z) {
            this.id = guiId;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }
}

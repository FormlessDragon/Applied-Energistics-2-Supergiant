package ae2.cellterminal.internal;

import ae2.api.cellterminal.CellTerminalTargetLocator;
import ae2.api.parts.IPart;
import ae2.core.definitions.AEParts;
import ae2.parts.misc.InterfacePart;
import ae2.tile.misc.TileInterface;
import ae2.tile.networking.TileCableBus;
import ae2.util.HeightTestWorld;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.IBlockAccess;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;

import static ae2.cellterminal.internal.CellTerminalTargetResolver.INTERFACE_PART_KIND;
import static ae2.cellterminal.internal.CellTerminalTargetResolver.INTERFACE_TILE_KIND;
import static ae2.cellterminal.internal.CellTerminalTargetResolver.requireInterfaceHost;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CellTerminalTargetResolverTest {
    @Test
    void resolvesTheRequestedBlockOrPartWithoutFallingBackToAnotherTarget() throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            var tile = new TileInterface();
            var part = new InterfacePart(AEParts.INTERFACE.item());
            var cable = new TileCableBus() {
                @Override
                public IPart getPart(EnumFacing side) {
                    return side == EnumFacing.WEST ? part : null;
                }
            };
            var pos = new BlockPos(8, -32, 15);
            var level = (IBlockAccess) Proxy.newProxyInstance(IBlockAccess.class.getClassLoader(),
                new Class<?>[]{IBlockAccess.class}, (proxy, method, args) -> {
                    assertEquals("getTileEntity", method.getName());
                    return pos.equals(args[0]) ? cable : BlockPos.ORIGIN.equals(args[0]) ? tile : null;
                });
            var block = new CellTerminalTargetLocator(INTERFACE_TILE_KIND, 0, BlockPos.ORIGIN, null);
            var sided = new CellTerminalTargetLocator(INTERFACE_PART_KIND, 0, pos, EnumFacing.WEST);
            assertSame(tile, requireInterfaceHost(block, level));
            assertSame(part, requireInterfaceHost(sided, level));
            assertThrows(IllegalStateException.class, () -> requireInterfaceHost(
                new CellTerminalTargetLocator(INTERFACE_PART_KIND, 0, pos, EnumFacing.EAST), level));
            assertThrows(IllegalStateException.class, () -> requireInterfaceHost(
                new CellTerminalTargetLocator(INTERFACE_TILE_KIND, 0, pos, null), level));
            assertThrows(IllegalStateException.class, () -> requireInterfaceHost(
                new CellTerminalTargetLocator(INTERFACE_PART_KIND, 0, pos.up(), EnumFacing.WEST), level));
            assertThrows(IllegalArgumentException.class, () -> requireInterfaceHost(
                new CellTerminalTargetLocator(CellTerminalTargetResolver.DRIVE_KIND, 0, pos, null), level));
        }
    }
}

package ae2.core.gui;

import ae2.api.implementations.items.WirelessTerminalDefinition;
import ae2.api.parts.IPart;
import ae2.api.parts.IPartHost;
import ae2.container.GuiIds;
import ae2.core.AppEngBase;
import ae2.core.gui.locator.BaublesItemLocator;
import ae2.core.gui.locator.ItemGuiHostLocator;
import ae2.items.tools.powered.WirelessTerminalRegistry;
import ae2.parts.AEBasePart;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

public final class GuiOpener {

    private GuiOpener() {
    }

    public static void openGui(EntityPlayer player, GuiIds.GuiKey bridge, TileEntity tile) {
        openGui(player, bridge, tile, false);
    }

    public static void openGui(EntityPlayer player, GuiIds.GuiKey bridge, TileEntity tile, boolean returnedFromSubScreen) {
        BlockPos pos = tile.getPos();
        player.openGui(AppEngBase.instance(), GuiIds.getGuiId(bridge, returnedFromSubScreen), tile.getWorld(),
            pos.getX(), pos.getY(), pos.getZ());
    }

    public static void openPartGui(EntityPlayer player, GuiIds.GuiKey key, AEBasePart part) {
        openPartGui(player, key, part, false);
    }

    public static void openMachineGui(EntityPlayer player, GuiIds.GuiKey key, Object machine, TileEntity tile,
                                      boolean returnedFromSubScreen) {
        if (machine instanceof AEBasePart part) {
            openPartGui(player, key, part, returnedFromSubScreen);
        } else if (!(machine instanceof IPart)) {
            openGui(player, key, tile, returnedFromSubScreen);
        } else if (tile instanceof IPartHost bus) {
            // IPart does not expose its side. Resolve it by identity, including the central slot.
            for (var side : EnumFacing.VALUES) {
                if (bus.getPart(side) == machine) {
                    openPartGui(player, key, bus, side, returnedFromSubScreen);
                    return;
                }
            }
            if (bus.getPart(null) == machine) {
                openPartGui(player, key, bus, null, returnedFromSubScreen);
            }
        }
    }

    public static void openPartGui(EntityPlayer player, GuiIds.GuiKey key, AEBasePart part,
                                   boolean returnedFromSubScreen) {
        BlockPos pos = part.getHost().getLocation().pos();
        int side = encodePartSide(Objects.requireNonNull(part.getSide(), "Part GUI requires a sided part"));
        openPositionedGui(player, key, pos, side, returnedFromSubScreen);
    }

    public static void openPartGui(EntityPlayer player, GuiIds.GuiKey key, IPartHost host, @Nullable EnumFacing side) {
        openPartGui(player, key, host, side, false);
    }

    public static void openPartGui(EntityPlayer player, GuiIds.GuiKey key, IPartHost host, @Nullable EnumFacing side,
                                   boolean returnedFromSubScreen) {
        BlockPos pos = host.getLocation().pos();
        openPositionedGui(player, key, pos, encodePartSide(side), returnedFromSubScreen);
    }

    public static boolean openItemGui(EntityPlayer player, GuiIds.GuiKey key, ItemGuiHostLocator locator) {
        return openItemGui(player, key, locator, false);
    }

    public static boolean openItemGui(EntityPlayer player, GuiIds.GuiKey key, ItemGuiHostLocator locator,
                                      boolean returnedFromSubScreen) {
        Integer slot = locator.getPlayerInventorySlot();
        if (slot == null) {
            if (canOpenFromBaubles(key) && locator instanceof BaublesItemLocator baublesLocator) {
                player.openGui(AppEngBase.instance(), GuiIds.getGuiId(key, returnedFromSubScreen), player.world,
                    encodeBaublesLocator(baublesLocator), 0, 0);
                return true;
            }
            return false;
        } else if (key == GuiIds.GuiKey.NETWORK_STATUS) {
            RayTraceResult hitResult = locator.hitResult();
            if (hitResult == null || hitResult.getBlockPos() == null) {
                return false;
            }
            openItemGui(player, key, slot, hitResult.getBlockPos(), returnedFromSubScreen);
            return true;
        }

        if (key == GuiIds.GuiKey.PATTERN_MODIFIER || key == GuiIds.GuiKey.ADVANCED_MEMORY_CARD) {
            RayTraceResult hitResult = locator.hitResult();
            if (hitResult != null && hitResult.getBlockPos() != null) {
                BlockPos pos = hitResult.getBlockPos();
                int packedHit = packHitResult(slot, hitResult);
                openPositionedGui(player, key, pos, packedHit, returnedFromSubScreen);
                return true;
            }
        }

        player.openGui(AppEngBase.instance(), GuiIds.getGuiId(key, returnedFromSubScreen), player.world, slot, 0, 0);
        return true;
    }

    public static boolean openWirelessTerminalGui(EntityPlayer player, WirelessTerminalDefinition definition,
                                                  ItemGuiHostLocator locator, boolean returnedFromSubScreen) {
        Integer slot = locator.getPlayerInventorySlot();
        int terminalIndex = WirelessTerminalRegistry.indexOf(definition);
        if (slot == null) {
            if (canOpenFromBaubles(GuiIds.GuiKey.WIRELESS_TERMINAL_DYNAMIC) && locator instanceof BaublesItemLocator baublesLocator) {
                player.openGui(AppEngBase.instance(), GuiIds.getGuiId(GuiIds.GuiKey.WIRELESS_TERMINAL_DYNAMIC, returnedFromSubScreen), player.world,
                    encodeBaublesLocator(baublesLocator), terminalIndex, 0);
                return true;
            }
            return false;
        }

        player.openGui(AppEngBase.instance(),
            GuiIds.getGuiId(GuiIds.GuiKey.WIRELESS_TERMINAL_DYNAMIC, returnedFromSubScreen),
            player.world, slot, terminalIndex, 0);
        return true;
    }

    private static boolean canOpenFromBaubles(GuiIds.GuiKey key) {
        return key == GuiIds.GuiKey.PATTERN_MODIFIER
            || key == GuiIds.GuiKey.PORTABLE_ITEM_CELL
            || key == GuiIds.GuiKey.PORTABLE_FLUID_CELL
            || key == GuiIds.GuiKey.WIRELESS_TERMINAL_DYNAMIC;
    }

    private static int encodeBaublesLocator(BaublesItemLocator locator) {
        return -1 - locator.baubleSlot();
    }

    private static int encodePartSide(@Nullable EnumFacing side) {
        return side == null ? EnumFacing.VALUES.length : side.ordinal();
    }

    public static void openItemGui(EntityPlayer player, GuiIds.GuiKey key, int slot, BlockPos pos,
                                   boolean returnedFromSubScreen) {
        openPositionedGui(player, key, pos, slot, returnedFromSubScreen);
    }

    private static void openPositionedGui(EntityPlayer player, GuiIds.GuiKey key, BlockPos pos, int metadata,
                                           boolean returnedFromSubScreen) {
        long packed = pos.toLong();
        player.openGui(AppEngBase.instance(), GuiIds.getPositionedGuiId(key, returnedFromSubScreen), player.world,
            (int) (packed >>> 32), metadata, (int) packed);
    }

    static BlockPos unpackPosition(int high, int low) {
        return BlockPos.fromLong(((long) high << 32) | (low & 0xFFFFFFFFL));
    }

    private static int packHitResult(int slot, RayTraceResult hitResult) {
        BlockPos pos = hitResult.getBlockPos();
        int side = hitResult.sideHit == null ? 0 : hitResult.sideHit.ordinal();
        int hitX = packHitCoordinate(hitResult.hitVec.x - pos.getX());
        int hitY = packHitCoordinate(hitResult.hitVec.y - pos.getY());
        int hitZ = packHitCoordinate(hitResult.hitVec.z - pos.getZ());
        return ((slot + 1) & 0xFF)
            | (side & 0x7) << 8
            | (hitX & 0xF) << 11
            | (hitY & 0xF) << 15
            | (hitZ & 0xF) << 19;
    }

    private static int packHitCoordinate(double coordinate) {
        return Math.clamp((int) Math.round(coordinate * 15.0), 0, 15);
    }
}

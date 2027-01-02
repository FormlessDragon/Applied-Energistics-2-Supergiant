package ae2.util;

import ae2.core.AELog;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import it.unimi.dsi.fastutil.objects.ReferenceSets;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.UUID;

/** Picks a machine icon from the face towards the attached device. */
public final class BlockDisplayStack {
    private static final Set<Block> FAILURES = ReferenceSets.synchronize(new ReferenceOpenHashSet<>());

    private BlockDisplayStack() {
    }

    public static ItemStack get(World level, BlockPos pos, EnumFacing targetSide) {
        var state = level.getBlockState(pos);
        var picked = pick(level, pos, targetSide, state, level.isRemote ? clientPlayer() : null);
        return picked.isEmpty() ? fallback(state) : picked;
    }

    public static ItemStack pick(World level, BlockPos pos, EnumFacing targetSide, IBlockState state,
                                 @Nullable EntityPlayer viewer) {
        Block block = state.getBlock();
        try {
            var direction = new Vec3d(targetSide.getDirectionVec());
            var from = new Vec3d(pos).add(0.5, 0.5, 0.5).add(direction.scale(0.499));
            var hit = level.rayTraceBlocks(from, from.subtract(direction), true);
            if (hit != null && pos.equals(hit.getBlockPos())) {
                var player = viewer != null ? viewer : serverPlayer(level);
                if (player != null && player.world == level) {
                    var picked = block.getPickBlock(state, hit, level, pos, player);
                    if (picked != null) return picked;
                }
            }
        } catch (Throwable e) {
            if (e instanceof VirtualMachineError fatal) throw fatal;
            if (FAILURES.add(block)) AELog.warn(e, "Failed to pick display stack for %s at %s", block, pos);
        }
        return ItemStack.EMPTY;
    }

    public static ItemStack fallback(IBlockState state) {
        Block block = state.getBlock();
        Item item = Item.getItemFromBlock(block);
        if (item == null) return ItemStack.EMPTY;
        return new ItemStack(item, 1, item.getHasSubtypes() ? block.getMetaFromState(state) : 0);
    }

    private static @Nullable EntityPlayer serverPlayer(World level) {
        if (!(level instanceof WorldServer serverLevel)) return null;
        var server = serverLevel.getMinecraftServer();
        if (server == null || !server.isCallingFromMinecraftThread()) return null;
        // Forge 1.12 caches fake players by profile alone. Keep display picks separate from automation and other dimensions.
        var profile = new UUID(0xe5eb1c44fe69402aL,
            0xa01c8db900000000L | Integer.toUnsignedLong(level.provider.getDimension()));
        return Platform.getFakeEntityPlayer(serverLevel, profile);
    }

    @SideOnly(Side.CLIENT)
    private static @Nullable EntityPlayer clientPlayer() {
        return Minecraft.getMinecraft().player;
    }
}

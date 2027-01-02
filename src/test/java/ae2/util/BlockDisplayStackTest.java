package ae2.util;

import net.minecraft.block.Block;
import net.minecraft.block.BlockColored;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.EnumDyeColor;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.world.World;
import net.minecraftforge.common.util.FakePlayer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockDisplayStackTest {
    @Test
    void machinePickRequiresAPlayerInTheTargetWorld(@TempDir Path directory) throws Exception {
        try (var ignored = HeightTestWorld.bootstrap()) {
            var world = HeightTestWorld.create(0, 255, 0, directory);
            var pos = new BlockPos(2, 10, 2);
            world.setBlockState(pos, Blocks.STONE.getDefaultState(), 0);
            var machine = new Block(Material.IRON) {
                int calls;

                @Override
                public ItemStack getPickBlock(IBlockState state, RayTraceResult hit, World level,
                                              BlockPos target, EntityPlayer player) {
                    calls++;
                    return player.world == level ? new ItemStack(Items.DIAMOND) : ItemStack.EMPTY;
                }
            };
            var state = machine.getDefaultState();
            var viewer = HeightTestWorld.allocate(FakePlayer.class);
            viewer.world = world;
            var picked = BlockDisplayStack.pick(world, pos, EnumFacing.NORTH, state, viewer);
            assertSame(Items.DIAMOND, picked.getItem());
            viewer.world = HeightTestWorld.create(0, 255, 0, directory);
            assertTrue(BlockDisplayStack.pick(world, pos, EnumFacing.NORTH, state, viewer).isEmpty());
            assertTrue(BlockDisplayStack.pick(world, pos, EnumFacing.NORTH, state, null).isEmpty());
            assertEquals(1, machine.calls);

            world.setBlockState(pos, Blocks.WOOL.getDefaultState().withProperty(BlockColored.COLOR, EnumDyeColor.GRAY), 0);
            var fallback = BlockDisplayStack.get(world, pos, EnumFacing.NORTH);
            assertSame(Item.getItemFromBlock(Blocks.WOOL), fallback.getItem());
            assertEquals(7, fallback.getMetadata());
        }
    }
}

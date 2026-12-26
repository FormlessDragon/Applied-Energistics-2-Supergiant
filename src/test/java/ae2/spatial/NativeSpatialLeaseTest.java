package ae2.spatial;

import ae2.api.movable.BlockEntityMoveStrategies;
import ae2.api.movable.BlockEntityMoveStrategies.CaptureStatus;
import ae2.api.movable.BlockEntityMoveStrategies.MoveId;
import ae2.api.util.AEColor;
import ae2.core.definitions.AEBlockEntities;
import ae2.tile.misc.TilePaint;
import ae2.tile.storage.TileSkyChest;
import ae2.tile.storage.TileSkyStoneTank;
import ae2.util.HeightTestWorld;
import net.minecraft.init.Items;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fluids.FluidRegistry;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.CapabilityFluidHandler;
import net.minecraftforge.items.IItemHandlerModifiable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeSpatialLeaseTest {
    private static AutoCloseable environment;
    @TempDir Path directory;

    @BeforeAll
    static void bootstrap() throws Exception {
        environment = HeightTestWorld.bootstrap();
        if (TileEntity.getKey(TileSkyChest.class) == null) AEBlockEntities.SKY_CHEST.register();
        if (TileEntity.getKey(TileSkyStoneTank.class) == null) AEBlockEntities.SKY_STONE_TANK.register();
        if (TileEntity.getKey(TilePaint.class) == null) AEBlockEntities.PAINT.register();
    }

    @AfterAll
    static void restore() throws Exception {
        environment.close();
    }

    @Test
    void oldChestReferencesCannotChangeLeasedNbtAndRetirementDoesNotAffectAReplacement() throws Exception {
        var world = ownerWorld();
        var sourcePos = new BlockPos(2, 64, 7);
        var source = new TileSkyChest();
        var inventory = source.getInternalInventory();
        var cached = (IItemHandlerModifiable) inventory.toItemHandler();
        var oldStack = new ItemStack(Items.STICK, 8);
        oldStack.setTagCompound(new NBTTagCompound());
        oldStack.getTagCompound().setInteger("value", 10);
        inventory.setItemDirect(0, oldStack);
        var oldForgeData = source.getTileData();
        attach(world, sourcePos, source);
        var before = source.writeToNBT(new NBTTagCompound()).copy();
        var operation = UUID.randomUUID();
        var lease = BlockEntityMoveStrategies.tryAcquireNative(operation, source);
        assertNotNull(lease);
        try (lease) {
            assertNull(BlockEntityMoveStrategies.tryAcquireNative(operation, source));
            assertThrows(IllegalStateException.class, lease::retire);
            oldStack.shrink(8);
            oldStack.getTagCompound().setInteger("value", -10);
            oldForgeData.setInteger("late", 1);
            source.getTileData().setInteger("late", 2);
            source.setCustomName("late");
            cached.getStackInSlot(0).shrink(1);
            cached.setStackInSlot(0, ItemStack.EMPTY);
            inventory.clear();
            assertTrue(cached.extractItem(0, 1, true).isEmpty());
            assertTrue(cached.extractItem(0, 1, false).isEmpty());
            var incoming = new ItemStack(Items.STICK, 2);
            assertSame(incoming, cached.insertItem(0, incoming, true));
            assertSame(incoming, cached.insertItem(0, incoming, false));
            var snapshot = source.writeToNBT(new NBTTagCompound());
            assertEquals(before, snapshot);
            snapshot.getTagList("inv", 10).getCompoundTagAt(0).getCompoundTag("tag").setInteger("value", 2);
            assertEquals(before, source.writeToNBT(new NBTTagCompound()));
            var targetPos = sourcePos.east();
            assertEquals(CaptureStatus.CAPTURED, BlockEntityMoveStrategies.capture(
                new MoveId(operation, 0, sourcePos, 0, targetPos), source).status());
            assertEquals(CaptureStatus.UNSUPPORTED, BlockEntityMoveStrategies.capture(
                new MoveId(UUID.randomUUID(), 0, sourcePos, 0, targetPos), source).status());

            var replacement = new TileSkyChest();
            replacement.getInternalInventory().setItemDirect(0, new ItemStack(Items.STICK, 5));
            attach(world, sourcePos, replacement);
            lease.retire();
            lease.retire();
            assertTrue(cached.getStackInSlot(0).isEmpty());
            assertEquals(5, replacement.getInternalInventory().getStackInSlot(0).getCount());
        }
        lease.close();
        assertNull(BlockEntityMoveStrategies.tryAcquireNative(operation, source));
        assertTrue(cached.extractItem(0, 1, false).isEmpty());
    }

    @Test
    void detachedDestinationTankKeepsItsFluidAndUnlocksExistingHandlers() throws Exception {
        var world = ownerWorld();
        var tile = new TileSkyStoneTank();
        var tank = tile.getTank();
        var water = new FluidStack(FluidRegistry.WATER, 3000);
        tank.setFluid(water);
        var oldProperties = tank.getTankProperties()[0];
        var handler = tile.getCapability(CapabilityFluidHandler.FLUID_HANDLER_CAPABILITY, EnumFacing.NORTH);
        assertSame(tank, handler);
        assertSame(tank, tile.getFluidHandler());
        tile.setWorld(world);
        tile.setPos(new BlockPos(4, 64, 4));
        var before = tile.writeToNBT(new NBTTagCompound()).copy();
        var lease = BlockEntityMoveStrategies.tryAcquireNative(UUID.randomUUID(), tile);
        assertNotNull(lease);
        try (lease) {
            assertThrows(IllegalStateException.class, lease::retire);
            assertFalse(oldProperties.canDrain());
            assertFalse(oldProperties.canFill());
            water.amount = 4;
            tank.getFluid().amount = 5;
            tank.getInfo().fluid.amount = 6;
            tank.setFluid(new FluidStack(FluidRegistry.LAVA, 1000));
            tank.setCapacity(1);
            tank.setCanDrain(false);
            tank.setCanFill(false);
            tank.readFromNBT(new NBTTagCompound());
            for (boolean execute : new boolean[]{false, true}) {
                assertNull(handler.drain(1000, execute));
                assertNull(tank.drainInternal(1000, execute));
                assertNull(tank.drainInternal(water, execute));
                assertEquals(0, handler.fill(water, execute));
                assertEquals(0, tank.fillInternal(water, execute));
            }
            assertEquals(before, tile.writeToNBT(new NBTTagCompound()));
            assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        }
        assertTrue(oldProperties.canDrain());
        assertTrue(oldProperties.canFill());
        assertEquals(3000, handler.drain(3000, false).amount);
        assertEquals(TileSkyStoneTank.BUCKET_CAPACITY * 1000, tank.getCapacity());

        var pos = tile.getPos();
        attach(world, pos, tile);
        var sourceLease = BlockEntityMoveStrategies.tryAcquireNative(UUID.randomUUID(), tile);
        assertNotNull(sourceLease);
        try (sourceLease) {
            world.getChunk(0, 0).getTileEntityMap().remove(pos);
            sourceLease.retire();
        }
        assertNull(tank.getFluid());
        assertNull(handler.drain(10, false));
        assertEquals(0, handler.fill(new FluidStack(FluidRegistry.WATER, 10), true));
    }

    @Test
    void paintLeaseDetachesPreviouslyExposedListAndRestoresNormalEditing() throws Exception {
        var world = ownerWorld();
        var tile = new TilePaint();
        var nbt = new NBTTagCompound();
        nbt.setByteArray("dots", new byte[]{1, 0, (byte) EnumFacing.NORTH.ordinal()});
        tile.loadTag(nbt);
        var oldDots = tile.getDots();
        attach(world, new BlockPos(1, 64, 1), tile);
        var before = tile.writeToNBT(new NBTTagCompound()).copy();
        var lease = BlockEntityMoveStrategies.tryAcquireNative(UUID.randomUUID(), tile);
        assertNotNull(lease);
        try (lease) {
            oldDots.clear();
            assertThrows(UnsupportedOperationException.class, () -> tile.getDots().clear());
            tile.neighborChanged();
            tile.addBlot(AEColor.WHITE, true, EnumFacing.UP, Vec3d.ZERO);
            nbt.setByteArray("dots", new byte[]{0});
            tile.loadTag(nbt);
            assertEquals(before, tile.writeToNBT(new NBTTagCompound()));
        }
        tile.getDots().clear();
        assertTrue(tile.getDots().isEmpty());
    }

    private HeightTestWorld ownerWorld() throws Exception {
        var world = HeightTestWorld.create(-64, 319, 0, directory);
        var server = HeightTestWorld.allocate(DedicatedServer.class);
        var owner = MinecraftServer.class.getDeclaredField("serverThread");
        owner.setAccessible(true);
        owner.set(server, Thread.currentThread());
        var worldServer = WorldServer.class.getDeclaredField("server");
        worldServer.setAccessible(true);
        worldServer.set(world, server);
        return world;
    }

    private static void attach(HeightTestWorld world, BlockPos pos, TileEntity tile) {
        tile.setWorld(world);
        tile.setPos(pos);
        world.getChunk(pos.getX() >> 4, pos.getZ() >> 4).getTileEntityMap().put(pos, tile);
    }
}

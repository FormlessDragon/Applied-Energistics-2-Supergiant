package ae2.spatial;

import ae2.api.config.AccessRestriction;
import ae2.api.config.Actionable;
import ae2.api.config.PowerMultiplier;
import ae2.api.config.PowerUnit;
import ae2.api.networking.energy.IAEPowerStorage;
import ae2.api.networking.energy.SpatialEnergyStorage;
import ae2.api.networking.spatial.SpatialStorageTransactions;
import ae2.api.networking.spatial.SpatialStorageTransactions.Commit;
import ae2.api.networking.spatial.SpatialStorageTransactions.Free;
import ae2.api.networking.spatial.SpatialStorageTransactions.Intent;
import ae2.api.networking.spatial.SpatialStorageTransactions.Operation;
import ae2.api.networking.spatial.SpatialStorageTransactions.Outcome;
import ae2.api.networking.spatial.SpatialStorageTransactions.Plot;
import ae2.api.networking.spatial.SpatialStorageTransactions.Port;
import ae2.api.networking.spatial.SpatialStorageTransactions.PortKey;
import ae2.api.networking.spatial.SpatialStorageTransactions.PowerPlan;
import ae2.core.definitions.AEBlockEntities;
import ae2.core.definitions.AEItems;
import ae2.items.storage.SpatialStorageCellItem;
import ae2.tile.networking.TileController;
import ae2.tile.networking.TileEnergyCell;
import ae2.tile.spatial.TileSpatialIOPort;
import ae2.util.HeightTestWorld;
import ae2.util.SettingsFrom;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.WorldServer;
import net.minecraftforge.fml.common.registry.ForgeRegistries;
import net.minecraftforge.fml.common.registry.GameRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SpatialCommitLeaseTest {
    private static AutoCloseable environment;
    @TempDir Path directory;

    @BeforeAll
    static void bootstrap() throws Exception {
        environment = HeightTestWorld.bootstrap();
        if (TileEntity.getKey(TileController.class) == null) AEBlockEntities.CONTROLLER.register();
        if (TileEntity.getKey(TileEnergyCell.class) == null) AEBlockEntities.ENERGY_CELL.register();
        if (TileEntity.getKey(ObservedPort.class) == null) {
            GameRegistry.registerTileEntity(ObservedPort.class, new ResourceLocation("ae2", "lease_test_port"));
        }
        var cell = AEItems.SPATIAL_CELL2.item();
        if (!ForgeRegistries.ITEMS.containsKey(cell.getRegistryName())) ForgeRegistries.ITEMS.register(cell);
    }

    @AfterAll
    static void restore() throws Exception {
        environment.close();
    }

    @Test
    void controllerReservationBlocksOrdinaryAndExternalEnergyUntilRelease() throws Exception {
        var world = ownerWorld();
        var controller = new TileController();
        controller.setInternalCurrentPower(400);
        attach(world, new BlockPos(2, 64, 2), controller);
        var forge = controller.getEnergyStorage(null);
        assertNotNull(forge);
        var change = SpatialEnergyStorage.prepare(UUID.randomUUID(), controller, 125);
        assertNotNull(change);

        var lease = SpatialEnergyStorage.tryAcquire(world, change);
        assertNotNull(lease);
        try (lease) {
            assertTrue(lease.matches());
            assertFalse(lease.matchesApplied());
            assertNull(SpatialEnergyStorage.tryAcquire(world, change));
            assertNull(SpatialEnergyStorage.prepare(UUID.randomUUID(), controller, 1));
            assertFalse(SpatialEnergyStorage.apply(world, change));
            assertThrows(IllegalStateException.class, lease::publish);
            assertUnavailable(controller);
            assertFalse(forge.canReceive());
            assertEquals(0, forge.receiveEnergy(20, true));
            assertEquals(0, forge.receiveEnergy(20, false));
            assertEquals(0, controller.getExternalPowerDemand(PowerUnit.AE, 20));
            assertEquals(20, controller.injectExternalPower(PowerUnit.AE, 20, Actionable.MODULATE));
            controller.setInternalCurrentPower(600);
            controller.setInternalMaxPower(200);
            controller.setInternalPowerFlow(AccessRestriction.WRITE);
            controller.setInternalPublicPowerStorage(false);
            assertTrue(lease.matches());
            assertEquals(AccessRestriction.READ_WRITE, controller.getPowerFlow());
            assertTrue(controller.isAEPublicPowerStorage());

            lease.apply();
            lease.apply();
            lease.publish();
            assertTrue(lease.matchesApplied());
            assertFalse(SpatialEnergyStorage.publish(world, change));
            assertUnavailable(controller);
        }
        lease.close();
        assertTrue(forge.canReceive());
        assertEquals(275, controller.getAECurrentPower());
        assertEquals(275, controller.getExtractableAEPower(300));
        assertTrue(SpatialEnergyStorage.matchesApplied(world, change));
    }

    @Test
    void replacingACellCannotRedirectItsLeaseAndAbortingDoesNotDebit() throws Exception {
        var world = ownerWorld();
        var pos = new BlockPos(6, 64, 7);
        var cell = new TileEnergyCell();
        cell.injectAEPower(100, Actionable.MODULATE);
        attach(world, pos, cell);
        var change = SpatialEnergyStorage.prepare(UUID.randomUUID(), cell, 40);
        assertNotNull(change);

        var aborted = SpatialEnergyStorage.tryAcquire(world, change);
        assertNotNull(aborted);
        try (aborted) {
            assertUnavailable(cell);
            var settings = new NBTTagCompound();
            settings.setDouble("stored_energy", 12);
            cell.importSettings(SettingsFrom.DISMANTLE_ITEM, settings, null);
            assertTrue(aborted.matches());
        }
        assertEquals(100, cell.getAECurrentPower());

        var lease = SpatialEnergyStorage.tryAcquire(world, change);
        assertNotNull(lease);
        var replacement = new TileEnergyCell();
        replacement.injectAEPower(100, Actionable.MODULATE);
        try (lease) {
            attach(world, pos, replacement);
            assertFalse(lease.matches());
            assertThrows(IllegalStateException.class, lease::apply);
        }
        assertEquals(100, replacement.getAECurrentPower());
        assertEquals(100, replacement.getExtractableAEPower(100));
    }

    @Test
    void portReceiptKeepsBothSlotsReservedThroughReentrantNotification() throws Exception {
        var world = ownerWorld();
        var tile = new ObservedPort();
        var position = new BlockPos(3, 64, 3);
        var id = UUID.randomUUID();
        var identity = UUID.randomUUID();
        var cell = AEItems.SPATIAL_CELL2.stack();
        var intent = new Intent(id, new PortKey(identity, 0, position), 1, 0, "overworld",
            new BlockPos(10, 64, 10), new BlockPos(13, 67, 13), -1, 100, 1, -1, cell.writeToNBT(new NBTTagCompound()));
        var plot = new Plot(2, 1, new BlockPos(192, 64, -320), intent.size(), -1, true);
        var operation = new Operation(intent, plot);
        var stored = new NBTTagCompound();
        stored.setUniqueId("spatialPort", identity);
        stored.setLong("spatialRevision", 1);
        stored.setTag("spatialTransaction", operation.write());
        tile.getInternalInventory().setItemDirect(0, cell);
        tile.loadTag(stored);
        attach(world, position, tile);

        var before = tile.writeToNBT(new NBTTagCompound());
        var after = before.copy();
        var written = SpatialStorageCellItem.withStoredDimension(intent.input(), plot.id(), plot.size());
        written.setInteger("Slot", 1);
        var contents = new NBTTagList();
        contents.appendTag(written);
        after.setTag("inv", contents);
        after.setLong("spatialRevision", operation.committedRevision());
        after.setUniqueId("spatialCommitted", operation.id());
        var power = new PowerPlan(id, intent.power(), 1, true, ObjectList.of());
        var commit = new Commit(operation, before, after, power);

        SpatialStorageTransactions.setHandler(new TestHandler());
        try {
            var port = tile.transactionPort();
            assertNotNull(port);
            var stale = before.copy();
            stale.setInteger("lastRedstoneState", 99);
            assertNull(port.tryAcquire(operation, new Commit(operation, stale, after, power)));

            var lease = port.tryAcquire(operation, commit);
            assertNotNull(lease);
            try (lease) {
                assertTrue(lease.matches());
                assertNull(port.tryAcquire(operation, commit));
                assertFalse(port.finish(operation, Outcome.REJECTED));
                assertFalse(port.finish(operation, Outcome.COMMITTED));
                cell.setCount(0); // A reference retained before acquisition no longer backs slot zero.
                assertTrue(lease.matches());
                assertTrue(lease.finish());
                assertTrue(lease.finish());
                assertTrue(tile.blockedDuringNotification);
                assertTrue(tile.getInternalInventory().extractItem(1, 1, false).isEmpty());
            }
            lease.close();
            assertFalse(tile.isSpatialTransactionPending());
            var result = tile.getInternalInventory().extractItem(1, 1, false);
            assertEquals(1, AEItems.SPATIAL_CELL2.item().getStoredPlotId(result));
            assertTrue(port.finish(operation, Outcome.COMMITTED));
        } finally {
            SpatialStorageTransactions.setHandler(null);
        }
    }

    private static void assertUnavailable(IAEPowerStorage storage) {
        assertEquals(0, storage.getExtractableAEPower(20));
        assertEquals(0, storage.getReceivableAEPower(20));
        for (var mode : Actionable.values()) {
            assertEquals(0, storage.extractAEPower(20, mode, PowerMultiplier.ONE));
            assertEquals(20, storage.injectAEPower(20, mode));
        }
    }

    private HeightTestWorld ownerWorld() throws Exception {
        var world = HeightTestWorld.create(0, 255, 0, directory);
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

    public static final class ObservedPort extends TileSpatialIOPort {
        private boolean blockedDuringNotification;

        @Override
        public void saveChanges() {
            // The test world has no live block listeners.
        }

        @Override
        public void markForClientUpdate() {
            ItemStack output = getInternalInventory().getStackInSlot(1);
            blockedDuringNotification = !output.isEmpty() && getInternalInventory().extractItem(1, 1, false).isEmpty();
        }
    }

    private static final class TestHandler implements SpatialStorageTransactions.Handler {
        @Override public boolean manages(MinecraftServer server, int dimension) { return true; }
        @Override public Plot resolvePlot(WorldServer level, Intent intent) { throw new AssertionError(); }
        @Override public void discardReservation(WorldServer level, Intent intent, Plot plot) { throw new AssertionError(); }
        @Override public boolean submit(WorldServer level, Port port, Operation operation) { throw new AssertionError(); }
        @Override public boolean recover(WorldServer level, Port port) { throw new AssertionError(); }
        @Override public NBTTagCompound readPlot(MinecraftServer server, int plotId) { throw new AssertionError(); }
        @Override public List<NBTTagCompound> plots(MinecraftServer server) { throw new AssertionError(); }
        @Override public boolean submitFree(MinecraftServer server, Free operation) { throw new AssertionError(); }
    }
}

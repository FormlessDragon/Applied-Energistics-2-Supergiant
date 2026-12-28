package ae2.me.service;

import ae2.api.config.AccessRestriction;
import ae2.api.config.Actionable;
import ae2.api.config.PowerMultiplier;
import ae2.api.networking.energy.SpatialEnergyStorage;
import ae2.api.networking.energy.SpatialEnergyStorage.Change;
import ae2.api.networking.energy.SpatialEnergyStorage.Composite;
import ae2.api.networking.energy.SpatialEnergyStorage.Guard;
import ae2.api.networking.energy.SpatialEnergyStorage.Lease;
import ae2.api.networking.energy.SpatialEnergyStorage.Members;
import ae2.api.networking.energy.SpatialEnergyStorage.Participant;
import ae2.api.networking.spatial.SpatialStorageTransactions.PowerPlan;
import ae2.tile.AEBaseTile;
import ae2.util.HeightTestWorld;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraftforge.fml.common.registry.GameRegistry;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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

class SpatialCompositeEnergyTest {
    private static final String KIND = "ae2:test_composite";
    private static AutoCloseable environment;
    private final UUID id = UUID.randomUUID();
    private final Channel channel = new Channel();
    private final Cell empty = new Cell(0);
    private final Cell first = new Cell(12);
    private final Cell second = new Cell(30);
    private final Cell tail = new Cell(20);
    private HeightTestWorld world;

    @BeforeAll
    static void bootstrap() throws Exception {
        environment = HeightTestWorld.bootstrap();
        GameRegistry.registerTileEntity(Cell.class, new ResourceLocation(KIND));
        SpatialEnergyStorage.registerParticipant(KIND, Cell.class, "stored", "capacity");
    }

    @AfterAll
    static void restore() throws Exception {
        environment.close();
    }

    @BeforeEach
    void setUp(@TempDir Path directory) throws Exception {
        world = HeightTestWorld.createOwner(directory);
        attach(0, channel);
        attach(1, channel.controller);
        attach(2, empty);
        attach(36, first);
        attach(4, second);
        attach(50, tail);
        channel.cells.addAll(ObjectList.of(empty, first, second, tail));
    }

    private void attach(int x, TileEntity tile) {
        var pos = new BlockPos(x, 64, 0);
        tile.setWorld(world);
        tile.setPos(pos);
        world.getChunk(x >> 4, 0).getTileEntityMap().put(pos, tile);
    }

    private EnergyStorageCache cache(Channel... channels) {
        var group = new EnergyStorageGroup(new EnergyPowerStatistics());
        for (var source : channels) group.register(source);
        return new EnergyStorageCache(ObjectArrayList.of(group));
    }

    @Test
    void overlayPreservesIterationOrderMultiplierAndWholeFenceWithoutSpending() {
        var changes = cache(channel).prepareSpatialPower(id, 32, 2, 16);
        assertNotNull(changes);
        assertEquals(2, changes.size());
        var a = changes.get(0);
        var b = changes.get(1);
        assertEquals(KIND, a.kindId());
        assertEquals(first.getPos(), a.position());
        assertEquals(second.getPos(), b.position());
        assertEquals(0, a.after());
        assertEquals(10, b.after());
        assertEquals(12, first.amount);
        assertEquals(30, second.amount);
        assertEquals(ObjectList.of(empty.getPos(), first.getPos(), second.getPos(), tail.getPos()), a.route().cells());
        assertSame(a.route(), b.route());
        var plan = new PowerPlan(id, 16, 2, false, changes);
        var encoded = plan.write();
        assertFalse(encoded.getTagList("changes", 10).getCompoundTagAt(1).hasKey("route"));
        assertEquals(plan, PowerPlan.read(encoded));
        assertEquals(b, Change.read(b.write()));
        assertThrows(IllegalArgumentException.class, () -> new PowerPlan(id, 16, 2, false, ObjectList.of(b, a)));
        var bad = a.write();
        bad.setString("kind", "ae2:unknown");
        assertThrows(IllegalArgumentException.class, () -> Change.read(bad));
    }

    @Test
    void patchAndReplayUseExactPhysicalImagesEvenAfterDisassembly() {
        second.amount = 20.00000025;
        var changes = cache(channel).prepareSpatialPower(id, 32, 1, 32);
        assertNotNull(changes);
        var change = changes.get(1);
        assertEquals(second.amount - 20, change.after());
        var before = second.writeToNBT(new NBTTagCompound());
        var after = SpatialEnergyStorage.patch(before, change);
        assertNotNull(after);
        assertEquals(change.before(), before.getDouble("stored"));
        assertEquals(change.after(), after.getDouble("stored"));
        assertEquals(after, SpatialEnergyStorage.patch(after, change));
        var bad = before.copy();
        bad.setDouble("capacity", 99);
        assertNull(SpatialEnergyStorage.patch(bad, change));
        bad = after.copy();
        bad.removeTag(SpatialEnergyStorage.MARKER_TAG);
        assertNull(SpatialEnergyStorage.patch(bad, change));
        channel.cells.clear();
        assertNull(SpatialEnergyStorage.tryAcquire(world, change));
        var replay = Change.read(change.write());
        try (var lease = SpatialEnergyStorage.tryAcquire(world, replay)) {
            assertNotNull(lease);
            assertTrue(lease.matches());
            lease.apply();
            lease.publish();
        }
        try (var lease = SpatialEnergyStorage.tryAcquire(world, replay)) {
            assertNotNull(lease);
            assertTrue(lease.matchesApplied());
            lease.apply();
            assertEquals(1, second.installs);
        }
    }

    @Test
    void leaseProtectsForgeDataAndLocationAndSurvivesEarlierAppliedSiblings() {
        var changes = cache(channel).prepareSpatialPower(id, 32, 1, 32);
        assertNotNull(changes);
        var alias = first.getTileData();
        alias.setInteger("value", 8);
        var pos = first.getPos();
        try (var a = SpatialEnergyStorage.tryAcquire(world, changes.get(0));
             var b = SpatialEnergyStorage.tryAcquire(world, changes.get(1))) {
            assertNotNull(a);
            assertNotNull(b);
            assertFalse(SpatialEnergyStorage.apply(world, changes.get(0)));
            assertNull(SpatialEnergyStorage.tryAcquire(world, changes.get(0)));
            alias.setInteger("value", 9);
            first.getTileData().setInteger("value", 11);
            var invalid = new NBTTagCompound();
            invalid.setInteger("x", 999);
            first.readFromNBT(invalid);
            first.handleUpdateTag(invalid);
            assertEquals(pos, first.getPos());
            assertEquals(8, first.getTileData().getInteger("value"));
            a.apply();
            assertTrue(b.matches());
            b.apply();
            a.publish();
            b.publish();
            assertTrue(a.matchesApplied());
            assertTrue(b.matchesApplied());
            assertTrue(first.guard.isLocked());
        }
        assertFalse(first.guard.isLocked());
        assertEquals(3, first.notifications);
        assertNull(SpatialEnergyStorage.prepareChanges(id, channel, 1));
    }

    @Test
    void groupReservationProtectsChannelAndUndebitedTailWithoutIndividualLeases() {
        var changes = cache(channel).prepareSpatialPower(id, 1, 1, 1);
        assertNotNull(changes);
        assertEquals(1, changes.size());
        assertFalse(tail.guard.isLocked());
        for (ReservedTile tile : ObjectList.of(channel, tail)) {
            var pos = tile.getPos();
            var retained = tile.getTileData();
            var nested = new NBTTagCompound();
            nested.setInteger("value", 8);
            retained.setTag("nested", nested);
            tile.reserved = true;
            tile.detachSpatialEnergyData();
            nested.setInteger("value", 9);
            retained.removeTag("nested");
            tile.getTileData().getCompoundTag("nested").setInteger("value", 10);
            var incoming = new NBTTagCompound();
            incoming.setInteger("x", 999);
            incoming.setTag("ForgeData", new NBTTagCompound());
            tile.readFromNBT(incoming);
            tile.handleUpdateTag(incoming);
            assertEquals(pos, tile.getPos());
            assertEquals(8, tile.getTileData().getCompoundTag("nested").getInteger("value"));
            tile.reserved = false;
            tile.getTileData().setInteger("released", 1);
            assertEquals(1, tile.getTileData().getInteger("released"));
        }
        assertFalse(tail.guard.isLocked());
    }

    @Test
    void rejectsStaleMembersAliasesAndUnknownTilesEvenBeyondTheDebitPrefix() {
        var change = SpatialEnergyStorage.prepareChanges(id, channel, 1).getFirst();
        channel.cells.set(3, first);
        assertNull(SpatialEnergyStorage.prepareChanges(id, channel, 1));
        assertNull(SpatialEnergyStorage.tryAcquire(world, change));
        channel.cells.set(3, tail);
        tail.amount++;
        assertNull(SpatialEnergyStorage.tryAcquire(world, change));
        tail.amount--;
        var alias = new Channel();
        alias.controller = channel.controller;
        alias.cells.addAll(channel.cells);
        attach(5, alias);
        assertNull(cache(channel, alias).prepareSpatialPower(id, 75, 1, 75));
        var unknown = new Cell(20) {};
        attach(50, unknown);
        channel.cells.set(3, unknown);
        assertNull(SpatialEnergyStorage.prepareChanges(id, channel, 1));
        var replacement = new Cell(20);
        attach(50, replacement);
        channel.cells.set(3, replacement);
        assertNull(SpatialEnergyStorage.tryAcquire(world, change));
        world.getChunk(3, 0).unloadQueued = true;
        assertNull(SpatialEnergyStorage.prepareChanges(id, channel, 1));
        assertEquals(12, first.amount);
    }

    private static class ReservedTile extends AEBaseTile {
        private boolean reserved;

        @Override protected boolean spatialDataReserved() { return reserved; }
    }

    private static final class Channel extends ReservedTile implements Composite {
        private TileEntity controller = new TileEntity() {};
        private final ObjectArrayList<Cell> cells = new ObjectArrayList<>();

        @Override public Members spatialMembers() { return new Members(controller, cells); }
        @Override public AccessRestriction getPowerFlow() { return AccessRestriction.READ_WRITE; }
        @Override public boolean isAEPublicPowerStorage() { return true; }
        @Override public double getAEMaxPower() { return cells.size() * 100; }
        @Override public double injectAEPower(double amount, Actionable mode) { return amount; }

        @Override
        public double getAECurrentPower() {
            double total = 0;
            for (var cell : cells) total += cell.amount;
            return total;
        }

        @Override
        public double extractAEPower(double amount, Actionable mode, PowerMultiplier multiplier) {
            assertEquals(Actionable.SIMULATE, mode);
            assertEquals(PowerMultiplier.ONE, multiplier);
            double taken = 0;
            for (var cell : cells) {
                if (!cell.guard.isLocked()) taken += Math.min(amount - taken, cell.amount);
                if (taken >= amount) break;
            }
            return taken;
        }
    }

    public static class Cell extends ReservedTile implements Participant {
        private final Guard guard = new Guard();
        private double amount;
        private NBTTagCompound marker;
        private int installs;
        private int notifications;

        public Cell() {}
        Cell(double amount) { this.amount = amount; }
        @Override public Guard spatialEnergyGuard() { return guard; }
        @Override public double spatialAmount() { return amount; }
        @Override public double spatialCapacity() { return 100; }
        @Override public @Nullable NBTBase spatialEnergyMarker() { return marker; }
        @Override public void publishSpatialEnergy() { notifications++; }

        @Override
        public void installSpatialEnergy(double amount, NBTTagCompound marker, Lease lease) {
            guard.requireAccess(lease);
            this.amount = amount;
            this.marker = marker.copy();
            installs++;
        }

        @Override
        public void saveAdditional(NBTTagCompound tag) {
            tag.setDouble("stored", amount);
            tag.setDouble("capacity", spatialCapacity());
            if (marker != null) tag.setTag(SpatialEnergyStorage.MARKER_TAG, marker.copy());
        }
    }
}

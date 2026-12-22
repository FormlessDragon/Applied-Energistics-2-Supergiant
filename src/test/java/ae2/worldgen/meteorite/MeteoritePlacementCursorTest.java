package ae2.worldgen.meteorite;

import ae2.core.definitions.AEBlocks;
import ae2.util.HeightTestWorld;
import ae2.worldgen.meteorite.fallout.FalloutMode;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.init.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.math.AxisAlignedBB;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.biome.Biome;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.gen.structure.StructureBoundingBox;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoritePlacementCursorTest {
    private static AutoCloseable environment;
    @TempDir
    Path directory;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterAll
    static void cleanup() throws Exception {
        environment.close();
    }

    @Test
    void everyCellCanResumeIncludingTheLastSectionCoreCleanupAndWaterTicks() throws Exception {
        var center = new BlockPos(-8, -15, -6);
        var settings = new PlacedMeteoriteSettings(center, 6, CraterType.NORMAL, FalloutMode.DEFAULT, false, true);
        var bounds = new StructureBoundingBox(-9, -64, -7, -7, 319, -5);
        var world = compare(settings, bounds, 1);
        assertEquals(1, world.cubes);
        assertTrue(world.buds > 0);
        assertEquals(0, world.cleanups);
        assertEquals(9, world.ticks);
        assertEquals(Blocks.BEDROCK, world.getBlockState(center.up(10)).getBlock());
        // Resume retains the original ceiling even after the last solid block in this section disappears.
        assertEquals(Blocks.AIR, world.getBlockState(new BlockPos(-9, 304, -7)).getBlock());
        assertEquals(319, world.highestRead);
        assertFalse(world.terrain.changes.containsKey(new BlockPos(-9, 319, -7)));
    }

    @Test
    void interruptedLavaPillarPreservesBothRandomSequences() throws Exception {
        var center = new BlockPos(-8, 57, -6);
        var settings = new PlacedMeteoriteSettings(center, 6, CraterType.LAVA, FalloutMode.DEFAULT, false, true);
        var world = compare(settings, new StructureBoundingBox(-47, -64, -6, -47, 319, -6), 1);
        assertTrue(world.terrain.changes.containsKey(new BlockPos(-47, 33, -6)));
        assertEquals(0, world.cubes);
    }

    @Test
    void lakeWithoutCraterSkipsCleanupAndHandlesUnevenSlices() throws Exception {
        var center = new BlockPos(-8, 57, -6);
        var settings = new PlacedMeteoriteSettings(center, 6, CraterType.NONE, FalloutMode.SAND, false, true);
        var world = compare(settings, new StructureBoundingBox(-24, -64, -6, -18, 319, -4), 7);
        assertEquals(0, world.cleanups);
        assertTrue(world.ticks > 0);
    }

    @Test
    void zeroBudgetDoesNoWorkAndCorruptCheckpointsCannotRestartAPiece() throws Exception {
        var center = new BlockPos(-8, 287, -6);
        var settings = new PlacedMeteoriteSettings(center, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, false);
        var bounds = new StructureBoundingBox(-16, -64, -16, -1, 319, -1);
        var world = createWorld(center);
        var placer = MeteoritePlacer.resume(world, settings, bounds, new Random(73), null);
        var initial = placer.saveProgress();
        assertFalse(placer.advance(0));
        assertEquals(initial, placer.saveProgress());
        assertTrue(world.events.isEmpty());
        MeteoritePlacer.validateProgress(settings, bounds, initial);

        var missing = initial.copy();
        missing.removeTag("y");
        var outside = initial.copy();
        outside.setInteger("x", 0);
        var invalidPhase = initial.copy();
        invalidPhase.setString("phase", "LAKE");
        var invalidDepth = initial.copy();
        invalidDepth.setInteger("depth", 20);
        for (var entry : List.of(missing, outside, invalidPhase, invalidDepth)) {
            assertThrows(IllegalArgumentException.class, () -> MeteoritePlacer.validateProgress(settings, bounds, entry));
        }
    }

    @Test
    void unloadingBetweenCellsAndBeforeOneTimeActionsKeepsTheNextOperationAndUnusedBudget() throws Exception {
        var center = new BlockPos(-8, 57, -6);
        var settings = new PlacedMeteoriteSettings(center, 4, CraterType.WATER, FalloutMode.DEFAULT, false, true);
        var bounds = new StructureBoundingBox(-8, -64, -6, -8, 319, -6);
        var expected = createWorld(center);
        var actual = createWorld(center);
        var reference = new Random(73);
        var random = new Random(73);
        MeteoritePlacer.place(expected, settings, bounds, reference);
        var placer = MeteoritePlacer.resume(actual, settings, bounds, random, null);
        var phases = new HashSet<String>();
        for (int slice = 0; ; slice++) {
            assertTrue(slice < 1000, "Cursor did not finish");
            var before = placer.saveProgress();
            phases.add(before.getString("phase"));
            int events = actual.events.size();
            assertFalse(placer.advance(100, () -> false));
            assertEquals(100, placer.remainingSteps());
            assertEquals(events, actual.events.size());
            assertEquals(before, placer.saveProgress());

            int[] calls = {0};
            boolean done = placer.advance(100, () -> calls[0]++ == 0);
            assertEquals(99, placer.remainingSteps());
            if (done) break;
            placer = MeteoritePlacer.resume(actual, settings, bounds, random, placer.saveProgress());
        }
        assertTrue(phases.containsAll(List.of("CRATER", "STONE", "CHEST", "DECAY", "LAKE_LEVEL", "LAKE")));
        assertEquals(0, expected.cleanups);
        assertEquals(0, actual.cleanups);
        assertEquals(expected.events, actual.events);
        assertEquals(reference.nextLong(), random.nextLong());
    }

    @Test
    void onlyNewUnownedDropsFromTheCurrentCraterWriteAreRemoved() throws Exception {
        var center = new BlockPos(-8, 57, -6);
        var bounds = new StructureBoundingBox(-16, -64, -16, -1, 319, -1);
        var settings = new PlacedMeteoriteSettings(center, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, false);
        var world = createWorld(center);
        world.terrain.setBlockState(center.west(7).down(2), Blocks.STONE.getDefaultState(), 0);
        var random = new Random(73);
        var original = MeteoritePlacer.resume(world, settings, bounds, random, null);
        var existing = item(world, center);
        join(existing);
        assertFalse(original.advance(1));
        var betweenTicks = item(world, center);
        join(betweenTicks);
        var placer = MeteoritePlacer.resume(world, settings, bounds, random, original.saveProgress());
        var fresh = item(world, center);
        var afterNested = item(world, center);
        var nested = item(world, center);
        var otherWorld = item(createWorld(center), center);
        var unrelated = item(world, center);
        var moved = item(world, center);
        var replaced = item(world, center);
        var restored = item(world, center);
        restored.addedToChunk = true;
        var owned = item(world, center);
        owned.setOwner("owner");
        var thrown = item(world, center);
        thrown.setThrower("thrower");
        var claimed = item(world, center);
        var cancelled = item(world, center);
        world.onWrite = () -> {
            assertFalse(placer.advance(100));
            for (var item : List.of(fresh, otherWorld, moved, replaced, restored, owned, thrown, claimed)) join(item);
            unrelated.onAddedToWorld();
            moved.posY += 0.125;
            replaced.setItem(new ItemStack(Blocks.GRASS));
            claimed.setOwner("later");
            MeteoriteCraterDrops.recordBlockDrop(cancelled);
            assertFalse(fresh.isDead);
            world.onWrite = () -> join(nested);
            var other = new PlacedMeteoriteSettings(center, 4, CraterType.NONE, FalloutMode.DEFAULT, false, false);
            MeteoritePlacer.place(world, other, bounds, new Random(17));
            join(afterNested);
        };
        assertFalse(placer.advance(100));
        assertTrue(fresh.isDead);
        assertTrue(afterNested.isDead);
        for (var item : List.of(existing, betweenTicks, nested, otherWorld, unrelated, moved, replaced, restored, owned, thrown,
            claimed, cancelled)) assertFalse(item.isDead);
        assertTrue(placer.advance(100_000));
        assertEquals(0, world.cleanups);
        assertFalse(betweenTicks.isDead);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void craterCapturesDropsBeyondThirtyAndAcrossTheLastBlockOfAPiece(boolean sliced) throws Exception {
        var center = new BlockPos(7758, 47, 71);
        var settings = new PlacedMeteoriteSettings(center, 7.1276407f, CraterType.WATER, FalloutMode.DEFAULT,
            false, false);
        var world = createWorld(center);
        // The archived crater's tall east rim, the last column of a piece, and a high section above cy + 30.
        for (var source : List.of(new BlockPos(7794, 72, 84), new BlockPos(7759, 71, 99),
            new BlockPos(7759, 305, 99))) {
            var support = source.down();
            world.terrain.setBlockState(support, Blocks.STONE.getDefaultState(), 0);
            var piece = new StructureBoundingBox(support.getX(), -64, support.getZ(), support.getX(), 319, support.getZ());
            var old = item(world, source);
            old.onAddedToWorld();
            var fresh = item(world, source);
            var recursive = item(world, source.east().up(2));
            world.onSource = support;
            world.onWrite = () -> {
                join(fresh);
                join(recursive);
            };
            var rng = new Random(73);
            if (sliced) {
                var placer = MeteoritePlacer.resume(world, settings, piece, rng, null);
                assertFalse(placer.advance(1));
                placer = MeteoritePlacer.resume(world, settings, piece, rng, placer.saveProgress());
                assertTrue(placer.advance(100_000));
            } else {
                MeteoritePlacer.place(world, settings, piece, rng);
            }
            assertTrue(fresh.isDead);
            assertTrue(recursive.isDead);
            assertFalse(old.isDead);
            assertEquals(0, world.cleanups);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void replayArchivedLitterSupportColumnsAcrossPieceAndSaveBoundaries(boolean sliced) throws Exception {
        // Seed 3527129814. The three end-of-flight saves agree on all 182 positions and stack counts.
        // Recreate support loss, not an assumption about the exact old terrain or modded block callbacks.
        var center = new BlockPos(7758, 47, 71);
        var settings = new PlacedMeteoriteSettings(center, 7.1276407f, CraterType.WATER, FalloutMode.DEFAULT,
            false, true);
        var world = createWorld(center);
        var pieces = new HashSet<BlockPos>();
        world.litter = new HashMap<>();
        world.emitted = new ArrayList<>();
        try (var input = new BufferedReader(new InputStreamReader(
            getClass().getResourceAsStream("litter-common.csv"), StandardCharsets.UTF_8))) {
            assertEquals("x,y,z,entities", input.readLine());
            String line;
            while ((line = input.readLine()) != null) {
                var cell = line.split(",");
                var support = new BlockPos(Integer.parseInt(cell[0]), Integer.parseInt(cell[1]) - 1,
                    Integer.parseInt(cell[2]));
                world.litter.put(support, Integer.parseInt(cell[3]));
                world.terrain.setBlockState(support, Blocks.STONE.getDefaultState(), 0);
                pieces.add(new BlockPos(support.getX() & ~15, 0, support.getZ() & ~15));
            }
        }
        assertEquals(182, world.litter.size());
        for (var origin : pieces) {
            var bounds = new StructureBoundingBox(origin.getX(), -64, origin.getZ(), origin.getX() + 15,
                319, origin.getZ() + 15);
            var rng = new Random(73);
            if (sliced) {
                var placer = MeteoritePlacer.resume(world, settings, bounds, rng, null);
                while (!placer.advance(257)) {
                    placer = MeteoritePlacer.resume(world, settings, bounds, rng, placer.saveProgress().copy());
                }
            } else {
                MeteoritePlacer.place(world, settings, bounds, rng);
            }
        }
        assertTrue(world.litter.isEmpty());
        assertEquals(440, world.emitted.size());
        for (var entity : world.emitted) assertTrue(entity.isDead);
        assertEquals(0, world.cleanups);
    }

    @Test
    void throwingBlockCallbacksReleaseTheCaptureScope() throws Exception {
        var center = new BlockPos(-8, 57, -6);
        var bounds = new StructureBoundingBox(-16, -64, -16, -1, 319, -1);
        var settings = new PlacedMeteoriteSettings(center, 4, CraterType.NORMAL, FalloutMode.DEFAULT, false, false);
        var world = createWorld(center);
        world.terrain.setBlockState(center.west(7).down(2), Blocks.STONE.getDefaultState(), 0);
        var placer = MeteoritePlacer.resume(world, settings, bounds, new Random(73), null);
        var drop = item(world, center);
        world.onWrite = () -> {
            join(drop);
            throw new IllegalStateException("test callback");
        };
        assertThrows(IllegalStateException.class, () -> placer.advance(100));
        assertTrue(drop.isDead);
        assertTrue(MeteoriteCraterDrops.suspend() == null);
    }

    private static EntityItem item(World world, BlockPos pos) {
        return new EntityItem(world, pos.getX() + 0.4, pos.getY() + 0.5, pos.getZ() + 0.5,
            new ItemStack(Blocks.DIRT));
    }

    private static void join(EntityItem item) {
        MeteoriteCraterDrops.recordBlockDrop(item);
        item.onAddedToWorld();
    }

    private RecordingWorld compare(PlacedMeteoriteSettings settings, StructureBoundingBox bounds, int budget)
        throws Exception {
        var expected = createWorld(settings.pos());
        var actual = createWorld(settings.pos());
        var reference = new Random(73);
        var random = new Random(73);
        MeteoritePlacer.place(expected, settings, bounds, reference);
        var progress = new NBTTagCompound();
        for (int slice = 0; ; slice++) {
            assertTrue(slice < 20_000, "Cursor did not finish");
            var placer = MeteoritePlacer.resume(actual, settings, bounds, random, progress);
            int before = actual.events.size();
            boolean done = placer.advance(budget);
            // A bud and its base, or water and its tick, form a single operation.
            assertTrue(actual.events.size() - before <= 2 * budget);
            if (done) {
                assertTrue(placer.advance(budget));
                break;
            }
            progress = placer.saveProgress().copy();
        }
        assertEquals(0, expected.cleanups);
        assertEquals(0, actual.cleanups);
        assertEquals(expected.events, actual.events);
        assertEquals(expected.terrain.changes, actual.terrain.changes);
        assertEquals(reference.nextLong(), random.nextLong());
        assertEquals(expected.rand.nextLong(), actual.rand.nextLong());
        return actual;
    }

    private RecordingWorld createWorld(BlockPos center) throws Exception {
        var world = HeightTestWorld.allocate(RecordingWorld.class);
        world.terrain = HeightTestWorld.create(-64, 319, center.getY() < 0 ? -7 : -64, directory);
        world.events = new ArrayList<>();
        var provider = World.class.getDeclaredField("provider");
        provider.setAccessible(true);
        provider.set(world, world.terrain.provider);
        var field = World.class.getDeclaredField("rand");
        field.setAccessible(true);
        field.set(world, new Random(17));
        if (center.getY() < 0) {
            world.terrain.setBlockState(center.up(10), Blocks.BEDROCK.getDefaultState(), 3);
            world.terrain.setBlockState(new BlockPos(-9, 304, -7), Blocks.STONE.getDefaultState(), 3);
        }
        return world;
    }

    private record Write(BlockPos pos, IBlockState state, int flags) {}

    private record Tick(BlockPos pos, Block block, int delay) {}

    private static final class RecordingWorld extends WorldServer {
        private HeightTestWorld terrain;
        private List<Object> events;
        private Map<BlockPos, Integer> litter;
        private List<EntityItem> emitted;
        private Runnable onWrite;
        private BlockPos onSource;
        private int cubes, buds, ticks, cleanups, highestRead;

        private RecordingWorld() {
            super(null, null, null, 0, null);
        }

        @Override
        public int getSeaLevel() {
            return terrain.getSeaLevel();
        }

        @Override
        public Biome getBiome(BlockPos pos) {
            return terrain.getBiome(pos);
        }

        @Override
        public Chunk getChunk(int x, int z) {
            return terrain.getChunk(x, z);
        }

        @Override
        public IBlockState getBlockState(BlockPos pos) {
            highestRead = Math.max(highestRead, pos.getY());
            return terrain.getBlockState(pos);
        }

        @Override
        public boolean setBlockState(BlockPos pos, IBlockState state, int flags) {
            if (litter != null && state.getBlock() == Blocks.AIR) {
                var count = litter.remove(pos);
                if (count != null) {
                    for (int i = 0; i < count; i++) {
                        var drop = item(this, pos.up());
                        emitted.add(drop);
                        join(drop);
                    }
                }
            }
            if (onWrite != null && (onSource == null || onSource.equals(pos))) {
                var callback = onWrite;
                onWrite = null;
                callback.run();
            }
            events.add(new Write(pos.toImmutable(), state, flags));
            Block block = state.getBlock();
            if (block == AEBlocks.MYSTERIOUS_CUBE.block()) cubes++;
            if (block == AEBlocks.SMALL_QUARTZ_BUD.block() || block == AEBlocks.MEDIUM_QUARTZ_BUD.block()
                || block == AEBlocks.LARGE_QUARTZ_BUD.block()) buds++;
            return terrain.setBlockState(pos, state, flags);
        }

        @Override
        public void scheduleUpdate(BlockPos pos, Block block, int delay) {
            ticks++;
            events.add(new Tick(pos.toImmutable(), block, delay));
        }

        @Override
        public <T extends Entity> List<T> getEntitiesWithinAABB(Class<? extends T> type, AxisAlignedBB box) {
            cleanups++;
            return List.of();
        }
    }
}

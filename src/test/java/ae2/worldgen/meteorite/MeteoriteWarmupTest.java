package ae2.worldgen.meteorite;

import ae2.api.features.MeteoriteWarmup;
import ae2.api.features.MeteoriteWarmup.Phase;
import ae2.server.services.compass.ServerCompassService;
import ae2.util.HeightTestWorld;
import ae2.worldgen.MeteoriteWorldGen;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MeteoriteWarmupTest {
    private static AutoCloseable environment;
    @TempDir
    Path directory;

    @BeforeAll
    static void setup() throws Exception {
        environment = HeightTestWorld.bootstrap();
    }

    @AfterEach
    void reset() {
        MeteoriteWarmup.setHandler(null);
        ServerCompassService.clearCache();
    }

    @AfterAll
    static void cleanup() throws Exception {
        environment.close();
    }

    @Test
    void plansUseTheOriginalRegionAndSpawnRollsEvenAtNegativeCoordinates() {
        for (long seed : new long[]{17, -739, Long.MAX_VALUE}) {
            for (int rx = -6; rx <= 6; rx++) {
                for (int rz = -6; rz <= 6; rz++) {
                    var placement = new Random(seed + 124895654L + rx * 341873128712L + rz * 132897987541L);
                    int x = rx * 24 + placement.nextInt(16);
                    int z = rz * 24 + placement.nextInt(16);
                    var rng = new Random(seed + x * 341873128712L + z * 132897987541L);
                    var plan = MeteoriteWorldGen.plan(seed, x, z);
                    assertNull(MeteoriteWorldGen.plan(seed, rx * 24 + 16, z));
                    if (!rng.nextBoolean()) {
                        assertNull(plan);
                        continue;
                    }
                    assertNotNull(plan);
                    assertEquals(x * 16 + rng.nextInt(16), plan.centerX());
                    assertEquals(z * 16 + rng.nextInt(16), plan.centerZ());
                    assertEquals(2.0f + rng.nextFloat() * 6.0f, plan.radius());
                    assertEquals((int) (plan.radius() * 2.0f), plan.scanRadius());
                }
            }
        }
    }

    @Test
    void previewsDoNotTouchStorageChunksOrRngAndCanResumeWithAnOfferLimit() throws Exception {
        var world = world();
        var plan = MeteoriteWorldGen.plan(17, -15, -33);
        assertNotNull(plan);
        var expected = new LinkedHashSet<ChunkPos>();
        for (int x = -plan.scanRadius(); x <= plan.scanRadius(); x++) {
            for (int z = -plan.scanRadius(); z <= plan.scanRadius(); z++) {
                expected.add(new ChunkPos((plan.centerX() + x) >> 4, (plan.centerZ() + z) >> 4));
            }
        }
        var actual = new ArrayList<ChunkPos>();
        assertEquals(0, MeteoriteWarmup.preview(world, -15, -33, 99));
        MeteoriteWarmup.setHandler((level, phase, ox, oz, x, z) -> {
            assertSame(world, level);
            assertEquals(Phase.CENTER, phase);
            assertEquals(-15, ox);
            assertEquals(-33, oz);
            actual.add(new ChunkPos(x, z));
        });
        assertEquals(0, MeteoriteWarmup.preview(world, -15, -33, 0));
        assertEquals(0, CompletableFuture.supplyAsync(() -> MeteoriteWarmup.preview(world, -15, -33, 1)).get());
        world.provider.setDimension(-1);
        assertEquals(0, MeteoriteWarmup.preview(world, -15, -33, 1));
        world.provider.setDimension(0);
        assertEquals(1, MeteoriteWarmup.preview(world, -15, -33, 1));
        assertEquals(expected.size() - 1, MeteoriteWarmup.preview(world, -15, -33, 99));
        assertEquals(0, MeteoriteWarmup.preview(world, -15, -33, 99));
        assertEquals(List.copyOf(expected), actual);
        assertEquals(new MeteoriteWarmup.Diagnostics(expected.size(), 0, 0, 0), MeteoriteWarmup.diagnostics(world));
        for (var target : expected) assertNull(world.getChunkProvider().getLoadedChunk(target.x, target.z));
        assertEquals(0, world.worldDirectoryLookups);
        assertTrue(world.changes.isEmpty());
        assertEquals(new Random(17).nextLong(), world.rand.nextLong());
    }

    @Test
    void rimPreviewFollowsCenterPriorityAndNeverReadsTerrainOrSaveData() throws Exception {
        var world = world();
        var plan = MeteoriteWorldGen.plan(17, -15, -33);
        assertNotNull(plan);
        var center = new LinkedHashSet<ChunkPos>();
        var rim = new LinkedHashSet<ChunkPos>();
        MeteoriteWarmup.setHandler((level, phase, ox, oz, x, z) -> {
            assertSame(world, level);
            assertEquals(-15, ox);
            assertEquals(-33, oz);
            assertTrue((phase == Phase.CENTER ? center : rim).add(new ChunkPos(x, z)));
        });
        assertEquals(0, MeteoriteWarmup.previewRim(world, -15, -33, 0));
        assertEquals(0, MeteoriteWarmup.previewRim(world, -8, -33, 3));
        assertTrue(MeteoriteWarmup.preview(world, -15, -33, 9) > 0);
        assertEquals(3, MeteoriteWarmup.previewRim(world, -15, -33, 3));
        assertEquals(3, rim.size());
        for (var candidate : rim) {
            assertFalse(center.contains(candidate));
            assertTrue(center.contains(new ChunkPos(candidate.x + 1, candidate.z))
                || center.contains(new ChunkPos(candidate.x - 1, candidate.z))
                || center.contains(new ChunkPos(candidate.x, candidate.z + 1))
                || center.contains(new ChunkPos(candidate.x, candidate.z - 1)));
        }
        assertTrue(MeteoriteWarmup.previewRim(world, -15, -33, 64) > 0);
        assertEquals(0, MeteoriteWarmup.previewRim(world, -15, -33, 64));
        assertEquals(new MeteoriteWarmup.Diagnostics(center.size(), rim.size(), 0, 0),
            MeteoriteWarmup.diagnostics(world));
        assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
        assertEquals(0, world.worldDirectoryLookups);
        assertEquals(new Random(17).nextLong(), world.rand.nextLong());
    }

    @Test
    void terrainDeliveryPreviewsAllFourPossibleOriginsWithOneSharedBudget() throws Exception {
        var plain = world();
        var expected = new ArrayList<String>();
        MeteoriteWarmup.setHandler((_, phase, ox, oz, x, z) -> expected.add(phase + " " + ox + " " + oz + " " + x + " " + z));
        int center = MeteoriteWarmup.preview(plain, -15, -33, 64);
        int rim = MeteoriteWarmup.previewRim(plain, -15, -33, 64);
        assertTrue(center > 0 && rim > 0);
        for (int i = 0; i < 4; i++) {
            var world = world();
            int cx = -15 + (i & 1), cz = -33 + (i >> 1);
            var actual = new ArrayList<String>();
            MeteoriteWarmup.setHandler((level, phase, ox, oz, x, z) -> {
                assertEquals(0, MeteoriteWarmup.terrainReady(level, cx, cz, 64));
                actual.add(phase + " " + ox + " " + oz + " " + x + " " + z);
            });
            assertEquals(0, MeteoriteWarmup.terrainReady(world, cx, cz, 0));
            assertEquals(0, CompletableFuture.supplyAsync(() -> MeteoriteWarmup.terrainReady(world, cx, cz, 8)).get());
            assertEquals(center + 1, MeteoriteWarmup.terrainReady(world, cx, cz, center + 1));
            assertEquals(rim - 1, MeteoriteWarmup.terrainReady(world, cx, cz, 64));
            assertEquals(0, MeteoriteWarmup.terrainReady(world, cx, cz, 64));
            assertEquals(expected, actual);
            assertTrue(world.getChunkProvider().loadedChunks.isEmpty());
            assertEquals(0, world.worldDirectoryLookups);
            assertEquals(new Random(17).nextLong(), world.rand.nextLong());
        }
    }

    @Test
    void terrainDeliveryStopsWhenTheFirstOfferUnloadsTheWorld() throws Exception {
        var world = world();
        MeteoriteWarmup.setHandler((level, _, _, _, _, _) -> MeteoriteWarmup.clear(level));
        assertEquals(1, MeteoriteWarmup.terrainReady(world, -14, -32, 64));
        assertEquals(new MeteoriteWarmup.Diagnostics(0, 0, 0, 0), MeteoriteWarmup.diagnostics(world));
    }

    @Test
    void realGenerationEmitsCenterAndRimHintsBeforeWritingAndMatchesNoHandler() throws Exception {
        var plain = world();
        var hinted = world();
        var original = MeteoritesWorldData.get(plain);
        var current = MeteoritesWorldData.get(hinted);
        var reference = new Random(19);
        var actual = new Random(19);
        assertTrue(MeteoriteStructure.forceSpawn(plain, -1, 0, reference, original));
        var first = original.writeToNBT(new NBTTagCompound());
        var settings = PlacedMeteoriteSettings.read(first.getTagList("meteorites", 10).getCompoundTagAt(0));
        var plan = new MeteoriteWarmup.Plan(settings.pos().getX(), settings.pos().getZ(), settings.meteoriteRadius());
        var hints = new ArrayList<ChunkPos>();
        var phases = new LinkedHashSet<Phase>();
        MeteoriteWarmup.setHandler((level, phase, ox, oz, x, z) -> {
            if (phase == Phase.PLACEMENT) return;
            assertTrue(hinted.changes.isEmpty());
            assertEquals(-1, ox);
            assertEquals(0, oz);
            phases.add(phase);
            hints.add(new ChunkPos(x, z));
        });
        assertTrue(MeteoriteStructure.forceSpawn(hinted, -1, 0, actual, current));
        var expected = new LinkedHashSet<ChunkPos>();
        for (int x = -plan.scanRadius(); x <= plan.scanRadius(); x++) {
            for (int z = -plan.scanRadius(); z <= plan.scanRadius(); z++) {
                expected.add(new ChunkPos((plan.centerX() + x) >> 4, (plan.centerZ() + z) >> 4));
            }
        }
        assertFalse(plan.visitRim(settings.pos().getY(), 63, (x, z) -> {
            expected.add(new ChunkPos(x >> 4, z >> 4));
            return false;
        }));
        assertEquals(List.of(Phase.CENTER, Phase.RIM), List.copyOf(phases));
        assertEquals(List.copyOf(expected), hints);
        assertEquals(first, current.writeToNBT(new NBTTagCompound()));
        assertEquals(plain.changes, hinted.changes);
        assertEquals(reference.nextLong(), actual.nextLong());
        assertEquals(plain.rand.nextLong(), hinted.rand.nextLong());
    }

    @Test
    void placementBudgetIsPerWorldAndTickAndRecursiveHintsDoNotReenter() throws Exception {
        var a = world();
        var b = world();
        var calls = new ArrayList<ChunkPos>();
        MeteoriteWarmup.setHandler((world, phase, ox, oz, x, z) -> {
            assertEquals(Phase.PLACEMENT, phase);
            assertTrue(Math.abs(ox - x) + Math.abs(oz - z) <= 1);
            calls.add(new ChunkPos(x, z));
            MeteoriteWarmup.beforePlacement(world, 500, 500);
        });
        for (int i = 0; i < 100; i++) MeteoriteWarmup.beforePlacement(a, 3 * i, -3);
        assertEquals(MeteoriteWarmup.MAX_OFFERS_PER_TICK, calls.size());
        assertEquals(calls.size(), new LinkedHashSet<>(calls).size());
        assertEquals(List.of(new ChunkPos(0, -3), new ChunkPos(-1, -3), new ChunkPos(1, -3),
            new ChunkPos(0, -4), new ChunkPos(0, -2)), calls.subList(0, 5));
        calls.clear();
        MeteoriteWarmup.beforePlacement(b, 0, -3);
        assertEquals(5, calls.size());
        setField(MinecraftServer.class, a.getMinecraftServer(), "tickCounter", 1);
        MeteoriteWarmup.beforePlacement(a, 0, -3);
        assertEquals(10, calls.size());
    }

    @Test
    void brokenSinkCannotInterruptGenerationAndCanRecoverNextTick() throws Exception {
        var world = world();
        var attempts = new int[1];
        MeteoriteWarmup.setHandler((_, _, _, _, _, _) -> {
            attempts[0]++;
            throw new IllegalStateException("Test scheduler rejected a hint");
        });
        var data = MeteoritesWorldData.get(world);
        assertTrue(MeteoriteStructure.forceSpawn(world, -1, 0, new Random(19), data));
        assertTrue(data.hasGenerated(-1, 0));
        assertFalse(world.changes.isEmpty());
        assertEquals(1, attempts[0]);
        assertEquals(new MeteoriteWarmup.Diagnostics(1, 0, 0, 1), MeteoriteWarmup.diagnostics(world));
        setField(MinecraftServer.class, world.getMinecraftServer(), "tickCounter", 1);
        MeteoriteWarmup.setHandler((_, _, _, _, _, _) -> attempts[0]++);
        MeteoriteWarmup.beforePlacement(world, 0, 0);
        assertEquals(6, attempts[0]);
        assertEquals(new MeteoriteWarmup.Diagnostics(1, 0, 5, 1), MeteoriteWarmup.diagnostics(world));
    }

    private HeightTestWorld world() throws Exception {
        var world = HeightTestWorld.create(-64, 319, 63, directory);
        var server = HeightTestWorld.allocate(DedicatedServer.class);
        setField(MinecraftServer.class, server, "serverThread", Thread.currentThread());
        setField(WorldServer.class, world, "server", server);
        return world;
    }

    private static void setField(Class<?> type, Object target, String name, Object value) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}

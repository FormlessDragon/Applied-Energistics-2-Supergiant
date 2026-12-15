package ae2.hooks.ticking;

import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingJobRegistryTest {
    @Test
    void sameTickGrantOnlyIncludesNewLiveRequestsOnce() throws Exception {
        var registry = new TickHandler.CraftingJobRegistry<String>();
        var world = world();
        long epoch = registry.getSessionEpoch();
        registry.register(world, "active", epoch);
        assertEquals(List.of("active"), registry.snapshot(world));
        registry.register(world, "cancel", epoch);
        registry.register(world, "late", epoch);
        registry.unregister(world, "cancel");
        assertEquals(List.of("late"), registry.firstGrants(world));
        assertTrue(registry.firstGrants(world).isEmpty());
        assertEquals(List.of("active", "late"), registry.snapshot(world));
        registry.register(world, "closed", epoch);
        registry.closeWorld(world);
        assertTrue(registry.firstGrants(world).isEmpty());
    }

    @Test
    void deadlineGuardAbsorbsOverrunsAndRecovers() {
        var guard = new TickHandler.DeadlineGuard();
        long first = guard.deadline(0, 5000000);
        guard.observe(first, first + 10000000, 0);
        long next = guard.deadline(0, 5000000);
        assertEquals(2500000, next);
        guard.observe(next, next, 0);
        assertTrue(guard.deadline(0, 5000000) > next);
    }

    @Test
    void transientPauseReserveRecoversFasterThanPersistentCpuOverrun() {
        var cpu = new TickHandler.DeadlineGuard();
        var paused = new TickHandler.DeadlineGuard();
        long end = cpu.deadline(0, 5000000);
        assertEquals(end, paused.deadline(0, 5000000));
        cpu.observe(end, end + 3000000, 0);
        paused.observe(end, end + 3000000, 3000000);
        for (int i = 0; i < 4; i++) {
            long a = cpu.deadline(0, 5000000);
            long b = paused.deadline(0, 5000000);
            cpu.observe(a, a, 0);
            paused.observe(b, b, 0);
        }
        assertTrue(paused.deadline(0, 5000000) > cpu.deadline(0, 5000000));
    }

    private static World world() throws Exception {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return (World) ((Unsafe) field.get(null)).allocateInstance(WorldServer.class);
    }

    @Test
    void closingWorldDetachesJobsAndRejectsLateRegistration() throws Exception {
        var registry = new TickHandler.CraftingJobRegistry<String>();
        World world = world();
        long epoch = registry.getSessionEpoch();

        assertTrue(registry.register(world, "running", epoch));
        assertEquals(List.of("running"), registry.closeWorld(world));
        assertTrue(registry.snapshot(world).isEmpty());
        assertFalse(registry.register(world, "late", epoch));
    }

    @Test
    void shutdownAndNewSessionRejectOldEpochAndKeepUnregisterIdempotent() throws Exception {
        var registry = new TickHandler.CraftingJobRegistry<String>();
        World world = world();
        long oldEpoch = registry.getSessionEpoch();

        assertTrue(registry.register(world, "old", oldEpoch));
        assertEquals(List.of("old"), registry.shutdown());
        registry.unregister(world, "old");
        registry.openSessionIfClosed();
        long newEpoch = registry.getSessionEpoch();

        assertNotEquals(oldEpoch, newEpoch);
        assertFalse(registry.register(world, "stale", oldEpoch));
        assertTrue(registry.register(world, "new", newEpoch));
        assertEquals(List.of("new"), registry.snapshot(world));
    }
}

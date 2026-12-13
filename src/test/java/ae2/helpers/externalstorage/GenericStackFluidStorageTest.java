package ae2.helpers.externalstorage;

import ae2.api.config.Actionable;
import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKeyType;
import ae2.api.stacks.GenericStack;
import net.minecraft.init.Bootstrap;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GenericStackFluidStorageTest {
    @Test
    void drainContinuesAtFirstFluidAndOnlyCombinesMatchingTanks() {
        Bootstrap.register();
        var water = AEFluidKey.of(FluidRegistry.WATER);
        var lava = AEFluidKey.of(FluidRegistry.LAVA);
        var inventory = new GenericStackInv(Set.of(AEKeyType.fluids()), null, GenericStackInv.Mode.STORAGE, 6) {
            @Override
            public long extract(int slot, AEKey what, long amount, Actionable mode) {
                assertTrue(slot >= 3, "empty prefix must not be scanned again");
                return super.extract(slot, what, amount, mode);
            }
        };
        inventory.setStack(3, new GenericStack(water, 600));
        inventory.setStack(4, new GenericStack(lava, 800));
        inventory.setStack(5, new GenericStack(water, 700));
        var fluid = new GenericStackFluidStorage(inventory);
        assertEquals(1000, fluid.drain(1000, false).amount);
        assertEquals(600, inventory.getAmount(3));
        var drained = fluid.drain(1000, true);
        assertSame(FluidRegistry.WATER, drained.getFluid());
        assertEquals(1000, drained.amount);
        assertEquals(0, inventory.getAmount(3));
        assertEquals(800, inventory.getAmount(4));
        assertEquals(300, inventory.getAmount(5));
    }
}

package ae2.server.services.compass;

import net.minecraft.nbt.NBTTagCompound;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CompassRegionHeightTest {
    @Test
    void legacyScanFlagsAreInvalidatedWhileExistingTargetsSurvive() {
        var legacy = new CompassRegion("legacy");
        legacy.markChunkChecked(0, 0);
        legacy.setHasCompassTarget(0, 0, 15, true);
        var data = legacy.writeToNBT(new NBTTagCompound());
        data.setInteger("version", 1);
        var restored = new CompassRegion("updated");
        restored.readFromNBT(data);
        assertFalse(restored.isChunkChecked(0, 0));
        assertTrue(restored.hasCompassTarget(0, 0, 15));
    }

    @Test
    void sectionBitmapsRoundTripAcrossZeroAndVanillaCeiling() {
        var region = new CompassRegion("height-test");
        int[] sections = {-1_000_000, -128, -4, -1, 0, 15, 16, 32, 1_000_000};
        for (int section : sections) assertTrue(region.setHasCompassTarget(-17, 1025, section, true));
        region.markChunkChecked(-17, 1025);
        var restored = new CompassRegion("height-test");
        restored.readFromNBT(region.writeToNBT(new NBTTagCompound()));
        assertTrue(restored.isChunkChecked(-17, 1025));
        assertEquals(sections.length, restored.getTargetSections(-17, 1025).size());
        for (int section : sections) {
            assertTrue(restored.hasCompassTarget(-17, 1025, section));
            assertFalse(restored.hasCompassTarget(-16, 1025, section));
            assertTrue(restored.setHasCompassTarget(-17, 1025, section, false));
            assertFalse(restored.hasCompassTarget(-17, 1025, section));
        }
        assertTrue(restored.getTargetSections(-17, 1025).isEmpty());
    }
}

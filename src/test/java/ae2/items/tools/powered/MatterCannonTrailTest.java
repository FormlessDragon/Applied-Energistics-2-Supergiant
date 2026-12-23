package ae2.items.tools.powered;

import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.RayTraceResult;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MatterCannonTrailTest {
    @Test
    void longAndFractionalTrailsUseLinearDistance() {
        var start = new Vec3d(20, 1, -3);
        var hit = new RayTraceResult(start.add(7.5, 0, 10), EnumFacing.NORTH, BlockPos.ORIGIN);
        assertEquals(13.5F, MatterCannonItem.trailLength(start, hit));
        assertEquals(32.0F, MatterCannonItem.trailLength(start, null));
    }
}

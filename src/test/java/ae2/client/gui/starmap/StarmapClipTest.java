package ae2.client.gui.starmap;

import org.junit.jupiter.api.Test;

import java.awt.geom.Path2D;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapClipTest {
    @Test
    void crossingLinkRequiresAVisibleEndpointAndKeepsTexturePhase() {
        var edge = new StarmapEdge();
        assertFalse(edge.clip(-43, 40, 170, 40, 7, 10, 100, 80));
        assertTrue(edge.clip(-43, 40, 80, 40, 7, 10, 100, 80));
        assertEquals(0, edge.x1);
        assertEquals(70, edge.x2);
        assertEquals(4 / 16f, edge.u1);
        assertEquals(74 / 16f, edge.u2);
        assertTrue(edge.clip(107, 40, -43, 40, 10, 7, 100, 80));
        assertEquals(97, edge.x1);
        assertEquals(0, edge.x2);
    }

    @Test
    void diagonalMissesAndStrokeOnlyIntersections() {
        var edge = new StarmapEdge();
        assertFalse(edge.clip(-30, 10, 10, -30, 0, 0, 100, 80));
        assertFalse(edge.clip(-20, -1, 120, -1, 0, 0, 100, 80));
        assertFalse(edge.clip(-20, -3, 120, -3, 0, 0, 100, 80));
        assertFalse(edge.clip(-60, 20, 5, 20, 5, 10, 100, 80));
        assertFalse(edge.clip(30, 20, 35, 20, 4, 4, 100, 80));
        assertTrue(edge.clip(50, -30, 50, 82, 2, 3, 100, 80));
    }

    @Test
    void markerCanLeaveTheViewportWhileItsHaloOrLabelIsStillVisible() {
        assertFalse(StarmapChart.intersectsViewport(101, 30, 121, 50, 100, 80));
        assertTrue(StarmapChart.intersectsViewport(96, 25, 126, 55, 100, 80));
        assertTrue(StarmapChart.intersectsViewport(86, 48, 124, 57, 100, 80));
        assertFalse(StarmapChart.intersectsViewport(-40, -12, -2, -3, 100, 80));
    }

    @Test
    void cullingAgreesWithTheTexturedQuadAtDifferentViewportSizes() {
        var random = new Random(3841);
        var edge = new StarmapEdge();
        for (int i = 0; i < 10000; i++) {
            int width = 1 + random.nextInt(240), height = 1 + random.nextInt(240);
            double ax = random.nextDouble(-250, 450), ay = random.nextDouble(-250, 450);
            double bx = random.nextDouble(-250, 450), by = random.nextDouble(-250, 450);
            double length = Math.hypot(bx - ax, by - ay);
            double a = random.nextDouble(25), b = random.nextDouble(25);
            double tx = (bx - ax) / length, ty = (by - ay) / length;
            double x1 = ax + a * tx, y1 = ay + a * ty, x2 = bx - b * tx, y2 = by - b * ty;
            var quad = new Path2D.Double();
            quad.moveTo(x1 - 2 * ty, y1 + 2 * tx);
            quad.lineTo(x2 - 2 * ty, y2 + 2 * tx);
            quad.lineTo(x2 + 2 * ty, y2 - 2 * tx);
            quad.lineTo(x1 + 2 * ty, y1 - 2 * tx);
            quad.closePath();
            boolean endpoint = Math.hypot(ax - Math.clamp(ax, 0, width), ay - Math.clamp(ay, 0, height)) <= a
                || Math.hypot(bx - Math.clamp(bx, 0, width), by - Math.clamp(by, 0, height)) <= b;
            assertEquals(endpoint && length > a + b && quad.intersects(0, 0, width, height),
                edge.clip(ax, ay, bx, by, a, b, width, height));
        }
    }
}

package ae2.client.gui.starmap;

import org.junit.jupiter.api.Test;

import java.awt.Rectangle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapViewportTest {
    @Test
    void chartAndPointerKeepTheirPhysicalSizeAtEveryGuiScale() {
        for (int[] size : new int[][] {{1920, 1080}, {3440, 1440}, {801, 1079}}) {
            int width = size[0], height = size[1];
            double scale = Math.min(width / 1536.0, height / 864.0);
            for (int factor = 1; factor <= 4; factor++) {
                var viewport = new StarmapViewport(width, height, factor);
                assertEquals(scale, viewport.renderScale() * factor, 1e-10);
                assertEquals((int) Math.ceil(width / scale), viewport.width());
                assertEquals((int) Math.ceil(height / scale), viewport.height());
                assertEquals(0, viewport.mouseY(height - 1));
                assertEquals(0, viewport.mouseX(0));
                assertEquals(width - 1, viewport.mouseX(width - 1) * scale, 1e-10);
                assertEquals(height - 1, viewport.mouseY(0) * scale, 1e-10);
                assertEquals(viewport.mouseX(503), viewport.fromGui(503.0 / factor), 1e-10);
            }
        }
    }

    @Test
    void exclusionsContainEveryRenderedSlotPixelAndScissorsClipToTheDisplay() {
        var slot = new Rectangle(143, 187, 36, 36);
        for (int factor = 1; factor <= 4; factor++) {
            var viewport = new StarmapViewport(1920, 1080, factor);
            // Physical bounds before rounding are [178.75, 223.75) x [233.75, 278.75).
            assertEquals(new Rectangle(178, 801, 46, 46), viewport.scissorBounds(slot));
            var exclusion = viewport.guiBounds(slot);
            assertTrue(exclusion.contains(178.75 / factor, 233.75 / factor));
            assertTrue(exclusion.contains(223.749 / factor, 278.749 / factor));
            assertEquals(new Rectangle(0, 1040, 40, 40), viewport.scissorBounds(new Rectangle(-4, -4, 36, 36)));
            assertTrue(viewport.scissorBounds(new Rectangle(1600, 1000, 36, 36)).isEmpty());
            assertTrue(viewport.guiBounds(new Rectangle(17, 19, 0, 0)).isEmpty());
        }
    }
}

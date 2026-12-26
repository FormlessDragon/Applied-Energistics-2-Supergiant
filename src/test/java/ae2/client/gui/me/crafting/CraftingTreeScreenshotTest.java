package ae2.client.gui.me.crafting;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CraftingTreeScreenshotTest {
    @Test
    void pngPreservesEveryArgbBitAcrossMixedTilesAndPartialEdges() throws IOException {
        var image = new CraftingTreeScreenshot(1050, 515, 512);
        int[] expected = new int[1050 * 515];
        for (int y = 0; y < 515; y += 512) {
            for (int x = 0; x < 1050; x += 512) {
                int w = Math.min(512, 1050 - x);
                int h = Math.min(512, 515 - y);
                int[] tile = new int[w * h];
                int colors = y > 0 ? 1 : x == 0 ? 256 : x == 512 ? 65536 : tile.length;
                for (int i = 0; i < tile.length; i++) {
                    int color = (i % colors) * 0x01030507 + x + y;
                    tile[i] = color;
                    expected[(y + i / w) * 1050 + x + i % w] = color;
                }
                image.addTile(x, y, tile);
            }
        }
        assertTrue(image.storedBytes() < expected.length * 3L);
        var png = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image.image(), "png", png));
        var decoded = ImageIO.read(new ByteArrayInputStream(png.toByteArray()));
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], decoded.getRGB(i % 1050, i / 1050));
        }
    }

    @Test
    void acceptsReportedDimensionsAndChecksCanvasBeforeAllocation() {
        var image = new CraftingTreeScreenshot(7470, 2620, 2045);
        assertEquals(7470 * 2620, image.getSize());
        assertThrows(IllegalArgumentException.class, () -> new CraftingTreeScreenshot(Long.MAX_VALUE, 3, 2048));
        assertThrows(IllegalArgumentException.class, () -> new CraftingTreeScreenshot(16384, 16385, 2048));
    }
}

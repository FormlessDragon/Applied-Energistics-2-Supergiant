package ae2.client.gui.starmap;

import ae2.client.gui.style.Blitter;

import java.awt.Rectangle;

/** Nine-sliced chart controls. Each state occupies one 16-pixel column of the resource-pack atlas. */
final class StarmapChromeSkin {
    private static final int TILE = 16;
    private static final int BORDER = 3;

    private StarmapChromeSkin() {
    }

    static void panel(Rectangle bounds) {
        Surface.PANEL.draw(bounds);
    }

    static void field(Rectangle bounds, boolean focused) {
        (focused ? Surface.FOCUSED_FIELD : Surface.FIELD).draw(bounds);
    }

    private enum Surface {
        PANEL(0), FIELD(5), FOCUSED_FIELD(6);

        private final Blitter[][] slices = new Blitter[3][3];

        Surface(int column) {
            var atlas = Blitter.texture("guis/starmap/controls.png", 128, 16);
            int v = 0;
            for (int row = 0; row < 3; row++) {
                int h = row == 1 ? TILE - 2 * BORDER : BORDER;
                int u = column * TILE;
                for (int col = 0; col < 3; col++) {
                    int w = col == 1 ? TILE - 2 * BORDER : BORDER;
                    slices[row][col] = atlas.copy().src(u, v, w, h);
                    u += w;
                }
                v += h;
            }
        }

        void draw(Rectangle bounds) {
            if (bounds.isEmpty()) return;
            int borderX = Math.min(BORDER, bounds.width / 2);
            int borderY = Math.min(BORDER, bounds.height / 2);
            int y = bounds.y;
            for (int row = 0; row < 3; row++) {
                int h = row == 1 ? bounds.height - 2 * borderY : borderY;
                int x = bounds.x;
                for (int col = 0; col < 3; col++) {
                    int w = col == 1 ? bounds.width - 2 * borderX : borderX;
                    if (w > 0 && h > 0) slices[row][col].dest(x, y, w, h).blit();
                    x += w;
                }
                y += h;
            }
        }
    }
}

package ae2.client.gui.starmap;

import ae2.client.gui.style.Blitter;

import java.awt.Rectangle;

final class StarmapChromeSkin {
    private static final int TILE = 16;
    private static final int BORDER = 3;

    private static final Blitter[][] slices = new Blitter[3][3];

    static {
        var atlas = Blitter.texture("guis/starmap/controls.png", 128, 16);
        int v = 0;
        for (int row = 0; row < 3; row++) {
            int h = row == 1 ? TILE - 2 * BORDER : BORDER;
            int u = 0;
            for (int col = 0; col < 3; col++) {
                int w = col == 1 ? TILE - 2 * BORDER : BORDER;
                slices[row][col] = atlas.copy().src(u, v, w, h);
                u += w;
            }
            v += h;
        }
    }

    static void panel(Rectangle bounds) {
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

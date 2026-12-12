/*
 * This file is part of Applied Energistics 2.
 * Copyright (c) 2021, TeamAppliedEnergistics, All rights reserved.
 *
 * Applied Energistics 2 is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Applied Energistics 2 is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Applied Energistics 2.  If not, see <http://www.gnu.org/licenses/lgpl>.
 */

package ae2.client.gui.style;

import net.minecraft.client.renderer.BufferBuilder;

public final class BackgroundGenerator {
    private static final int BORDER = 4;
    private static final int SIZE = 256;
    private static final int TILED_SIZE = SIZE - 2 * BORDER;
    private static final Blitter BACKGROUND = Blitter.texture("guis/background.png", SIZE, SIZE);

    private BackgroundGenerator() {
    }

    public static void draw(int width, int height, int x, int y) {
        if (width < 2 * BORDER || height < 2 * BORDER) {
            return;
        }
        var buffer = BACKGROUND.beginBatch();
        appendTiles(buffer, width, height, x, y);
        Blitter.endBatch();
    }

    static void appendTiles(BufferBuilder buffer, int width, int height, int x, int y) {
        int bottom = y + height - BORDER;
        appendRow(buffer, x, y, width, 0, BORDER);
        for (int top = y + BORDER; top < bottom; top += TILED_SIZE) {
            appendRow(buffer, x, top, width, BORDER, Math.min(TILED_SIZE, bottom - top));
        }
        appendRow(buffer, x, bottom, width, SIZE - BORDER, BORDER);
    }

    private static void appendRow(BufferBuilder buffer, int x, int y, int width, int v, int height) {
        int right = x + width - BORDER;
        BACKGROUND.src(0, v, BORDER, height).dest(x, y).appendTo(buffer);
        for (int left = x + BORDER; left < right; left += TILED_SIZE) {
            BACKGROUND.src(BORDER, v, Math.min(TILED_SIZE, right - left), height).dest(left, y).appendTo(buffer);
        }
        BACKGROUND.src(SIZE - BORDER, v, BORDER, height).dest(right, y).appendTo(buffer);
    }
}

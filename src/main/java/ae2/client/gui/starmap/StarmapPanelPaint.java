package ae2.client.gui.starmap;

import ae2.client.gui.Icon;
import ae2.client.gui.style.BackgroundGenerator;
import ae2.client.gui.style.Blitter;
import ae2.client.gui.widgets.AE2Button;
import net.minecraft.client.Minecraft;

/** Editor widgets are drawn in the same 16-pixel item coordinates as the pattern encoding terminal. */
final class StarmapPanelPaint {
    private static final Blitter CRAFTING = Blitter.texture("guis/pattern_modes.png").src(0, 0, 124, 66);
    private static final Blitter PROCESSING = Blitter.texture("guis/pattern_modes.png").src(0, 70, 124, 66);
    private static final Blitter TEXT_FIELD = Blitter.texture("guis/text_field.png", 128, 128);
    private static final int HANDLE_HEIGHT = 15;
    private static final Blitter HANDLE = Blitter.texture("guis/sprites/small_scroller.png", 7, HANDLE_HEIGHT)
        .src(0, 0, 7, HANDLE_HEIGHT);
    private static final Blitter DISABLED_HANDLE = Blitter.texture("guis/sprites/small_scroller_disabled.png",
        7, HANDLE_HEIGHT).src(0, 0, 7, HANDLE_HEIGHT);

    private StarmapPanelPaint() {
    }

    static void frame(int x, int y, int w, int h) {
        BackgroundGenerator.draw(w, h, x, y);
    }

    static void button(String label, int x, int y, int w, int h, boolean enabled, boolean hover) {
        AE2Button.renderButtonBackground(x, y, w, h, enabled, enabled && hover);
        var font = Minecraft.getMinecraft().fontRenderer;
        String text = font.trimStringToWidth(label, Math.max(0, w - 4));
        int color = !enabled ? 0x413f54 : hover ? 0x517497 : 0xf2f2f2;
        int baseline = y + (h - font.FONT_HEIGHT) / 2 + (enabled ? (hover ? 1 : 0) : 2);
        font.drawString(text, x + (w - font.getStringWidth(text)) / 2, baseline, color);
    }

    static void icon(Icon icon, int x, int y, int w, int h) {
        icon.getBlitter().dest(x, y, w, h).blit();
    }

    @SuppressWarnings("SameParameterValue")
    static void board(boolean crafting, int x, int y) {
        (crafting ? CRAFTING : PROCESSING).dest(x, y).blit();
    }

    @SuppressWarnings("SameParameterValue")
    static void field(int x, int y, int w, int h, boolean focus) {
        int v = focus ? 24 : 0;
        TEXT_FIELD.src(0, v, 1, 12).dest(x, y, 1, h).blit();
        TEXT_FIELD.src(1, v, 126, 12).dest(x + 1, y, w - 2, h).blit();
        TEXT_FIELD.src(127, v, 1, 12).dest(x + w - 1, y, 1, h).blit();
    }

    @SuppressWarnings("SameParameterValue")
    static void scrollbar(int x, int y, int h, int row, int maxRow) {
        int travel = Math.max(0, h - HANDLE_HEIGHT);
        int offset = maxRow <= 0 ? 0 : Math.clamp(row, 0, maxRow) * travel / maxRow;
        (maxRow <= 0 ? DISABLED_HANDLE : HANDLE).dest(x, y + offset).blit();
    }
}

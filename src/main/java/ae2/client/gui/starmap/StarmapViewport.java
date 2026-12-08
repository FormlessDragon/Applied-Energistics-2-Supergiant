package ae2.client.gui.starmap;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ScaledResolution;

import java.awt.Rectangle;

/**
 * Converts between the full-screen chart, Minecraft's scaled GUI, and raw framebuffer pixels.
 */
public final class StarmapViewport {
    static final float PANEL_SCALE = 2.2f;
    private final int displayWidth;
    private final int displayHeight;
    private final double pixelScale;
    private final double renderScale;
    StarmapViewport(int displayWidth, int displayHeight, int guiScaleFactor) {
        this.displayWidth = Math.max(1, displayWidth);
        this.displayHeight = Math.max(1, displayHeight);
        this.pixelScale = Math.min(this.displayWidth / 1536.0, this.displayHeight / 864.0);
        this.renderScale = pixelScale / guiScaleFactor;
    }

    static int panelCoordinate(int virtualOffset) {
        return (int) Math.floor(virtualOffset / (double) PANEL_SCALE);
    }

    static Rectangle panelBounds(int left, int top, Rectangle nativeBounds) {
        var result = scaleBounds(nativeBounds, PANEL_SCALE);
        result.translate(left, top);
        return result;
    }

    public static StarmapViewport from(Minecraft minecraft) {
        return new StarmapViewport(minecraft.displayWidth, minecraft.displayHeight,
            new ScaledResolution(minecraft).getScaleFactor());
    }

    private static Rectangle scaleBounds(Rectangle bounds, double scale) {
        int x = (int) Math.floor(bounds.x * scale);
        int y = (int) Math.floor(bounds.y * scale);
        int right = (int) Math.ceil(bounds.getMaxX() * scale);
        int bottom = (int) Math.ceil(bounds.getMaxY() * scale);
        return new Rectangle(x, y, bounds.width <= 0 ? 0 : right - x, bounds.height <= 0 ? 0 : bottom - y);
    }

    public int width() {
        return (int) Math.ceil(displayWidth / pixelScale);
    }

    public int height() {
        return (int) Math.ceil(displayHeight / pixelScale);
    }

    public double pixelScale() {
        return pixelScale;
    }

    /**
     * Multiply the GUI model-view matrix by this value before drawing virtual geometry or text.
     */
    public double renderScale() {
        return renderScale;
    }

    public double mouseX(int rawX) {
        return rawX / pixelScale;
    }

    public double mouseY(int rawY) {
        return (displayHeight - 1 - rawY) / pixelScale;
    }

    public double fromGui(double coordinate) {
        return coordinate / renderScale;
    }

    /**
     * Round outwards so the last pixel of a slot or tab also belongs to its JEI exclusion.
     */
    public Rectangle guiBounds(Rectangle virtualBounds) {
        return scaleBounds(virtualBounds, renderScale);
    }

    /**
     * Returns the clipped lower-left-origin box expected by glScissor.
     */
    public Rectangle scissorBounds(Rectangle virtualBounds) {
        Rectangle pixels = scaleBounds(virtualBounds, pixelScale);
        int left = Math.clamp(pixels.x, 0, displayWidth);
        int right = Math.clamp(pixels.x + pixels.width, left, displayWidth);
        int top = Math.clamp(pixels.y, 0, displayHeight);
        int bottom = Math.clamp(pixels.y + pixels.height, top, displayHeight);
        return new Rectangle(left, displayHeight - bottom, right - left, bottom - top);
    }
}

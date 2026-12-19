package ae2.client.gui;

import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import org.lwjgl.opengl.GL11;

/**
 * Shared GUI depth budget. Leave room for Forge listeners that add their own item-model depth.
 */
public final class GuiRenderLayers {
    public static final float REPOSITORY_ITEM = 40;
    public static final float ITEM_AMOUNT = 40;
    public static final float REPOSITORY_AMOUNT = 60;
    public static final float BUTTON_BADGE = 80;
    public static final float FLOATING_WINDOW = 100;
    public static final float SEARCH_ASSIST = 120;
    public static final float CONFIRMATION = 140;
    public static final float TOOLTIP = 200;
    public static final float TOOLTIP_IMAGE = 400;
    public static final float TOOLTIP_IMAGE_TEXT = 560;

    /** Item models can project past the next window. Isolate its depth without erasing the GUI underneath. */
    public static void beginGuiLayer() {
        GlStateManager.depthMask(true);
        GlStateManager.depthFunc(GL11.GL_LEQUAL);
        GlStateManager.clear(GL11.GL_DEPTH_BUFFER_BIT);
        GlStateManager.disableDepth();
        RenderHelper.disableStandardItemLighting();
        GlStateManager.color(1, 1, 1, 1);
    }

    private GuiRenderLayers() {
    }
}

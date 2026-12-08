package ae2.client.gui.starmap;

import ae2.client.gui.style.Blitter;
import ae2.core.AppEng;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.GL11;

/**
 * Resource-pack artwork for the starmap. Coordinates are in the screen's virtual canvas.
 */
public final class StarmapSprites {
    private static final String DIRECTORY = "guis/starmap/";
    private static final Blitter SKY = Blitter.texture(DIRECTORY + "sky.png", 512, 512);
    private static final ResourceLocation MARKERS = AppEng.makeId("textures/" + DIRECTORY + "markers.png");
    private static final ResourceLocation LINKS = AppEng.makeId("textures/" + DIRECTORY + "links.png");

    private StarmapSprites() {
    }

    public static void background(int width, int height) {
        SKY.src(0, 0, width, height).dest(0, 0, width, height).blit();
    }

    public static void drawEdges(Runnable draw) {
        drawBatch(LINKS, draw);
    }

    public static void drawMarkers(Runnable draw) {
        drawBatch(MARKERS, draw);
    }

    private static void drawBatch(ResourceLocation texture, Runnable draw) {
        Minecraft.getMinecraft().getTextureManager().bindTexture(texture);
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ZERO);
        GlStateManager.color(1, 1, 1, 1);
        Tessellator.getInstance().getBuffer().begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR);
        try {
            draw.run();
        } finally {
            Tessellator.getInstance().draw();
        }
    }

    public static void node(float cx, float cy, float diameter, int kind, float opacity, boolean highlighted) {
        marker(cx, cy, diameter, kind, highlighted ? 1 : 0, opacity);
    }

    public static void star(float cx, float cy, float diameter, int kind, float opacity, boolean highlighted) {
        marker(cx, cy, diameter, kind, highlighted ? 3 : 2, opacity);
    }

    static void searchMatch(float cx, float cy, float diameter, boolean current) {
        node(cx, cy, diameter, 0, current ? 1 : .65f, true);
        node(cx, cy, diameter * .94f, 0, 1, true);
        node(cx, cy, diameter * .88f, 0, 1, true);
    }

    private static void marker(float cx, float cy, float diameter, int column, int row, float opacity) {
        int alpha = Math.clamp(Math.round(opacity * 255), 0, 255);
        if (alpha == 0 || diameter <= 0) return;
        var buffer = Tessellator.getInstance().getBuffer();
        float half = diameter * .5f;
        boolean inactive = column == StarmapChart.INACTIVE;
        float u = (inactive ? 1 : column) * .25f;
        int green = inactive ? 74 : 255;
        int blue = inactive ? 68 : 255;
        float v = row * .25f;
        vertex(buffer, cx - half, cy + half, u, v + .25f, alpha, green, blue);
        vertex(buffer, cx + half, cy + half, u + .25f, v + .25f, alpha, green, blue);
        vertex(buffer, cx + half, cy - half, u + .25f, v, alpha, green, blue);
        vertex(buffer, cx - half, cy - half, u, v, alpha, green, blue);
    }

    static void edge(StarmapEdge edge, boolean draft, boolean highlighted, float opacity) {
        var buffer = Tessellator.getInstance().getBuffer();
        float v = (draft ? .5f : 0) + (highlighted ? .25f : 0);
        int alpha = Math.round(255 * opacity);
        vertex(buffer, edge.x1 + edge.nx, edge.y1 + edge.ny, edge.u1, v + .25f, alpha);
        vertex(buffer, edge.x2 + edge.nx, edge.y2 + edge.ny, edge.u2, v + .25f, alpha);
        vertex(buffer, edge.x2 - edge.nx, edge.y2 - edge.ny, edge.u2, v, alpha);
        vertex(buffer, edge.x1 - edge.nx, edge.y1 - edge.ny, edge.u1, v, alpha);
    }

    private static void vertex(BufferBuilder buffer, float x, float y, float u, float v, int alpha) {
        vertex(buffer, x, y, u, v, alpha, 255, 255);
    }

    private static void vertex(BufferBuilder buffer, float x, float y, float u, float v, int alpha, int green, int blue) {
        buffer.pos(x, y, 0).tex(u, v).color(255, green, blue, alpha).endVertex();
    }
}

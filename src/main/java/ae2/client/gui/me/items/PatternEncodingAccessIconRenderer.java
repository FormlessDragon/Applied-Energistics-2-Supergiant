package ae2.client.gui.me.items;

import ae2.api.client.AEKeyRendering;
import ae2.api.client.WirelessTerminalIconRenderer;
import ae2.api.stacks.AEItemKey;
import ae2.core.definitions.AEBlocks;
import ae2.core.definitions.AEItems;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.DoubleBuffer;

public final class PatternEncodingAccessIconRenderer implements WirelessTerminalIconRenderer {
    public static final WirelessTerminalIconRenderer INSTANCE = new PatternEncodingAccessIconRenderer();

    private static final int SIZE = 16;
    private static final int CLIP_PLANE = GL11.GL_CLIP_PLANE5;
    private static final float DASH_LENGTH_X = 2.25F;
    private static final float DASH_STEP_X = 4.0F;
    private static final float DIVIDER_OFFSET = 0.27F;

    private final AEItemKey blankPattern = AEItemKey.of(AEItems.BLANK_PATTERN.item());
    private final AEItemKey patternProvider = AEItemKey.of(AEBlocks.PATTERN_PROVIDER.item());
    private final DoubleBuffer clipEquation = BufferUtils.createDoubleBuffer(4);

    private PatternEncodingAccessIconRenderer() {
    }

    @Override
    public void run(Minecraft minecraft, int width, int height, float partialTicks, boolean hovered, boolean enabled) {
        GlStateManager.pushMatrix();
        try {
            GlStateManager.scale(width / (float) SIZE, height / (float) SIZE, 1.0F);
            drawClippedItems(minecraft);
            drawDivider();
        } finally {
            GlStateManager.popMatrix();
        }
    }

    private void drawClippedItems(Minecraft minecraft) {
        GL11.glPushAttrib(GL11.GL_TRANSFORM_BIT);
        try {
            GL11.glEnable(CLIP_PLANE);
            // The plane is fixed in GUI coordinates while the item renderer transforms each model.
            setClipPlane(-1, SIZE);
            AEKeyRendering.drawInGui(minecraft, 0, 0, this.blankPattern);
            setClipPlane(1, -SIZE);
            AEKeyRendering.drawInGui(minecraft, 0, 0, this.patternProvider);
        } finally {
            GL11.glPopAttrib();
        }
    }

    private void setClipPlane(double slope, double offset) {
        this.clipEquation.put(0, slope);
        this.clipEquation.put(1, slope);
        this.clipEquation.put(2, 0.0);
        this.clipEquation.put(3, offset);
        GL11.glClipPlane(CLIP_PLANE, this.clipEquation);
    }

    private static void drawDivider() {
        var tessellator = Tessellator.getInstance();
        var buffer = tessellator.getBuffer();
        GlStateManager.disableTexture2D();
        try {
            buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            for (float x = 1; x < SIZE - 1; x += DASH_STEP_X) {
                float endX = Math.min(x + DASH_LENGTH_X, SIZE - 1);
                float y = SIZE - x;
                float endY = SIZE - endX;
                float d = DIVIDER_OFFSET;
                buffer.pos(x + d, y + d, 0).color(45, 39, 53, 255).endVertex();
                buffer.pos(endX + d, endY + d, 0).color(45, 39, 53, 255).endVertex();
                buffer.pos(endX - d, endY - d, 0).color(45, 39, 53, 255).endVertex();
                buffer.pos(x - d, y - d, 0).color(45, 39, 53, 255).endVertex();
            }
            tessellator.draw();
        } finally {
            GlStateManager.enableTexture2D();
        }
    }
}

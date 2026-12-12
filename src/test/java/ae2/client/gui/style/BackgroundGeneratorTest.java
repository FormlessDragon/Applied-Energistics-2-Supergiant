package ae2.client.gui.style;

import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.ResourceLocation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lwjgl.opengl.GL11;

import java.awt.Rectangle;

import static org.junit.jupiter.api.Assertions.assertEquals;

class BackgroundGeneratorTest {
    @Test
    void changingEitherBlitterDoesNotModifyTheOther() {
        var source = Blitter.texture(new ResourceLocation("ae2", "test")).src(1, 2, 3, 4).dest(5, 6);
        var copy = source.copy();
        copy.srcWidth(7).srcHeight(8).dest(9, 10);
        assertEquals(new Rectangle(5, 6, 3, 4), source.getDestRect());
        source.src(11, 12, 13, 14).dest(15, 16);
        assertEquals(1, copy.getSrcX());
        assertEquals(2, copy.getSrcY());
        assertEquals(new Rectangle(9, 10, 7, 8), copy.getDestRect());
    }

    @ParameterizedTest
    @CsvSource({"8, 8, 4", "58, 49, 9", "256, 256, 9", "257, 257, 16", "610, 302, 20"})
    void batchedTilesKeepBordersAndRepeatWithoutStretch(int width, int height, int quads) {
        var buffer = new BufferBuilder(4096);
        var format = DefaultVertexFormats.POSITION_TEX_COLOR;
        buffer.begin(GL11.GL_QUADS, format);
        BackgroundGenerator.appendTiles(buffer, width, height, -12, 25);
        buffer.finishDrawing();
        assertEquals(4 * quads, buffer.getVertexCount());
        var data = buffer.getByteBuffer();
        int stride = format.getSize();
        int area = 0;
        for (int i = 0; i < quads; i++) {
            int bottomLeft = 4 * i * stride;
            int topRight = bottomLeft + 2 * stride;
            int x = (int) data.getFloat(bottomLeft) + 12;
            int y = (int) data.getFloat(topRight + 4) - 25;
            int w = (int) data.getFloat(topRight) + 12 - x;
            int h = (int) data.getFloat(bottomLeft + 4) - 25 - y;
            int u = x == 0 ? 0 : x == width - 4 ? 252 : 4;
            int v = y == 0 ? 0 : y == height - 4 ? 252 : 4;
            assertEquals(u, data.getFloat(bottomLeft + 12) * 256);
            assertEquals(v, data.getFloat(topRight + 16) * 256);
            assertEquals(u + w, data.getFloat(topRight + 12) * 256);
            assertEquals(v + h, data.getFloat(bottomLeft + 16) * 256);
            area += w * h;
        }
        assertEquals(width * height, area);
    }
}

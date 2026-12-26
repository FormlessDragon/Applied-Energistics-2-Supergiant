package ae2.client.render.bloom;

import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;

final class BloomFramebuffer {

    private final int framebuffer = GL30.glGenFramebuffers();
    private final int texture = GL11.glGenTextures();
    private int width;
    private int height;

    void resize(int width, int height) {
        if (this.width == width && this.height == height) {
            return;
        }

        bindTexture();
        // Alpha carries window-space depth. Normalized RGBA would round it enough to defeat occlusion.
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_RGBA32F, width, height, 0, GL11.GL_RGBA, GL11.GL_FLOAT,
            (ByteBuffer) null);
        GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GlStateManager.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);

        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, this.framebuffer);
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D,
            this.texture, 0);
        if (GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("Incomplete beam bloom color framebuffer");
        }
        this.width = width;
        this.height = height;
    }

    void bind() {
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, this.framebuffer);
        GlStateManager.viewport(0, 0, this.width, this.height);
    }

    void bindTexture() {
        GlStateManager.bindTexture(this.texture);
    }

    int width() {
        return this.width;
    }

    int height() {
        return this.height;
    }

    void delete() {
        GL30.glDeleteFramebuffers(this.framebuffer);
        GlStateManager.deleteTexture(this.texture);
    }
}

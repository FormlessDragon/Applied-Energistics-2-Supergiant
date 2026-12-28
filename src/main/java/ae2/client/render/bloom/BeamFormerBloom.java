package ae2.client.render.bloom;

import ae2.client.render.BeamFormerRenderer;
import ae2.client.render.GlowRenderer.GlowColor;
import ae2.core.AELog;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

@SideOnly(Side.CLIENT)
public final class BeamFormerBloom {

    public static final BeamFormerBloom INSTANCE = new BeamFormerBloom();

    private static final String HIGHLIGHT_VERTEX = """
        #version 120

        varying vec3 beamColor;

        void main() {
            beamColor = gl_Color.rgb;
            gl_Position = ftransform();
        }
        """;
    static final String HIGHLIGHT_FRAGMENT = """
        #version 120

        varying vec3 beamColor;

        void main() {
            gl_FragColor = vec4(beamColor, gl_FragCoord.z);
        }
        """;
    // Keep raw window depth, including reversed Z. Negative alpha can be discarded even when
    // alpha testing is disabled by a core-profile compatibility layer. Black contributes no light.
    private static final String BLOOM_DEPTH = """
        uniform bool reverseDepth;

        vec4 emptyBloom() {
            return vec4(0.0, 0.0, 0.0, reverseDepth ? 1.0 : 0.0);
        }

        float farthestDepth(float a, float b) {
            return reverseDepth ? min(a, b) : max(a, b);
        }
        """;
    static final String BLUR_FRAGMENT = """
        #version 120
        """ + BLOOM_DEPTH + """

        varying vec2 textureCoords;
        uniform sampler2D sourceTexture;
        uniform vec2 texelStep;
        uniform bool downsample;

        void accumulate(inout vec4 result, vec2 offset, float weight) {
            vec4 sampleColor = texture2D(sourceTexture, textureCoords + offset * texelStep);
            result.rgb += sampleColor.rgb * weight;
            // Keep the farthest contributor so the blurred light cannot move in front of an occluder.
            result.a = farthestDepth(result.a, sampleColor.a);
        }
        
        void main() {
            vec4 color = emptyBloom();
            if (downsample) {
                for (int y = 0; y < 4; y++) {
                    for (int x = 0; x < 4; x++) {
                        accumulate(color, vec2(float(x), float(y)) - vec2(1.5), 0.0625);
                    }
                }
            } else {
                accumulate(color, vec2(0.0), 0.227027);
                accumulate(color, vec2(1.0), 0.194595);
                accumulate(color, vec2(-1.0), 0.194595);
                accumulate(color, vec2(2.0), 0.121622);
                accumulate(color, vec2(-2.0), 0.121622);
                accumulate(color, vec2(3.0), 0.054054);
                accumulate(color, vec2(-3.0), 0.054054);
                accumulate(color, vec2(4.0), 0.016216);
                accumulate(color, vec2(-4.0), 0.016216);
            }
            gl_FragColor = color;
        }
        """;
    static final String ADD_FRAGMENT = """
        #version 120
        """ + BLOOM_DEPTH + """

        varying vec2 textureCoords;
        uniform sampler2D sourceTexture;
        uniform vec2 sourceSize;
        uniform float intensity;

        void accumulate(inout vec4 color, vec2 pixel, float weight) {
            if (weight > 0.0) {
                vec4 sampleColor = texture2D(sourceTexture, (pixel + 0.5) / sourceSize);
                color.rgb += sampleColor.rgb * weight;
                color.a = farthestDepth(color.a, sampleColor.a);
            }
        }
        
        void main() {
            vec2 samplePos = textureCoords * sourceSize - 0.5;
            vec2 pixel = floor(samplePos);
            vec2 fraction = fract(samplePos);
            vec4 color = emptyBloom();
            accumulate(color, pixel, (1.0 - fraction.x) * (1.0 - fraction.y));
            accumulate(color, pixel + vec2(1.0, 0.0), fraction.x * (1.0 - fraction.y));
            accumulate(color, pixel + vec2(0.0, 1.0), (1.0 - fraction.x) * fraction.y);
            accumulate(color, pixel + vec2(1.0, 1.0), fraction.x * fraction.y);
            if (max(color.r, max(color.g, color.b)) <= 0.0) {
                discard;
            }
            gl_FragDepth = color.a;
            gl_FragColor = vec4(color.rgb * intensity, 0.0);
        }
        """;
    private static final int MAX_POOLED_COMMANDS = 256;
    private static final int INITIAL_COMMAND_CAPACITY = 32;
    private static final int DOWNSAMPLE = 4;
    private static final int BLUR_PASSES = 3;
    private static final float BLOOM_INTENSITY = 2.35F;
    private static final double BLOOM_SOURCE_RADIUS_SCALE = 1.15D;
    private static final ObjectList<BeamCommand> COMMANDS = new ObjectArrayList<>(INITIAL_COMMAND_CAPACITY);
    private static final ObjectList<BeamCommand> COMMAND_POOL = new ObjectArrayList<>(MAX_POOLED_COMMANDS);
    private static final IntBuffer VIEWPORT = BufferUtils.createIntBuffer(4);
    private static final FloatBuffer COLOR = BufferUtils.createFloatBuffer(4);
    private static final ByteBuffer COLOR_MASK = BufferUtils.createByteBuffer(4);
    private static final FloatBuffer CLEAR_COLOR = BufferUtils.createFloatBuffer(4);

    private BloomFramebuffer highlight;
    private BloomFramebuffer blurA;
    private BloomFramebuffer blurB;
    private BloomShader highlightShader;
    private BloomShader blurShader;
    private BloomShader addShader;
    private boolean bloomUnavailable;

    private BeamFormerBloom() {
    }

    public static void queue(double startX, double startY, double startZ, double endX, double endY, double endZ,
                             EnumFacing direction, double radius, GlowColor color) {
        if (compareEndpoints(startX, startY, startZ, endX, endY, endZ) > 0) {
            return;
        }
        BeamCommand command = COMMAND_POOL.isEmpty() ? new BeamCommand() : COMMAND_POOL.remove(COMMAND_POOL.size() - 1);
        command.set(startX, startY, startZ, endX, endY, endZ, direction, radius, color);
        COMMANDS.add(command);
    }

    private static void recycleCommands() {
        for (BeamCommand command : COMMANDS) {
            command.clear();
            if (COMMAND_POOL.size() < MAX_POOLED_COMMANDS) {
                COMMAND_POOL.add(command);
            }
        }
        COMMANDS.clear();
    }

    private static int compareEndpoints(double startX, double startY, double startZ, double endX, double endY,
                                        double endZ) {
        int compare = Double.compare(startX, endX);
        if (compare != 0) {
            return compare;
        }
        compare = Double.compare(startY, endY);
        if (compare != 0) {
            return compare;
        }
        return Double.compare(startZ, endZ);
    }

    private static void setLighting(boolean enabled) {
        if (enabled) {
            GlStateManager.enableLighting();
        } else {
            GlStateManager.disableLighting();
        }
    }

    private static void setFog(boolean enabled) {
        if (enabled) {
            GlStateManager.enableFog();
        } else {
            GlStateManager.disableFog();
        }
    }

    private static void setTexture2d(boolean enabled) {
        if (enabled) {
            GlStateManager.enableTexture2D();
        } else {
            GlStateManager.disableTexture2D();
        }
    }

    private static void setDepthTest(boolean enabled) {
        if (enabled) {
            GlStateManager.enableDepth();
        } else {
            GlStateManager.disableDepth();
        }
    }

    private static void setBlend(boolean enabled) {
        if (enabled) {
            GlStateManager.enableBlend();
        } else {
            GlStateManager.disableBlend();
        }
    }

    private static void setCull(boolean enabled) {
        if (enabled) {
            GlStateManager.enableCull();
        } else {
            GlStateManager.disableCull();
        }
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void renderWorldLast(RenderWorldLastEvent event) {
        if (COMMANDS.isEmpty()) {
            return;
        }

        try {
            Minecraft minecraft = Minecraft.getMinecraft();
            if (minecraft.player == null || minecraft.world == null || GL11.glGetInteger(GL11.GL_DEPTH_BITS) == 0) {
                return;
            }

            RenderState state = RenderState.capture();
            try {
                GlStateManager.setActiveTexture(GL13.GL_TEXTURE0);
                GlStateManager.matrixMode(GL11.GL_MODELVIEW);
                GlStateManager.enableDepth();
                boolean reverseDepth = state.depthFunc == GL11.GL_GREATER || state.depthFunc == GL11.GL_GEQUAL;
                GlStateManager.depthFunc(reverseDepth ? GL11.GL_GEQUAL : GL11.GL_LEQUAL);
                GlStateManager.depthMask(false);
                GlStateManager.disableBlend();
                GlStateManager.disableCull();
                drawBeams(minecraft, 1.0D);

                if (!this.bloomUnavailable && BloomShader.isSupported() && GL.getCapabilities().OpenGL30
                    && GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM) == 0) {
                    renderBloom(minecraft, reverseDepth);
                }
            } catch (RuntimeException ignored) {
            } finally {
                state.restore();
            }
        } finally {
            recycleCommands();
        }
    }

    private void drawBeams(Minecraft minecraft, double radiusScale) {
        double camX = minecraft.getRenderManager().viewerPosX;
        double camY = minecraft.getRenderManager().viewerPosY;
        double camZ = minecraft.getRenderManager().viewerPosZ;

        GlStateManager.pushMatrix();
        try {
            GlStateManager.translate(-camX, -camY, -camZ);
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.disableLighting();
            GlStateManager.disableFog();
            GlStateManager.disableTexture2D();
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240.0F, 240.0F);

            Tessellator tessellator = Tessellator.getInstance();
            BufferBuilder buffer = tessellator.getBuffer();
            buffer.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            for (BeamCommand command : COMMANDS) {
                BeamFormerRenderer.renderBeam(buffer, command.startX, command.startY, command.startZ, command.endX,
                    command.endY, command.endZ, command.direction, command.radius * radiusScale, command.color);
            }
            tessellator.draw();
        } finally {
            GlStateManager.popMatrix();
        }
    }

    private void renderBloom(Minecraft minecraft, boolean reverseDepth) {
        SceneTarget scene = SceneTarget.capture();
        if (scene == null) {
            return;
        }

        try {
            GlStateManager.disableAlpha();
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            GL30.glColorMaski(0, true, true, true, true);
            ensureResources(scene.width, scene.height);
            this.highlight.bind();
            try {
                // Borrow scene depth read-only. Clearing the highlight must leave the shared image intact.
                scene.depth.attach();
                if (!scene.depth.isAttached()
                    || GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER) != GL30.GL_FRAMEBUFFER_COMPLETE) {
                    return;
                }
                clearBloom(reverseDepth);
                this.highlightShader.use();
                drawBeams(minecraft, BLOOM_SOURCE_RADIUS_SCALE);
            } finally {
                this.highlightShader.release();
                DepthAttachment.detach();
            }

            blur(reverseDepth);
            scene.restore();
            scene.restoreRasterState();
            GlStateManager.enableDepth();
            GlStateManager.enableBlend();
            GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);
            GlStateManager.tryBlendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE);
            this.blurA.bindTexture();
            try {
                this.addShader.use();
                GL20.glUniform1i(this.addShader.uniformLocation("sourceTexture"), 0);
                GL20.glUniform2f(this.addShader.uniformLocation("sourceSize"), this.blurA.width(), this.blurA.height());
                GL20.glUniform1f(this.addShader.uniformLocation("intensity"), BLOOM_INTENSITY);
                GL20.glUniform1i(this.addShader.uniformLocation("reverseDepth"), reverseDepth ? 1 : 0);
                BloomFullscreen.draw();
            } finally {
                this.addShader.release();
            }
        } catch (RuntimeException e) {
            this.bloomUnavailable = true;
            AELog.warn(e, "Disabling beam former bloom after a rendering error");
            releaseResources();
        } finally {
            scene.restore();
            scene.restoreRasterState();
            GL20.glBlendEquationSeparate(scene.blendEquationRgb, scene.blendEquationAlpha);
        }
    }

    private void ensureResources(int width, int height) {
        if (this.highlight == null) {
            this.highlight = new BloomFramebuffer();
            this.blurA = new BloomFramebuffer();
            this.blurB = new BloomFramebuffer();
            this.highlightShader = new BloomShader(HIGHLIGHT_VERTEX, HIGHLIGHT_FRAGMENT);
            this.blurShader = new BloomShader(BLUR_FRAGMENT);
            this.addShader = new BloomShader(ADD_FRAGMENT);
        }

        int lowWidth = Math.max(1, (width + DOWNSAMPLE - 1) / DOWNSAMPLE);
        int lowHeight = Math.max(1, (height + DOWNSAMPLE - 1) / DOWNSAMPLE);
        this.highlight.resize(width, height);
        this.blurA.resize(lowWidth, lowHeight);
        this.blurB.resize(lowWidth, lowHeight);
    }

    private static void clearBloom(boolean reverseDepth) {
        // The near plane is neutral for farthestDepth. Never clear the borrowed scene depth.
        GL30.glClearBuffer(GL11.GL_COLOR, 0, CLEAR_COLOR.put(3, reverseDepth ? 1.0F : 0.0F));
    }

    private void blur(boolean reverseDepth) {
        GlStateManager.disableDepth();
        try {
            this.blurShader.use();
            GL20.glUniform1i(this.blurShader.uniformLocation("sourceTexture"), 0);
            GL20.glUniform1i(this.blurShader.uniformLocation("reverseDepth"), reverseDepth ? 1 : 0);
            GL20.glUniform1i(this.blurShader.uniformLocation("downsample"), 1);
            blurPass(this.highlight, this.blurA, 1.0F / this.highlight.width(), 1.0F / this.highlight.height(),
                reverseDepth);
            GL20.glUniform1i(this.blurShader.uniformLocation("downsample"), 0);
            for (int i = 0; i < BLUR_PASSES; i++) {
                blurPass(this.blurA, this.blurB, 0.0F, 1.0F / this.blurA.height(), reverseDepth);
                blurPass(this.blurB, this.blurA, 1.0F / this.blurB.width(), 0.0F, reverseDepth);
            }
        } finally {
            this.blurShader.release();
        }
    }

    private void blurPass(BloomFramebuffer source, BloomFramebuffer target, float dx, float dy, boolean reverseDepth) {
        target.bind();
        // A discarded or uncovered fragment must never retain light from a previous pass or frame.
        clearBloom(reverseDepth);
        source.bindTexture();
        GL20.glUniform2f(this.blurShader.uniformLocation("texelStep"), dx, dy);
        BloomFullscreen.draw();
    }

    private void releaseResources() {
        if (this.highlight != null) {
            this.highlight.delete();
        }
        if (this.blurA != null) {
            this.blurA.delete();
        }
        if (this.blurB != null) {
            this.blurB.delete();
        }
        if (this.highlightShader != null) {
            this.highlightShader.delete();
        }
        if (this.blurShader != null) {
            this.blurShader.delete();
        }
        if (this.addShader != null) {
            this.addShader.delete();
        }
        this.highlight = null;
        this.blurA = null;
        this.blurB = null;
        this.highlightShader = null;
        this.blurShader = null;
        this.addShader = null;
    }

    private record SceneTarget(int framebuffer, int width, int height, boolean scissor,
                               int blendEquationRgb, int blendEquationAlpha, boolean redMask, boolean greenMask,
                               boolean blueMask, boolean alphaMask, DepthAttachment depth) {
        static SceneTarget capture() {
            int framebuffer = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            if (framebuffer == 0 || GL11.glGetInteger(GL13.GL_SAMPLES) != 0) {
                return null;
            }
            GL11.glGetInteger(GL11.GL_VIEWPORT, VIEWPORT);
            int width = VIEWPORT.get(2);
            int height = VIEWPORT.get(3);
            if (VIEWPORT.get(0) != 0 || VIEWPORT.get(1) != 0 || width <= 0 || height <= 0) {
                return null;
            }
            DepthAttachment depth = DepthAttachment.capture();
            if (depth == null) {
                return null;
            }
            GL11.glGetBoolean(GL11.GL_COLOR_WRITEMASK, COLOR_MASK);
            return new SceneTarget(framebuffer, width, height, GL11.glIsEnabled(GL11.GL_SCISSOR_TEST),
                GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB),
                GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA), COLOR_MASK.get(0) != 0, COLOR_MASK.get(1) != 0,
                COLOR_MASK.get(2) != 0, COLOR_MASK.get(3) != 0, depth);
        }

        void restore() {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, this.framebuffer);
            GlStateManager.viewport(0, 0, this.width, this.height);
        }

        void restoreRasterState() {
            if (this.scissor) {
                GL11.glEnable(GL11.GL_SCISSOR_TEST);
            }
            GL30.glColorMaski(0, this.redMask, this.greenMask, this.blueMask, this.alphaMask);
        }
    }

    private record DepthAttachment(int type, int name, int level) {
        static DepthAttachment capture() {
            int type = query(GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
            if (type == GL30.GL_RENDERBUFFER) {
                return new DepthAttachment(type, query(GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME), 0);
            }
            // A whole texture can be attached without guessing its target. With a layered image the completeness
            // check will reject it because the bloom color attachment is a single image.
            if (type != GL11.GL_TEXTURE || !GL.getCapabilities().OpenGL32
                || query(GL30.GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_CUBE_MAP_FACE) != 0
                || query(GL30.GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LAYER) != 0) {
                return null;
            }
            return new DepthAttachment(type, query(GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME),
                query(GL30.GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL));
        }

        private static int query(int parameter) {
            return GL30.glGetFramebufferAttachmentParameteri(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
                parameter);
        }

        void attach() {
            if (this.type == GL30.GL_RENDERBUFFER) {
                GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
                    GL30.GL_RENDERBUFFER, this.name);
            } else {
                GL32.glFramebufferTexture(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, this.name, this.level);
            }
        }

        boolean isAttached() {
            return this.name != 0 && query(GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) == this.type
                && query(GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME) == this.name;
        }

        static void detach() {
            GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, 0);
        }
    }

    private static final class BeamCommand {
        private double startX;
        private double startY;
        private double startZ;
        private double endX;
        private double endY;
        private double endZ;
        private EnumFacing direction;
        private double radius;
        private GlowColor color;

        private void set(double startX, double startY, double startZ, double endX, double endY, double endZ,
                         EnumFacing direction, double radius, GlowColor color) {
            this.startX = startX;
            this.startY = startY;
            this.startZ = startZ;
            this.endX = endX;
            this.endY = endY;
            this.endZ = endZ;
            this.direction = direction;
            this.radius = radius;
            this.color = color;
        }

        private void clear() {
            this.direction = null;
            this.color = null;
        }
    }

    private record RenderState(boolean lighting, boolean fog, boolean texture2d, boolean depthTest, boolean blend,
                               boolean cull, boolean alphaTest, boolean depthMask, int depthFunc, int blendSrcRgb,
                               int blendDstRgb, int blendSrcAlpha, int blendDstAlpha, int matrixMode, int activeTexture,
                               int texture0Binding, float red, float green, float blue, float alpha, float lightmapX,
                               float lightmapY) {
        static RenderState capture() {
            int activeTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            GlStateManager.setActiveTexture(GL13.GL_TEXTURE0);
            int texture0Binding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            boolean texture2d = GL11.glIsEnabled(GL11.GL_TEXTURE_2D);
            GlStateManager.setActiveTexture(activeTexture);
            GL11.glGetFloat(GL11.GL_CURRENT_COLOR, COLOR);
            return new RenderState(
                GL11.glIsEnabled(GL11.GL_LIGHTING),
                GL11.glIsEnabled(GL11.GL_FOG),
                texture2d,
                GL11.glIsEnabled(GL11.GL_DEPTH_TEST),
                GL11.glIsEnabled(GL11.GL_BLEND),
                GL11.glIsEnabled(GL11.GL_CULL_FACE),
                GL11.glIsEnabled(GL11.GL_ALPHA_TEST),
                GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK),
                GL11.glGetInteger(GL11.GL_DEPTH_FUNC),
                GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB),
                GL11.glGetInteger(GL14.GL_BLEND_DST_RGB),
                GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA),
                GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA),
                GL11.glGetInteger(GL11.GL_MATRIX_MODE),
                activeTexture,
                texture0Binding,
                COLOR.get(0), COLOR.get(1), COLOR.get(2), COLOR.get(3),
                OpenGlHelper.lastBrightnessX,
                OpenGlHelper.lastBrightnessY
            );
        }

        void restore() {
            setLighting(this.lighting);
            setFog(this.fog);
            setDepthTest(this.depthTest);
            setBlend(this.blend);
            setCull(this.cull);
            if (this.alphaTest) {
                GlStateManager.enableAlpha();
            } else {
                GlStateManager.disableAlpha();
            }
            GlStateManager.depthMask(this.depthMask);
            GlStateManager.depthFunc(this.depthFunc);
            GlStateManager.tryBlendFuncSeparate(this.blendSrcRgb, this.blendDstRgb, this.blendSrcAlpha, this.blendDstAlpha);
            GlStateManager.color(this.red, this.green, this.blue, this.alpha);
            GlStateManager.matrixMode(this.matrixMode);
            GlStateManager.setActiveTexture(GL13.GL_TEXTURE0);
            setTexture2d(this.texture2d);
            GlStateManager.bindTexture(this.texture0Binding);
            GlStateManager.setActiveTexture(this.activeTexture);
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, this.lightmapX, this.lightmapY);
        }
    }
}

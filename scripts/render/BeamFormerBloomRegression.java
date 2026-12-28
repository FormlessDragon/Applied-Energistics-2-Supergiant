package ae2.client.render.bloom;

import org.lwjgl.opengl.GL;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL33C.*;

/**
 * Standalone GPU regression. Compile against build/classes/java/main and LWJGL 3 (core, GLFW, OpenGL).
 * Run this class with those modules and their natives on the classpath. No Minecraft instance is needed.
 */
public final class BeamFormerBloomRegression {
    private static final int SIZE = 256;
    private static final int LOW = SIZE / 4;
    private static final String VERTEX = """
        #version 330 core
        out vec2 textureCoords;
        out vec3 beamColor;
        void main() {
            textureCoords = vec2((gl_VertexID << 1) & 2, gl_VertexID & 2);
            gl_Position = vec4(textureCoords * 2.0 - 1.0, 0.0, 1.0);
            beamColor = vec3(1.0, 0.6, 0.8);
        }
        """;

    public static void main(String[] args) {
        check(glfwInit(), "GLFW initialization failed");
        try {
            runProfile(true);
            runProfile(false);
        } finally {
            glfwTerminate();
        }
    }

    private static void runProfile(boolean core) {
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
        glfwWindowHint(GLFW_OPENGL_PROFILE, core ? GLFW_OPENGL_CORE_PROFILE : GLFW_OPENGL_COMPAT_PROFILE);
        long window = glfwCreateWindow(SIZE, SIZE, "Bloom regression", 0, 0);
        check(window != 0, "OpenGL 3.3 required");
        try {
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println(glGetString(GL_RENDERER) + " / " + glGetString(GL_VERSION) + ", core=" + core);
            glBindVertexArray(glGenVertexArrays());
            glBindFramebuffer(GL_FRAMEBUFFER, glGenFramebuffers());
            run(false, core);
            run(true, core);
            check(glGetError() == GL_NO_ERROR, "Unexpected GL error");
        } finally {
            GL.setCapabilities(null);
            glfwDestroyWindow(window);
        }
    }

    private static void run(boolean reverse, boolean core) {
        int highlight = program(BeamFormerBloom.HIGHLIGHT_FRAGMENT, reverse, core);
        int blur = program(BeamFormerBloom.BLUR_FRAGMENT, reverse, core);
        int add = program(BeamFormerBloom.ADD_FRAGMENT, reverse, core);
        int source = texture(SIZE), a = texture(LOW), b = texture(LOW);
        float near = reverse ? 1 : 0;
        float farBeam = reverse ? 0.125f : 0.875f;
        float first = 0;
        // Poison both buffers. Deliberately omit the defensive clears to prove that the shader
        // alone overwrites every background pixel under the compatibility alpha test.
        target(a, LOW);
        glClearColor(1, 1, 1, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        target(b, LOW);
        glClear(GL_COLOR_BUFFER_BIT);
        for (int frame = 0; frame <= 61; frame++) {
            target(source, SIZE);
            glClearColor(0, 0, 0, near);
            glClear(GL_COLOR_BUFFER_BIT);
            glUseProgram(highlight);
            if (frame < 61) {
                int x = frame == 60 ? 200 : 64;
                glEnable(GL_SCISSOR_TEST);
                beam(x, farBeam);
                beam(x + 4, 1 - farBeam);
                glDisable(GL_SCISSOR_TEST);
            }
            glDepthRange(0, 1);
            glUseProgram(blur);
            glUniform1i(glGetUniformLocation(blur, "downsample"), 1);
            pass(blur, source, a, 1f / SIZE, 1f / SIZE);
            glUniform1i(glGetUniformLocation(blur, "downsample"), 0);
            for (int i = 0; i < 3; i++) {
                pass(blur, a, b, 0, 1f / LOW);
                pass(blur, b, a, 1f / LOW, 0);
            }
            float[] pixel = read(16, 32);
            if (frame == 0) first = pixel[0];
            if (frame < 60) {
                check(first > 0 && pixel[0] == first, "Increasing brightness on static beam");
                check(pixel[3] == farBeam, "Lost farthest contributing depth");
                check(read(50, 32)[0] == 0, "Light outside blur radius");
                if (frame == 59) checkOcclusion(add, source, a, reverse);
            } else {
                check(pixel[0] == 0 && pixel[3] == near, "Stale beam after move");
                check((read(50, 32)[0] > 0) == (frame == 60), "Stale or missing second beam");
            }
        }
        System.out.println("PASS reverseDepth=" + reverse + ", first and last static red=" + first);
    }

    private static void checkOcclusion(int add, int scene, int light, boolean reverse) {
        target(scene, SIZE);
        int depth = glGenRenderbuffers();
        glBindRenderbuffer(GL_RENDERBUFFER, depth);
        glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, SIZE, SIZE);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, depth);
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(reverse ? GL_GEQUAL : GL_LEQUAL);
        glUseProgram(add);
        glBindTexture(GL_TEXTURE_2D, light);
        glUniform2f(glGetUniformLocation(add, "sourceSize"), LOW, LOW);
        glUniform1f(glGetUniformLocation(add, "intensity"), 2.35f);
        glClearDepth(0.5);
        glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        check(read(66, 128)[0] == 0, "Bloom through wall");
        glClearDepth(reverse ? 0 : 1);
        glClear(GL_DEPTH_BUFFER_BIT);
        glDrawArrays(GL_TRIANGLES, 0, 3);
        check(read(66, 128)[0] > 0, "Visible beam incorrectly occluded");
        glDisable(GL_DEPTH_TEST);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, 0);
        glDeleteRenderbuffers(depth);
    }

    private static void beam(int x, float depth) {
        glScissor(x, 0, 4, SIZE);
        glDepthRange(depth, depth);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    private static void pass(int program, int source, int dest, float dx, float dy) {
        target(dest, LOW);
        glBindTexture(GL_TEXTURE_2D, source);
        glUniform2f(glGetUniformLocation(program, "texelStep"), dx, dy);
        glDrawArrays(GL_TRIANGLES, 0, 3);
    }

    private static float[] read(int x, int y) {
        float[] rgba = new float[4];
        glReadPixels(x, y, 1, 1, GL_RGBA, GL_FLOAT, rgba);
        return rgba;
    }

    private static int texture(int size) {
        int id = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, id);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA32F, size, size, 0, GL_RGBA, GL_FLOAT, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        return id;
    }

    private static void target(int texture, int size) {
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        check(glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE, "Incomplete FBO");
        glViewport(0, 0, size, size);
    }

    private static int program(String fragment, boolean reverse, boolean core) {
        String vertex = VERTEX;
        if (core) {
            // Reproduce the legacy-to-core output rewrite and disabled alpha test from Actinium beta-0.1.1.
            fragment = fragment.replace("#version 120", "#version 330 core\nout vec4 frag;\nuniform float alphaRef;")
                .replace("varying ", "in ").replace("texture2D(", "texture(").replace("gl_FragColor", "frag");
            fragment = fragment.substring(0, fragment.lastIndexOf('}')) + "if (frag.a <= alphaRef) discard;\n}";
        } else {
            vertex = vertex.replace("330 core", "130").replace("out vec", "varying vec");
        }
        int id = glCreateProgram();
        attach(id, GL_VERTEX_SHADER, vertex);
        attach(id, GL_FRAGMENT_SHADER, fragment);
        glLinkProgram(id);
        check(glGetProgrami(id, GL_LINK_STATUS) != 0, glGetProgramInfoLog(id));
        glUseProgram(id);
        glUniform1f(glGetUniformLocation(id, "alphaRef"), -1);
        glUniform1i(glGetUniformLocation(id, "reverseDepth"), reverse ? 1 : 0);
        return id;
    }

    private static void attach(int id, int type, String src) {
        int shader = glCreateShader(type);
        glShaderSource(shader, src);
        glCompileShader(shader);
        check(glGetShaderi(shader, GL_COMPILE_STATUS) != 0, glGetShaderInfoLog(shader));
        glAttachShader(id, shader);
        glDeleteShader(shader);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}

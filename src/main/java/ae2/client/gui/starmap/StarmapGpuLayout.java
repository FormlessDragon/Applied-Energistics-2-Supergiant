package ae2.client.gui.starmap;

import ae2.core.AELog;
import org.lwjgl.opengl.GL;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;

import static org.lwjgl.opengl.GL43C.*;

/** The layout worker owns the coordinates. Only the GUI thread submits GL work or reads a completed buffer. */
final class StarmapGpuLayout {
    private volatile Job pending;
    private boolean closed, cancelled;
    private int program;

    static StarmapGpuLayout create() {
        return GL.getCapabilities().OpenGL43 ? new StarmapGpuLayout() : null;
    }

    boolean solve(int[][] neighbors, double[] x, double[] y) {
        var job = new Job(neighbors, x, y);
        synchronized (this) {
            if (cancelled) throw new CancellationException();
            if (closed) return false;
            pending = job;
        }
        if (!job.done.join()) return false;
        for (int i = 0; i < x.length; i++) {
            x[i] = job.positions[2 * i];
            y[i] = job.positions[2 * i + 1];
        }
        return true;
    }

    private static final class Job {
        final CompletableFuture<Boolean> done = new CompletableFuture<>();
        final float[] positions;
        final int[] adjacency;
        final int passes;
        final int[] buffers = new int[3];
        final int[] timestamps = new int[2];
        int pass, batchSize;
        long fence;

        Job(int[][] neighbors, double[] x, double[] y) {
            int n = x.length, length = n + 1;
            for (int[] row : neighbors) length += row.length;
            adjacency = new int[length];
            positions = new float[n * 2];
            int cursor = n + 1;
            for (int i = 0; i < n; i++) {
                positions[2 * i] = (float) x[i];
                positions[2 * i + 1] = (float) y[i];
                adjacency[i] = cursor;
                System.arraycopy(neighbors[i], 0, adjacency, cursor, neighbors[i].length);
                cursor += neighbors[i].length;
            }
            adjacency[n] = cursor;
            passes = n <= 2000 ? 80 : 40;
            batchSize = Math.clamp(8192 / n, 1, 8);
        }
    }

    void advance() {
        var job = pending;
        if (job == null) return;
        if (job.fence != 0) {
            int state = glClientWaitSync(job.fence, 0, 0);
            if (state == GL_TIMEOUT_EXPIRED) return;
            if (state == GL_WAIT_FAILED) {
                AELog.warn("Starmap GPU fence failed, continuing layout on CPU");
                close();
                return;
            }
            glDeleteSync(job.fence);
            job.fence = 0;
            if (job.pass < job.passes) {
                long elapsed = glGetQueryObjecti64(job.timestamps[1], GL_QUERY_RESULT)
                    - glGetQueryObjecti64(job.timestamps[0], GL_QUERY_RESULT);
                if (elapsed > 0) job.batchSize = Math.clamp(2_000_000L * job.batchSize / elapsed, 1, 16);
            }
        }
        int originalProgram = glGetInteger(GL_CURRENT_PROGRAM);
        int originalBuffer = glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING);
        int[] bindings = new int[3];
        long[] offsets = new long[3], sizes = new long[3];
        for (int i = 0; i < 3; i++) {
            bindings[i] = glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, i);
            if (bindings[i] != 0) {
                offsets[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, i);
                sizes[i] = glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, i);
            }
        }
        try {
            int n = job.positions.length / 2;
            if (job.pass == 0) {
                long maxBytes = glGetInteger64(GL_MAX_SHADER_STORAGE_BLOCK_SIZE);
                if ((n + 63L) / 64 > glGetIntegeri(GL_MAX_COMPUTE_WORK_GROUP_COUNT, 0)
                    || Math.max(job.positions.length, job.adjacency.length) * 4L > maxBytes) {
                    release(job, false);
                    return;
                }
                if (program == 0) program = compile();
                glGenBuffers(job.buffers);
                glGenQueries(job.timestamps);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, job.buffers[0]);
                glBufferData(GL_SHADER_STORAGE_BUFFER, job.positions, GL_DYNAMIC_COPY);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, job.buffers[1]);
                glBufferData(GL_SHADER_STORAGE_BUFFER, (long) job.positions.length * Float.BYTES, GL_DYNAMIC_COPY);
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, job.buffers[2]);
                glBufferData(GL_SHADER_STORAGE_BUFFER, job.adjacency, GL_STATIC_DRAW);
            }
            if (job.pass == job.passes) {
                glBindBuffer(GL_SHADER_STORAGE_BUFFER, job.buffers[job.pass & 1]);
                glGetBufferSubData(GL_SHADER_STORAGE_BUFFER, 0, job.positions);
                for (float p : job.positions) if (!Float.isFinite(p)) throw new IllegalStateException("Invalid GPU position");
                release(job, true);
                return;
            }
            glUseProgram(program);
            glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 2, job.buffers[2]);
            glUniform1i(0, n);
            glUniform1i(2, job.passes);
            int end = Math.min(job.passes, job.pass + job.batchSize);
            glQueryCounter(job.timestamps[0], GL_TIMESTAMP);
            while (job.pass < end) {
                glUniform1i(1, job.pass);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 0, job.buffers[job.pass & 1]);
                glBindBufferBase(GL_SHADER_STORAGE_BUFFER, 1, job.buffers[(job.pass + 1) & 1]);
                glDispatchCompute((n + 63) / 64, 1, 1);
                glMemoryBarrier(GL_SHADER_STORAGE_BARRIER_BIT | GL_BUFFER_UPDATE_BARRIER_BIT);
                job.pass++;
            }
            glQueryCounter(job.timestamps[1], GL_TIMESTAMP);
            job.fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            glFlush();
        } catch (IOException | RuntimeException e) {
            AELog.warn(e, "Starmap GPU layout failed, continuing on CPU");
            close();
        } finally {
            for (int i = 0; i < 3; i++) {
                if (sizes[i] > 0) glBindBufferRange(GL_SHADER_STORAGE_BUFFER, i, bindings[i], offsets[i], sizes[i]);
                else glBindBufferBase(GL_SHADER_STORAGE_BUFFER, i, bindings[i]);
            }
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, originalBuffer);
            glUseProgram(originalProgram);
        }
    }

    private static int compile() throws IOException {
        String source;
        try (var in = StarmapGpuLayout.class.getResourceAsStream("/assets/ae2/shaders/starmap_layout.comp")) {
            if (in == null) throw new IOException("Missing starmap layout shader");
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        int shader = glCreateShader(GL_COMPUTE_SHADER);
        try {
            glShaderSource(shader, source);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) throw new IOException(glGetShaderInfoLog(shader));
            int result = glCreateProgram();
            glAttachShader(result, shader);
            glLinkProgram(result);
            if (glGetProgrami(result, GL_LINK_STATUS) != 0) return result;
            String message = glGetProgramInfoLog(result);
            glDeleteProgram(result);
            throw new IOException(message);
        } finally {
            glDeleteShader(shader);
        }
    }

    private void release(Job job, boolean success) {
        if (job.fence != 0) glDeleteSync(job.fence);
        glDeleteQueries(job.timestamps);
        glDeleteBuffers(job.buffers);
        pending = null;
        job.done.complete(success);
    }

    synchronized void cancel() {
        cancelled = true;
        if (pending != null) pending.done.cancel(false);
        close();
    }

    synchronized void close() {
        closed = true;
        if (pending != null) release(pending, false);
        if (program != 0) glDeleteProgram(program);
        program = 0;
    }
}

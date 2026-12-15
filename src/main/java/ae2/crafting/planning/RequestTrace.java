package ae2.crafting.planning;

import java.lang.management.ManagementFactory;
import java.util.UUID;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/** One terminal event per request. Tick gaps and worker waits can overlap and must not be summed. */
@Name("ae2.CraftingRequest")
@Category("AE2")
@StackTrace(false)
public final class RequestTrace extends Event {
    public String requestId;
    public String status;
    public String path = "capture";
    public long amount;
    public int ticks;
    public int operationYields;
    public int deadlineYields;
    public int validationPauses;
    public long validationOperations;
    public long snapshotOperations;
    public long vmOperations;
    @Timespan public long firstTickWait;
    @Timespan public long betweenTicks;
    @Timespan public long captureTime;
    @Timespan public long captureCpu;
    @Timespan public long workerQueue;
    @Timespan public long workerElapsed;
    @Timespan public long workerPaused;
    @Timespan public long callbackWait;
    @Timespan public long workerCpu;

    private transient long registered, tickStart, lastTick, queued, workerStart, cpuStart;
    private transient long captureCpuStart, captureThread, workerThread;
    private transient boolean finished;

    public static RequestTrace start(UUID id) {
        var event = new RequestTrace();
        if (!event.isEnabled()) return null;
        event.begin();
        event.requestId = id.toString();
        return event;
    }

    public void registered() { registered = System.nanoTime(); }

    public synchronized void tick(boolean capturing) {
        long now = System.nanoTime();
        if (ticks++ == 0) firstTickWait = now - registered;
        else betweenTicks += now - lastTick;
        if (capturing) {
            tickStart = now;
            captureThread = Thread.currentThread().threadId();
            captureCpuStart = cpu();
        }
    }

    private void closeCapture(long now) {
        if (tickStart == 0) return;
        captureTime += now - tickStart;
        long stop = captureThread == Thread.currentThread().threadId() ? cpu() : -1;
        if (captureCpuStart < 0 || stop < 0) captureCpu = -1;
        else if (captureCpu >= 0) captureCpu += stop - captureCpuStart;
        tickStart = 0;
    }

    public synchronized void endTick(PlanningSlice slice) {
        lastTick = System.nanoTime();
        if (finished) return;
        closeCapture(lastTick);
        if (slice != null && queued == 0) {
            if (slice.exhaustedOperations()) operationYields++;
            else deadlineYields++;
        }
    }

    public synchronized void submit(boolean reused) {
        path = reused ? "graph" : "build";
        queued = System.nanoTime();
        closeCapture(queued);
    }

    private static long cpu() {
        var bean = ManagementFactory.getThreadMXBean();
        return bean.isCurrentThreadCpuTimeSupported() ? bean.getCurrentThreadCpuTime() : -1;
    }

    public synchronized void worker() {
        workerStart = System.nanoTime();
        workerQueue = workerStart - queued;
        workerThread = Thread.currentThread().threadId();
        cpuStart = cpu();
    }

    public synchronized void finish(String result, CraftingSnapshot snapshot, long operations,
                                    long paused, long callbacks) {
        if (finished) return;
        finished = true;
        long now = System.nanoTime();
        end();
        closeCapture(now);
        status = result;
        if (snapshot != null) {
            snapshotOperations = snapshot.operations();
            validationOperations = snapshot.validationOperations();
            validationPauses = snapshot.validationPauses();
        }
        vmOperations = operations;
        if (workerStart != 0) {
            workerElapsed = now - workerStart;
            workerPaused = paused;
            callbackWait = callbacks;
            long stop = workerThread == Thread.currentThread().threadId() ? cpu() : -1;
            workerCpu = cpuStart < 0 || stop < 0 ? -1 : stop - cpuStart;
        }
        commit();
    }
}

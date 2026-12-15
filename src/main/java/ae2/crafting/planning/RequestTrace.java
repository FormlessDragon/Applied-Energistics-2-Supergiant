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
    private transient UUID id;
    public String status;
    public String path = "capture";
    public long amount;
    public boolean independent;
    public boolean workerCapture;
    @Timespan public long workerCaptureCpu, sessionCpu;
    public int ticks, ownerReturns;
    private transient long priorCpu;
    public int operationYields;
    public int deadlineYields;
    public int validationPauses;
    public long validationOperations;
    public long snapshotOperations;
    public long vmOperations;
    @Timespan public long firstTickWait;
    @Timespan public long betweenTicks;
    @Timespan public long longestGap;
    public int gapBeforeTick;
    @Timespan public long longestSlice;
    public int longestSliceTick;
    public int sharedDependencyPages, allocatedDependencyPages;
    public long allocatedDependencyBytes;
    @jdk.jfr.DataAmount public long dependencyPageBytes;
    private transient long sliceStart;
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
        event.id = id;
        event.requestId = id.toString();
        return event;
    }

    public void registered() { registered = System.nanoTime(); }

    /** One owner grant, including the gap since the preceding grant and its outgoing stage. */
    @jdk.jfr.Name("ae2.CraftingTick")
    @jdk.jfr.StackTrace(false)
    public static final class Tick extends Event {
        public String requestId, next;
        public int number;
        @Timespan public long gap, cpu;
    }

    private transient Tick current;
    private transient SchedulingTrace ownerGap;

    public synchronized void tick(boolean capturing) {
        long now = System.nanoTime();
        if (ownerGap != null) {
            ownerGap.finish();
            ownerGap = null;
        }
        sliceStart = now;
        long gap = now - (ticks++ == 0 ? registered : lastTick);
        current = new Tick();
        current.requestId = requestId;
        current.number = ticks;
        current.gap = gap;
        current.cpu = cpu();
        current.begin();
        if (ticks == 1) firstTickWait = gap;
        else betweenTicks += gap;
        if (gap > longestGap) {
            longestGap = gap;
            gapBeforeTick = ticks;
        }
        if (capturing) {
            tickStart = now;
            captureThread = Thread.currentThread().threadId();
            captureCpuStart = cpu();
        }
    }

    public boolean directIndex;
    @Timespan public long indexLatency;

    public synchronized void indexReady() {
        indexLatency = System.nanoTime() - queued;
        queued += indexLatency;
    }

    private void closeCapture(long now) {
        if (tickStart == 0) return;
        captureTime += now - tickStart;
        long stop = captureThread == Thread.currentThread().threadId() ? cpu() : -1;
        if (captureCpuStart < 0 || stop < 0) captureCpu = -1;
        else if (captureCpu >= 0) captureCpu += stop - captureCpuStart;
        tickStart = 0;
    }

    public synchronized void endTick(PlanningSlice slice, String next) {
        lastTick = System.nanoTime();
        current.end();
        current.next = finished ? "complete" : next;
        current.cpu = current.cpu < 0 ? -1 : cpu() - current.cpu;
        current.commit();
        current = null;
        if (finished) return;
        long sliceElapsed = lastTick - sliceStart;
        if (sliceElapsed > longestSlice) {
            longestSlice = sliceElapsed;
            longestSliceTick = ticks;
        }
        closeCapture(lastTick);
        if (queued == 0) ownerGap = SchedulingTrace.start(requestId, "betweenGrants");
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

    public static long cpu() {
        var bean = ManagementFactory.getThreadMXBean();
        return bean.isCurrentThreadCpuTimeSupported() ? bean.getCurrentThreadCpuTime() : -1;
    }

    public synchronized void returnToOwner() {
        ownerReturns++;
        queued = 0;
        workerStart = 0;
        priorCpu = workerCaptureCpu;
    }

    public synchronized void worker() {
        workerStart = System.nanoTime();
        workerQueue += workerStart - queued;
        workerThread = Thread.currentThread().threadId();
        cpuStart = cpu();
    }

    long workerCpuSinceStart(long stop) {
        return cpuStart < 0 || stop < 0 ? -1 : stop - cpuStart;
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
            snapshot.reportPages(this);
            validationOperations = snapshot.validationOperations();
            validationPauses = snapshot.validationPauses();
        }
        vmOperations = operations;
        if (workerStart != 0) {
            workerElapsed = now - workerStart;
            workerPaused = paused;
            callbackWait = callbacks;
            long stop = workerThread == Thread.currentThread().threadId() ? cpu() : -1;
            workerCpu = stop < 0 || cpuStart < 0 ? -1 : priorCpu + workerCpuSinceStart(stop);
        }
        commit();
        StallRecorder.observe(id, Math.max(longestGap, longestSlice));
    }
}

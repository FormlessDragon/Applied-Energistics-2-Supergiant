package ae2.crafting.planning;

import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/** Phase times exclude parked time and synchronous callbacks. Counters are aggregated on the worker. */
@Name("ae2.CraftingWorker")
@Category("AE2")
@StackTrace(false)
public final class WorkerTrace extends Event {
    public String requestId;
    public long read, demand, propagate, node, input, output, commitBalances, seal;
    public long countChecks, validation, publication, other, operations;
    public long pauses;
    @Timespan public long initialWait;
    @Timespan public long waiting;
    @Timespan public long callbacks;
    @Timespan public long planningTime;
    @Timespan public long validationTime;
    @Timespan public long publicationTime;

    private transient long start, publicationStart;
    private transient BuildStage stage;

    /** One event per graph phase, including pauses for correlation with GC and compilation windows. */
    @Name("ae2.GraphStage")
    @Category("AE2")
    @StackTrace(false)
    public static final class BuildStage extends Event {
        public String requestId, phase;
        @Timespan public long cpu, parked;
        @jdk.jfr.DataAmount public long allocated;
        private static final java.lang.management.ThreadMXBean THREADS =
            java.lang.management.ManagementFactory.getThreadMXBean();

        private static long bytes() {
            return THREADS instanceof com.sun.management.ThreadMXBean bean && bean.isThreadAllocatedMemoryEnabled()
                ? bean.getCurrentThreadAllocatedBytes() : -1;
        }

        private static long cpuTime() {
            return THREADS.isCurrentThreadCpuTimeSupported() ? THREADS.getCurrentThreadCpuTime() : -1;
        }
    }

    public void stage(String name, long blocked) {
        if (stage != null) {
            stage.end();
            stage.parked = blocked - stage.parked;
            if (stage.cpu >= 0) stage.cpu = BuildStage.cpuTime() - stage.cpu;
            if (stage.allocated >= 0) stage.allocated = BuildStage.bytes() - stage.allocated;
            stage.commit();
            stage = null;
        }
        if (name == null) return;
        stage = new BuildStage();
        stage.requestId = requestId;
        stage.phase = name;
        stage.parked = blocked;
        stage.cpu = BuildStage.cpuTime();
        stage.allocated = BuildStage.bytes();
        stage.begin();
    }
    private transient Phase phase = Phase.PLAN;

    public enum Phase { PLAN, VALIDATE, PUBLISH }

    public static WorkerTrace start(RequestTrace request) {
        if (request == null) return null;
        var trace = new WorkerTrace();
        if (!trace.isEnabled()) return null;
        trace.requestId = request.requestId;
        trace.begin();
        trace.start = System.nanoTime();
        return trace;
    }

    public void transition(Phase next, long paused, long callback, long spent) {
        long now = System.nanoTime() - paused - callback;
        switch (phase) {
            case PLAN -> planningTime += now - start;
            case VALIDATE -> validationTime += now - start;
            case PUBLISH -> {
                publicationTime += now - start;
                publication += spent - publicationStart;
            }
        }
        if (next == Phase.PUBLISH) publicationStart = spent;
        phase = next;
        start = now;
    }

    public void finish(long spent, long paused, long callback, long pauseCount) {
        stage(null, paused + callback);
        transition(Phase.PLAN, paused, callback, spent);
        operations = spent;
        waiting = paused;
        callbacks = callback;
        pauses = pauseCount;
        other = spent - demand - propagate - node - input - output - commitBalances - seal
            - countChecks - validation - publication;
        commit();
    }
}

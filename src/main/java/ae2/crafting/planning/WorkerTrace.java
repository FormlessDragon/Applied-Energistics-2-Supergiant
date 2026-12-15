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

    @Timespan public long setupCpu, plannerCpu, graphCpu, demandCpu, applyCpu;
    @Timespan public long balancesCpu, settlementCpu, validationCpu, ledgerCpu, publicationCpu;
    @Timespan public long replayCpu, compactCpu, pruneCpu, checkCpu;
    public long replaySteps, compactSteps, pruneSteps, checkSteps;
    public enum Check { REPLAY, COMPACT, PRUNE, CHECK }
    private transient Check check;
    private transient long checkStart;

    /** Sample CPU at repair phase transitions only. */
    public void check(Check next) {
        if (check != next) {
            long now = BuildStage.cpuTime();
            long delta = checkStart < 0 || now < checkStart ? -1 : now - checkStart;
            if (check != null) switch (check) {
                case REPLAY -> replayCpu = accumulate(replayCpu, delta);
                case COMPACT -> compactCpu = accumulate(compactCpu, delta);
                case PRUNE -> pruneCpu = accumulate(pruneCpu, delta);
                case CHECK -> checkCpu = accumulate(checkCpu, delta);
            }
            checkStart = now;
            check = next;
        }
        if (next != null) switch (next) {
            case REPLAY -> replaySteps++;
            case COMPACT -> compactSteps++;
            case PRUNE -> pruneSteps++;
            case CHECK -> checkSteps++;
        }
    }

    private transient long start, publicationStart, cpuStart;
    private transient BuildStage stage;
    private transient SchedulingTrace scheduling, graphScheduling;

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

        static long bytes() {
            return THREADS instanceof com.sun.management.ThreadMXBean bean && bean.isThreadAllocatedMemoryEnabled()
                ? bean.getCurrentThreadAllocatedBytes() : -1;
        }

        private static long cpuTime() {
            return THREADS.isCurrentThreadCpuTimeSupported() ? THREADS.getCurrentThreadCpuTime() : -1;
        }
    }

    /** Per-graph edge timings. Thread time excludes preemption and includes clock-read overhead. */
    @Name("ae2.EdgeReads")
    @Category("AE2")
    @StackTrace(false)
    @jdk.jfr.Enabled(false)
    public static final class EdgeReads extends Event {
        public String requestId;
        public long slots;
        @Timespan public long material, quantity, link, linkCpu;

        public long cpu() { return BuildStage.cpuTime(); }

        public void linked(long start) {
            if (start < 0) linkCpu = -1;
            else if (linkCpu >= 0) linkCpu += cpu() - start;
        }
    }

    public EdgeReads edgeReads() {
        var reads = new EdgeReads();
        if (!reads.isEnabled()) return null;
        reads.requestId = requestId;
        reads.begin();
        return reads;
    }

    public void stage(String name, long blocked) {
        if (stage != null) {
            stage.end();
            stage.parked = blocked - stage.parked;
            if (stage.cpu >= 0) stage.cpu = BuildStage.cpuTime() - stage.cpu;
            if (stage.allocated >= 0) stage.allocated = BuildStage.bytes() - stage.allocated;
            if (graphScheduling != null) graphScheduling.finish();
            stage.commit();
            stage = null;
        }
        if (name == null) return;
        if (phase != Phase.GRAPH) transition(Phase.GRAPH, blocked, 0, 0);
        stage = new BuildStage();
        stage.requestId = requestId;
        stage.phase = name;
        stage.parked = blocked;
        stage.cpu = BuildStage.cpuTime();
        stage.allocated = BuildStage.bytes();
        graphScheduling = SchedulingTrace.start(requestId, name);
        stage.begin();
    }
    private transient Phase phase = Phase.PLAN;

    public enum Phase { PLAN, GRAPH, DEMAND, APPLY, BALANCES, SETTLE, VALIDATE, LEDGER, PUBLISH }

    public static WorkerTrace start(RequestTrace request, long paused) {
        if (request == null) return null;
        var trace = new WorkerTrace();
        if (!trace.isEnabled()) return null;
        trace.requestId = request.requestId;
        trace.begin();
        trace.start = System.nanoTime() - paused;
        trace.cpuStart = BuildStage.cpuTime();
        trace.setupCpu = request.workerCpuSinceStart(trace.cpuStart);
        trace.scheduling = SchedulingTrace.start(trace.requestId, "worker");
        return trace;
    }

    public void transition(Phase next, long paused, long callback, long spent) {
        long now = System.nanoTime() - paused - callback;
        switch (phase) {
            case PLAN, GRAPH, DEMAND, APPLY, BALANCES, SETTLE, LEDGER -> planningTime += now - start;
            case VALIDATE -> validationTime += now - start;
            case PUBLISH -> {
                publicationTime += now - start;
                publication += spent - publicationStart;
            }
        }
        long cpu = BuildStage.cpuTime();
        long delta = cpuStart < 0 || cpu < 0 ? -1 : cpu - cpuStart;
        switch (phase) {
            case PLAN -> plannerCpu = accumulate(plannerCpu, delta);
            case GRAPH -> graphCpu = accumulate(graphCpu, delta);
            case DEMAND -> demandCpu = accumulate(demandCpu, delta);
            case APPLY -> applyCpu = accumulate(applyCpu, delta);
            case BALANCES -> balancesCpu = accumulate(balancesCpu, delta);
            case SETTLE -> settlementCpu = accumulate(settlementCpu, delta);
            case VALIDATE -> validationCpu = accumulate(validationCpu, delta);
            case LEDGER -> ledgerCpu = accumulate(ledgerCpu, delta);
            case PUBLISH -> publicationCpu = accumulate(publicationCpu, delta);
        }
        cpuStart = cpu;
        if (next == Phase.PUBLISH) publicationStart = spent;
        phase = next;
        start = now;
    }

    private static long accumulate(long total, long delta) {
        return total < 0 || delta < 0 ? -1 : total + delta;
    }

    public void finish(long spent, long paused, long callback, long pauseCount) {
        check(null);
        stage(null, paused + callback);
        transition(Phase.PLAN, paused, callback, spent);
        operations = spent;
        if (scheduling != null) scheduling.finish();
        waiting = paused;
        callbacks = callback;
        pauses = pauseCount;
        other = spent - demand - propagate - node - input - output - commitBalances - seal
            - countChecks - validation - publication;
        commit();
    }
}

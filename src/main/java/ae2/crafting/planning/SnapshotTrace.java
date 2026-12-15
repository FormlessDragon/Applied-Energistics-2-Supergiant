package ae2.crafting.planning;

import java.lang.management.ManagementFactory;
import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;
import jdk.jfr.Timespan;

/** One event per capture slice. Deadline samples separate interleaved operations without a clock read per label. */
@Name("ae2.SnapshotSlice")
@Category("AE2")
@StackTrace(false)
public final class SnapshotTrace extends Event {
    public String requestId;
    public int tick;
    public int indexProviders, indexEmitters, indexPatterns, indexWrites;
    @Timespan public long providerTime, emitterTime, indexPatternTime;
    public int indexSteps, cacheSteps, materials, patterns, inputs, balances, validations;
    @Timespan public long indexTime, cacheTime, materialTime, patternTime, inputTime, balanceTime, validationTime;
    @Timespan public long cpu, budgetLeft;
    @jdk.jfr.DataAmount public long allocated;
    public boolean submitted;
    @Timespan public long inventoryTime, setupTime;
    private transient long stageStart;

    public enum Preparation { TICKET, STORAGE, FREEZE, SUBSET, CONTEXT, VERIFY }
    @Timespan public long ticketTime, storageTime, freezeTime, subsetTime, contextTime, verifierTime;
    @Timespan public long ticketCpu, storageCpu, freezeCpu, subsetCpu, contextCpu, verifierCpu;
    private transient long stageCpu;

    private transient Preparation phase;

    void stage(Preparation next) {
        long now = System.nanoTime();
        long stop = cpuTime(), elapsed = now - stageStart;
        long used = stageCpu < 0 || stop < stageCpu ? -1 : stop - stageCpu;
        if (phase != null) switch (phase) {
            case TICKET -> { ticketTime += elapsed; ticketCpu = used; }
            case STORAGE -> { storageTime += elapsed; storageCpu = used; }
            case FREEZE -> { freezeTime += elapsed; freezeCpu = used; }
            case SUBSET -> { subsetTime += elapsed; subsetCpu = used; }
            case CONTEXT -> { contextTime += elapsed; contextCpu = used; }
            case VERIFY -> { verifierTime += elapsed; verifierCpu = used; }
        }
        inventoryTime = storageTime + freezeTime;
        setupTime = ticketTime + subsetTime + contextTime + verifierTime;
        phase = next;
        stageCpu = stop;
        stageStart = now;
    }
    private static final java.lang.management.ThreadMXBean THREADS = ManagementFactory.getThreadMXBean();
    private transient long last;
    private transient Step step;

    public enum Step { INDEX_PROVIDER, INDEX_EMITTER, INDEX_PATTERN, CACHE, MATERIAL, PATTERN, INPUT, BALANCE, VALIDATE }

    public enum WritePhase { INDEX_OUTPUT, INDEX_FUZZY, INDEX_MEDIUM, INDEX_DEFINITION }

    /** Opt-in timings for index writes, including synchronous initialization outside a request. */
    @Name("ae2.IndexWrites")
    @Category("AE2")
    @jdk.jfr.Enabled(false)
    @StackTrace(false)
    public static final class IndexWrites extends Event {
        public String requestId;
        public int tick, writes;
        @Timespan public long outputTime, fuzzyTime, mediumTime, definitionTime;
        private transient long last;
        private transient WritePhase phase;

        void transition(WritePhase next) {
            long now = System.nanoTime();
            if (phase != null) {
                long elapsed = now - last;
                switch (phase) {
                    case INDEX_OUTPUT -> outputTime += elapsed;
                    case INDEX_FUZZY -> fuzzyTime += elapsed;
                    case INDEX_MEDIUM -> mediumTime += elapsed;
                    case INDEX_DEFINITION -> { definitionTime += elapsed; writes++; }
                }
            }
            last = now;
            phase = next;
        }
    }

    static SnapshotTrace start(RequestTrace request) {
        var event = new SnapshotTrace();
        if (!event.isEnabled()) return null;
        event.requestId = request.requestId;
        event.tick = request.ticks;
        event.cpu = cpuTime();
        event.allocated = bytes();
        event.begin();
        return event;
    }

    private static long cpuTime() {
        return THREADS.isCurrentThreadCpuTimeSupported() ? THREADS.getCurrentThreadCpuTime() : -1;
    }

    private static long bytes() {
        return THREADS instanceof com.sun.management.ThreadMXBean bean && bean.isThreadAllocatedMemoryEnabled()
            ? bean.getCurrentThreadAllocatedBytes() : -1;
    }

    void boundary(long now) {
        if (step != null) {
            long elapsed = now - last;
            switch (step) {
                case INDEX_PROVIDER -> { indexSteps++; indexProviders++; providerTime += elapsed; }
                case INDEX_EMITTER -> { indexSteps++; indexEmitters++; emitterTime += elapsed; }
                case INDEX_PATTERN -> { indexSteps++; indexPatterns++; indexWrites++; indexPatternTime += elapsed; }
                case CACHE -> { cacheSteps++; cacheTime += elapsed; }
                case MATERIAL -> { materials++; materialTime += elapsed; }
                case PATTERN -> { patterns++; patternTime += elapsed; }
                case INPUT -> { inputs++; inputTime += elapsed; }
                case BALANCE -> { balances++; balanceTime += elapsed; }
                case VALIDATE -> { validations++; validationTime += elapsed; }
            }
        }
        step = null;
        last = now;
    }

    void label(Step next) { step = next; }

    void finish(long deadline, boolean submitted) {
        long now = System.nanoTime();
        boundary(now);
        indexTime = providerTime + emitterTime + indexPatternTime;
        end();
        this.submitted = submitted;
        budgetLeft = Math.max(0, deadline - now);
        if (cpu >= 0) cpu = cpuTime() - cpu;
        if (allocated >= 0) allocated = bytes() - allocated;
        commit();
    }
}

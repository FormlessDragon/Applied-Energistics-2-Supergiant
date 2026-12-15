package ae2.crafting.planning;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import jdk.jfr.*;

/** Linux scheduler counters for the executing thread. CPU numbers are endpoint observations only. */
@Name("ae2.Scheduling")
@Category("AE2")
@StackTrace(false)
@Enabled(false)
public final class SchedulingTrace extends Event {
    private static final Path SELF = Path.of("/proc/thread-self");
    private static final int PROCESSOR_FIELD = 39;
    public String requestId, phase;
    public int firstCpu, lastCpu;
    @Timespan public long runnableWait;
    public long dispatches;
    public long migrations;

    /** Kernel cumulative counter includes migrations that return to the original CPU. */
    private static long migrations() {
        try {
            for (var line : Files.readAllLines(SELF.resolve("sched"))) {
                if (line.startsWith("se.nr_migrations ")) return Long.parseLong(line.substring(line.indexOf(':') + 1).trim());
            }
        } catch (IOException | RuntimeException unavailable) {
            return -1;
        }
        return -1;
    }

    static SchedulingTrace start(String requestId, String phase) {
        var event = new SchedulingTrace();
        if (!event.isEnabled() || !Files.isDirectory(SELF)) return null;
        event.requestId = requestId;
        event.phase = phase;
        if (!event.sample(false)) return null;
        event.begin();
        return event;
    }

    void finish() {
        end();
        if (sample(true)) commit();
    }

    private boolean sample(boolean end) {
        try {
            String stat = Files.readString(SELF.resolve("stat"));
            // The process name in field two can include spaces and parentheses.
            String[] fields = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
            int cpu = Integer.parseInt(fields[PROCESSOR_FIELD - 3]);
            String[] schedule = Files.readString(SELF.resolve("schedstat")).trim().split(" +");
            long wait = Long.parseLong(schedule[1]);
            long count = Long.parseLong(schedule[2]);
            long current = migrations();
            migrations = !end ? current : migrations < 0 || current < migrations ? -1 : current - migrations;
            if (end) {
                lastCpu = cpu;
                runnableWait = wait - runnableWait;
                dispatches = count - dispatches;
            } else {
                firstCpu = cpu;
                runnableWait = wait;
                dispatches = count;
            }
            return true;
        } catch (IOException | RuntimeException unavailable) {
            return false;
        }
    }
}

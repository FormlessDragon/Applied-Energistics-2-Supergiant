import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/** Join scheduling samples by request and clip concurrent event intervals to the request window. */
class PlanningTimeline {
    private static long overlap(RecordedEvent request, List<RecordedEvent> events, long thread) {
        long total = 0;
        var cursor = request.getStartTime();
        for (var event : events) {
            if (!event.getStartTime().isBefore(request.getEndTime())) break;
            if (!event.getEndTime().isAfter(cursor)) continue;
            if (thread >= 0 && (event.getThread() == null || event.getThread().getOSThreadId() != thread)) continue;
            var start = event.getStartTime().isAfter(cursor) ? event.getStartTime() : cursor;
            cursor = event.getEndTime().isAfter(request.getEndTime()) ? request.getEndTime() : event.getEndTime();
            total += Duration.between(start, cursor).toNanos();
        }
        return total;
    }

    public static void main(String[] args) throws Exception {
        var events = RecordingFile.readAllEvents(Path.of(args[0]));
        events.sort(Comparator.comparing(RecordedEvent::getStartTime));
        var schedule = new HashMap<String, RecordedEvent>();
        var compilation = new ArrayList<RecordedEvent>();
        var pauses = new ArrayList<RecordedEvent>();
        var waits = new ArrayList<RecordedEvent>();
        var requests = new ArrayList<RecordedEvent>();
        var samples = new ArrayList<RecordedEvent>();
        for (var e : events) {
            switch (e.getEventType().getName()) {
                case "ae2.Scheduling" -> {
                    if ("worker".equals(e.getString("phase"))) schedule.put(e.getString("requestId"), e);
                }
                case "ae2.CraftingRequest" -> requests.add(e);
                case "ae2.END" -> samples.add(e);
                case "jdk.Compilation" -> compilation.add(e);
                case "jdk.GCPhasePause" -> pauses.add(e);
                case "jdk.JavaMonitorWait", "jdk.ThreadPark" -> waits.add(e);
            }
        }
        System.out.println("request,network,phase,elapsedNs,ticks,betweenTicksNs,captureCpuNs,workerCpuNs,firstCpu,lastCpu,runnableNs,dispatches,jitOverlapNs,gcPauseNs,workerWaitNs,workerCapture,workerCaptureCpuNs,longestGapNs,gapBeforeTick,longestSliceNs,longestSliceTick,migrations,sharedPages,allocatedPages,allocatedIdBytes,dependencyPageBytes,ownerReturns,directIndex,indexLatencyNs,sessionCpuNs,firstTickWaitNs");
        for (var r : requests) {
            var id = r.getString("requestId");
            var s = schedule.get(id);
            int network = -1;
            String phase = r.getString("path");
            for (var sample : samples) {
                if (sample.getStartTime().isAfter(r.getStartTime())) break;
                if (sample.getEndTime().isBefore(r.getStartTime())) continue;
                network = sample.getInt("network");
                phase = sample.getString("phase");
                break;
            }
            System.out.printf("%s,%d,%s,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%b,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%d,%b,%d,%d,%d%n",
                id, network, phase, r.getDuration().toNanos(), r.getInt("ticks"), r.getLong("betweenTicks"),
                r.getLong("captureCpu"), r.getLong("workerCpu"), s == null ? -1 : s.getInt("firstCpu"),
                s == null ? -1 : s.getInt("lastCpu"), s == null ? -1 : s.getLong("runnableWait"),
                s == null ? -1 : s.getLong("dispatches"), overlap(r, compilation, -1), overlap(r, pauses, -1),
                s == null ? -1 : overlap(s, waits, s.getThread().getOSThreadId()),
                r.getBoolean("workerCapture"), r.getLong("workerCaptureCpu"),
                r.getLong("longestGap"), r.getInt("gapBeforeTick"), r.getLong("longestSlice"),
                r.getInt("longestSliceTick"), s == null ? -1 : s.getLong("migrations"),
                r.getInt("sharedDependencyPages"), r.getInt("allocatedDependencyPages"),
                r.getLong("allocatedDependencyBytes"), r.getLong("dependencyPageBytes"), r.getInt("ownerReturns"), r.getBoolean("directIndex"), r.getLong("indexLatency"),
                r.getLong("sessionCpu"), r.getLong("firstTickWait"));
        }
    }
}

package ae2.helpers.patternmodifier;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PatternModifierWarningTest {
    @Test
    void concurrentFailuresSaturateTheWarningCountAndKeepItSaturated() throws Exception {
        var countField = PatternModifierLogic.class.getDeclaredField("REENCODE_FAILURE_WARNING_COUNT");
        countField.setAccessible(true);
        var count = (AtomicInteger) countField.get(null);
        var warn = PatternModifierLogic.class.getDeclaredMethod("warnReencodeFailure", String.class, RuntimeException.class);
        warn.setAccessible(true);
        int previous = count.getAndSet(8);
        try {
            var start = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(8)) {
                var tasks = new ObjectArrayList<Future<?>>();
                for (int i = 0; i < 8; i++) {
                    tasks.add(executor.submit(() -> {
                        start.await();
                        for (int failure = 0; failure < 100; failure++) {
                            warn.invoke(null, "testing", new IllegalStateException("controlled failure"));
                        }
                        return null;
                    }));
                }
                start.countDown();
                for (var task : tasks) {
                    task.get(5, TimeUnit.SECONDS);
                }
            }
            assertEquals(9, count.get());
            warn.invoke(null, "testing again", new IllegalStateException("controlled failure"));
            assertEquals(9, count.get());
        } finally {
            count.set(previous);
        }
    }
}

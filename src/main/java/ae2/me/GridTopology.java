package ae2.me;

import it.unimi.dsi.fastutil.objects.ObjectArrayFIFOQueue;

/**
 * Keep callbacks that can reconnect a grid out of service registration and graph traversal.
 * The outermost change drains them on the calling thread, including work queued by earlier callbacks.
 */
public final class GridTopology {
    private static final ThreadLocal<GridTopology> LOCAL = ThreadLocal.withInitial(GridTopology::new);

    private final ObjectArrayFIFOQueue<Runnable> pending = new ObjectArrayFIFOQueue<>();
    private boolean active;

    private GridTopology() {
    }

    static void change(Runnable operation) {
        var state = LOCAL.get();
        if (state.active) {
            int start = state.pending.size();
            try {
                operation.run();
            } catch (RuntimeException | Error failure) {
                while (state.pending.size() > start) {
                    state.pending.dequeueLast();
                }
                throw failure;
            }
            return;
        }

        state.active = true;
        try {
            operation.run();
            state.drain();
        } finally {
            state.pending.clear();
            state.active = false;
        }
    }

    /** Runs immediately outside a change. Nested notifications are delivered in FIFO order. */
    public static void afterChange(Runnable callback) {
        var state = LOCAL.get();
        if (state.active) {
            state.pending.enqueue(callback);
        } else {
            change(callback);
        }
    }

    private void drain() {
        RuntimeException failure = null;
        while (!pending.isEmpty()) {
            var callback = pending.dequeue();
            try {
                callback.run();
            } catch (RuntimeException e) {
                // A failed observer must not strand other registrations on the old grid.
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}

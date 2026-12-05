package ae2.client.gui.starmap;

import java.util.Arrays;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;

/** Barnes-Hut repulsion for one connected component. Leaves hold a range of node indices. */
final class StarmapRepulsion {
    private static final class Helpers {
        static final ForkJoinPool POOL = new ForkJoinPool(3);
    }

    private final double[] x, y;
    private final int[] order;
    private final ForkJoinTask<?>[] tasks;
    private int[] first, end, after;
    private double[] centerX, centerY, span;
    private int cells;

    StarmapRepulsion(double[] x, double[] y) {
        this.x = x;
        this.y = y;
        order = new int[x.length];
        int lanes = Math.clamp(Math.min(x.length / 1024, Runtime.getRuntime().availableProcessors() / 3), 1, 4);
        tasks = new ForkJoinTask<?>[lanes - 1];
        first = new int[x.length];
        end = new int[x.length];
        after = new int[x.length];
        centerX = new double[x.length];
        centerY = new double[x.length];
        span = new double[x.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
    }

    void apply(double[] fx, double[] fy, double strength) {
        cells = 0;
        build(0, order.length);
        int lanes = tasks.length + 1;
        for (int i = 0; i < tasks.length; i++) {
            int lo = (int) ((long) i * order.length / lanes);
            int hi = (int) ((long) (i + 1) * order.length / lanes);
            tasks[i] = Helpers.POOL.submit(() -> repelRange(lo, hi, fx, fy, strength));
        }
        repelRange((int) ((long) tasks.length * order.length / lanes), order.length, fx, fy, strength);
        for (var task : tasks) task.join();
    }

    private void repelRange(int lo, int hi, double[] fx, double[] fy, double strength) {
        for (int k = lo; k < hi; k++) repel(order[k], fx, fy, strength);
    }

    private void build(int lo, int hi) {
        int cell = cells++;
        if (cell == first.length) {
            first = Arrays.copyOf(first, cells * 2);
            end = Arrays.copyOf(end, cells * 2);
            centerX = Arrays.copyOf(centerX, cells * 2);
            centerY = Arrays.copyOf(centerY, cells * 2);
            span = Arrays.copyOf(span, cells * 2);
            after = Arrays.copyOf(after, cells * 2);
        }
        first[cell] = lo;
        end[cell] = hi;
        double minX = x[order[lo]], maxX = minX, minY = y[order[lo]], maxY = minY;
        double sx = 0, sy = 0;
        for (int k = lo; k < hi; k++) {
            int i = order[k];
            sx += x[i];
            sy += y[i];
            minX = Math.min(minX, x[i]);
            maxX = Math.max(maxX, x[i]);
            minY = Math.min(minY, y[i]);
            maxY = Math.max(maxY, y[i]);
        }
        centerX[cell] = sx / (hi - lo);
        centerY[cell] = sy / (hi - lo);
        span[cell] = Math.max(maxX - minX, maxY - minY);
        if (hi - lo > 8 && span[cell] >= .001) {
            double midX = (maxX + minX) * .5, midY = (maxY + minY) * .5;
            int north = split(lo, hi, y, midY);
            int west = split(lo, north, x, midX);
            int east = split(north, hi, x, midX);
            if (lo < west) build(lo, west);
            if (west < north) build(west, north);
            if (north < east) build(north, east);
            if (east < hi) build(east, hi);
        }
        after[cell] = cells;
    }

    private int split(int lo, int hi, double[] coordinate, double middle) {
        for (int i = lo; i < hi; i++) {
            if (coordinate[order[i]] <= middle) {
                int swap = order[i];
                order[i] = order[lo];
                order[lo++] = swap;
            }
        }
        return lo;
    }

    private void repel(int i, double[] fx, double[] fy, double strength) {
        double px = x[i], py = y[i], forceX = 0, forceY = 0;
        for (int cell = 0; cell < cells;) {
            double dx = px - centerX[cell], dy = py - centerY[cell];
            double distance = dx * dx + dy * dy;
            int count = end[cell] - first[cell];
            if (span[cell] < .001 || span[cell] * span[cell] < .36 * distance) {
                double force = strength * count / Math.max(1, distance);
                forceX += dx * force;
                forceY += dy * force;
                cell = after[cell];
            } else if (count <= 8) {
                for (int k = first[cell]; k < end[cell]; k++) {
                    int j = order[k];
                    dx = px - x[j];
                    dy = py - y[j];
                    double force = strength / Math.max(1, dx * dx + dy * dy);
                    forceX += dx * force;
                    forceY += dy * force;
                }
                cell++;
            } else {
                cell++;
            }
        }
        fx[i] = forceX;
        fy[i] = forceY;
    }
}

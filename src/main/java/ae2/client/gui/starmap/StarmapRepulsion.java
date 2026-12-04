package ae2.client.gui.starmap;

import java.util.Arrays;

/** Barnes-Hut repulsion for one connected component. Leaves hold a range of node indices. */
final class StarmapRepulsion {
    private final double[] x, y;
    private final int[] order;
    private int[] first, end, children;
    private double[] centerX, centerY, span;
    private int cells;

    StarmapRepulsion(double[] x, double[] y) {
        this.x = x;
        this.y = y;
        order = new int[x.length];
        first = new int[x.length];
        end = new int[x.length];
        children = new int[x.length * 4];
        centerX = new double[x.length];
        centerY = new double[x.length];
        span = new double[x.length];
        for (int i = 0; i < order.length; i++) order[i] = i;
    }

    void apply(double[] fx, double[] fy, double strength) {
        cells = 0;
        build(0, order.length);
        for (int i = 0; i < order.length; i++) repel(i, 0, fx, fy, strength);
    }

    private int build(int lo, int hi) {
        int cell = cells++;
        if (cell == first.length) {
            first = Arrays.copyOf(first, cells * 2);
            end = Arrays.copyOf(end, cells * 2);
            centerX = Arrays.copyOf(centerX, cells * 2);
            centerY = Arrays.copyOf(centerY, cells * 2);
            span = Arrays.copyOf(span, cells * 2);
            children = Arrays.copyOf(children, cells * 8);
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
        int base = cell * 4;
        Arrays.fill(children, base, base + 4, -1);
        if (hi - lo <= 8 || span[cell] < .001) return cell;
        double midX = (maxX + minX) * .5, midY = (maxY + minY) * .5;
        int north = split(lo, hi, y, midY);
        int west = split(lo, north, x, midX);
        int east = split(north, hi, x, midX);
        child(base, lo, west);
        child(base + 1, west, north);
        child(base + 2, north, east);
        child(base + 3, east, hi);
        return cell;
    }

    private void child(int slot, int lo, int hi) {
        if (lo < hi) {
            int index = build(lo, hi);
            children[slot] = index;
        }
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

    private void repel(int i, int cell, double[] fx, double[] fy, double strength) {
        double dx = x[i] - centerX[cell], dy = y[i] - centerY[cell];
        double distance = dx * dx + dy * dy;
        int count = end[cell] - first[cell];
        // This opening angle also ensures a cell containing the target is never approximated.
        if (span[cell] < .001 || span[cell] * span[cell] < .36 * distance) {
            double force = strength * count / Math.max(1, distance);
            fx[i] += dx * force;
            fy[i] += dy * force;
        } else if (count <= 8) {
            for (int k = first[cell]; k < end[cell]; k++) {
                int j = order[k];
                dx = x[i] - x[j];
                dy = y[i] - y[j];
                double force = strength / Math.max(1, dx * dx + dy * dy);
                fx[i] += dx * force;
                fy[i] += dy * force;
            }
        } else {
            for (int q = 0; q < 4; q++) {
                int child = children[cell * 4 + q];
                if (child >= 0) repel(i, child, fx, fy, strength);
            }
        }
    }
}

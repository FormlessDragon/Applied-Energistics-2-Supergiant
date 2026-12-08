package ae2.client.gui.starmap;

/**
 * Visible part of the four-pixel-wide link strip, in virtual screen coordinates.
 */
final class StarmapEdge {
    private static final double HALF_WIDTH = 2;
    float x1, y1, x2, y2, nx, ny, u1, u2;

    private static boolean endpointVisible(double x, double y, double radius, int width, int height) {
        double dx = x - Math.clamp(x, 0, width), dy = y - Math.clamp(y, 0, height);
        return dx * dx + dy * dy <= radius * radius;
    }

    boolean clip(double ax, double ay, double bx, double by, double radiusA, double radiusB, int width, int height) {
        if (width <= 0 || height <= 0 || !endpointVisible(ax, ay, radiusA, width, height)
            && !endpointVisible(bx, by, radiusB, width, height)) return false;

        double dx = bx - ax, dy = by - ay;
        double length = Math.hypot(dx, dy);
        if (length <= radiusA + radiusB) return false;
        double tx = dx / length, ty = dy / length;
        double halfW = width * .5, halfH = height * .5;
        double cx = halfW - ax, cy = halfH - ay;

        // Project the viewport onto the strip's normal and tangent. Only the tangent interval needs drawing.
        double normalReach = halfW * Math.abs(ty) + halfH * Math.abs(tx);
        if (Math.abs(cy * tx - cx * ty) >= normalReach + HALF_WIDTH) return false;
        double middle = cx * tx + cy * ty;
        double reach = halfW * Math.abs(tx) + halfH * Math.abs(ty);
        double start = Math.max(radiusA, middle - reach);
        double end = Math.min(length - radiusB, middle + reach);
        if (end <= start) return false;

        double sx = ax + start * tx, sy = ay + start * ty;
        double ex = ax + end * tx, ey = ay + end * ty;
        double px = -HALF_WIDTH * ty, py = HALF_WIDTH * tx;
        if (Math.max(sx, ex) + Math.abs(px) <= 0 || Math.min(sx, ex) - Math.abs(px) >= width
            || Math.max(sy, ey) + Math.abs(py) <= 0 || Math.min(sy, ey) - Math.abs(py) >= height) return false;
        x1 = (float) sx;
        y1 = (float) sy;
        x2 = (float) ex;
        y2 = (float) ey;
        nx = (float) px;
        ny = (float) py;
        u1 = (float) (((start - radiusA) % 16) / 16);
        u2 = (float) (u1 + (end - start) / 16);
        return true;
    }
}

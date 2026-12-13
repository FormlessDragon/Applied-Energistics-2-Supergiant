package ae2.client.gui;

import java.util.List;

/**
 * Content coordinates supplied by Forge's native text-tooltip rendering path.
 */
public record TooltipImageLayout(int x, int y, int width) {
    public static final int ROW_HEIGHT = 17;

    public static int findImageLine(List<String> lines) {
        for (int i = 0, size = lines.size(); i < size; i++) {
            if (StackTooltipRenderer.isReservedTooltipLine(lines.get(i))) {
                return i;
            }
        }
        return -1;
    }

    public static TooltipImageLayout vanilla(int x, int y, int width, List<String> lines) {
        int line = findImageLine(lines);
        // Without a reserved region, there is no safe position for native image content.
        return line < 0 ? null : new TooltipImageLayout(x, y + line * 10 + (line > 0 ? 2 : 0),
            Math.max(16, width));
    }

    public int columns() {
        return Math.max(1, (width + 1) / ROW_HEIGHT);
    }

    public int contentHeight(int count, boolean hasMore) {
        return contentHeight(count, hasMore ? 10 : 0);
    }

    public int contentHeight(int count, int moreWidth) {
        int rows = (count + columns() - 1) / columns();
        if (moreWidth > 0 && (count == 0 || lastRowWidth(count) + moreWidth > width)) rows++;
        return rows * ROW_HEIGHT;
    }

    public int moreX(int count, int moreWidth) {
        return x + (lastRowWidth(count) + moreWidth <= width ? lastRowWidth(count) : 0);
    }

    public int moreY(int count, int moreWidth) {
        return y + Math.max(0, contentHeight(count, moreWidth) - ROW_HEIGHT);
    }

    private int lastRowWidth(int count) {
        return count == 0 ? 0 : ((count - 1) % columns() + 1) * ROW_HEIGHT;
    }

    public int cellX(int index) {
        return x + index % columns() * ROW_HEIGHT;
    }

    public int cellY(int index) {
        return y + index / columns() * ROW_HEIGHT;
    }
}

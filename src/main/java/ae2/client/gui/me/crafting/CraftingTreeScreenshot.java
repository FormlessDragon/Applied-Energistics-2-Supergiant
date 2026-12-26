package ae2.client.gui.me.crafting;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

import java.awt.Point;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.DataBuffer;
import java.awt.image.SinglePixelPackedSampleModel;
import java.awt.image.WritableRaster;

/**
 * ImageIO reads the PNG a row at a time. Keep the tiles in their cheapest exact representation
 * instead of allocating a second full-size ARGB surface to stitch them together.
 */
final class CraftingTreeScreenshot extends DataBuffer {
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private final int width;
    private final int height;
    private final int tileSize;
    private final int columns;
    private final Tile[] tiles;
    private long storedBytes;

    CraftingTreeScreenshot(long width, long height, int tileSize) {
        super(TYPE_INT, pixelCount(width, height));
        this.width = (int) width;
        this.height = (int) height;
        this.tileSize = tileSize;
        this.columns = Math.ceilDiv(this.width, tileSize);
        this.tiles = new Tile[columns * Math.ceilDiv(this.height, tileSize)];
    }

    private static int pixelCount(long width, long height) {
        // At most one byte per indexed pixel for the canvas bound, even for single-color tiles.
        if (width <= 0 || height <= 0 || width > MAX_BYTES / height) {
            throw tooLarge(width, height);
        }
        return (int) (width * height);
    }

    private static IllegalArgumentException tooLarge(long width, long height) {
        return new IllegalArgumentException("Crafting tree screenshot is too large: " + width + "x" + height
            + " pixels (max 256 MiB after lossless packing)");
    }

    void addTile(int x, int y, int[] pixels) {
        int index = y / tileSize * columns + x / tileSize;
        if (x % tileSize != 0 || y % tileSize != 0 || tiles[index] != null
            || pixels.length != Math.min(tileSize, width - x) * Math.min(tileSize, height - y)) {
            throw new IllegalArgumentException("Invalid screenshot tile");
        }
        var tile = Tile.pack(pixels);
        storedBytes += tile.bytes();
        if (storedBytes > MAX_BYTES) throw tooLarge(width, height);
        tiles[index] = tile;
    }

    long storedBytes() {
        return storedBytes;
    }

    BufferedImage image() {
        int[] masks = {0xff0000, 0xff00, 0xff, 0xff000000};
        var model = new SinglePixelPackedSampleModel(TYPE_INT, width, height, masks);
        var raster = new WritableRaster(model, this, new Point()) { };
        return new BufferedImage(ColorModel.getRGBdefault(), raster, false, null);
    }

    @Override
    public int getElem(int bank, int index) {
        int y = index / width;
        int x = index - y * width;
        int column = x / tileSize;
        var tile = tiles[y / tileSize * columns + column];
        int stride = Math.min(tileSize, width - column * tileSize);
        return tile.argb(y % tileSize * stride + x % tileSize);
    }

    @Override
    public void setElem(int bank, int index, int value) {
        throw new UnsupportedOperationException("Read-only screenshot");
    }

    private record Tile(int[] colors, byte[] small, short[] large) {
        static Tile pack(int[] pixels) {
            var palette = new Int2IntOpenHashMap();
            palette.defaultReturnValue(-1);
            for (int color : pixels) {
                palette.putIfAbsent(color, palette.size());
                if (palette.size() > 65536 || palette.size() * 4L >= pixels.length * 3L) {
                    return new Tile(pixels, null, null);
                }
            }
            int[] colors = new int[palette.size()];
            for (var it = palette.int2IntEntrySet().fastIterator(); it.hasNext(); ) {
                var entry = it.next();
                colors[entry.getIntValue()] = entry.getIntKey();
            }
            if (colors.length == 1) return new Tile(colors, null, null);
            if (colors.length <= 256) {
                byte[] indices = new byte[pixels.length];
                for (int i = 0; i < pixels.length; i++) indices[i] = (byte) palette.get(pixels[i]);
                return new Tile(colors, indices, null);
            }
            if (colors.length * 2L >= pixels.length) return new Tile(pixels, null, null);
            short[] indices = new short[pixels.length];
            for (int i = 0; i < pixels.length; i++) indices[i] = (short) palette.get(pixels[i]);
            return new Tile(colors, null, indices);
        }

        int argb(int index) {
            if (small != null) return colors[Byte.toUnsignedInt(small[index])];
            if (large != null) return colors[Short.toUnsignedInt(large[index])];
            return colors[colors.length == 1 ? 0 : index];
        }

        long bytes() {
            return 4L * colors.length + (small == null ? 0 : small.length) + (large == null ? 0 : 2L * large.length);
        }
    }
}

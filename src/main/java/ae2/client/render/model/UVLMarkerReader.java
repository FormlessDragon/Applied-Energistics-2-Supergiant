package ae2.client.render.model;

import com.google.gson.Gson;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import org.apache.commons.io.input.CloseShieldInputStream;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.SequenceInputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

final class UVLMarkerReader {
    private static final Gson GSON = new Gson();
    private static final int PROBE_LIMIT = 64 * 1024;

    private UVLMarkerReader() {
    }

    static boolean accepts(IResourceManager manager, ResourceLocation model) throws IOException {
        String path = model.getPath();
        if (!path.startsWith("models/")) {
            path = "models/" + path;
        }
        var location = new ResourceLocation(model.getNamespace(), path + ".json");
        var resource = manager.getResource(location);
        try (var input = resource.getInputStream()) {
            return hasMarker(input);
        } finally {
            // A model stream close failure rejects the model, as before. Also release the pack's
            // optional .mcmeta stream, without making its cleanup part of the marker decision.
            try {
                resource.close();
            } catch (Exception ignored) {
            }
        }
    }

    static boolean hasMarker(InputStream source) throws IOException {
        if (Charset.defaultCharset() != StandardCharsets.UTF_8) {
            return parse(source);
        }

        // A UTF-8 spelling of ae2_uvl_marker must contain literal "uvl" or a JSON escape.
        // Only reject after EOF. A possible match always goes through the original Gson adapter.
        int capacity = initialCapacity(source);
        if (capacity > PROBE_LIMIT) {
            return parse(source);
        }
        byte[] prefix = new byte[capacity];
        int used = 0;
        while (used < PROBE_LIMIT) {
            if (used == prefix.length) {
                prefix = Arrays.copyOf(prefix, Math.min(PROBE_LIMIT, used * 4));
            }
            int count = source.read(prefix, used, prefix.length - used);
            if (count < 0) {
                return false;
            }
            int start = used;
            used += count;
            if (count == 0 || couldHaveMarker(prefix, start, used)) {
                break;
            }
        }
        // Replay the same open stream, including for non-seekable or mutable resources.
        return parse(new SequenceInputStream(new ByteArrayInputStream(prefix, 0, used),
            CloseShieldInputStream.wrap(source)));
    }

    private static int initialCapacity(InputStream source) {
        // ZIP streams often know the exact uncompressed size. Leave room to observe EOF,
        // but never trust this estimate as a length or as evidence that the file is empty.
        try {
            return Math.clamp((long) source.available() + 1, 256, PROBE_LIMIT + 1);
        } catch (IOException | RuntimeException ignored) {
            return 512;
        }
    }

    private static boolean couldHaveMarker(byte[] prefix, int start, int end) {
        for (int i = start; i < end; i++) {
            if (prefix[i] == '\\' || prefix[i] == 'l' && i >= 2 && prefix[i - 1] == 'v' && prefix[i - 2] == 'u') {
                return true;
            }
        }
        return false;
    }

    private static boolean parse(InputStream input) {
        Marker marker = GSON.fromJson(new InputStreamReader(input), Marker.class);
        return marker != null && marker.ae2_uvl_marker;
    }

    private static final class Marker {
        boolean ae2_uvl_marker;
    }
}

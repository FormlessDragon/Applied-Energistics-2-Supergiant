package ae2.client.render.model;

import com.google.gson.Gson;
import net.minecraft.client.resources.FallbackResourceManager;
import net.minecraft.client.resources.IResourcePack;
import net.minecraft.client.resources.data.MetadataSerializer;
import net.minecraft.util.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Proxy;
import java.nio.charset.Charset;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UVLMarkerReaderTest {
    private static final Gson GSON = new Gson();
    private static final String YES = "{\"ae2_uvl_marker\":true}";
    private static final ResourceLocation MODEL = new ResourceLocation("other", "block/example");

    private static final class OriginalMarker {
        boolean ae2_uvl_marker;
    }

    private static boolean original(byte[] data) {
        try (var reader = new InputStreamReader(new ByteArrayInputStream(data))) {
            var marker = GSON.fromJson(reader, OriginalMarker.class);
            return marker != null && marker.ae2_uvl_marker;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean probe(InputStream stream) {
        try (stream) {
            return UVLMarkerReader.hasMarker(stream);
        } catch (Exception ignored) {
            return false;
        }
    }

    @Test
    void matchesOriginalGsonIncludingDuplicatesEscapesAndInvalidTails() {
        String[] cases = {"", "null", "true", "[]", "[" + YES + "]", "{}", YES, "\ufeff" + YES,
            "{nested:" + YES + "}", "{note:'ae2_uvl_marker'}", "/* ae2_uvl_marker */ {}",
            "{'ae2_uvl_marker':'True'}", "{ae2_uvl_marker:true}", "{\"ae2_\\u0075vl_marker\":true}",
            "{\"ae2_uv\\u006c_marker\":\"tr\\u0075e\"}", "{AE2_UVL_MARKER:true}", YES + " {}",
            YES + " // trailing", YES + " broken", "{ae2_uvl_marker:true,broken:[1,2}",
            "{ae2_uvl_marker:true,ae2_uvl_marker:null}", "{ae2_uvl_marker:true,ae2_uvl_marker:false}",
            "{ae2_uvl_marker:0,ae2_uvl_marker:true}", "{ae2_uvl_marker:false,ae2_uvl_marker:'TRUE'}",
            "{ae2_uvl_marker:true,ae2_uvl_marker:[]}", "{ae2_uvl_marker:{}}", "{ae2_uvl_marker:1}",
            "{ae2_uvl_marker:null}", "{ae2_uvl_marker:' true '}", "{ae2_uvl_marker:'yes'}",
            "{\"中文\":\"☃\",\"ae2_uvl_marker\":true}", ")]}'\n" + YES};
        for (String json : cases) {
            byte[] data = json.getBytes(Charset.defaultCharset());
            assertEquals(original(data), probe(new ByteArrayInputStream(data)), json);
        }
        byte[] malformed = "{note:'?',ae2_uvl_marker:true}".getBytes(Charset.defaultCharset());
        malformed[7] = (byte) 0xff;
        assertEquals(original(malformed), probe(new ByteArrayInputStream(malformed)));
    }

    @Test
    void shortReadsAndWrongLengthHintsNeverTruncateTheDocument() {
        for (int pad : new int[]{0, 248, 249, 250, 504, 505, 65527, 65528, 65536, 100000}) {
            for (String tail : new String[]{YES, YES + " false", "{\"ae2_\\u0075vl_marker\":true}", "{}"}) {
                byte[] bytes = (" ".repeat(pad) + tail).getBytes(Charset.defaultCharset());
                boolean expected = original(bytes);
                for (int hint : new int[]{0, 1, 512, Integer.MAX_VALUE}) {
                    var stream = new ByteArrayInputStream(bytes) {
                        @Override public int available() { return hint; }
                        @Override public boolean markSupported() { return false; }
                        @Override public void reset() { throw new AssertionError("Unexpected rewind"); }
                        @Override public int read(byte[] b, int off, int len) {
                            return super.read(b, off, Math.min(7, len));
                        }
                    };
                    assertEquals(expected, probe(stream), "pad=" + pad + " hint=" + hint + " tail=" + tail);
                }
            }
        }
        assertTrue(probe(new ByteArrayInputStream(YES.getBytes(Charset.defaultCharset())) {
            @Override public int available() { throw new UnsupportedOperationException(); }
        }));
    }

    @Test
    void packSelectionAndMutableDataFollowTheCurrentManagerAndCloseBothStreams() {
        var lower = new Pack(YES);
        var upper = new Pack("{}");
        var metadata = new Pack(null);
        metadata.metadata = true;
        var manager = manager(lower, upper, metadata);
        assertFalse(accepts(manager, MODEL));
        assertEquals(0, lower.opens);
        assertEquals(1, upper.closes);
        assertEquals(1, metadata.closes);
        upper.json = YES;
        assertTrue(accepts(manager, new ResourceLocation("other", "models/block/example")));
        upper.json = null;
        assertTrue(accepts(manager, MODEL));
        lower.json = "{ae2_uvl_marker:true,";
        assertFalse(accepts(manager, MODEL));
        lower.json = null;
        assertFalse(accepts(manager, MODEL));
        lower.json = YES;
        assertTrue(accepts(manager, MODEL));
        assertEquals(2, upper.opens);
        assertEquals(3, lower.opens);
        assertEquals(5, metadata.opens);
        assertEquals(upper.opens, upper.closes);
        assertEquals(lower.opens, lower.closes);
        assertEquals(metadata.opens, metadata.closes);
        assertFalse(accepts(manager, new ResourceLocation("ae2", "block/example")));
        assertFalse(accepts(manager, new ResourceLocation("other", "models/models/block/example")));
    }

    @Test
    void ioFailuresRejectOnlyTheCurrentAttempt() {
        var pack = new Pack(YES);
        var manager = manager(pack);
        pack.failRead = true;
        assertFalse(accepts(manager, MODEL));
        pack.failRead = false;
        pack.failClose = true;
        assertFalse(accepts(manager, MODEL));
        pack.failClose = false;
        assertTrue(accepts(manager, MODEL));
        assertEquals(3, pack.opens);
        assertEquals(3, pack.closes);
        var metadata = new Pack(null);
        metadata.metadata = true;
        metadata.failClose = true;
        assertTrue(accepts(manager(pack, metadata), MODEL));
        assertEquals(1, metadata.closes);
    }

    @Test
    void nestedAndConcurrentLookupsDoNotShareModelBytesOrResults() throws Exception {
        var outer = new Pack(YES);
        var inner = manager(new Pack("{}"));
        outer.onRead = () -> assertFalse(accepts(inner, MODEL));
        assertTrue(accepts(manager(outer), MODEL));
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> repeatLookups(YES, true));
            var second = pool.submit(() -> repeatLookups("{}", false));
            first.get();
            second.get();
        }
    }

    private static void repeatLookups(String json, boolean expected) {
        var pack = new Pack(json);
        var manager = manager(pack);
        for (int i = 0; i < 100; i++) {
            assertEquals(expected, accepts(manager, MODEL));
        }
        assertEquals(100, pack.opens);
        assertEquals(pack.opens, pack.closes);
    }

    private static boolean accepts(FallbackResourceManager manager, ResourceLocation location) {
        try {
            return UVLMarkerReader.accepts(manager, location);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static FallbackResourceManager manager(Pack... packs) {
        var manager = new FallbackResourceManager(new MetadataSerializer());
        for (var pack : packs) {
            manager.addResourcePack((IResourcePack) Proxy.newProxyInstance(IResourcePack.class.getClassLoader(),
                new Class<?>[]{IResourcePack.class}, (_, method, args) -> switch (method.getName()) {
                    case "getPackName" -> "same-name";
                    case "resourceExists" -> pack.exists((ResourceLocation) args[0]);
                    case "getInputStream" -> pack.open();
                    default -> throw new AssertionError(method);
                }));
        }
        return manager;
    }

    private static final class Pack {
        String json;
        boolean metadata;
        boolean failRead;
        boolean failClose;
        int opens;
        int closes;
        Runnable onRead;

        Pack(String json) {
            this.json = json;
        }

        boolean exists(ResourceLocation location) {
            return "other".equals(location.getNamespace()) && switch (location.getPath()) {
                case "models/block/example.json" -> json != null;
                case "models/block/example.json.mcmeta" -> metadata;
                default -> false;
            };
        }

        InputStream open() {
            opens++;
            var bytes = new ByteArrayInputStream((metadata ? "{}" : json).getBytes(Charset.defaultCharset()));
            return new InputStream() {
                private boolean closed;

                @Override public int read() throws IOException {
                    if (metadata) throw new AssertionError("Unexpected metadata parse");
                    if (failRead) throw new IOException("read");
                    if (onRead != null) {
                        var action = onRead;
                        onRead = null;
                        action.run();
                    }
                    return bytes.read();
                }

                @Override public void close() throws IOException {
                    if (closed) return;
                    closed = true;
                    closes++;
                    if (failClose) throw new IOException("close");
                }
            };
        }
    }
}

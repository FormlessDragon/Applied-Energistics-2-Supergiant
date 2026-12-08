package ae2.integration.modules.waila;

import ae2.api.integrations.igtooltip.styles.NumberFormat;
import ae2.api.integrations.igtooltip.styles.ProgressStyle;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WailaTooltipBuilderTest {
    @Test
    void flattenedLayoutsRetainInsertionOrderAndCompleteProgressLabels() {
        var lines = new ArrayList<String>();
        var builder = new WailaTooltipBuilder(lines);
        builder.addLine("before");
        var row = builder.horizontal();
        row.progress(Long.MAX_VALUE - 1, Long.MAX_VALUE,
            new ProgressStyle().numberFormat(NumberFormat.NONE).prefix("工位 12.34%"));
        row.vertical().progress(Long.MAX_VALUE, Long.MAX_VALUE, new ProgressStyle().prefix("energy ").suffix(" AE"));
        builder.progress(1, 2, new ProgressStyle().showText(false));
        builder.addLine("after");
        assertEquals(List.of("before", "工位 12.34%", "energy 9223372036854775807 AE", "after"), lines);
        assertTrue(builder.extension(String.class).isEmpty());
        assertEquals("-9,223,372,036,854,775,808", NumberFormat.COMMAS.format(Long.MIN_VALUE));
        assertEquals("-9.2E", NumberFormat.COMPACT.format(Long.MIN_VALUE));
    }

    @Test
    void commonApiAndWailaResolveAndRunWithoutLoadingAnyTopClass() throws Exception {
        var requestedTopClasses = new ArrayList<String>();
        var parent = getClass().getClassLoader();
        var isolated = new ClassLoader(parent) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (name.startsWith("mcjty.theoneprobe.") || name.startsWith("ae2.api.integrations.theoneprobe.")) {
                    requestedTopClasses.add(name);
                    throw new ClassNotFoundException(name);
                }
                if (!name.startsWith("ae2.api.integrations.igtooltip.")
                    && !name.startsWith("ae2.integration.modules.waila.")) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    var loaded = findLoadedClass(name);
                    if (loaded == null) {
                        try (var stream = parent.getResourceAsStream(name.replace('.', '/') + ".class")) {
                            if (stream == null) throw new ClassNotFoundException(name);
                            var bytes = stream.readAllBytes();
                            loaded = defineClass(name, bytes, 0, bytes.length);
                        } catch (IOException e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            }
        };
        for (var name : List.of("TooltipProvider", "TooltipBuilder", "CommonRegistration", "ClientRegistration")) {
            Class.forName("ae2.api.integrations.igtooltip." + name, true, isolated).getDeclaredMethods();
        }
        for (var name : List.of("WailaModule", "WailaBlockEntityInfoProvider", "WailaEntityInfoProvider")) {
            Class.forName("ae2.integration.modules.waila." + name, true, isolated).getDeclaredMethods();
        }
        var type = Class.forName("ae2.integration.modules.waila.WailaTooltipBuilder", true, isolated);
        var constructor = type.getDeclaredConstructor(List.class);
        constructor.setAccessible(true);
        var lines = new ArrayList<String>();
        var builder = constructor.newInstance(lines);
        var api = Class.forName("ae2.api.integrations.igtooltip.TooltipBuilder", true, isolated);
        api.getMethod("progress", long.class, long.class).invoke(builder, Long.MAX_VALUE, Long.MAX_VALUE);
        assertEquals(List.of(Long.toString(Long.MAX_VALUE)), lines);
        assertTrue(requestedTopClasses.isEmpty(), requestedTopClasses.toString());
    }
}

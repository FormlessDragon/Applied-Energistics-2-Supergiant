package ae2.integration.modules.theoneprobe;

import ae2.api.integrations.theoneprobe.TopBlockContext;
import ae2.api.integrations.theoneprobe.TopIntegration;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import mcjty.theoneprobe.api.IElement;
import mcjty.theoneprobe.api.IElementFactory;
import mcjty.theoneprobe.api.IEntityDisplayOverride;
import mcjty.theoneprobe.api.IOverlayRenderer;
import mcjty.theoneprobe.api.IOverlayStyle;
import mcjty.theoneprobe.api.IProbeHitData;
import mcjty.theoneprobe.api.IProbeInfo;
import mcjty.theoneprobe.api.IProbeInfoProvider;
import mcjty.theoneprobe.api.ITheOneProbe;
import mcjty.theoneprobe.api.ProbeMode;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.init.Bootstrap;
import net.minecraft.world.World;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TopIntegrationTest {
    private static final List<String> registrations = new ArrayList<>();
    private static int elementId;
    private static ITheOneProbe api;

    @Test
    void servicesRegisterOnceInOrderAndRetainNativeFactoriesOverridesAndHud() {
        Bootstrap.register();
        var factories = new ArrayList<IElementFactory>();
        var providers = new ArrayList<IProbeInfoProvider>();
        var entityOverrides = new ArrayList<IEntityDisplayOverride>();
        var overlayInfo = new ProbeInfoRecorder();
        var overlayStyles = new ArrayList<IOverlayStyle>();
        var overlayStyle = (IOverlayStyle) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{IOverlayStyle.class}, (proxy, method, args) -> proxy);
        var renderer = new IOverlayRenderer() {
            public IOverlayStyle createDefaultStyle() {
                return overlayStyle;
            }

            public IProbeInfo createProbeInfo() {
                return overlayInfo.info;
            }

            public void render(IOverlayStyle style, IProbeInfo info) {
                assertSame(overlayInfo.info, info);
                overlayStyles.add(style);
            }
        };
        var top = (ITheOneProbe) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ITheOneProbe.class},
            (proxy, method, args) -> {
                return switch (method.getName()) {
                    case "registerProvider" -> {
                        providers.add((IProbeInfoProvider) args[0]);
                        yield null;
                    }
                    case "registerEntityDisplayOverride" -> {
                        entityOverrides.add((IEntityDisplayOverride) args[0]);
                        yield null;
                    }
                    case "registerElementFactory" -> {
                        factories.add((IElementFactory) args[0]);
                        yield 73 + factories.size() - 1;
                    }
                    case "getElementFactory" -> factories.get((int) args[0] - 73);
                    case "getOverlayRenderer" -> renderer;
                    default -> null;
                };
            });
        new TheOneProbeModule().apply(top);
        new TheOneProbeModule().apply(top);
        assertEquals(List.of("first", "second"), registrations);
        assertSame(top, api);
        assertEquals(73, elementId);
        assertEquals(2, providers.size());

        var info = new ProbeInfoRecorder();
        providers.getLast().addProbeInfo(ProbeMode.NORMAL, info.info, null, null, Blocks.STONE.getDefaultState(), null);
        assertEquals("horizontal", info.calls.getFirst().method());
        assertEquals("AE", info.calls.getFirst().child().calls.getFirst().arguments().getFirst());
        var element = (IElement) info.calls.getFirst().child().calls.get(1).arguments().getFirst();
        assertEquals(73, element.getID());
        var buffer = Unpooled.buffer();
        try {
            element.toBytes(buffer);
            var decoded = (SampleElement) api.getElementFactory(element.getID()).createElement(buffer);
            assertEquals(Long.MAX_VALUE, decoded.value());
            assertEquals(24, decoded.getWidth());
            assertEquals(8, decoded.getHeight());
        } finally {
            buffer.release();
        }
        assertTrue(entityOverrides.getFirst().overrideStandardInfo(ProbeMode.EXTENDED, info.info, null, null, null, null));
        assertFalse(entityOverrides.getFirst().overrideStandardInfo(ProbeMode.NORMAL, info.info, null, null, null, null));

        // Client event code can retain the native API and draw a completely independent HUD.
        var hud = api.getOverlayRenderer();
        var style = hud.createDefaultStyle().location(10, -1, 20, -1).boxColor(0x80000000)
                       .borderColor(0xff00ff00).borderThickness(2).borderOffset(3);
        hud.createProbeInfo().text("independent HUD");
        hud.render(style, overlayInfo.info);
        assertEquals(1, overlayStyles.size());
        assertSame(overlayStyle, overlayStyles.getFirst());
    }

    public static class FirstIntegration implements TopIntegration {
        @Override
        public void register(ITheOneProbe top) {
            registrations.add("first");
            api = top;
            elementId = top.registerElementFactory(buf -> new SampleElement(elementId, buf.readLong()));
            top.registerProvider(new IProbeInfoProvider() {
                public String getID() {
                    return "test:ordinary_block";
                }

                public void addProbeInfo(ProbeMode mode, IProbeInfo info,
                                         EntityPlayer player, World world,
                                         IBlockState state, IProbeHitData hit) {
                    if (state.getBlock() == Blocks.STONE) {
                        var builder = new TopTooltipBuilder(new TopBlockContext(mode, info, player, world, state, hit));
                        var row = builder.horizontal();
                        row.text("AE");
                        // A native custom element in the same nested row.
                        row.extension(TopBlockContext.class).orElseThrow().info()
                           .element(new SampleElement(elementId, Long.MAX_VALUE));
                        row.vertical().text("nested");
                    }
                }
            });
            top.registerEntityDisplayOverride((mode, info, player, world, entity, hit) -> {
                info.text("custom entity title");
                return mode == ProbeMode.EXTENDED;
            });
            top.registerBlockDisplayOverride((mode, info, player, world, state, hit) -> false);
            top.registerProbeConfigProvider(new AEConfigProvider());
            top.createProbeConfig();
        }
    }

    public static class SecondIntegration implements TopIntegration {
        @Override
        public void register(ITheOneProbe top) {
            registrations.add("second");
        }
    }

    private record SampleElement(int id, long value) implements IElement {
        public void render(int x, int y) {
        }

        public int getWidth() {
            return 24;
        }

        public int getHeight() {
            return 8;
        }

        public void toBytes(ByteBuf buf) {
            buf.writeLong(value);
        }

        public int getID() {
            return id;
        }
    }
}

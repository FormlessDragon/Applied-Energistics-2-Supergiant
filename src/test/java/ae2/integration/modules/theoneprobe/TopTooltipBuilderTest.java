package ae2.integration.modules.theoneprobe;

import ae2.api.integrations.igtooltip.styles.Alignment;
import ae2.api.integrations.igtooltip.styles.EntityStyle;
import ae2.api.integrations.igtooltip.styles.IconStyle;
import ae2.api.integrations.igtooltip.styles.ItemStyle;
import ae2.api.integrations.igtooltip.styles.LayoutStyle;
import ae2.api.integrations.igtooltip.styles.NumberFormat;
import ae2.api.integrations.igtooltip.styles.ProgressStyle;
import ae2.api.integrations.theoneprobe.TopBlockContext;
import ae2.api.integrations.theoneprobe.TopEntityContext;
import ae2.util.CollectionLoops;
import mcjty.theoneprobe.api.ElementAlignment;
import mcjty.theoneprobe.api.IEntityStyle;
import mcjty.theoneprobe.api.IIconStyle;
import mcjty.theoneprobe.api.IItemStyle;
import mcjty.theoneprobe.api.ILayoutStyle;
import mcjty.theoneprobe.api.IProbeHitData;
import mcjty.theoneprobe.api.IProgressStyle;
import mcjty.theoneprobe.api.ProbeMode;
import net.minecraft.entity.Entity;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static net.minecraft.util.EnumFacing.UP;
import static net.minecraft.util.math.BlockPos.ORIGIN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TopTooltipBuilderTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void nestedLayoutsExposeTheActualChildAndPreserveNativeHitAndMode() {
        var root = new ProbeInfoRecorder();
        var hit = new IProbeHitData() {
            public BlockPos getPos() {
                return ORIGIN;
            }

            public EnumFacing getSideHit() {
                return UP;
            }

            public Vec3d getHitVec() {
                return new Vec3d(0.2, 1, 0.7);
            }

            public ItemStack getPickBlock() {
                return ItemStack.EMPTY;
            }
        };
        var context = new TopBlockContext(ProbeMode.EXTENDED, root.info, null, null, null, hit);
        var builder = new TopTooltipBuilder(context);
        var row = builder.horizontal(new LayoutStyle().spacing(3).borderColor(0x12345678).alignment(Alignment.CENTER));
        row.addLine("AE");
        var nativeContext = row.extension(TopBlockContext.class).orElseThrow();
        nativeContext.info().text("native");
        var column = row.vertical();
        column.addLine("nested");
        builder.addLine("root");

        assertSame(context, builder.extension(TopBlockContext.class).orElseThrow());
        assertTrue(row.extension(TopEntityContext.class).isEmpty());
        assertSame(hit, nativeContext.hit());
        assertEquals(ProbeMode.EXTENDED, nativeContext.mode());
        var rowNode = root.calls.getFirst().child();
        assertSame(rowNode.info, nativeContext.info());
        assertEquals(List.of("text", "text", "vertical"), CollectionLoops.mapImmutable(rowNode.calls, ProbeInfoRecorder.Call::method));
        assertSame(rowNode.calls.get(2).child().info, column.extension(TopBlockContext.class).orElseThrow().info());
        var style = (ILayoutStyle) root.calls.getFirst().arguments().getFirst();
        assertEquals(3, style.getSpacing());
        assertEquals(0x12345678, style.getBorderColor());
        assertEquals(ElementAlignment.ALIGN_CENTER, style.getAlignment());

        var entity = new TopTooltipBuilder(new TopEntityContext(ProbeMode.DEBUG, root.info, null, null, null, null));
        assertEquals(ProbeMode.DEBUG, entity.horizontal().vertical().extension(TopEntityContext.class).orElseThrow().mode());
    }

    @Test
    void progressPreservesLongsAllStylesAndEachNumberFormat() {
        var root = new ProbeInfoRecorder();
        var builder = new TopTooltipBuilder(root.info);
        long current = 9_007_199_254_740_993L;
        for (var format : NumberFormat.values()) {
            builder.progress(current, Long.MAX_VALUE, new ProgressStyle().width(173).height(19)
                                                                         .borderColor(1).backgroundColor(2).filledColor(3).alternateFilledColor(4)
                                                                         .showText(false).prefix("label").suffix("suffix").numberFormat(format).lifeBar(true).armorBar(true));
            var call = root.calls.getLast();
            assertEquals(current, call.arguments().get(0));
            assertEquals(Long.MAX_VALUE, call.arguments().get(1));
            var style = (IProgressStyle) call.arguments().get(2);
            assertEquals(173, style.getWidth());
            assertEquals(19, style.getHeight());
            assertEquals(1, style.getBorderColor());
            assertEquals(2, style.getBackgroundColor());
            assertEquals(3, style.getFilledColor());
            assertEquals(4, style.getAlternatefilledColor());
            assertFalse(style.isShowText());
            assertEquals("label", style.getPrefix());
            assertEquals("suffix", style.getSuffix());
            assertEquals(format.name(), style.getNumberFormat().name());
            assertTrue(style.isLifeBar());
            assertTrue(style.isArmorBar());
        }
        builder.progress(-1, 0);
        var style = (IProgressStyle) root.calls.getLast().arguments().get(2);
        var defaults = root.info.defaultProgressStyle();
        assertEquals(defaults.getWidth(), style.getWidth());
        assertEquals(defaults.getFilledColor(), style.getFilledColor());
        assertEquals(defaults.getNumberFormat(), style.getNumberFormat());
        assertEquals(-1L, root.calls.getLast().arguments().getFirst());
    }

    @Test
    void elementKindsKeepTheirOwnDimensionsAndTextureCoordinates() {
        var root = new ProbeInfoRecorder();
        var builder = new TopTooltipBuilder(root.info);
        builder.item(ItemStack.EMPTY, new ItemStyle().width(20).height(21));
        var item = (IItemStyle) root.calls.getLast().arguments().get(1);
        assertEquals(20, item.getWidth());
        assertEquals(21, item.getHeight());
        builder.itemLabel(ItemStack.EMPTY);
        assertEquals("itemLabel", root.calls.getLast().method());
        builder.entity("minecraft:pig", new EntityStyle().width(22).height(23).scale(0.5f));
        var entity = (IEntityStyle) root.calls.getLast().arguments().get(1);
        assertEquals(22, entity.getWidth());
        assertEquals(23, entity.getHeight());
        assertEquals(0.5f, entity.getScale());
        builder.entity((Entity) null, new EntityStyle().width(24));
        assertEquals(24, ((IEntityStyle) root.calls.getLast().arguments().get(1)).getWidth());
        var texture = new ResourceLocation("addon", "textures/progress.png");
        builder.icon(texture, 4, 5, 6, 7, new IconStyle().width(8).height(9).textureWidth(256).textureHeight(128));
        assertEquals(List.of(texture, 4, 5, 6, 7), root.calls.getLast().arguments().subList(0, 5));
        var icon = (IIconStyle) root.calls.getLast().arguments().get(5);
        assertEquals(8, icon.getWidth());
        assertEquals(9, icon.getHeight());
        assertEquals(256, icon.getTextureWidth());
        assertEquals(128, icon.getTextureHeight());
    }
}

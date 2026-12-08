package ae2.integration.modules.uie;

import ae2.api.stacks.AEFluidKey;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.cells.IStackTooltipDataProvider;
import ae2.items.storage.StorageCellTooltipComponent;
import neofontrender.api.client.tooltip.NfrTooltipApi;
import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraftforge.fluids.FluidRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UieTooltipCompatTest {
    private static final String RESERVED = "\u00a70\u00a7r\u00a70\u00a7r\u00a0";

    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    @Test
    void providerRetainsNativeFluidsAmountsAndUpgradeDataWithoutItemConversion() {
        var fluid = new GenericStack(AEFluidKey.of(FluidRegistry.WATER), Long.MAX_VALUE);
        var upgrades = List.of(new ItemStack(new Item(), 3));
        var data = new StorageCellTooltipComponent(upgrades, List.of(fluid), true, true);
        var cell = new ItemStack(new TestCell(data));
        var lines = List.of("cell", RESERVED, RESERVED, "ALT action");

        var document = UieTooltipCompat.Backend.createDocument(cell, lines).orElseThrow();
        assertEquals(1, document.nodes.size());
        var node = assertInstanceOf(UieTooltipCompat.Backend.NativeContent.class, document.nodes.getFirst());
        assertSame(data, node.data());
        assertSame(fluid, node.data().content().getFirst());
        assertSame(upgrades.getFirst(), node.data().upgrades().getFirst());
        assertEquals(Long.MAX_VALUE, node.data().content().getFirst().amount());
        assertTrue(node.data().hasMoreContent());
        assertTrue(node.data().showAmounts());
        assertTrue(UieTooltipCompat.Backend.createDocument(cell, List.of("cell", "ALT action")).isEmpty());
    }

    @Test
    void reservedRowsBecomeNativeTextWithoutMovingFollowingActionHintsOrForeignNodes() {
        var data = new StorageCellTooltipComponent(List.of(),
            List.of(new GenericStack(AEFluidKey.of(FluidRegistry.WATER), 123)), false, true);
        var nativeNode = new UieTooltipCompat.Backend.NativeContent(data);
        var foreignNode = new NfrTooltipApi.TextNode("other mod", 0xFFFFFF, false);
        var source = new NfrTooltipApi.TooltipDocument(null,
            List.of("cell", "bytes", RESERVED, RESERVED, "ALT action", "owner"), List.of(nativeNode, foreignNode));

        var normalized = UieTooltipCompat.Backend.normalizeDocument(source, null);
        assertEquals(5, normalized.lines.size());
        assertEquals(List.of("cell", "bytes"), normalized.lines.subList(0, 2));
        assertTrue(normalized.lines.get(2).startsWith("<ae2:cell "));
        assertEquals(List.of("ALT action", "owner"), normalized.lines.subList(3, 5));
        assertEquals(source.nodes, normalized.nodes);
        assertSame(normalized, UieTooltipCompat.Backend.normalizeDocument(normalized, null));
        // Rendering middleware must not mutate the original Forge lines used on native fallback.
        assertEquals(List.of("cell", "bytes", RESERVED, RESERVED, "ALT action", "owner"), source.lines);
    }

    @Test
    void middlewareLeavesOtherTooltipsAndNativeFallbackPlaceholdersUntouched() {
        var source = NfrTooltipApi.TooltipDocument.builder(null, List.of("item", RESERVED)).build();
        assertSame(source, UieTooltipCompat.Backend.normalizeDocument(source, null));
        assertTrue(UieTooltipCompat.Backend.createDocument(ItemStack.EMPTY, source.lines).isEmpty());
        assertEquals(-1, UieTooltipCompat.Backend.findAnchor(List.of("item", "other mod")));
    }

    private static final class TestCell extends Item implements IStackTooltipDataProvider {
        private final StorageCellTooltipComponent data;

        private TestCell(StorageCellTooltipComponent data) {
            this.data = data;
        }

        @Override
        public Optional<StorageCellTooltipComponent> getStackTooltipData(ItemStack stack) {
            return Optional.of(data);
        }
    }
}

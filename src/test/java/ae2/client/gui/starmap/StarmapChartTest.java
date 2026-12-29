package ae2.client.gui.starmap;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.container.me.starmap.StarmapSessionRows;
import ae2.core.AEConfig;
import ae2.core.network.StarmapWindowMessage;
import ae2.starmap.StarmapGrid;
import ae2.starmap.StarmapWire;
import ae2.text.TextComponents;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.util.text.TextComponentTranslation;
import net.minecraft.util.text.translation.LanguageMap;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.awt.geom.Line2D;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import static java.util.Objects.requireNonNull;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapChartTest {
    private static Field sideDelegate;
    private static Object previousSide;

    @BeforeAll
    static void bootstrap() throws ReflectiveOperationException {
        sideDelegate = FMLCommonHandler.class.getDeclaredField("sidedDelegate");
        sideDelegate.setAccessible(true);
        previousSide = sideDelegate.get(FMLCommonHandler.instance());
        if (previousSide == null) {
            var sidedHandler = Proxy.newProxyInstance(IFMLSidedHandler.class.getClassLoader(), new Class<?>[]{IFMLSidedHandler.class},
                (_, method, _) -> {
                    if (method.getName().equals("getSide")) return Side.SERVER;
                    throw new AssertionError(method);
                });
            sideDelegate.set(FMLCommonHandler.instance(), sidedHandler);
        }
        Bootstrap.register();
        AEConfig.init();
    }

    @AfterAll
    static void cleanup() throws IllegalAccessException {
        sideDelegate.set(FMLCommonHandler.instance(), previousSide);
    }

    private static AEItemKey key(Item item) {
        return AEItemKey.of(new ItemStack(item));
    }

    private static NBTTagCompound row(Item definition, Item output, boolean draft, Item... inputs) {
        var tag = new NBTTagCompound();
        tag.setTag("definition", key(definition).toTag());
        var stack = key(output).toTagGeneric();
        stack.setLong(GenericStack.AMOUNT_FIELD, 3);
        tag.setTag("output", stack);
        tag.setBoolean("draft", draft);
        var inputTags = new NBTTagList();
        for (var input : inputs) inputTags.appendTag(key(input).toTagGeneric());
        tag.setTag("inputs", inputTags);
        return tag;
    }

    private static void addEdge(LongArrayList edges, int a, int b) {
        edges.add((long) Math.min(a, b) << 32 | Integer.toUnsignedLong(Math.max(a, b)));
    }

    @Test
    void removingAProducerWithADamagedKeyRestoresItsConsumersFromWireRows() {
        var parent = row(Items.BOOK, Items.COMPASS, false, Items.APPLE);
        var child = row(Items.PAPER, Items.APPLE, false, Items.COAL);
        var chart = new StarmapChart();
        chart.setRows(List.of(parent, child));
        var producer = requireNonNull(chart.find(key(Items.PAPER), false));
        var output = (AEItemKey) producer.item();
        assertNotSame(producer.geometry().item(), output);
        // Simulate legacy code violating the read-only contract after indexing.
        output.getReadOnlyStack().setCount(2);
        assertNotEquals(producer.geometry().item(), output);
        var replacement = row(Items.FEATHER, Items.CLOCK, false, Items.APPLE);
        assertTrue(chart.applyChange(new StarmapSessionRows.Change(List.of(child), List.of(replacement)), Long.MAX_VALUE));
        assertNull(chart.find(key(Items.PAPER), false));
        assertNull(chart.findMaterial(key(Items.COAL)));
        var material = requireNonNull(chart.findMaterial(key(Items.APPLE)));
        assertEquals(2, material.geometry().adjacent.size());
        assertTrue(material.geometry().adjacent.containsKey(chart.find(key(Items.BOOK), false).geometry()));
        assertTrue(material.geometry().adjacent.containsKey(chart.find(key(Items.FEATHER), false).geometry()));
        chart.setRows(List.of(parent, child));
        assertNull(chart.findMaterial(key(Items.APPLE)));
        assertEquals(2, chart.find(key(Items.PAPER), false).geometry().adjacent.size());
    }

    @Test
    void delayedSearchMetadataRefreshesMatchesWithoutRebuildingTheGraph() {
        var source = row(Items.PAPER, Items.APPLE, false, Items.COAL);
        source.setInteger("id", 1);
        source.setUniqueId("ref", StarmapWire.reference(source.getCompoundTag("definition")));
        var alternatives = new NBTTagList();
        alternatives.appendTag(key(Items.DIAMOND).toTagGeneric());
        source.setTag("searchInputs", alternatives);
        var products = new NBTTagList();
        products.appendTag(key(Items.APPLE).toTagGeneric());
        source.setTag("outputs", products);
        var rows = new NBTTagList();
        rows.appendTag(source);
        var graphPacket = new NBTTagCompound();
        StarmapWire.writePage(graphPacket, rows, false, false);
        var graphRows = StarmapWire.readPage(graphPacket);
        var data = graphRows.getCompoundTagAt(0);
        assertFalse(data.hasKey("searchInputs"));
        assertFalse(data.hasKey("outputs"));
        var chart = new StarmapChart();
        chart.deferSearch();
        chart.setRows(List.of(data));
        var anchor = requireNonNull(chart.find(key(Items.PAPER), false));
        double x = anchor.geometry().x, y = anchor.geometry().y;
        chart.setSearch("diamond", "");
        assertEquals(0, chart.matchCount());
        var metadata = new NBTTagCompound();
        StarmapWire.writePage(metadata, rows, true, true);
        var info = StarmapWire.readPage(metadata).getCompoundTagAt(0);
        assertFalse(info.hasKey("definition"));
        assertFalse(info.hasKey("inputs"));
        assertFalse(info.hasKey("output"));
        for (var key : new String[]{"searchInputs", "outputs", "providers"}) {
            if (info.hasKey(key)) data.setTag(key, info.getTag(key));
        }
        assertEquals(0, chart.acceptSearch(List.of(data), 0, 0));
        assertEquals(1, chart.acceptSearch(List.of(data), 0, Long.MAX_VALUE));
        chart.finishSearch();
        assertEquals(1, chart.matchCount());
        assertSame(anchor, requireNonNull(chart.find(key(Items.PAPER), false)));
        assertEquals(x, anchor.geometry().x);
        assertEquals(y, anchor.geometry().y);
    }

    @Test
    void compoundKeepsOnePositionAndOneDependencyPerProductWhileEditingExactVariants() {
        var first = row(Items.PAPER, Items.APPLE, false, Items.COAL);
        var second = row(Items.BOOK, Items.APPLE, true, Items.COAL, Items.STICK);
        second.getCompoundTag("output").setLong(GenericStack.AMOUNT_FIELD, 9);
        first.setInteger("id", 1);
        second.setInteger("id", -2);
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(List.of(first, second));
        var live = requireNonNull(chart.find(key(Items.PAPER), false));
        var draft = requireNonNull(chart.find(key(Items.BOOK), true));
        assertSame(live.geometry(), draft.geometry());
        assertEquals(2, live.variantCount());
        assertSame(draft, live.variantAt(1));
        assertSame(live, draft.variantAt(0));
        assertEquals(9, draft.amount());
        assertEquals(3, live.amount());
        assertEquals(2, live.geometry().adjacent.size());
        assertEquals(1, requireNonNull(chart.findMaterial(key(Items.COAL))).geometry().adjacent.size());
        assertSame(live, chart.hit(draft.screenX(), draft.screenY()));
        chart.prefer(draft);
        assertSame(draft, chart.hit(live.screenX(), live.screenY()));
        chart.setFilter(2);
        assertSame(live, chart.hit(draft.screenX(), draft.screenY()));
        assertEquals(1, live.variantCount());
        assertFalse(requireNonNull(chart.findMaterial(key(Items.STICK))).visible());
        chart.setFilter(0);
        chart.setSearch("&minecraft:stick", "");
        chart.selectVisible();
        assertArrayEquals(new int[]{-2}, chart.selectedIds());
        chart.toggleSearchMode();
        assertFalse(live.visible());
        assertTrue(draft.visible());
        assertEquals(1, draft.variantCount());
        chart.setSearch("", "");
        chart.setRows(List.of(first));
        assertSame(live, chart.hit(live.screenX(), live.screenY()));
        assertNull(chart.findMaterial(key(Items.STICK)));
        assertEquals(1, live.geometry().adjacent.size());
        assertEquals(1, live.variantCount());
    }

    @Test
    void distantEdgesRetainVisibleOpacity() {
        float near = StarmapChart.ambientOpacity(0, 240);
        float middle = StarmapChart.ambientOpacity(240 * 240, 240);
        float distant = StarmapChart.ambientOpacity(1e12, 240);
        assertTrue(near > middle && middle > distant && distant >= .30f);
    }

    @Test
    void providerSearchResolvesTranslatedAndStyledNamesOnClient() {
        LanguageMap.inject(new ByteArrayInputStream(
            "ae2.test.starmap=§bME §e矩阵通信接口\n".getBytes(StandardCharsets.UTF_8)));
        var row = row(Items.PAPER, Items.APPLE, false, Items.COAL);
        var names = new NBTTagList();
        var encoded = TextComponents.componentKey(new TextComponentTranslation("ae2.test.starmap"));
        names.appendTag(new NBTTagString(encoded));
        row.setTag("providers", names);
        var chart = new StarmapChart();
        chart.setRows(List.of(row));
        chart.setSearch("", "", "me 矩阵");
        assertEquals(1, chart.matchCount());
        chart.setSearch("", "", "ae2.test.starmap");
        assertEquals(0, chart.matchCount());
        assertTrue(StarmapChart.localizeProvider(encoded).contains("矩阵通信接口"));
    }

    @Test
    void providerSearchMatchesExactVariantsAndRefreshesAfterRename() {
        var first = row(Items.PAPER, Items.APPLE, false, Items.COAL);
        var second = row(Items.BOOK, Items.APPLE, false, Items.STICK);
        first.setInteger("id", 1);
        second.setInteger("id", 2);
        var names = new NBTTagList();
        names.appendTag(new NBTTagString("Forge"));
        names.appendTag(new NBTTagString("Workshop"));
        first.setTag("providers", names);
        var other = new NBTTagList();
        other.appendTag(new NBTTagString("Assembler"));
        second.setTag("providers", other);
        var chart = new StarmapChart();
        chart.setRows(List.of(first, second));
        var node = requireNonNull(chart.find(key(Items.PAPER), false));
        chart.setSearch("", "", "  fORgE  ");
        assertEquals(1, chart.matchCount());
        assertSame(node, chart.matchAt(0));
        chart.selectVisible();
        assertArrayEquals(new int[]{1}, chart.selectedIds());
        chart.setSearch("&minecraft:stick", "", "forge");
        assertEquals(0, chart.matchCount());
        chart.setSearch("", "", "work");
        chart.toggleSearchMode();
        assertTrue(node.visible());
        assertFalse(requireNonNull(chart.find(key(Items.BOOK), false)).visible());
        double x = node.geometry().x, y = node.geometry().y;
        var renamed = first.copy();
        renamed.setTag("providers", other);
        chart.applyChange(new StarmapSessionRows.Change(List.of(first), List.of(renamed)), Long.MAX_VALUE);
        assertEquals(0, chart.matchCount());
        assertEquals(x, requireNonNull(chart.find(key(Items.PAPER), false)).geometry().x);
        assertEquals(y, requireNonNull(chart.find(key(Items.PAPER), false)).geometry().y);
        chart.setSearch("", "", "assembler");
        assertEquals(2, chart.matchCount());
        chart.setSearch("", "", "");
        assertFalse(chart.searching());
    }

    @Test
    void simultaneousEditsWithTheSameProductRetainTheirOwnPositions() {
        var chart = new StarmapChart();
        var first = row(Items.PAPER, Items.APPLE, false, Items.STICK);
        var second = row(Items.BOOK, Items.APPLE, false, Items.FEATHER);
        first.setInteger("id", 7);
        second.setInteger("id", 8);
        chart.setRows(List.of(first, second));
        var a = requireNonNull(chart.find(key(Items.PAPER), false));
        var b = requireNonNull(chart.find(key(Items.BOOK), false));
        var nextA = row(Items.MAP, Items.APPLE, false, Items.STICK);
        var nextB = row(Items.BREAD, Items.APPLE, false, Items.FEATHER);
        nextA.setInteger("id", 9);
        nextA.setInteger("layoutId", 7);
        nextB.setInteger("id", 10);
        nextB.setInteger("layoutId", 8);
        chart.applyChange(new StarmapSessionRows.Change(List.of(first, second),
            List.of(nextB, nextA)), Long.MAX_VALUE);
        assertEquals(a.geometry().x, requireNonNull(chart.find(key(Items.MAP), false)).geometry().x);
        assertEquals(a.geometry().y, requireNonNull(chart.find(key(Items.MAP), false)).geometry().y);
        assertEquals(b.geometry().x, requireNonNull(chart.find(key(Items.BREAD), false)).geometry().x);
        assertEquals(b.geometry().y, requireNonNull(chart.find(key(Items.BREAD), false)).geometry().y);
    }

    @Test
    void deletingSeveralSearchResultsKeepsTheOthersInOrderBeforeNewRows() {
        var chart = new StarmapChart();
        var first = row(Items.PAPER, Items.APPLE, false, Items.COAL);
        var second = row(Items.BOOK, Items.BREAD, false, Items.COAL);
        var third = row(Items.MAP, Items.STICK, false, Items.COAL);
        var fourth = row(Items.FEATHER, Items.WHEAT, false, Items.COAL);
        var added = row(Items.DIAMOND, Items.GOLD_INGOT, false, Items.COAL);
        chart.setRows(List.of(first, second, third, fourth));
        chart.setSearch("&coal", "");
        assertEquals(4, chart.matchCount());
        var keepA = chart.matchAt(1);
        var keepB = chart.matchAt(3);
        chart.jumpToMatch(3);
        chart.applyChange(new StarmapSessionRows.Change(List.of(first, third), List.of(added)), Long.MAX_VALUE);
        assertEquals(3, chart.matchCount());
        assertSame(keepA, chart.matchAt(0));
        assertSame(keepB, chart.matchAt(1));
        assertEquals(1, chart.currentMatchIndex());
        assertSame(chart.find(key(Items.DIAMOND), false), chart.matchAt(2));
    }

    @Test
    void compactSearchTracksNewProducersAndIgnoresUnrelatedUpdates() {
        var chart = new StarmapChart();
        var recipe = row(Items.BOOK, Items.APPLE, false, Items.COAL);
        var producer = row(Items.PAPER, Items.COAL, true, Items.STICK);
        var unrelated = row(Items.MAP, Items.BREAD, false, Items.WHEAT);
        recipe.setInteger("id", 1);
        producer.setInteger("id", -1);
        unrelated.setInteger("id", 2);
        chart.setRows(List.of(recipe));
        chart.setSearch("&coal", "");
        chart.toggleSearchMode();
        chart.selectVisible();
        assertTrue(requireNonNull(chart.findMaterial(key(Items.COAL))).visible());
        chart.setRows(List.of(recipe, unrelated));
        assertFalse(requireNonNull(chart.find(key(Items.MAP), false)).visible());
        assertArrayEquals(new int[]{1}, chart.selectedIds());
        chart.setRows(List.of(recipe, producer, unrelated));
        assertNull(chart.findMaterial(key(Items.COAL)));
        assertTrue(requireNonNull(chart.find(key(Items.PAPER), true)).visible());
        assertFalse(requireNonNull(chart.findMaterial(key(Items.STICK))).visible());
        chart.setRows(List.of(producer, unrelated));
        assertFalse(requireNonNull(chart.find(key(Items.PAPER), true)).visible());
        assertEquals(0, chart.selectionSize());
    }

    @Test
    void filteredInputKeepsItsProducerAndOutputSearchAddsNoContext() {
        var chart = new StarmapChart();
        var a = row(Items.PAPER, Items.COAL, true, Items.STICK);
        var b = row(Items.BOOK, Items.APPLE, false, Items.COAL, Items.FEATHER);
        var c = row(Items.MAP, Items.BREAD, false, Items.WHEAT);
        a.setInteger("id", -1);
        b.setInteger("id", 7);
        c.setInteger("id", 8);
        chart.setRows(List.of(a, b, c));
        var producer = requireNonNull(chart.find(key(Items.PAPER), true));
        var apple = requireNonNull(chart.find(key(Items.BOOK), false));
        var unrelated = requireNonNull(chart.find(key(Items.MAP), false));
        double originalX = producer.geometry().x, originalY = producer.geometry().y;
        chart.selectVisible();
        assertEquals(3, chart.selectionSize());
        chart.setSearch("&minecraft:coal", "*apple|*potato");
        chart.selectVisible();
        assertArrayEquals(new int[]{7}, chart.selectedIds());
        assertEquals(1, chart.matchCount());
        assertTrue(unrelated.visible());
        chart.toggleSearchMode();
        assertTrue(producer.visible());
        assertTrue(apple.visible());
        assertFalse(unrelated.visible());
        assertFalse(requireNonNull(chart.findMaterial(key(Items.FEATHER))).visible());
        chart.toggleSelected(producer);
        assertEquals(2, chart.selectionSize());
        chart.selectVisible();
        assertArrayEquals(new int[]{7}, chart.selectedIds());
        chart.setSearch("", "*apple");
        assertFalse(producer.visible());
        assertTrue(apple.visible());
        chart.setSearch("&minecraft:feather", "");
        assertTrue(requireNonNull(chart.findMaterial(key(Items.FEATHER))).visible());
        chart.setSearch("&nothing_here", "");
        assertEquals(0, chart.matchCount());
        assertFalse(apple.visible());
        chart.selectVisible();
        assertEquals(0, chart.selectionSize());
        chart.setSearch("", "");
        assertTrue(unrelated.visible());
        assertEquals(originalX, producer.geometry().x);
        assertEquals(originalY, producer.geometry().y);
        chart.clearSelection();
        assertEquals(0, chart.selectionSize());
    }

    @Test
    void sharedMaterialChangesUpdateOnlyItsConsumersAndKeepSearchAndHitTestingCurrent() {
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        var rows = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 300; i++) {
            var pattern = row(Items.PAPER, Items.APPLE, false, Items.COAL);
            pattern.getCompoundTag("definition").setShort("Damage", (short) i);
            rows.add(pattern);
        }
        chart.setRows(rows);
        var material = requireNonNull(chart.findMaterial(key(Items.COAL)));
        assertEquals(1, material.geometry().adjacent.size());
        double x = material.geometry().x, y = material.geometry().y;
        chart.setFilter(1);
        chart.setSearch("", key(Items.APPLE).getDisplayName().getUnformattedText());
        var draft = row(Items.BOOK, Items.APPLE, true, Items.COAL);
        assertTrue(chart.applyChange(new StarmapSessionRows.Change(
            List.of(), List.of(draft)), Long.MAX_VALUE));
        var added = requireNonNull(chart.find(key(Items.BOOK), true));
        assertEquals(1, material.geometry().adjacent.size());
        assertEquals(x, material.geometry().x);
        assertEquals(y, material.geometry().y);
        assertTrue(material.visible());
        assertSame(added, chart.matchAt(0));
        assertSame(added, chart.hit(added.screenX(), added.screenY()));
        assertTrue(chart.applyChange(new StarmapSessionRows.Change(
            List.of(draft), List.of()), Long.MAX_VALUE));
        assertFalse(material.visible());
        assertEquals(1, material.geometry().adjacent.size());
        assertEquals(0, chart.matchCount());
        assertEquals(300, chart.count(0));
    }

    @Test
    void localBatchOnLargeChartKeepsExistingNodesAcrossFrameBudgets() {
        var chart = new StarmapChart();
        var initial = new ObjectArrayList<NBTTagCompound>();
        var batch = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 5064; i++) {
            var pattern = row(Items.PAPER, Items.APPLE, false);
            pattern.getCompoundTag("definition").setShort("Damage", (short) i);
            pattern.setInteger("id", i + 1);
            (i < 5000 ? initial : batch).add(pattern);
        }
        chart.setRows(initial);
        var anchor = requireNonNull(chart.find(AEItemKey.fromTag(initial.getFirst().getCompoundTag("definition")), false));
        assertNotNull(anchor);
        double x = anchor.geometry().x, y = anchor.geometry().y;
        var add = new StarmapSessionRows.Change(List.of(), batch);
        for (int i = 0; i < batch.size(); i++) assertFalse(chart.applyChange(add, 0));
        assertFalse(chart.applyChange(add, 0));
        assertEquals(5000, chart.count(0));
        assertTrue(chart.applyChange(add, System.nanoTime() + 5_000_000_000L));
        assertEquals(5064, chart.count(0));
        var inactive = new ObjectArrayList<NBTTagCompound>();
        for (int i = batch.size() - 1; i >= 0; i--) {
            var ghost = batch.get(i).copy();
            ghost.setBoolean("inactive", true);
            inactive.add(ghost);
        }
        var retire = new StarmapSessionRows.Change(batch, inactive);
        for (int i = 0; i < inactive.size(); i++) assertFalse(chart.applyChange(retire, 0));
        assertFalse(chart.applyChange(retire, 0));
        assertEquals(5064, chart.count(0));
        assertTrue(chart.applyChange(retire, System.nanoTime() + 5_000_000_000L));
        assertEquals(5000, chart.count(0));
        var remove = new StarmapSessionRows.Change(inactive, List.of());
        assertFalse(chart.applyChange(remove, 0));
        assertTrue(chart.applyChange(remove, System.nanoTime() + 5_000_000_000L));
        assertEquals(5000, chart.count(0));
        assertSame(anchor, requireNonNull(chart.find(anchor.definition(), false)));
        assertEquals(x, anchor.geometry().x);
        assertEquals(y, anchor.geometry().y);
    }

    @Test
    void filterMasksOneGraphAndSearchIncludesByproductsWithoutMakingThemNodes() {
        var live = row(Items.PAPER, Items.STICK, false, Items.COAL);
        var outputs = new NBTTagList();
        outputs.appendTag(key(Items.STICK).toTagGeneric());
        outputs.appendTag(key(Items.APPLE).toTagGeneric());
        live.setTag("outputs", outputs);
        var alternatives = live.getTagList("inputs", 10).copy();
        alternatives.appendTag(key(Items.FEATHER).toTagGeneric());
        live.setTag("searchInputs", alternatives);
        var rows = new ObjectArrayList<NBTTagCompound>();
        rows.add(live);
        rows.add(live.copy());
        rows.add(row(Items.BOOK, Items.STICK, true, Items.COAL, Items.IRON_INGOT));
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        assertEquals(3, chart.count(0));
        var liveNode = requireNonNull(chart.find(key(Items.PAPER), false));
        var draft = requireNonNull(chart.find(key(Items.BOOK), true));
        var coal = requireNonNull(chart.findMaterial(key(Items.COAL)));
        var iron = requireNonNull(chart.findMaterial(key(Items.IRON_INGOT)));
        assertNotNull(liveNode);
        assertNotNull(draft);
        assertNotNull(coal);
        assertNotNull(iron);
        assertNull(chart.findMaterial(key(Items.APPLE)));
        assertEquals(key(Items.COAL).getDisplayName().getUnformattedText(), liveNode.ingredients());
        assertEquals(key(Items.STICK).getDisplayName().getUnformattedText() + ", "
            + key(Items.APPLE).getDisplayName().getUnformattedText(), liveNode.products());
        assertEquals(3, liveNode.amount());
        double x = draft.screenX(), y = draft.screenY();
        chart.setFilter(1);
        assertFalse(liveNode.visible());
        assertTrue(coal.visible() && iron.visible());
        assertEquals(x, draft.screenX());
        assertEquals(y, draft.screenY());
        assertSame(draft, chart.hit(x, y));
        chart.setFilter(2);
        assertTrue(coal.visible());
        assertFalse(iron.visible());
        chart.setSearch(key(Items.COAL).getDisplayName().getUnformattedText(), key(Items.APPLE).getDisplayName().getUnformattedText());
        assertTrue(liveNode.visible());
        assertFalse(draft.visible());
        assertEquals(3, chart.count(0));
        chart.setFilter(0);
        assertTrue(draft.visible() && iron.visible());
        var last = chart.stepMatch(1);
        assertNotNull(last);
        assertNotSame(liveNode, last);
        assertSame(liveNode, chart.stepMatch(1));
        chart.setRows(rows);
        assertSame(last, chart.stepMatch(1));
        assertSame(liveNode, chart.stepMatch(-1));
        chart.stepMatch(1);
        chart.setSearch("", key(Items.APPLE).getDisplayName().getUnformattedText());
        assertSame(last, chart.stepMatch(1));
        chart.setFilter(1);
        assertNull(chart.stepMatch(1));
        assertTrue(draft.visible() && coal.visible() && iron.visible());
        chart.setSearch("", "");
        assertFalse(chart.hasMatches());
    }

    @Test
    void inactivePatternKeepsItsPositionWhenAnotherRecipeMakesTheSameItem() {
        var first = row(Items.PAPER, Items.STICK, false, Items.COAL);
        var second = row(Items.BOOK, Items.STICK, false, Items.IRON_INGOT);
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(List.of(first, second));
        var original = requireNonNull(chart.find(key(Items.PAPER), false));
        var survivor = requireNonNull(chart.find(key(Items.BOOK), false));
        double x = original.screenX(), y = original.screenY();
        var inactive = first.copy();
        inactive.setBoolean("inactive", true);
        chart.setRows(List.of(inactive, second));
        assertNull(chart.find(key(Items.PAPER), false));
        assertSame(survivor, requireNonNull(chart.find(key(Items.BOOK), false)));
        assertSame(survivor, chart.hit(x, y));
        chart.setFilter(2);
        assertSame(survivor, chart.hit(x, y));
        chart.setFilter(0);
        chart.setRows(List.of(first, second));
        assertEquals(2, requireNonNull(chart.hit(x, y)).variantCount());
    }

    @Test
    void addingRemovingAndReplacingPatternsPreservesPositionsAcrossMergesAndSplits() {
        var rows = new ObjectArrayList<NBTTagCompound>();
        rows.add(row(Items.PAPER, Items.STICK, false, Items.COAL));
        rows.add(row(Items.MAP, Items.APPLE, false, Items.IRON_INGOT));
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        var a = requireNonNull(chart.find(key(Items.PAPER), false));
        var b = requireNonNull(chart.find(key(Items.MAP), false));
        var coal = requireNonNull(chart.findMaterial(key(Items.COAL)));
        var iron = requireNonNull(chart.findMaterial(key(Items.IRON_INGOT)));
        var anchors = new StarmapChart.Node[]{a, b, coal, iron};
        double[] x = new double[anchors.length], y = new double[anchors.length];
        for (int i = 0; i < anchors.length; i++) {
            x[i] = anchors[i].geometry().x;
            y[i] = anchors[i].geometry().y;
        }

        rows.add(row(Items.BOOK, Items.DIAMOND, true, Items.STICK, Items.APPLE));
        chart.setRows(rows);
        var bridge = requireNonNull(chart.find(key(Items.BOOK), true));
        for (int i = 0; i < anchors.length; i++) {
            assertEquals(x[i], anchors[i].geometry().x);
            assertEquals(y[i], anchors[i].geometry().y);
            assertTrue(Math.hypot(bridge.geometry().x - x[i], bridge.geometry().y - y[i]) >= 47.9);
        }

        rows.set(2, row(Items.BOOK, Items.DIAMOND, false, Items.STICK, Items.APPLE));
        chart.setRows(rows);
        var uploaded = requireNonNull(chart.find(key(Items.BOOK), false));
        assertEquals(bridge.geometry().x, uploaded.geometry().x);
        assertEquals(bridge.geometry().y, uploaded.geometry().y);
        var reopened = new StarmapChart();
        reopened.setRows(rows.reversed());
        assertEquals(bridge.geometry().x, requireNonNull(reopened.find(key(Items.BOOK), false)).geometry().x);
        assertEquals(bridge.geometry().y, requireNonNull(reopened.find(key(Items.BOOK), false)).geometry().y);

        rows.remove(2);
        rows.add(row(Items.BOWL, Items.COAL, true, Items.FLINT));
        chart.setRows(rows);
        var coalPattern = requireNonNull(chart.find(key(Items.BOWL), true));
        assertNull(chart.findMaterial(key(Items.COAL)));
        assertEquals(x[2], coalPattern.geometry().x);
        assertEquals(y[2], coalPattern.geometry().y);
        for (int i : new int[]{0, 1, 3}) {
            assertEquals(x[i], anchors[i].geometry().x);
            assertEquals(y[i], anchors[i].geometry().y);
        }
        var flint = requireNonNull(chart.findMaterial(key(Items.FLINT)));
        assertEquals(62, Math.hypot(flint.geometry().x - coalPattern.geometry().x, flint.geometry().y - coalPattern.geometry().y), .01);
    }

    @Test
    void sharedIngredientsLeaveReadableLinksAndRoomForIcons() {
        Item[] items = {Items.PAPER, Items.BOOK, Items.MAP, Items.STICK, Items.COAL, Items.IRON_INGOT,
            Items.APPLE, Items.DIAMOND, Items.FLINT, Items.GOLD_INGOT, Items.EMERALD, Items.QUARTZ,
            Items.BRICK, Items.CLAY_BALL, Items.FEATHER, Items.STRING, Items.BONE, Items.BOWL};
        Arrays.sort(items, Comparator.comparing(item -> key(item).toTagGeneric().toString()));
        int[][] inputs = {{}, {0}, {1}, {1}, {1, 3}, {2}, {5}, {6}, {3, 4, 5, 7}, {4, 5, 7},
            {7}, {8, 9}, {6}, {10, 12}, {10}, {11}, {12}, {14}};
        var rows = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < items.length; i++) {
            var ingredients = new Item[inputs[i].length];
            for (int j = 0; j < ingredients.length; j++) ingredients[j] = items[inputs[i][j]];
            rows.add(row(items[i], items[i], false, ingredients));
        }
        var chart = new StarmapChart();
        chart.setRows(rows);
        var nodes = new StarmapChart.Node[items.length];
        for (int i = 0; i < items.length; i++) nodes[i] = requireNonNull(chart.find(key(items[i]), false));
        var lines = new ObjectArrayList<Line2D.Double>();
        int crossings = 0;
        for (int i = 0; i < inputs.length; i++) {
            for (int j : inputs[i]) {
                var line = new Line2D.Double(nodes[i].geometry().x, nodes[i].geometry().y, nodes[j].geometry().x, nodes[j].geometry().y);
                for (int k = 0; k < nodes.length; k++) {
                    if (k != i && k != j)
                        assertTrue(line.ptSegDist(nodes[k].geometry().x, nodes[k].geometry().y) >= 19);
                }
                for (var other : lines) {
                    if (other.getP1().equals(line.getP1()) || other.getP2().equals(line.getP1())
                        || other.getP1().equals(line.getP2()) || other.getP2().equals(line.getP2())) continue;
                    if (other.intersectsLine(line)) crossings++;
                }
                lines.add(line);
            }
        }
        assertTrue(crossings <= 5, "Crossings: " + crossings);
    }

    @Test
    void cachedEmptyOutputListsKeepEachRecipesPrimaryProductAndQuantity() {
        var apple = row(Items.PAPER, Items.APPLE, false, Items.COAL);
        var bread = row(Items.BOOK, Items.BREAD, false, Items.COAL);
        var secondApple = row(Items.MAP, Items.APPLE, false, Items.COAL);
        secondApple.getCompoundTag("output").setLong(GenericStack.AMOUNT_FIELD, 11);
        var chart = new StarmapChart();
        chart.setRows(List.of(apple, bread, secondApple));
        assertEquals(key(Items.BREAD).getDisplayName().getUnformattedText(), requireNonNull(chart.find(key(Items.BOOK), false)).products());
        assertEquals(key(Items.APPLE).getDisplayName().getUnformattedText(), requireNonNull(chart.find(key(Items.MAP), false)).products());
        assertEquals(3, requireNonNull(chart.find(key(Items.PAPER), false)).amount());
        assertEquals(11, requireNonNull(chart.find(key(Items.MAP), false)).amount());
    }

    @Test
    void denseComponentKeepsProjectedHalosSeparateThroughoutZoomAndPan() throws ReflectiveOperationException {
        var rows = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 512; i++) {
            var recipe = row(Items.PAPER, Items.APPLE, false, Items.COAL, Items.STICK);
            recipe.getCompoundTag("definition").setShort("Damage", (short) i);
            recipe.getCompoundTag("output").setShort("Damage", (short) i);
            rows.add(recipe);
        }
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        var nodes = new ObjectArrayList<StarmapChart.Node>();
        for (var row : rows)
            nodes.add(requireNonNull(chart.find(AEItemKey.fromTag(row.getCompoundTag("definition")), false)));
        nodes.add(requireNonNull(chart.findMaterial(key(Items.COAL))));
        nodes.add(requireNonNull(chart.findMaterial(key(Items.STICK))));
        for (int i = 0; i < 30; i++) chart.zoom(768, 432, -1);
        var project = StarmapChart.class.getDeclaredMethod("project", Iterable.class);
        project.setAccessible(true);
        for (int step = 0; step < 30; step++) {
            var symbols = new ObjectArrayList<StarmapChart.Node>();
            for (var node : nodes) symbols.add(node.geometry());
            project.invoke(chart, symbols);
            for (int i = 0; i < nodes.size(); i++) {
                var a = nodes.get(i);
                for (int j = 0; j < i; j++) {
                    var b = nodes.get(j);
                    assertTrue(Math.hypot(a.screenX() - b.screenX(), a.screenY() - b.screenY())
                        > a.geometry().outerRadius + b.geometry().outerRadius);
                }
            }
            chart.zoom(760, 428, 1);
            chart.pan(700, 432, 733, 440);
        }
    }

    @Test
    @Timeout(120)
    @SuppressWarnings("BusyWait")
    void pagedTenThousandPatternGraphBuildsOnceAndResolvesLazyDefinitions() throws InterruptedException {
        var rows = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 10_000; i++) {
            var recipe = row(Items.PAPER, Items.APPLE, false, Items.APPLE, Items.APPLE, Items.COAL);
            recipe.setInteger("id", i + 1);
            recipe.getCompoundTag("definition").setShort("Damage", (short) i);
            recipe.setUniqueId("ref", StarmapWire.reference(recipe.getCompoundTag("definition")));
            recipe.getCompoundTag("output").setShort("Damage", (short) i);
            recipe.getTagList("inputs", 10).getCompoundTagAt(0).setShort("Damage", (short) (i / 3));
            recipe.getTagList("inputs", 10).getCompoundTagAt(1).setShort("Damage", (short) Math.max(0, i - 1));
            rows.add(recipe);
        }
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        var assembler = new StarmapWindowMessage.Assembler(true);
        var pages = StarmapGrid.batch(rows);
        var begin = new NBTTagCompound();
        begin.setInteger("batch", 1);
        begin.setInteger("pages", pages.size());
        begin.setInteger("count", rows.size());
        var batch = new StarmapWire.Batch(begin);
        var end = new NBTTagCompound();
        end.setString("event", "end");
        end.setInteger("batch", 1);
        for (int i = 0; i < pages.size(); i++) {
            var message = new NBTTagCompound();
            message.setInteger("page", i);
            message.setInteger("batch", 1);
            StarmapWire.writePage(message, pages.get(i));
            StarmapWindowMessage.send(1, message, frame -> {
                var assembled = assembler.accept(frame);
                if (assembled != null) batch.accept(assembled);
            });
            assertEquals(0, chart.count(0));
            assertFalse(batch.complete(message));
            assertEquals(i + 1 == pages.size(), batch.complete(end));
        }
        assertTrue(batch.complete(end));
        var change = new StarmapSessionRows.Change(List.of(), batch.rows());
        while (!chart.applyChange(change, System.nanoTime() + 3_000_000)) Thread.sleep(1);
        assertEquals(10_000, chart.count(0));
        var key = AEItemKey.fromTag(rows.getFirst().getCompoundTag("definition"));
        var restored = requireNonNull(chart.find(key, false));
        assertEquals(key, restored.definition());
        var last = AEItemKey.fromTag(rows.getLast().getCompoundTag("definition"));
        assertEquals(last, requireNonNull(chart.find(last, false)).definition());
    }

    @Test
    void remoteGroupCompactionIsIndependentOfNodeEnumeration() {
        int n = 34;
        var edges = new LongArrayList();
        double[][] expected = new double[n][2];
        for (boolean reverse : new boolean[]{false, true}) {
            double[] x = new double[n], y = new double[n];
            for (int i = 0; i < n; i++) {
                int index = reverse ? n - 1 - i : i;
                int local = i < 25 ? i : i - 25, width = i < 25 ? 5 : 3;
                x[index] = local % width * 60 + (i < 25 ? 0 : 10_000);
                int row = local / width;
                y[index] = row * 60;
            }
            edges.clear();
            for (int i = 0; i < n; i++) {
                int local = i < 25 ? i : i - 25, width = i < 25 ? 5 : 3;
                int index = reverse ? n - 1 - i : i;
                if (local % width != 0) addEdge(edges, index, reverse ? n - i : i - 1);
                if (local >= width) addEdge(edges, index, reverse ? n - 1 - i + width : i - width);
            }
            addEdge(edges, reverse ? n - 1 : 0, reverse ? n - 26 : 25);
            assertTrue(StarmapLayout.compactRemoteGroups(edges.toLongArray(), x, y));
            for (int i = 0; i < n; i++) {
                int index = reverse ? n - 1 - i : i;
                if (!reverse) {
                    expected[i][0] = x[index];
                    expected[i][1] = y[index];
                } else {
                    assertEquals(expected[i][0], x[index], .00001);
                    assertEquals(expected[i][1], y[index], .00001);
                }
                if (i < 25) {
                    assertEquals(i % 5 * 60, x[index]);
                    int row = i / 5;
                    assertEquals(row * 60, y[index]);
                } else assertTrue(Math.hypot(x[index] - 120, y[index] - 120) < 600);
                for (int j = 0; j < index; j++) assertTrue(Math.hypot(x[index] - x[j], y[index] - y[j]) >= 47.999);
            }
            assertFalse(StarmapLayout.compactRemoteGroups(edges.toLongArray(), x, y));
        }
    }

    @Test
    @SuppressWarnings("BusyWait")
    void joiningAFormerlySeparateCloudMovesOnlyTheRemoteBranch() throws ReflectiveOperationException, InterruptedException {
        for (boolean reverse : new boolean[]{false, true}) {
            var rows = new ObjectArrayList<NBTTagCompound>();
            for (int i = 0; i < 400; i++) {
                var recipe = row(Items.PAPER, Items.APPLE, false, Items.COAL);
                recipe.getCompoundTag("definition").setShort("Damage", (short) i);
                recipe.getCompoundTag("output").setShort("Damage", (short) i);
                recipe.setInteger("id", i + 1);
                rows.add(recipe);
            }
            var branch = new ObjectArrayList<NBTTagCompound>();
            for (int i = 0; i < 12; i++) {
                var recipe = row(Items.BOOK, Items.BREAD, false, Items.STRING);
                recipe.getCompoundTag("definition").setShort("Damage", (short) i);
                recipe.getCompoundTag("output").setShort("Damage", (short) i);
                recipe.setInteger("id", 401 + i);
                branch.add(recipe);
            }
            var chart = new StarmapChart();
            var all = new ObjectArrayList<>(rows);
            all.addAll(branch);
            all.add(row(Items.MAP, Items.EMERALD, false));
            chart.setRows(reverse ? all.reversed() : all);
            var symbols = new ObjectArrayList<StarmapChart.Node>();
            var original = new double[rows.size()][2];
            for (int i = 0; i < rows.size(); i++) {
                var node = requireNonNull(chart.find(AEItemKey.fromTag(rows.get(i).getCompoundTag("definition")), false)).geometry();
                symbols.add(node);
                original[i][0] = node.x;
                original[i][1] = node.y;
            }
            var coal = requireNonNull(chart.findMaterial(key(Items.COAL))).geometry();
            symbols.add(coal);
            var branchNodes = new ObjectArrayList<StarmapChart.Node>();
            for (var recipe : branch) {
                branchNodes.add(requireNonNull(chart.find(AEItemKey.fromTag(recipe.getCompoundTag("definition")), false)).geometry());
            }
            branchNodes.add(requireNonNull(chart.findMaterial(key(Items.STRING))).geometry());
            for (var node : branchNodes) {
                node.x += reverse ? -15_000 : 15_000;
                node.y += 8000;
                symbols.add(node);
            }
            double cx = 0, cy = 0, bx = 0, by = 0;
            int coreSize = rows.size() + 1;
            for (int i = 0; i < coreSize; i++) {
                cx += symbols.get(i).x;
                cy += symbols.get(i).y;
            }
            cx /= coreSize;
            cy /= coreSize;
            for (var node : branchNodes) {
                bx += node.x;
                by += node.y;
            }
            bx /= branchNodes.size();
            by /= branchNodes.size();
            double coreRadius = 0, branchRadius = 0;
            for (int i = 0; i < coreSize; i++)
                coreRadius = Math.max(coreRadius, Math.hypot(symbols.get(i).x - cx, symbols.get(i).y - cy));
            for (var node : branchNodes) branchRadius = Math.max(branchRadius, Math.hypot(node.x - bx, node.y - by));
            double angle = Math.atan2(by - cy, bx - cx), distance = coreRadius + branchRadius + 62;
            var island = requireNonNull(chart.find(key(Items.MAP), false)).geometry();
            island.x = cx + Math.cos(angle) * distance + branchNodes.getFirst().x - bx;
            island.y = cy + Math.sin(angle) * distance + branchNodes.getFirst().y - by;
            double islandX = island.x, islandY = island.y;
            symbols.add(island);
            var field = StarmapChart.class.getDeclaredField("layout");
            field.setAccessible(true);
            ((StarmapLayout) field.get(chart)).remember(symbols);
            var before = new double[branchNodes.size()][2];
            for (int i = 0; i < branchNodes.size(); i++) {
                before[i][0] = branchNodes.get(i).x;
                before[i][1] = branchNodes.get(i).y;
            }
            var changed = branch.getFirst().copy();
            changed.getTagList("inputs", 10).appendTag(key(Items.COAL).toTagGeneric());
            var change = new StarmapSessionRows.Change(List.of(branch.getFirst()), List.of(changed));
            if (reverse) {
                while (!chart.applyChange(change, System.nanoTime() + 3_000_000)) Thread.sleep(1);
            } else assertTrue(chart.applyChange(change, Long.MAX_VALUE));
            for (int i = 0; i < rows.size(); i++) {
                symbols.set(i, requireNonNull(chart.find(AEItemKey.fromTag(rows.get(i).getCompoundTag("definition")), false)).geometry());
            }
            symbols.set(rows.size(), requireNonNull(chart.findMaterial(key(Items.COAL))).geometry());
            for (int i = 0; i < branch.size(); i++) {
                branchNodes.set(i, requireNonNull(chart.find(AEItemKey.fromTag(branch.get(i).getCompoundTag("definition")), false)).geometry());
            }
            branchNodes.set(branch.size(), requireNonNull(chart.findMaterial(key(Items.STRING))).geometry());
            for (int i = 0; i < branchNodes.size(); i++) symbols.set(rows.size() + 1 + i, branchNodes.get(i));
            island = requireNonNull(chart.find(key(Items.MAP), false)).geometry();
            symbols.set(symbols.size() - 1, island);
            assertEquals(islandX, island.x);
            assertEquals(islandY, island.y);
            double tx = branchNodes.getFirst().x - before[0][0], ty = branchNodes.getFirst().y - before[0][1];
            assertTrue(Math.hypot(tx, ty) > 10_000);
            for (int i = 0; i < branchNodes.size(); i++) {
                assertEquals(tx, branchNodes.get(i).x - before[i][0], .00001);
                assertEquals(ty, branchNodes.get(i).y - before[i][1], .00001);
            }
            for (int i = 0; i < rows.size(); i++) {
                assertEquals(original[i][0], symbols.get(i).x);
                assertEquals(original[i][1], symbols.get(i).y);
            }
            for (int i = 0; i < symbols.size(); i++)
                for (int j = 0; j < i; j++) {
                    assertTrue(Math.hypot(symbols.get(i).x - symbols.get(j).x, symbols.get(i).y - symbols.get(j).y) >= 47.999);
                }
        }
    }

    @Test
    void attachingLargeRecipeNetworkKeepsExistingCoordinatesAndReservesSpaceForEveryAddition() {
        var anchor = row(Items.BOOK, Items.APPLE, false, Items.COAL);
        var chart = new StarmapChart();
        chart.setRows(List.of(anchor));
        var first = requireNonNull(chart.find(key(Items.BOOK), false));
        var coal = requireNonNull(chart.findMaterial(key(Items.COAL)));
        double x = first.geometry().x, y = first.geometry().y, cx = coal.geometry().x, cy = coal.geometry().y;
        var additions = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 300; i++) {
            var recipe = row(Items.PAPER, Items.BREAD, false, Items.APPLE, Items.COAL);
            recipe.getCompoundTag("definition").setShort("Damage", (short) i);
            recipe.getCompoundTag("output").setShort("Damage", (short) i);
            additions.add(recipe);
        }
        assertTrue(chart.applyChange(new StarmapSessionRows.Change(List.of(), additions), Long.MAX_VALUE));
        assertEquals(x, first.geometry().x);
        assertEquals(y, first.geometry().y);
        assertEquals(cx, coal.geometry().x);
        assertEquals(cy, coal.geometry().y);
        var checked = new ObjectArrayList<>(List.of(first, coal));
        for (var row : additions) {
            var node = requireNonNull(chart.find(AEItemKey.fromTag(row.getCompoundTag("definition")), false));
            for (var other : checked)
                assertTrue(Math.hypot(node.geometry().x - other.geometry().x, node.geometry().y - other.geometry().y) >= 47.999);
            checked.add(node);
        }
    }

    @Test
    void workspaceUsesMapCoordinatesWithoutAddingAPattern() {
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(List.of(row(Items.PAPER, Items.STICK, false)));
        var node = requireNonNull(chart.find(key(Items.PAPER), false));
        var anchor = chart.pointAt(node.screenX(), node.screenY());
        assertEquals(node.geometry().x, anchor.x(), .001);
        assertEquals(node.geometry().y, anchor.y(), .001);
        var free = chart.importPoint();
        assertTrue(Math.hypot(free.x() - node.geometry().x, free.y() - node.geometry().y) >= 48);
        chart.openWorkspace(chart.pointAt(160, 220));
        assertEquals(1, chart.count(0));
        assertEquals(0, chart.count(1));
        chart.clearWorkspace();
        assertSame(node, requireNonNull(chart.find(key(Items.PAPER), false)));
        assertEquals(0, chart.count(1));
    }

    @Test
    void reopeningChangedPatternsRecentersAfterTheSnapshotIsComplete() {
        var first = row(Items.PAPER, Items.APPLE, false, Items.STICK);
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(List.of(first));
        chart.pan(768, 432, 6000, 5000);
        var saved = chart.saveView();

        var second = row(Items.BOOK, Items.DIAMOND, false, Items.COAL);
        var reopened = new StarmapChart();
        reopened.setViewport(1536, 864);
        reopened.restoreView(saved);
        assertEquals(saved, reopened.saveView());
        var rows = new ObjectArrayList<NBTTagCompound>();
        rows.add(second);
        assertFalse(reopened.loadRows(rows, 0));
        assertEquals(saved, reopened.saveView());
        assertTrue(reopened.loadRows(rows, Long.MAX_VALUE));

        var expected = new StarmapChart();
        expected.setViewport(1536, 864);
        expected.setRows(rows);
        assertEquals(expected.saveView(), reopened.saveView());
        var node = requireNonNull(reopened.find(key(Items.BOOK), false));
        assertTrue(node.screenX() > 0 && node.screenX() < 1536);
        assertTrue(node.screenY() > 0 && node.screenY() < 864);

        chart.setRows(rows);
        var liveUpdate = chart.saveView();
        assertEquals(saved.getDouble("x"), liveUpdate.getDouble("x"));
        assertEquals(saved.getDouble("y"), liveUpdate.getDouble("y"));
    }

    @Test
    void reopeningRepackedLayoutRecentersEvenWhenTheSavedPatternsAreCurrent() {
        var original = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 40; i++) {
            var pattern = row(Items.PAPER, Items.APPLE, false, Items.COAL);
            pattern.getCompoundTag("definition").setShort("Damage", (short) i);
            pattern.getCompoundTag("output").setShort("Damage", (short) i);
            original.add(pattern);
        }
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(original);
        var updated = new ObjectArrayList<>(original.subList(20, 40));
        for (int i = 0; i < 20; i++) {
            var pattern = row(Items.BOOK, Items.APPLE, false, Items.COAL);
            pattern.getCompoundTag("definition").setShort("Damage", (short) i);
            pattern.getCompoundTag("output").setShort("Damage", (short) (i + 40));
            updated.add(pattern);
        }
        chart.setRows(updated);
        chart.pan(768, 432, 6000, 5000);
        var saved = chart.saveView();

        var reopened = new StarmapChart();
        reopened.setViewport(1536, 864);
        reopened.setRows(updated);
        var centered = reopened.saveView();
        assertEquals(saved.getLong("graph"), centered.getLong("graph"));
        assertNotEquals(saved.getLong("layout"), centered.getLong("layout"));
        reopened.restoreView(saved);
        assertEquals(centered, reopened.saveView());
    }

    @Test
    void cameraSignatureIgnoresRowOrderAndSourceCountsButIncludesRetiredNodes() {
        var first = row(Items.PAPER, Items.APPLE, false, Items.STICK);
        var second = row(Items.BOOK, Items.DIAMOND, true, Items.COAL);
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(List.of(first, second));
        chart.pan(768, 432, 1800, 1400);
        var saved = chart.saveView();

        var updated = first.copy();
        updated.setInteger("copies", 17);
        var reopened = new StarmapChart();
        reopened.setViewport(1536, 864);
        reopened.setRows(List.of(second.copy(), updated));
        reopened.restoreView(saved);
        assertEquals(saved, reopened.saveView());

        var retired = first.copy();
        retired.setBoolean("inactive", true);
        chart.setRows(List.of(retired, second));
        var oldSession = chart.saveView();
        reopened = new StarmapChart();
        reopened.setViewport(1536, 864);
        reopened.restoreView(oldSession);
        reopened.setRows(List.of(second));
        assertNotEquals(oldSession.getLong("graph"), reopened.saveView().getLong("graph"));
        assertTrue(requireNonNull(reopened.find(key(Items.BOOK), true)).screenX() < 1536);
    }

    @Test
    void returningToCompactSearchRestoresItsCameraInsteadOfTheFullGraphCamera() {
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(List.of(row(Items.PAPER, Items.STICK, false, Items.COAL, Items.APPLE)));
        chart.setSearch("&coal", "");
        chart.toggleSearchMode();
        chart.zoom(768, 432, 1);
        chart.pan(768, 432, 833, 412);
        var node = requireNonNull(chart.find(key(Items.PAPER), false));
        var current = chart.currentView();
        double x = node.screenX(), y = node.screenY();
        assertNotEquals(chart.saveView().getDouble("z"), current.getDouble("z"));

        chart.zoom(768, 432, 1);
        chart.pan(768, 432, 950, 520);
        chart.restoreView(current);

        assertTrue(chart.resultsOnly());
        assertEquals(current.getDouble("z"), chart.currentView().getDouble("z"), .0001);
        assertEquals(x, node.screenX(), .001);
        assertEquals(y, node.screenY(), .001);
    }

    @Test
    void panAndZoomKeepTheSameProjectedItemUnderThePointerAndSurviveReopen() {
        var rows = new ObjectArrayList<NBTTagCompound>();
        rows.add(row(Items.PAPER, Items.STICK, false, Items.COAL, Items.APPLE));
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        var node = requireNonNull(chart.find(key(Items.PAPER), false));
        assertNotNull(node);
        double x = node.screenX(), y = node.screenY();
        chart.pan(x, y, x + 65, y - 20);
        x += 65;
        y -= 20;
        assertEquals(x, node.screenX(), .001);
        assertEquals(y, node.screenY(), .001);
        double startingZoom = chart.saveView().getDouble("z");
        for (int delta : new int[]{1, -120}) {
            chart.queueZoom(x, y, delta);
            chart.animateZoom(System.nanoTime() + 2_000_000_000L);
            double expectedZoom = delta > 0 ? startingZoom * 1.20 : startingZoom;
            assertEquals(expectedZoom, chart.saveView().getDouble("z"), .0001);
            assertEquals(x, node.screenX(), .001);
            assertEquals(y, node.screenY(), .001);
        }
        for (int i = 0; i < 24; i++) chart.zoom(x, y, 1);
        assertEquals(x, node.screenX(), .001);
        assertEquals(y, node.screenY(), .001);
        assertSame(node, chart.hit(x, y));
        var reopened = new StarmapChart();
        reopened.restoreView(chart.saveView());
        reopened.setRows(rows);
        reopened.setViewport(1536, 864);
        var restored = requireNonNull(reopened.find(key(Items.PAPER), false));
        assertNotNull(restored);
        assertEquals(x, restored.screenX(), .001);
        assertEquals(y, restored.screenY(), .001);
    }
}

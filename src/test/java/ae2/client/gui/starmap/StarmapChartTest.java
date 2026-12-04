package ae2.client.gui.starmap;

import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.container.me.starmap.StarmapSessionRows;
import ae2.core.AEConfig;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.IFMLSidedHandler;
import net.minecraftforge.fml.relauncher.Side;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.awt.geom.Line2D;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Comparator;

import static org.junit.jupiter.api.Assertions.*;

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
                (proxy, method, args) -> method.getName().equals("getSide") ? Side.SERVER : null);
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

    @Test
    void simultaneousEditsWithTheSameProductRetainTheirOwnPositions() {
        var chart = new StarmapChart();
        var first = row(Items.PAPER, Items.APPLE, false, Items.STICK);
        var second = row(Items.BOOK, Items.APPLE, false, Items.FEATHER);
        first.setInteger("id", 7);
        second.setInteger("id", 8);
        chart.setRows(java.util.List.of(first, second));
        var a = chart.find(key(Items.PAPER), false);
        var b = chart.find(key(Items.BOOK), false);
        var nextA = row(Items.MAP, Items.APPLE, false, Items.STICK);
        var nextB = row(Items.BREAD, Items.APPLE, false, Items.FEATHER);
        nextA.setInteger("id", 9);
        nextA.setInteger("layoutId", 7);
        nextB.setInteger("id", 10);
        nextB.setInteger("layoutId", 8);
        chart.applyChange(new StarmapSessionRows.Change(java.util.List.of(first, second),
            java.util.List.of(nextB, nextA)), Long.MAX_VALUE);
        assertEquals(a.x, chart.find(key(Items.MAP), false).x);
        assertEquals(a.y, chart.find(key(Items.MAP), false).y);
        assertEquals(b.x, chart.find(key(Items.BREAD), false).x);
        assertEquals(b.y, chart.find(key(Items.BREAD), false).y);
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
        chart.setRows(java.util.List.of(recipe));
        chart.setSearch("&coal", "");
        chart.toggleSearchMode();
        chart.selectVisible();
        assertTrue(chart.findMaterial(key(Items.COAL)).visible());
        chart.setRows(java.util.List.of(recipe, unrelated));
        assertFalse(chart.find(key(Items.MAP), false).visible());
        assertArrayEquals(new int[]{1}, chart.selectedIds());
        chart.setRows(java.util.List.of(recipe, producer, unrelated));
        assertNull(chart.findMaterial(key(Items.COAL)));
        assertTrue(chart.find(key(Items.PAPER), true).visible());
        assertFalse(chart.findMaterial(key(Items.STICK)).visible());
        chart.setRows(java.util.List.of(producer, unrelated));
        assertFalse(chart.find(key(Items.PAPER), true).visible());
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
        chart.setRows(java.util.List.of(a, b, c));
        var producer = chart.find(key(Items.PAPER), true);
        var apple = chart.find(key(Items.BOOK), false);
        var unrelated = chart.find(key(Items.MAP), false);
        double originalX = producer.x, originalY = producer.y;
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
        assertFalse(chart.findMaterial(key(Items.FEATHER)).visible());
        chart.toggleSelected(producer);
        assertEquals(2, chart.selectionSize());
        chart.selectVisible();
        assertArrayEquals(new int[]{7}, chart.selectedIds());
        chart.setSearch("", "*apple");
        assertFalse(producer.visible());
        assertTrue(apple.visible());
        chart.setSearch("&minecraft:feather", "");
        assertTrue(chart.findMaterial(key(Items.FEATHER)).visible());
        chart.setSearch("&nothing_here", "");
        assertEquals(0, chart.matchCount());
        assertFalse(apple.visible());
        chart.selectVisible();
        assertEquals(0, chart.selectionSize());
        chart.setSearch("", "");
        assertTrue(unrelated.visible());
        assertEquals(originalX, producer.x);
        assertEquals(originalY, producer.y);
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
        var material = chart.findMaterial(key(Items.COAL));
        assertEquals(300, material.adjacent.size());
        double x = material.x, y = material.y;
        chart.setFilter(1);
        chart.setSearch("", key(Items.APPLE).getDisplayName().getUnformattedText());
        var draft = row(Items.BOOK, Items.APPLE, true, Items.COAL);
        assertTrue(chart.applyChange(new StarmapSessionRows.Change(
            java.util.List.of(), java.util.List.of(draft)), Long.MAX_VALUE));
        var added = chart.find(key(Items.BOOK), true);
        assertEquals(301, material.adjacent.size());
        assertEquals(x, material.x);
        assertEquals(y, material.y);
        assertTrue(material.visible());
        assertSame(added, chart.matchAt(0));
        assertSame(added, chart.hit(added.screenX(), added.screenY()));
        assertTrue(chart.applyChange(new StarmapSessionRows.Change(
            java.util.List.of(draft), java.util.List.of()), Long.MAX_VALUE));
        assertFalse(material.visible());
        assertEquals(300, material.adjacent.size());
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
        var anchor = chart.find(AEItemKey.fromTag(initial.getFirst().getCompoundTag("definition")), false);
        assertNotNull(anchor);
        double x = anchor.x, y = anchor.y;
        var add = new StarmapSessionRows.Change(java.util.List.of(), batch);
        for (int i = 0; i < batch.size(); i++) assertFalse(chart.applyChange(add, 0));
        assertFalse(chart.applyChange(add, 0));
        assertTrue(chart.count(0) > 5000 && chart.count(0) < 5064);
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
        assertTrue(chart.count(0) > 5000 && chart.count(0) < 5064);
        assertTrue(chart.applyChange(retire, System.nanoTime() + 5_000_000_000L));
        assertEquals(5000, chart.count(0));
        var remove = new StarmapSessionRows.Change(inactive, java.util.List.of());
        assertFalse(chart.applyChange(remove, 0));
        assertTrue(chart.applyChange(remove, System.nanoTime() + 5_000_000_000L));
        assertEquals(5000, chart.count(0));
        assertSame(anchor, chart.find(anchor.definition(), false));
        assertEquals(x, anchor.x);
        assertEquals(y, anchor.y);
    }

    @Test
    void inactivePatternKeepsItsPositionWhenAnotherRecipeMakesTheSameItem() {
        var first = row(Items.PAPER, Items.STICK, false, Items.COAL);
        var second = row(Items.BOOK, Items.STICK, false, Items.IRON_INGOT);
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(java.util.List.of(first, second));
        var original = chart.find(key(Items.PAPER), false);
        var survivor = chart.find(key(Items.BOOK), false);
        double x = original.screenX(), y = original.screenY();
        var inactive = first.copy();
        inactive.setBoolean("inactive", true);
        chart.setRows(java.util.List.of(inactive, second));
        assertNull(chart.find(key(Items.PAPER), false));
        assertSame(survivor, chart.find(key(Items.BOOK), false));
        assertTrue(chart.hit(x, y).inactive());
        chart.setFilter(2);
        assertNull(chart.hit(x, y));
        chart.setFilter(0);
        chart.setRows(java.util.List.of(first, second));
        assertSame(chart.find(key(Items.PAPER), false), chart.hit(x, y));
    }

    @Test
    void filterMasksOneGraphAndSearchIncludesByproductsWithoutMakingThemNodes() {
        var live = row(Items.PAPER, Items.STICK, false, Items.COAL);
        var outputs = new NBTTagList();
        outputs.appendTag(key(Items.STICK).toTagGeneric());
        outputs.appendTag(key(Items.APPLE).toTagGeneric());
        live.setTag("outputs", outputs);
        var rows = new ObjectArrayList<NBTTagCompound>();
        rows.add(live);
        rows.add(live.copy());
        rows.add(row(Items.BOOK, Items.STICK, true, Items.COAL, Items.IRON_INGOT));
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        assertEquals(3, chart.count(0));
        var liveNode = chart.find(key(Items.PAPER), false);
        var draft = chart.find(key(Items.BOOK), true);
        var coal = chart.findMaterial(key(Items.COAL));
        var iron = chart.findMaterial(key(Items.IRON_INGOT));
        assertNotNull(liveNode);
        assertNotNull(draft);
        assertNotNull(coal);
        assertNotNull(iron);
        assertNull(chart.findMaterial(key(Items.APPLE)));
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
    void addingRemovingAndReplacingPatternsPreservesPositionsAcrossMergesAndSplits() {
        var rows = new ObjectArrayList<NBTTagCompound>();
        rows.add(row(Items.PAPER, Items.STICK, false, Items.COAL));
        rows.add(row(Items.MAP, Items.APPLE, false, Items.IRON_INGOT));
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        var a = chart.find(key(Items.PAPER), false);
        var b = chart.find(key(Items.MAP), false);
        var coal = chart.findMaterial(key(Items.COAL));
        var iron = chart.findMaterial(key(Items.IRON_INGOT));
        var anchors = new StarmapChart.Node[]{a, b, coal, iron};
        double[] x = Arrays.stream(anchors).mapToDouble(node -> node.x).toArray();
        double[] y = Arrays.stream(anchors).mapToDouble(node -> node.y).toArray();

        rows.add(row(Items.BOOK, Items.DIAMOND, true, Items.STICK, Items.APPLE));
        chart.setRows(rows);
        var bridge = chart.find(key(Items.BOOK), true);
        for (int i = 0; i < anchors.length; i++) {
            assertEquals(x[i], anchors[i].x);
            assertEquals(y[i], anchors[i].y);
            assertTrue(Math.hypot(bridge.x - x[i], bridge.y - y[i]) >= 47.9);
        }

        rows.set(2, row(Items.BOOK, Items.DIAMOND, false, Items.STICK, Items.APPLE));
        chart.setRows(rows);
        var uploaded = chart.find(key(Items.BOOK), false);
        assertEquals(bridge.x, uploaded.x);
        assertEquals(bridge.y, uploaded.y);
        var reopened = new StarmapChart();
        reopened.setRows(rows.reversed());
        assertEquals(bridge.x, reopened.find(key(Items.BOOK), false).x);
        assertEquals(bridge.y, reopened.find(key(Items.BOOK), false).y);

        rows.remove(2);
        rows.add(row(Items.BOWL, Items.COAL, true, Items.FLINT));
        chart.setRows(rows);
        var coalPattern = chart.find(key(Items.BOWL), true);
        assertNull(chart.findMaterial(key(Items.COAL)));
        assertEquals(x[2], coalPattern.x);
        assertEquals(y[2], coalPattern.y);
        for (int i : new int[]{0, 1, 3}) {
            assertEquals(x[i], anchors[i].x);
            assertEquals(y[i], anchors[i].y);
        }
        var flint = chart.findMaterial(key(Items.FLINT));
        assertEquals(62, Math.hypot(flint.x - coalPattern.x, flint.y - coalPattern.y), .01);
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
            var ingredients = Arrays.stream(inputs[i]).mapToObj(j -> items[j]).toArray(Item[]::new);
            rows.add(row(items[i], items[i], false, ingredients));
        }
        var chart = new StarmapChart();
        chart.setRows(rows);
        var nodes = Arrays.stream(items).map(item -> chart.find(key(item), false)).toArray(StarmapChart.Node[]::new);
        var lines = new ObjectArrayList<Line2D.Double>();
        int crossings = 0;
        for (int i = 0; i < inputs.length; i++) {
            for (int j : inputs[i]) {
                var line = new Line2D.Double(nodes[i].x, nodes[i].y, nodes[j].x, nodes[j].y);
                for (int k = 0; k < nodes.length; k++) {
                    if (k != i && k != j) assertTrue(line.ptSegDist(nodes[k].x, nodes[k].y) >= 19);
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
    void denseComponentKeepsProjectedHalosSeparateThroughoutZoomAndPan() {
        var rows = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 512; i++) {
            var recipe = row(Items.PAPER, Items.APPLE, false, Items.COAL, Items.STICK);
            recipe.getCompoundTag("definition").setShort("Damage", (short) i);
            rows.add(recipe);
        }
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        var nodes = new ObjectArrayList<StarmapChart.Node>();
        for (var row : rows) nodes.add(chart.find(AEItemKey.fromTag(row.getCompoundTag("definition")), false));
        nodes.add(chart.findMaterial(key(Items.COAL)));
        nodes.add(chart.findMaterial(key(Items.STICK)));
        for (int i = 0; i < 30; i++) chart.zoom(768, 432, -1);
        for (int step = 0; step < 30; step++) {
            for (int i = 0; i < nodes.size(); i++) {
                var a = nodes.get(i);
                for (int j = 0; j < i; j++) {
                    var b = nodes.get(j);
                    assertTrue(Math.hypot(a.screenX() - b.screenX(), a.screenY() - b.screenY())
                        > a.outerRadius + b.outerRadius);
                }
            }
            chart.zoom(760, 428, 1);
            chart.pan(700, 432, 733, 440);
        }
    }

    @Test
    void attachingLargeRecipeNetworkKeepsExistingCoordinatesAndReservesSpaceForEveryAddition() {
        var anchor = row(Items.BOOK, Items.APPLE, false, Items.COAL);
        var chart = new StarmapChart();
        chart.setRows(java.util.List.of(anchor));
        var first = chart.find(key(Items.BOOK), false);
        var coal = chart.findMaterial(key(Items.COAL));
        double x = first.x, y = first.y, cx = coal.x, cy = coal.y;
        var additions = new ObjectArrayList<NBTTagCompound>();
        for (int i = 0; i < 300; i++) {
            var recipe = row(Items.PAPER, Items.BREAD, false, Items.APPLE, Items.COAL);
            recipe.getCompoundTag("definition").setShort("Damage", (short) i);
            additions.add(recipe);
        }
        assertTrue(chart.applyChange(new StarmapSessionRows.Change(java.util.List.of(), additions), Long.MAX_VALUE));
        assertEquals(x, first.x);
        assertEquals(y, first.y);
        assertEquals(cx, coal.x);
        assertEquals(cy, coal.y);
        var checked = new ObjectArrayList<>(java.util.List.of(first, coal));
        for (var row : additions) {
            var node = chart.find(AEItemKey.fromTag(row.getCompoundTag("definition")), false);
            for (var other : checked) assertTrue(Math.hypot(node.x - other.x, node.y - other.y) >= 47.999);
            checked.add(node);
        }
    }

    @Test
    void workspaceUsesMapCoordinatesWithoutAddingAPattern() {
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(java.util.List.of(row(Items.PAPER, Items.STICK, false)));
        var node = chart.find(key(Items.PAPER), false);
        var anchor = chart.pointAt(node.screenX(), node.screenY());
        assertEquals(node.x, anchor.x(), .001);
        assertEquals(node.y, anchor.y(), .001);
        var free = chart.importPoint();
        assertTrue(Math.hypot(free.x() - node.x, free.y() - node.y) >= 48);
        chart.openWorkspace(chart.pointAt(160, 220));
        assertEquals(1, chart.count(0));
        assertEquals(0, chart.count(1));
        chart.clearWorkspace();
        assertSame(node, chart.find(key(Items.PAPER), false));
        assertEquals(0, chart.count(1));
    }

    @Test
    void reopeningChangedPatternsRecentersAfterTheSnapshotIsComplete() {
        var first = row(Items.PAPER, Items.APPLE, false, Items.STICK);
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(java.util.List.of(first));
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
        var node = reopened.find(key(Items.BOOK), false);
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
            original.add(pattern);
        }
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(original);
        var updated = new ObjectArrayList<>(original.subList(20, 40));
        for (int i = 0; i < 20; i++) {
            var pattern = row(Items.BOOK, Items.APPLE, false, Items.COAL);
            pattern.getCompoundTag("definition").setShort("Damage", (short) i);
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
        chart.setRows(java.util.List.of(first, second));
        chart.pan(768, 432, 1800, 1400);
        var saved = chart.saveView();

        var updated = first.copy();
        updated.setInteger("copies", 17);
        var reopened = new StarmapChart();
        reopened.setViewport(1536, 864);
        reopened.setRows(java.util.List.of(second.copy(), updated));
        reopened.restoreView(saved);
        assertEquals(saved, reopened.saveView());

        var retired = first.copy();
        retired.setBoolean("inactive", true);
        chart.setRows(java.util.List.of(retired, second));
        var oldSession = chart.saveView();
        reopened = new StarmapChart();
        reopened.setViewport(1536, 864);
        reopened.restoreView(oldSession);
        reopened.setRows(java.util.List.of(second));
        assertNotEquals(oldSession.getLong("graph"), reopened.saveView().getLong("graph"));
        assertTrue(reopened.find(key(Items.BOOK), true).screenX() < 1536);
    }

    @Test
    void panAndZoomKeepTheSameProjectedItemUnderThePointerAndSurviveReopen() {
        var rows = new ObjectArrayList<NBTTagCompound>();
        rows.add(row(Items.PAPER, Items.STICK, false, Items.COAL, Items.APPLE));
        var chart = new StarmapChart();
        chart.setViewport(1536, 864);
        chart.setRows(rows);
        var node = chart.find(key(Items.PAPER), false);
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
        var restored = reopened.find(key(Items.PAPER), false);
        assertNotNull(restored);
        assertEquals(x, restored.screenX(), .001);
        assertEquals(y, restored.screenY(), .001);
    }
}

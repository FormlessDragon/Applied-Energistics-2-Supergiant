package ae2.client.gui.starmap;

import ae2.api.client.starmap.StarmapEditorPanel;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapEncoders;
import ae2.api.starmap.StarmapPatternForm;
import ae2.client.gui.style.GuiStyle;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.init.Bootstrap;
import net.minecraft.init.Items;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ResourceLocation;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StarmapRecipeBoardTest {
    @BeforeAll
    static void bootstrap() {
        Bootstrap.register();
    }

    private static StarmapRecipeBoard board(boolean crafting, Supplier<GenericStack> result) throws IOException {
        return board(crafting, result, (_, _) -> {
            throw new AssertionError("Unexpected quantity edit");
        });
    }

    private static StarmapRecipeBoard board(boolean crafting, Supplier<GenericStack> result,
                                            BiConsumer<GenericStack, Consumer<GenericStack>> editAmount) throws IOException {
        String mode = crafting ? "crafting" : "processing";
        String path = "/assets/ae2/screens/terminals/encoding/" + mode + ".json";
        try (var stream = Objects.requireNonNull(StarmapRecipeBoardTest.class.getResourceAsStream(path));
             var reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
            var style = GuiStyle.GSON.fromJson(reader, GuiStyle.class);
            return new StarmapRecipeBoard(crafting, result, new Context(crafting ? StarmapEncoders.CRAFTING : StarmapEncoders.PROCESSING), null, style, new Rectangle(-8, -15, 195, 180), editAmount);
        }
    }

    @Test
    void lastProcessingPageEditsFinalSlotsWithoutCompactingTheForm() throws IOException {
        var board = board(false, () -> null);
        var context = new Context(StarmapEncoders.PROCESSING);
        var ingredient = new GenericStack(AEItemKey.of(Items.DIAMOND), 25);
        for (int i = 0; i < 30; i++) board.mouseScrolled(context, 0, 0, -120);
        assertTrue(board.placeGhost(context, 52, 43, ingredient));
        assertTrue(board.placeGhost(context, 101, 43, ingredient));
        assertEquals(ingredient, context.form().inputs().get(80));
        assertEquals(ingredient, context.form().outputs().get(26));
        assertNull(context.form().inputs().getFirst());
        assertNull(context.form().outputs().getFirst());
        context.locked = true;
        assertTrue(board.ghostAreas(context, ingredient).isEmpty());
        assertFalse(board.placeGhost(context, 101, 7, ingredient));
    }

    @Test
    void craftingTransferNormalizesCountAndProtectsRecipeResult() throws IOException {
        var ingredient = new GenericStack(AEItemKey.of(Items.DIAMOND), 25);
        var board = board(true, () -> ingredient);
        var context = new Context(StarmapEncoders.CRAFTING);
        var areas = board.ghostAreas(context, ingredient);
        assertEquals(9, areas.size());
        assertEquals(new Rectangle(7, 7, 16, 16), areas.getFirst());
        assertFalse(board.placeGhost(context, 6, 7, ingredient));
        assertFalse(board.placeGhost(context, 23, 7, ingredient));
        assertTrue(board.placeGhost(context, 7, 7, ingredient));
        assertEquals(1, context.form().inputs().getFirst().amount());
        assertFalse(board.placeGhost(context, 98, 25, ingredient));
        assertEquals(ingredient, board.ingredientAt(context, 98, 25));
    }

    @Test
    void oneMiddleClickOpensTheQuantityEditorAndItsResultUpdatesTheClickedSlot() throws IOException {
        var requested = new ObjectArrayList<GenericStack>();
        var setters = new ObjectArrayList<Consumer<GenericStack>>();
        var board = board(false, () -> null, (stack, setter) -> {
            requested.add(stack);
            setters.add(setter);
        });
        var context = new Context(StarmapEncoders.PROCESSING);
        var ingredient = new GenericStack(AEItemKey.of(Items.DIAMOND), 25);
        assertTrue(board.placeGhost(context, 16, 7, ingredient));

        assertTrue(board.mouseClicked(context, 16, 7, 2));
        assertEquals(1, requested.size());
        assertEquals(ingredient, requested.getFirst());
        assertEquals(ingredient, context.form().inputs().getFirst());

        var changed = new GenericStack(ingredient.what(), 1234);
        setters.getFirst().accept(changed);
        assertEquals(changed, context.form().inputs().getFirst());
        setters.getFirst().accept(null);
        assertTrue(context.form().inputs().isEmpty());
    }

    @Test
    void readOnlyAndEmptySlotsDoNotOpenTheQuantityEditor() throws IOException {
        var board = board(false, () -> null);
        var context = new Context(StarmapEncoders.PROCESSING);
        assertTrue(board.mouseClicked(context, 16, 7, 2));
        assertTrue(board.placeGhost(context, 16, 7, new GenericStack(AEItemKey.of(Items.DIAMOND), 3)));
        context.locked = true;
        assertTrue(board.mouseClicked(context, 16, 7, 2));
    }

    @Test
    void detachedCopiesAndImportsDoNotResumeEditingTheirOriginalPattern() {
        var form = new Context(StarmapEncoders.PROCESSING).form();
        var definition = AEItemKey.of(Items.PAPER);
        for (var origin : new String[]{"copy", "unsaved", "material"}) {
            assertFalse(new StarmapEditorPanels.State(origin, definition, form, form, null).resumesSource());
        }
        for (var origin : new String[]{"live", "readonly", "draft"}) {
            assertTrue(new StarmapEditorPanels.State(origin, definition, form, form, null).resumesSource());
        }
    }

    private static final class Context implements StarmapEditorPanel.Context {
        private StarmapPatternForm form;
        private boolean locked;

        Context(ResourceLocation type) {
            form = new StarmapPatternForm(type, ObjectLists.emptyList(), ObjectLists.emptyList(), new NBTTagCompound());
        }

        public StarmapPatternForm form() {
            return form;
        }

        public boolean readOnly() {
            return locked;
        }

        public void setForm(StarmapPatternForm form) {
            this.form = form;
        }

        public int width() {
            return 124;
        }

        public int height() {
            return 66;
        }
    }
}

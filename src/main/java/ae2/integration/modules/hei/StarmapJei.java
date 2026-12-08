package ae2.integration.modules.hei;

import ae2.api.stacks.GenericStack;
import ae2.client.gui.starmap.GuiStarmap;
import ae2.client.gui.style.Blitter;
import ae2.integration.modules.hei.target.FakeSlotTarget;
import ae2.integration.modules.hei.target.HeiGhostTargetSupport;
import ae2.integration.modules.hei.target.TextFieldTarget;
import ae2.mixins.hei.AccessorOverlayArea;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import mezz.jei.api.gui.IAdvancedGuiHandler;
import mezz.jei.api.gui.IGhostIngredientHandler;
import mezz.jei.api.gui.IGuiProperties;
import mezz.jei.gui.overlay.IngredientListOverlay;
import mezz.jei.gui.overlay.bookmarks.BookmarkOverlay;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.util.List;

/**
 * Integration boundary. All rectangles crossing JEI's API use vanilla GUI coordinates.
 */
public final class StarmapJei implements IAdvancedGuiHandler<GuiStarmap>, IGhostIngredientHandler<GuiStarmap> {
    private static final Blitter BACKGROUND = Blitter.texture("guis/starmap/jei_background.png", 1, 1).src(0, 0, 1, 1);

    private static long frame;

    static @Nullable IGuiProperties properties(GuiStarmap screen) {
        if (!screen.jeiEnabled() || screen.width <= 0 || screen.height <= 0) return null;
        // HEI needs at least 4 x 20 native GUI pixels even with the largest Minecraft GUI scale.
        int sideWidth = Math.clamp(Math.round(screen.width * 0.15f), 90, screen.width / 3);
        return new OverlaySpace(sideWidth, screen.width, screen.height);
    }

    private record OverlaySpace(int sideWidth, int screenWidth, int screenHeight) implements IGuiProperties {
        @Override
        public @NotNull Class<GuiStarmap> getGuiClass() {
            return GuiStarmap.class;
        }

        @Override
        public int getGuiLeft() {
            return sideWidth;
        }

        @Override
        public int getGuiTop() {
            return 0;
        }

        @Override
        public int getGuiXSize() {
            return screenWidth - 2 * sideWidth;
        }

        @Override
        public int getGuiYSize() {
            return screenHeight;
        }

        @Override
        public int getScreenWidth() {
            return screenWidth;
        }

        @Override
        public int getScreenHeight() {
            return screenHeight;
        }
    }

    @Override
    public @NotNull Class<GuiStarmap> getGuiContainerClass() {
        return GuiStarmap.class;
    }

    @Override
    public List<Rectangle> getGuiExtraAreas(GuiStarmap screen) {
        return screen.jeiEnabled() ? screen.jeiExclusions() : ObjectLists.emptyList();
    }

    @Override
    public @Nullable Object getIngredientUnderMouse(@NotNull GuiStarmap screen, int mouseX, int mouseY) {
        if (overOverlay(screen, mouseX, mouseY)) return null;
        var stack = screen.ingredientAt(mouseX, mouseY);
        return stack == null ? null : GenericIngredientHelper.stackToIngredient(stack);
    }

    @Override
    public <I> @NotNull List<Target<I>> getTargets(GuiStarmap screen, @NotNull I ingredient, boolean doStart) {
        if (!screen.jeiEnabled()) return ObjectLists.emptyList();
        if (doStart) HeiPlugin.GUI_HANDLER.beginGhost(ingredient);
        var targets = new ObjectArrayList<Target<I>>();
        for (var field : screen.getTextFields()) {
            if (!field.getVisible()) continue;
            var target = new TextFieldTarget<I>(screen, field);
            targets.add(new Target<>() {
                @Override
                public @NotNull Rectangle getArea() {
                    return screen.textFieldBounds(target.getArea());
                }

                @Override
                public void accept(@NotNull I dropped) {
                    target.accept(dropped);
                }
            });
        }
        GenericStack stack = GenericIngredientHelper.ingredientToStack(ingredient);
        if (stack == null) return targets;
        // A drag may begin while the editor is sliding, or before Minecraft changes GUI scale.
        // All targets in this drag share one updated bounds list per rendered frame.
        class SlotBounds {
            private long measured = frame;
            private List<Rectangle> slots = screen.ghostAreas(stack);

            Rectangle get(int index) {
                if (measured != frame) {
                    slots = screen.ghostAreas(stack);
                    measured = frame;
                }
                return index < slots.size() ? slots.get(index) : new Rectangle();
            }
        }
        var bounds = new SlotBounds();
        for (int i = 0; i < bounds.slots.size(); i++) {
            final int index = i;
            targets.add(new Target<>() {
                @Override
                public @NotNull Rectangle getArea() {
                    return bounds.get(index);
                }

                @Override
                public void accept(@NotNull I dropped) {
                    var value = GenericIngredientHelper.ingredientToStack(dropped);
                    var slot = getArea();
                    if (screen.jeiEnabled() && value != null && !slot.isEmpty()) {
                        int x = slot.x + slot.width / 2, y = slot.y + slot.height / 2;
                        var mark = screen.replacementMarkAt(x, y);
                        if (mark != null) new FakeSlotTarget<I>(screen, mark).accept(dropped);
                        else {
                            var pin = HeiGhostTargetSupport.toManualPinStack(dropped, HeiGhostTargetSupport.getActiveMouseButton());
                            if (pin == null || !screen.acceptTerminalPin(x, y, pin)) screen.acceptGhost(x, y, value);
                        }
                    }
                }
            });
        }
        return targets;
    }

    @Override
    public void onComplete() {
        HeiPlugin.GUI_HANDLER.onComplete();
    }

    /**
     * Called after the chart and before the panels, with the vanilla GUI matrix.
     */
    public static void drawBackground(GuiStarmap screen) {
        frame++;
        var runtime = HeiPlugin.getRuntime();
        if (screen.jeiEnabled() && runtime != null) {
            if (runtime.getIngredientListOverlay() instanceof IngredientListOverlay items) {
                items.updateScreen(screen, false);
                if (items.isListDisplayed()) drawArea(area(items));
            }
            if (runtime.getBookmarkOverlay() instanceof BookmarkOverlay bookmarks && bookmarks.isListDisplayed()) {
                drawArea(area(bookmarks));
            }
        }
    }

    /**
     * Keep unhandled clicks/scrolls on empty sidebar cells from reaching the map.
     */
    public static boolean overOverlay(GuiStarmap screen, int x, int y) {
        var runtime = HeiPlugin.getRuntime();
        if (!screen.jeiEnabled() || runtime == null) return false;
        for (var excluded : screen.jeiExclusions()) if (excluded.contains(x, y)) return false;
        if (runtime.getIngredientListOverlay() instanceof IngredientListOverlay items && items.isMouseOver(x, y)) {
            return true;
        }
        return runtime.getBookmarkOverlay() instanceof BookmarkOverlay bookmarks && bookmarks.isListDisplayed()
            && area(bookmarks).contains(x, y);
    }

    private static Rectangle area(Object overlay) {
        return ((AccessorOverlayArea) overlay).ae2$getDisplayArea();
    }

    private static void drawArea(Rectangle area) {
        if (!area.isEmpty()) BACKGROUND.dest(area.x, area.y, area.width, area.height).blit();
    }
}

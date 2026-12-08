package ae2.api.client.starmap;

import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapPatternForm;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

import java.awt.Rectangle;
import java.util.List;

/**
 * Client controls for one encoder type in the Pattern Starmap Dispatcher. All positions and rectangles are in
 * panel-local GUI units, with the origin at the top left of the embedded area. The dispatcher supplies the current
 * drawing transform and clip rectangle. Use resource-pack textures for backgrounds, buttons and slot frames.
 * The dispatcher owns the mode switch, confirm/upload buttons and encoded-pattern output slot.
 *
 * @see StarmapClientEditors#register
 */
@SideOnly(Side.CLIENT)
public interface StarmapEditorPanel {
    void draw(Context context, int mouseX, int mouseY, float partialTicks);

    /**
     * Return true to consume the event.
     */
    default boolean mouseClicked(Context context, int x, int y, int button) {
        return false;
    }

    default boolean mouseReleased(Context context, int x, int y, int button) {
        return false;
    }

    default boolean mouseDragged(Context context, int x, int y, int button, long elapsed) {
        return false;
    }

    @SuppressWarnings("UnusedReturnValue")
    default boolean mouseScrolled(Context context, int x, int y, int wheel) {
        return false;
    }

    /**
     * Return true while a text input has focus so ingredient lookup shortcuts do not intercept typing.
     */
    default boolean typing(Context context) {
        return false;
    }

    /**
     * Release any focused text field when the host moves focus away or replaces this panel.
     */
    default void blurText(Context context) {
    }

    default boolean keyTyped(Context context, char typed, int key) {
        return false;
    }

    /**
     * Localized tooltip lines for the host's standard game tooltip renderer.
     */
    default List<String> tooltip(Context context, int x, int y) {
        return ObjectLists.emptyList();
    }

    /**
     * Ingredient under the cursor for recipe and usage lookup.
     */
    default @Nullable GenericStack ingredientAt(Context context, int x, int y) {
        return null;
    }

    /**
     * Local slot rectangles that can accept the given virtual ingredient.
     */
    default List<Rectangle> ghostAreas(Context context, GenericStack ingredient) {
        return ObjectLists.emptyList();
    }

    /**
     * Update the virtual slot's working form. Return true if the ingredient was accepted.
     */
    default boolean placeGhost(Context context, int x, int y, GenericStack ingredient) {
        return false;
    }

    /**
     * The current local editing session. Read this context during a callback so a subsequent network update or
     * a change to the active node is reflected in the next render and input event.
     */
    interface Context {
        StarmapPatternForm form();

        boolean readOnly();

        /**
         * Replaces the working form for this type. The host ignores changes in a read-only session.
         */
        void setForm(StarmapPatternForm form);

        int width();

        int height();
    }
}

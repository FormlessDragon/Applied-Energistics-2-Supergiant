package ae2.mixins.hei;

import mezz.jei.gui.overlay.IngredientListOverlay;
import mezz.jei.gui.overlay.bookmarks.BookmarkOverlay;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.awt.Rectangle;

/**
 * The post-layout area, including the navigation and search/footer margin, at the user's JEI column count.
 */
@Mixin(value = {IngredientListOverlay.class, BookmarkOverlay.class}, remap = false)
public interface AccessorOverlayArea {
    @Accessor("displayArea")
    Rectangle ae2$getDisplayArea();
}

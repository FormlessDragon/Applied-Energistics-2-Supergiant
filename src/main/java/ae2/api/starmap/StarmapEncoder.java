package ae2.api.starmap;

import ae2.api.crafting.IPatternDetails;
import ae2.api.stacks.GenericStack;
import ae2.client.gui.Icon;
import ae2.helpers.patternprovider.PatternContainer;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.jetbrains.annotations.Nullable;

import java.util.List;

public interface StarmapEncoder {
    ResourceLocation id();

    /**
     * Single icon displayed for this type on the mode switch and in its selector.
     */
    @SideOnly(Side.CLIENT)
    Icon icon();

    /**
     * Return null for a definition owned by a different encoder.
     */
    @Nullable StarmapPatternForm open(IPatternDetails pattern);

    /**
     * Revalidate the entire form against the world. Return EMPTY for an incomplete or invalid recipe.
     */
    ItemStack encode(World world, StarmapPatternForm form);

    boolean accepts(PatternContainer target, IPatternDetails pattern);

    /**
     * Optional JEI transfer. Empty slots and ordered ingredient alternatives are preserved.
     */
    @SuppressWarnings("unused")
    default @Nullable StarmapPatternForm importRecipe(String category, @Nullable ResourceLocation recipeId,
                                                      List<List<GenericStack>> inputs, List<List<GenericStack>> outputs) {
        return null;
    }
}

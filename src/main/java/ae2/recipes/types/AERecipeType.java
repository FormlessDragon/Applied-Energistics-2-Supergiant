package ae2.recipes.types;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.util.ResourceLocation;

import java.util.Collections;
import java.util.List;
import java.util.function.Predicate;

public final class AERecipeType<T> {
    private final ResourceLocation id;
    private final List<T> recipes = new ObjectArrayList<>();
    private final List<T> recipesView = Collections.unmodifiableList(this.recipes);
    private long revision;

    public AERecipeType(ResourceLocation id) {
        this.id = id;
    }

    public ResourceLocation getId() {
        return this.id;
    }

    public void clear() {
        this.recipes.clear();
        this.revision++;
    }

    public void register(T recipe) {
        this.recipes.add(recipe);
        this.revision++;
    }

    public boolean remove(T recipe) {
        if (!this.recipes.remove(recipe)) {
            return false;
        }
        this.revision++;
        return true;
    }

    public int removeIf(Predicate<T> predicate) {
        int previousSize = this.recipes.size();
        if (this.recipes.removeIf(predicate)) {
            this.revision++;
        }
        return previousSize - this.recipes.size();
    }

    public long getRevision() {
        return this.revision;
    }

    public List<T> getRecipes() {
        return this.recipesView;
    }
}

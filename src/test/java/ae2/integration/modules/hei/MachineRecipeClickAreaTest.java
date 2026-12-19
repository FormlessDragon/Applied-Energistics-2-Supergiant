package ae2.integration.modules.hei;

import ae2.client.gui.implementations.GuiCondenser;
import ae2.client.gui.implementations.GuiCrystalAssembler;
import ae2.client.gui.implementations.GuiInscriber;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import mezz.jei.api.IModRegistry;
import org.junit.jupiter.api.Test;

import java.awt.Rectangle;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MachineRecipeClickAreaTest {
    @Test
    void arrowsOpenOnlyTheirOwnCategoryAndLeaveAdjacentControlsAlone() {
        var areas = new Reference2ObjectOpenHashMap<Class<?>, Area>();
        var registry = (IModRegistry) Proxy.newProxyInstance(IModRegistry.class.getClassLoader(),
            new Class<?>[]{IModRegistry.class}, (proxy, method, args) -> {
                assertEquals("addRecipeClickArea", method.getName());
                var categories = (String[]) args[5];
                assertEquals(1, categories.length);
                var rect = new Rectangle((int) args[1], (int) args[2], (int) args[3], (int) args[4]);
                assertNull(areas.put((Class<?>) args[0], new Area(categories[0], rect)));
                return null;
            });
        HeiPlugin.registerRecipeClickAreas(registry);
        assertEquals(3, areas.size());
        areas.get(GuiInscriber.class).check(InscriberRecipeCategory.UID, 82, 39, 24, 63, 113, 135);
        areas.get(GuiCrystalAssembler.class).check(CrystalAssemblerRecipeCategory.UID, 81, 39, 42, 62, 130, 152);
        areas.get(GuiCondenser.class).check(CondenserCategory.UID, 70, 52, 28, 51, 105, 120);
    }

    private record Area(String category, Rectangle bounds) {
        void check(String expected, int x, int y, int width, int input, int output, int progress) {
            assertEquals(expected, category);
            assertTrue(bounds.contains(x, y, width, 16));
            assertFalse(bounds.intersects(input, y, 18, 18));
            assertFalse(bounds.intersects(output, y, 18, 18));
            assertFalse(bounds.intersects(progress, 25, 6, 32));
            assertFalse(bounds.contains(x, y + 18));
        }
    }
}

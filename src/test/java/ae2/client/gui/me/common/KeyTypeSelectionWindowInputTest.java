package ae2.client.gui.me.common;

import ae2.client.Point;
import ae2.client.gui.style.GuiStyleManager;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.TextComponentString;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyTypeSelectionWindowInputTest {
    private static IResourceManager previousResources;

    @BeforeAll
    static void resources() throws ReflectiveOperationException {
        var field = GuiStyleManager.class.getDeclaredField("resourceManager");
        field.setAccessible(true);
        previousResources = (IResourceManager) field.get(null);
        var resources = (IResourceManager) Proxy.newProxyInstance(IResourceManager.class.getClassLoader(),
            new Class<?>[]{IResourceManager.class}, (proxy, method, args) -> {
                if (!method.getName().equals("getResource")) throw new AssertionError(method);
                var location = (ResourceLocation) args[0];
                return Proxy.newProxyInstance(IResource.class.getClassLoader(), new Class<?>[]{IResource.class},
                    (resource, operation, values) -> switch (operation.getName()) {
                        case "getInputStream" -> KeyTypeSelectionWindowInputTest.class.getResourceAsStream(
                            "/assets/ae2/" + location.getPath());
                        case "getResourcePackName" -> "test";
                        case "getResourceLocation" -> location;
                        case "hasMetadata" -> false;
                        case "close" -> null;
                        default -> throw new AssertionError(operation);
                    });
            });
        GuiStyleManager.initialize(resources);
    }

    @AfterAll
    static void restoreResources() {
        GuiStyleManager.initialize(previousResources);
    }

    private static void field(Object instance, String name, Object value) {
        try {
            Field field = instance.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(instance, value);
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    @Test
    void headerPressRetainsCaptureUntilReleaseOutsideTheWindow() {
        var window = new KeyTypeSelectionWindow<>(null, new TextComponentString("Types"));
        field(window, "visible", true);
        assertTrue(window.onMouseDown(new Point(12, 8), 0));
        assertTrue(window.wantsAllMouseUpEvents());
        window.onMouseUp(new Point(1000, 1000), 0);
        assertFalse(window.wantsAllMouseUpEvents());
    }

    @Test
    void rightPressDoesNotStartDragging() {
        var window = new KeyTypeSelectionWindow<>(null, new TextComponentString("Types"));
        field(window, "visible", true);
        assertTrue(window.onMouseDown(new Point(12, 8), 1));
        assertFalse(window.wantsAllMouseUpEvents());
    }

    @Test
    void releasingOverAnUnpressedCheckboxCannotActivateIt() {
        var window = new KeyTypeSelectionWindow<>(null, new TextComponentString("Types"));
        field(window, "visible", true);
        int[] releases = {0};
        var checkbox = new GuiButton(0, 0, 0, 16, 16, "") {
            @Override
            public void mouseReleased(int x, int y) {
                releases[0]++;
            }
        };
        field(window, "buttons", ObjectArrayList.of(checkbox));
        window.onMouseUp(new Point(8, 8), 0);
        assertEquals(0, releases[0]);
        field(window, "pressedWidget", checkbox);
        assertTrue(window.wantsAllMouseUpEvents());
        window.onMouseUp(new Point(8, 8), 0);
        window.onMouseUp(new Point(8, 8), 0);
        assertEquals(1, releases[0]);
        assertFalse(window.wantsAllMouseUpEvents());
    }
}

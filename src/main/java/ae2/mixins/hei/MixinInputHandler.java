package ae2.mixins.hei;

import ae2.client.gui.starmap.GuiStarmap;
import ae2.integration.modules.hei.HeiClientFeatures;
import ae2.integration.modules.hei.PatternIngredientLookup;
import mezz.jei.input.InputHandler;
import net.minecraft.client.Minecraft;
import net.minecraftforge.client.event.GuiScreenEvent;
import org.lwjgl.input.Mouse;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Redirects what clicking an ingredient in a JEI screen looks up to the pattern output it stands for.
 * <p>
 * The keybinding that does the same through {@code showRecipeOrUses} is handled by {@link MixinInputHandlerFocus},
 * because only HEI has that method.
 */
@Mixin(value = InputHandler.class, remap = false)
public class MixinInputHandler {

    @Unique
    private int ae2$toggleButtons;

    // JEI's own handler is HIGHEST and receives even cancelled Forge events. Claim the toggle before it
    // dispatches to search, ghost dragging or an ingredient click, without changing any JEI global settings.
    @Inject(method = "onGuiMouseEvent", at = @At("HEAD"), cancellable = true)
    private void ae2$handleOverlaySwitch(GuiScreenEvent.MouseInputEvent.Pre event, CallbackInfo ci) {
        if (HeiClientFeatures.claimsCurrentMouseEvent()) {
            ci.cancel();
            return;
        }

        if (!(event.getGui() instanceof GuiStarmap screen)) {
            ae2$toggleButtons = 0;
            return;
        }
        int button = Mouse.getEventButton();
        if (button < 0 || button >= Integer.SIZE) return;
        int mask = 1 << button;
        int x = Mouse.getEventX() * screen.width / screen.mc.displayWidth;
        int y = screen.height - Mouse.getEventY() * screen.height / screen.mc.displayHeight - 1;
        if (Mouse.getEventButtonState()) {
            ae2$toggleButtons &= ~mask;
            if (!screen.jeiToggleBounds().contains(x, y)) return;
            ae2$toggleButtons |= mask;
            if (button == 0) screen.toggleJei();
        } else {
            if ((ae2$toggleButtons & mask) == 0) return;
            ae2$toggleButtons &= ~mask;
        }
        event.setCanceled(true);
        ci.cancel();
    }

    @Inject(method = "isContainerTextFieldFocused", at = @At("HEAD"), cancellable = true)
    private void ae2$checkVirtualSearchFields(CallbackInfoReturnable<Boolean> cir) {
        if (Minecraft.getMinecraft().currentScreen instanceof GuiStarmap screen && screen.isStarmapTextFocused()) {
            cir.setReturnValue(true);
        }
    }

    @ModifyArg(
        method = "handleMouseClickedFocus(ILmezz/jei/input/IClickedIngredient;)Z",
        at = @At(
            value = "INVOKE",
            target = "Lmezz/jei/gui/Focus;<init>(Lmezz/jei/api/recipe/IFocus$Mode;Ljava/lang/Object;)V"),
        index = 1)
    private Object ae2$redirectMouseLookupToPatternOutput(Object ingredient) {
        return PatternIngredientLookup.redirectToPrimaryOutput(ingredient, Minecraft.getMinecraft().world);
    }
}

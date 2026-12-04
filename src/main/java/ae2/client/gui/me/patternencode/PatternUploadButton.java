package ae2.client.gui.me.patternencode;

import ae2.client.gui.AEBaseGui;
import ae2.client.gui.Icon;
import ae2.client.gui.widgets.DynamicIconButton;
import ae2.container.me.patternencode.ContainerPatternEncodingTerm;
import ae2.core.localization.ButtonToolTips;
import ae2.parts.encoding.EncodingMode;
import net.minecraft.client.Minecraft;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

public final class PatternUploadButton extends DynamicIconButton {
    public static final int SIZE = 12;
    private final Consumer<Boolean> upload;

    PatternUploadButton(ContainerPatternEncodingTerm terminal) {
        this(terminal::uploadPattern, () -> terminal.getMode() == EncodingMode.PROCESSING);
        setVisibility(false);
    }

    public PatternUploadButton(Consumer<Boolean> upload, BooleanSupplier processing) {
        super(() -> Icon.PATTERN_UPLOAD, ButtonToolTips.PatternUpload.text(),
            () -> List.of(ButtonToolTips.PatternUpload.text(), (processing.getAsBoolean()
                ? ButtonToolTips.PatternUploadProcessingHint : ButtonToolTips.PatternUploadHint).text(),
                ButtonToolTips.PatternUploadSelectHint.text()), () -> upload.accept(false));
        this.upload = upload;
        setFittedIconSize(SIZE);
    }

    @Override
    public boolean mousePressed(@NotNull Minecraft minecraft, int x, int y) {
        boolean pressed = super.mousePressed(minecraft, x, y);
        // AEBaseGui dispatches right clicks on press. Vanilla dispatches the primary action on release.
        if (pressed && minecraft.currentScreen instanceof AEBaseGui<?> gui && gui.isHandlingRightClick()) {
            upload.accept(true);
        }
        return pressed;
    }
}

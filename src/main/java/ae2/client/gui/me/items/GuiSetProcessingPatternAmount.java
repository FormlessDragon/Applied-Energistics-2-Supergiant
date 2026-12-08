package ae2.client.gui.me.items;

import ae2.api.client.AEKeyRendering;
import ae2.api.stacks.GenericStack;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.Icon;
import ae2.client.gui.NumberEntryType;
import ae2.client.gui.me.common.ClientDisplaySlot;
import ae2.client.gui.me.patternencode.GuiPatternEncodingTerm;
import ae2.client.gui.style.GuiStyle;
import ae2.client.gui.style.GuiStyleManager;
import ae2.client.gui.widgets.GuiNumberEntryButtonSettings;
import ae2.client.gui.widgets.NumberEntryButtonConfigButton;
import ae2.client.gui.widgets.NumberEntryWidget;
import ae2.client.gui.widgets.TabButton;
import ae2.container.AEBaseContainer;
import ae2.container.SlotSemantics;
import ae2.container.slot.FakeSlot;
import ae2.core.localization.ButtonToolTips;
import ae2.core.localization.GuiText;
import ae2.core.localization.Tooltips;
import ae2.text.TextComponentItemStack;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.inventory.Slot;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

public class GuiSetProcessingPatternAmount extends AEBaseGui<AEBaseContainer> {
    private final AEBaseGui<?> parent;
    private final GenericStack currentStack;
    private final Consumer<GenericStack> setter;
    private final NumberEntryWidget amount;
    @Nullable
    private Slot displaySlot;

    public GuiSetProcessingPatternAmount(GuiPatternEncodingTerm parent, GenericStack currentStack,
                                         Consumer<GenericStack> setter) {
        this(parent, currentStack, setter,
            TextComponentItemStack.of(parent.getContainer().getHost().getMainContainerIcon()));
    }

    public GuiSetProcessingPatternAmount(AEBaseGui<?> parent, GenericStack currentStack,
                                         Consumer<GenericStack> setter, ITextComponent parentIconTooltip) {
        super(parent.getContainer(), parent.getContainer().getPlayerInventory(),
            GuiStyleManager.loadStyleDoc("/screens/set_processing_pattern_amount.json"));
        this.parent = parent;
        this.currentStack = currentStack;
        this.setter = setter;

        widgets.addButton("save", GuiText.Set.text(), this::confirm);
        widgets.add("back", new TabButton(Icon.BACK, parentIconTooltip, this::returnToParent));
        widgets.add("numberEntryButtonConfig", new NumberEntryButtonConfigButton(this::openNumberEntryButtonSettings));

        this.amount = widgets.addNumberEntryWidget("amountToStock", NumberEntryType.of(currentStack.what()));
        this.amount.setLongValue(currentStack.amount());
        GuiStyle currentStyle = getStyle();
        if (currentStyle == null) {
            throw new IllegalStateException("GUI style has not been initialized");
        }
        this.amount.setTextFieldStyle(currentStyle.getWidget("amountToStockInput"));
        this.amount.setPreviewFieldStyle(currentStyle.getWidget("amountToStockPreview"));
        this.amount.setMinValue(0);
        this.amount.setOnConfirm(this::confirm);

        setSlotsHidden(SlotSemantics.TOOLBOX, true);
    }

    public static void openForSlot(AEBaseGui<?> parent, FakeSlot slot, ITextComponent backTooltip) {
        var stack = GenericStack.fromItemStack(slot.getRawStack());
        if (stack != null) parent.switchToScreen(new GuiSetProcessingPatternAmount(parent, stack,
            value -> slot.setFilterTo(GenericStack.wrapInItemStack(value)), backTooltip));
    }

    public static List<ITextComponent> amountTooltip(GenericStack stack) {
        var lines = new ObjectArrayList<>(AEKeyRendering.getTooltip(stack.what()));
        lines.add(Tooltips.getAmountTooltip(ButtonToolTips.Amount, stack));
        lines.add(new TextComponentString(Tooltips.getSetAmountTooltipLocal()));
        return lines;
    }

    @Override
    public void initGui() {
        ensureDisplaySlot();
        super.initGui();
    }

    private void confirm() {
        this.amount.getLongValue().ifPresent(newAmount -> {
            this.setter.accept(newAmount <= 0 ? null : new GenericStack(this.currentStack.what(), newAmount));
            returnToParent();
        });
    }

    private void openNumberEntryButtonSettings() {
        switchToScreen(new GuiNumberEntryButtonSettings(this));
    }

    private void removeDisplaySlot() {
        if (this.displaySlot != null && getContainer().isClientSideSlot(this.displaySlot)) {
            getContainer().removeClientSideSlot(this.displaySlot);
        }
        this.displaySlot = null;
    }

    private void ensureDisplaySlot() {
        if (this.displaySlot != null && getContainer().isClientSideSlot(this.displaySlot)) {
            return;
        }
        this.displaySlot = getContainer().addClientSideSlot(new ClientDisplaySlot(this.currentStack),
            SlotSemantics.MACHINE_OUTPUT);
    }

    private void returnToParent() {
        removeDisplaySlot();
        switchToScreen(this.parent);
        this.parent.returnFromSubScreen(this);
    }

    @Override
    public void onGuiClosed() {
        removeDisplaySlot();
        super.onGuiClosed();
    }

}

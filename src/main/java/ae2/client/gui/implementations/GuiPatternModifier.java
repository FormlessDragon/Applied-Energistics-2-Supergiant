package ae2.client.gui.implementations;

import ae2.api.stacks.GenericStack;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.Icon;
import ae2.client.gui.me.items.GuiSetProcessingPatternAmount;
import ae2.client.gui.style.GuiStyle;
import ae2.client.gui.widgets.AE2Button;
import ae2.client.gui.widgets.DynamicIconButton;
import ae2.client.gui.widgets.GridSelectionPopup;
import ae2.client.gui.widgets.IconButton;
import ae2.client.gui.widgets.PageNavigationButton;
import ae2.client.gui.widgets.SimpleIconButton;
import ae2.client.gui.widgets.TooltipButton;
import ae2.container.SlotSemantics;
import ae2.container.implementations.ContainerPatternModifier;
import ae2.container.slot.FakeSlot;
import ae2.core.AppEng;
import ae2.core.definitions.AEItems;
import ae2.core.localization.ButtonToolTips;
import ae2.core.localization.GuiText;
import ae2.core.localization.Tooltips;
import ae2.helpers.patternmodifier.PatternModifierActions;
import ae2.helpers.patternmodifier.PatternModifierLogic;
import ae2.integration.Integrations;
import ae2.text.TextComponentItemStack;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.Slot;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

public class GuiPatternModifier extends AEBaseGui<ContainerPatternModifier> {
    private static final int TOOL_HEIGHT = 212;
    private static final int TOOL_PLAYER_INVENTORY_TOP = 128;
    private static final int PAGE_MULTIPLY = 0;
    private static final int PAGE_REPLACE = 1;
    private static final int PAGE_PROPERTY = 2;
    private static final int PAGE_CLONE = 3;
    private static final ResourceLocation MULTIPLY_TEXTURE = AppEng.makeId("textures/guis/pattern_editor_1.png");
    private static final ResourceLocation CLONE_TEXTURE = AppEng.makeId("textures/guis/pattern_editor_2.png");
    private static final ResourceLocation REPLACE_TEXTURE = AppEng.makeId("textures/guis/pattern_editor_3.png");
    private static final GuiText MODE_MULTIPLY = GuiText.PatternModifierMultiply;
    private static final GuiText MODE_REPLACE = GuiText.PatternModifierReplace;
    private static final GuiText MODE_PATTERN = GuiText.PatternModifierPatternMode;
    private static final GuiText MODE_CLONE = GuiText.PatternModifierClone;

    private final IconButton modeButton;
    private final PageNavigationButton previousProviderPageButton;
    private final PageNavigationButton nextProviderPageButton;
    private final AE2Button replaceButton;
    private final IconButton matchAmountButton;
    private boolean matchAmount;
    private final IconButton cloneButton;
    private final AE2Button clearButton;
    private final IconButton inventoryButton;
    private final AE2Button[] multiplyButtons;
    private final AE2Button[] propertyButtons;

    public GuiPatternModifier(ContainerPatternModifier container, InventoryPlayer playerInventory, GuiStyle style) {
        super(container, playerInventory, style);
        this.xSize = 176;
        this.ySize = TOOL_HEIGHT;

        this.modeButton = new DynamicIconButton(
            () -> Icon.SCHEDULING_DEFAULT,
            GuiText.PatternModifierChangeMode.text(),
            GuiPatternModifier::modeButtonTooltip,
            this.container::nextPage);
        this.previousProviderPageButton = new PageNavigationButton(Icon.ARROW_LEFT,
            GuiText.PatternProviderPagePrevious.text(), GuiText.PatternProviderPageNext.text(),
            () -> this.container.setProviderPage(this.container.getProviderPage() - 1));
        this.nextProviderPageButton = new PageNavigationButton(Icon.ARROW_RIGHT,
            GuiText.PatternProviderPagePrevious.text(), GuiText.PatternProviderPageNext.text(),
            () -> this.container.setProviderPage(this.container.getProviderPage() + 1));
        this.replaceButton = new TooltipButton(0, 0, 46, 20, GuiText.PatternModifierReplaceButton.text(),
            GuiText.PatternModifierReplace.text(), () -> this.container.replace(matchAmount));
        this.matchAmountButton = new DynamicIconButton(
            () -> matchAmount ? Icon.REGULATE_STOCK_ON : Icon.REGULATE_STOCK_OFF, GuiText.PatternModifierMatchAmount.text(),
            () -> List.of(GuiText.PatternModifierMatchAmount.text(),
                (matchAmount ? GuiText.PatternModifierAmountOn : GuiText.PatternModifierAmountOff).text()),
            () -> matchAmount = !matchAmount);
        this.cloneButton = new SimpleIconButton(Icon.ARROW_RIGHT, GuiText.PatternModifierCloneDescription.text(),
            this.container::clonePattern);
        this.clearButton = new TooltipButton(0, 0, 36, 20, GuiText.PatternModifierClear.text(),
            GuiText.PatternModifierClearDescription.text(), this.container::clearPatterns);
        this.inventoryButton = new DynamicIconButton(
            () -> this.container.isProviderInventoryMode() ? Icon.PATTERN_ACCESS_SHOW : Icon.PATTERN_ACCESS_HIDE,
            GuiText.PatternModifierInventorySwitch.text(),
            this.container::togglePatternInventory);
        this.multiplyButtons = createAmountButtons();
        this.propertyButtons = new AE2Button[]{
            propertyButton(PatternModifierLogic.CraftingProperty.SUBSTITUTE, true),
            propertyButton(PatternModifierLogic.CraftingProperty.SUBSTITUTE, false),
            propertyButton(PatternModifierLogic.CraftingProperty.FLUID_SUBSTITUTE, true),
            propertyButton(PatternModifierLogic.CraftingProperty.FLUID_SUBSTITUTE, false)
        };
        this.widgets.add("mode", this.modeButton);
        this.widgets.add("previousProviderPage", this.previousProviderPageButton);
        this.widgets.add("nextProviderPage", this.nextProviderPageButton);
        this.widgets.add("replace", this.replaceButton);
        this.widgets.add("matchAmount", this.matchAmountButton);
        this.widgets.add("clone", this.cloneButton);
        this.widgets.add("clear", this.clearButton);
        this.widgets.add("inventory", this.inventoryButton);
        for (int index = 0; index < this.multiplyButtons.length; index++) {
            this.widgets.add("amount_" + index, this.multiplyButtons[index]);
        }
        for (int index = 0; index < this.propertyButtons.length; index++) {
            this.widgets.add("property_" + index, this.propertyButtons[index]);
        }
    }

    @Override
    protected void mouseClicked(int x, int y, int button) throws IOException {
        if (button == 2 && container.getPage() == PAGE_REPLACE && findSlot(x, y) instanceof FakeSlot mark) {
            GuiSetProcessingPatternAmount.openForSlot(this, mark, TextComponentItemStack.of(AEItems.PATTERN_MODIFIER.stack()));
            return;
        }
        super.mouseClicked(x, y, button);
    }

    @Override
    protected void renderHoveredToolTip(int x, int y) {
        if (getCarriedItem().isEmpty() && getSlotUnderMouse() instanceof FakeSlot mark
            && !(Integrations.hei().isEnabled() && Integrations.hei().getCurrentGhostIngredient() != null)) {
            var stack = GenericStack.fromItemStack(mark.getRawStack());
            if (stack != null) {
                drawKeyTooltipWithImages(x, y, stack.what(), GuiSetProcessingPatternAmount.amountTooltip(stack));
                return;
            }
        }
        super.renderHoveredToolTip(x, y);
    }

    private static GridSelectionPopup.Entry<Integer> modeEntry(int page, Icon icon, GuiText label) {
        return GridSelectionPopup.Entry.icon(page, icon, Collections.singletonList(label.text()));
    }

    @Override
    protected void actionPerformed(@NotNull GuiButton button) throws IOException {
        if (button == this.modeButton && isHandlingRightClick()) {
            openModeSelectionPopup();
            return;
        }
        super.actionPerformed(button);
    }

    @Override
    public void drawBG(int offsetX, int offsetY, int mouseX, int mouseY, float partialTicks) {
        bindTexture(getBackgroundTexture());
        drawTexturedModalRect(offsetX, offsetY, 0, 0, this.xSize, TOOL_HEIGHT);
    }

    @Override
    protected void updateBeforeRender() {
        super.updateBeforeRender();
        this.container.updateVisibleSlots();
        this.repositionPatternSlots();
        this.repositionPlayerInventorySlots();
        int page = this.container.getPage();
        boolean providerLayout = this.isProviderPatternLayout();
        this.inventoryButton.setVisibility(this.container.isProviderInventoryAvailable());
        this.previousProviderPageButton.setVisibility(providerLayout
            && this.container.getProviderPageCount() > 1 && this.container.getProviderPage() > 0);
        this.nextProviderPageButton.setVisibility(providerLayout
            && this.container.getProviderPageCount() > 1
            && this.container.getProviderPage() + 1 < this.container.getProviderPageCount());
        this.matchAmountButton.setVisibility(page == PAGE_REPLACE);
        this.replaceButton.visible = page == PAGE_REPLACE;
        this.replaceButton.enabled = page == PAGE_REPLACE;
        this.cloneButton.visible = page == PAGE_CLONE;
        this.cloneButton.enabled = page == PAGE_CLONE;
        this.clearButton.visible = page == PAGE_MULTIPLY;
        this.clearButton.enabled = page == PAGE_MULTIPLY;
        for (AE2Button button : this.multiplyButtons) {
            button.visible = page == PAGE_MULTIPLY;
            button.enabled = page == PAGE_MULTIPLY;
        }
        for (AE2Button button : this.propertyButtons) {
            button.visible = page == PAGE_PROPERTY;
            button.enabled = page == PAGE_PROPERTY;
        }
    }

    @Override
    public void drawFG(int offsetX, int offsetY, int mouseX, int mouseY) {
        this.fontRenderer.drawString(GuiText.PatternModifier.getLocal(getModeName().getLocal()), 8, 6,
            0x404040);
        if (this.container.getPage() == PAGE_PROPERTY) {
            this.fontRenderer.drawString(GuiText.PatternModifierSubstitute.getLocal(), 8, 22, 0x404040);
            this.fontRenderer.drawString(GuiText.PatternModifierFluidSubstitute.getLocal(), 8, 44, 0x404040);
        } else if (this.container.getPage() == PAGE_CLONE) {
            this.fontRenderer.drawString(GuiText.PatternModifierTarget.getLocal(), 51, 25, 0x404040);
            this.fontRenderer.drawString(GuiText.PatternModifierBlank.getLocal(), 52, 62, 0x404040);
        }
    }

    private void repositionPatternSlots() {
        int activeSlots = this.container.getActivePatternSlots();
        int index = 0;
        for (var slot : this.container.getSlots(SlotSemantics.ENCODED_PATTERN)) {
            if (index < activeSlots) {
                slot.xPos = 8 + index % 9 * 18;
                slot.yPos = 61 + index / 9 * 18;
            }
            index++;
        }
    }

    private void repositionPlayerInventorySlots() {
        int index = 0;
        for (Slot slot : this.container.getSlots(SlotSemantics.PLAYER_INVENTORY)) {
            slot.xPos = 8 + index % 9 * 18;
            slot.yPos = TOOL_PLAYER_INVENTORY_TOP + index / 9 * 18;
            index++;
        }
        index = 0;
        for (Slot slot : this.container.getSlots(SlotSemantics.PLAYER_HOTBAR)) {
            slot.xPos = 8 + index * 18;
            slot.yPos = TOOL_PLAYER_INVENTORY_TOP + 58;
            index++;
        }
    }

    private ResourceLocation getBackgroundTexture() {
        return switch (this.container.getPage()) {
            case PAGE_REPLACE -> REPLACE_TEXTURE;
            case PAGE_CLONE -> CLONE_TEXTURE;
            default -> MULTIPLY_TEXTURE;
        };
    }

    private boolean isProviderPatternLayout() {
        return this.container.isProviderInventoryMode()
            && this.container.isProviderInventoryAvailable()
            && (this.container.getPage() == PAGE_MULTIPLY
            || this.container.getPage() == PAGE_REPLACE
            || this.container.getPage() == PAGE_PROPERTY);
    }

    private GuiText getModeName() {
        return switch (this.container.getPage()) {
            case PAGE_REPLACE -> MODE_REPLACE;
            case PAGE_PROPERTY -> MODE_PATTERN;
            case PAGE_CLONE -> MODE_CLONE;
            default -> MODE_MULTIPLY;
        };
    }

    private void openModeSelectionPopup() {
        var entries = GridSelectionPopup.<Integer>entries();
        entries.add(modeEntry(PAGE_MULTIPLY, Icon.CRAFT_HAMMER, MODE_MULTIPLY));
        entries.add(modeEntry(PAGE_REPLACE, Icon.COPY_MODE_ON, MODE_REPLACE));
        entries.add(modeEntry(PAGE_PROPERTY, Icon.COG, MODE_PATTERN));
        entries.add(modeEntry(PAGE_CLONE, Icon.ARROW_RIGHT, MODE_CLONE));
        var bounds = getBounds(false);
        this.openSelectionPopup(GridSelectionPopup.forButton(this.modeButton, this.guiLeft, this.guiTop, bounds.width,
            bounds.height, entries, this.container::setPage));
    }

    private AE2Button amountButton(int factor, boolean divide) {
        String prefix = divide ? "÷" : "x";
        ITextComponent tooltip = divide
            ? GuiText.PatternModifierDivideDescription.text(factor)
            : GuiText.PatternModifierMultiplyDescription.text(factor);
        return new TooltipButton(0, 0, 23, 20, new TextComponentString(prefix + factor),
            tooltip, () -> this.container.modifyAmounts(factor, divide));
    }

    private AE2Button[] createAmountButtons() {
        AE2Button[] buttons = new AE2Button[PatternModifierActions.STANDALONE_FACTORS.length * 2];
        for (int index = 0; index < PatternModifierActions.STANDALONE_FACTORS.length; index++) {
            int factor = PatternModifierActions.STANDALONE_FACTORS[index];
            buttons[index] = amountButton(factor, false);
            buttons[index + PatternModifierActions.STANDALONE_FACTORS.length] = amountButton(factor, true);
        }
        return buttons;
    }

    private AE2Button propertyButton(PatternModifierLogic.CraftingProperty property, boolean value) {
        ITextComponent label = value ? GuiText.PatternModifierEnable.text() : GuiText.PatternModifierDisable.text();
        return new AE2Button(0, 0, 23, 20, label,
            () -> this.container.setCraftingProperty(property, value));
    }

    private static List<ITextComponent> modeButtonTooltip() {
        return List.of(
            GuiText.PatternModifierChangeMode.text(),
            Tooltips.muted(ButtonToolTips.CycleModeAction.text(Tooltips.getMouseButtonText(0))),
            Tooltips.muted(ButtonToolTips.SelectModeAction.text(Tooltips.getMouseButtonText(1))));
    }
}

package ae2.client.gui.starmap;

import ae2.api.client.AEKeyRendering;
import ae2.api.client.starmap.StarmapEditorPanel;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.GenericStack;
import ae2.api.starmap.StarmapPatternForm;
import ae2.client.gui.AEBaseGui;
import ae2.client.gui.Icon;
import ae2.client.gui.me.patternencode.ProcessingEncodingPanel;
import ae2.client.gui.style.GuiStyle;
import ae2.client.gui.style.SlotPosition;
import ae2.client.gui.widgets.SmallTextTooltipButton;
import ae2.container.SlotSemantics;
import ae2.container.slot.FakeSlot;
import ae2.container.slot.FakeSlotFilterSupport;
import ae2.container.slot.SlotBackgroundIcon;
import ae2.core.localization.Tooltips;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.InventoryAction;
import ae2.integration.Integrations;
import ae2.parts.encoding.ProcessingPatternAmountHelper;
import ae2.util.ConfigGuiInventory;
import ae2.util.ConfigInventory;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLists;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.resources.I18n;
import org.jetbrains.annotations.Contract;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.input.Keyboard;

import java.awt.Rectangle;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** The same two 124x66 slot layouts as the encoding terminal's pattern_modes texture. */
final class StarmapRecipeBoard implements StarmapEditorPanel {
    private final GuiStarmap screen;
    private final SlotPosition inputPosition, outputPosition;
    private final Rectangle footerBounds;
    private final ConfigGuiInventory inputs, outputs;
    private final Minecraft mc = Minecraft.getMinecraft();
    private final Supplier<GenericStack> craftingResult;
    private final boolean crafting;
    private final ObjectArrayList<FakeSlot> slots = new ObjectArrayList<>();
    private int row;
    private FakeSlot editing, dragged;
    private GuiTextField amount;
    private boolean scrolling;
    private final SmallTextTooltipButton[] amounts;

    StarmapRecipeBoard(boolean crafting, Supplier<GenericStack> craftingResult, Context context,
                      GuiStarmap screen, GuiStyle style, Rectangle footerBounds) {
        this.screen = screen;
        this.footerBounds = footerBounds;
        inputPosition = style.getSlots().get((crafting ? SlotSemantics.CRAFTING_GRID : SlotSemantics.PROCESSING_INPUTS).id());
        outputPosition = style.getSlots().get((crafting ? SlotSemantics.CRAFTING_RESULT : SlotSemantics.PROCESSING_OUTPUTS).id());
        inputs = ConfigInventory.configStacks(crafting ? 9 : AEProcessingPattern.MAX_INPUT_SLOTS)
            .allowOverstacking(true).build().createGuiWrapper();
        outputs = ConfigInventory.configStacks(crafting ? 1 : AEProcessingPattern.MAX_OUTPUT_SLOTS)
            .allowOverstacking(true).build().createGuiWrapper();
        amounts = crafting ? new SmallTextTooltipButton[0]
            : ProcessingEncodingPanel.createAmountButtons(op -> scaleAmounts(context, op));
        for (int i = 0; i < amounts.length; i++) {
            amounts[i].x = i % 2 == 0 ? 91 : 120;
            amounts[i].y = i < 2 ? 7 : i < 4 ? 17 : 42;
        }
        this.crafting = crafting;
        this.craftingResult = craftingResult;
        positionSlots(0);
    }

    private void positionSlots(int firstRow) {
        row = Math.clamp(firstRow, 0, maxRow());
        slots.clear();
        for (int i = 0; i < 9; i++) {
            var pos = inputPosition.resolve(footerBounds, i);
            var slot = new FakeSlot(inputs, 3 * row + i, pos.x(), pos.y());
            slot.setHideAmount(crafting);
            slots.add(slot);
        }
        for (int i = 0; i < (crafting ? 1 : 3); i++) {
            var pos = outputPosition.resolve(footerBounds, i);
            var slot = new FakeSlot(outputs, row + i, pos.x(), pos.y());
            if (!crafting && slot.getSlotIndex() == 0) slot.setBackgroundIcon(SlotBackgroundIcon.PRIMARY_OUTPUT);
            slots.add(slot);
        }
    }

    private int maxRow() {
        return inputs.size() / 3 - 3;
    }

    private @Nullable FakeSlot slotAt(int x, int y) {
        for (var slot : slots) if (AEBaseGui.isMouseOverSlot(slot, x, y)) return slot;
        return null;
    }

    @Contract("null, _ -> false")
    private boolean editable(@Nullable FakeSlot slot, Context ctx) {
        return !ctx.readOnly() && slot != null && (!crafting || slot.getInventory() != outputs);
    }

    private GenericStack get(Context ctx, FakeSlot slot) {
        boolean output = slot.getInventory() == outputs;
        if (crafting && output) return craftingResult.get();
        var values = output ? ctx.form().outputs() : ctx.form().inputs();
        int index = slot.getSlotIndex();
        return index < values.size() ? values.get(index) : null;
    }

    private ConfigGuiInventory syncSlot(Context context, FakeSlot slot) {
        var inventory = (ConfigGuiInventory) slot.getInventory();
        inventory.getDelegate().setStack(slot.getSlotIndex(), get(context, slot));
        return inventory;
    }

    private void put(Context ctx, FakeSlot slot, @Nullable GenericStack value) {
        if (!editable(slot, ctx)) return;
        boolean output = slot.getInventory() == outputs;
        var f = ctx.form();
        var list = new ObjectArrayList<>(output ? f.outputs() : f.inputs());
        int index = slot.getSlotIndex();
        while (list.size() <= index) list.add(null);
        list.set(index, value);
        ctx.setForm(new StarmapPatternForm(f.type(), output ? f.inputs() : list,
            output ? list : f.outputs(), f.options()));
    }

    private static void scaleAmounts(Context ctx, ProcessingPatternAmountHelper.Operation operation) {
        var f = ctx.form();
        if (ctx.readOnly() || !ProcessingPatternAmountHelper.canApply(f.inputs(), operation)
            || !ProcessingPatternAmountHelper.canApply(f.outputs(), operation)) return;
        var inputs = new ObjectArrayList<>(f.inputs());
        var outputs = new ObjectArrayList<>(f.outputs());
        inputs.replaceAll(stack -> ProcessingPatternAmountHelper.apply(stack, operation));
        outputs.replaceAll(stack -> ProcessingPatternAmountHelper.apply(stack, operation));
        ctx.setForm(new StarmapPatternForm(f.type(), inputs, outputs, f.options()));
    }

    private boolean showControl(Context ctx, int i) {
        if (crafting || i == 0) return true;
        if (i == 1) {
            int count = 0;
            for (var stack : ctx.form().outputs()) if (stack != null && ++count == 2) return true;
            return false;
        }
        return Integrations.hei().isEnabled();
    }

    private Icon controlIcon(Context ctx, int i) {
        if (i == 0) return Icon.S_CLEAR;
        if (!crafting) {
            if (i == 1) return GuiScreen.isShiftKeyDown() ? Icon.S_CLEAR : Icon.S_CYCLE;
            return screen.getContainer().mergeProcessingInputs() ? Icon.S_MERGE_ENABLED : Icon.S_MERGE_DISABLED;
        }
        var opts = ctx.form().options();
        if (i == 1)
            return opts.getBoolean("substitute")
                    ? Icon.S_SUBSTITUTION_ENABLED
                    : Icon.S_SUBSTITUTION_DISABLED;
        return opts.getBoolean("fluids")
                ? Icon.S_FLUID_SUBSTITUTION_ENABLED
                : Icon.S_FLUID_SUBSTITUTION_DISABLED;
    }

    private Rectangle control(int i) {
        if (crafting) return new Rectangle(62 + 10 * i, 6, 8, 8);
        return new Rectangle(i == 0 ? 71 : 81, i == 1 ? 16 : 6, 8, 8);
    }

    @Override
    public void draw(Context ctx, int mx, int my, float partialTicks) {
        StarmapPanelPaint.board(crafting, 0, 0);
        var hovered = amount == null ? slotAt(mx, my) : null;
        for (var slot : slots) {
            syncSlot(ctx, slot);
            screen.drawEditorSlot(slot, slot == hovered);
        }
        if (!crafting) StarmapPanelPaint.scrollbar(7, 7, 52, row, maxRow());
        for (int i = 0; i < 3; i++) {
            if (!showControl(ctx, i)) continue;
            var box = control(i);
            StarmapPanelPaint.icon(controlIcon(ctx, i), box.x, box.y, 8, 8);
        }
        for (var button : amounts) {
            button.enabled = !ctx.readOnly();
            button.drawButton(mc, mx, my, partialTicks);
        }
        if (amount != null) {
            StarmapPanelPaint.frame(2, 2, 120, 62);
            mc.fontRenderer.drawString(I18n.format("gui.ae2.StarmapEditor.amount"), 9, 8, 0x404040);
            StarmapPanelPaint.field(8, 20, 108, 16, amount.isFocused());
            amount.drawTextBox();
            StarmapPanelPaint.button(
                    I18n.format("gui.done"),
                    68,
                    43,
                    45,
                    14,
                    parsedAmount() > 0,
                    mx >= 68 && mx < 113 && my >= 43 && my < 57);
        }
    }

    private long parsedAmount() {
        try {
            return Long.parseLong(amount.getText());
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    private void closeAmount() {
        if (amount != null && amount.isFocused()) amount.setFocused(false);
        amount = null;
        editing = null;
    }

    @Override
    public void blurText(Context ctx) {
        closeAmount();
    }

    private void acceptAmount(Context ctx) {
        long n = parsedAmount();
        var old = get(ctx, editing);
        if (n > 0 && old != null) {
            put(ctx, editing, new GenericStack(old.what(), n));
            closeAmount();
        }
    }

    @Override
    public boolean mouseClicked(Context ctx, int x, int y, int button) {
        if (amount != null) {
            if (ctx.readOnly()) {
                closeAmount();
                return true;
            }
            if (button == 0 && new Rectangle(68, 43, 45, 14).contains(x, y)) acceptAmount(ctx);
            else amount.mouseClicked(x, y, button);
            return true;
        }
        if (!crafting && x >= 6 && x < 14 && button == 0) {
            scrolling = true;
            positionSlots(Math.round((y - 10) * maxRow() / 45f));
            return true;
        }
        if (ctx.readOnly()) return true;
        if (button == 0) {
            for (var amountButton : amounts) {
                if (amountButton.getTooltipArea().contains(x, y)) {
                    amountButton.mouseReleased(x, y);
                    return true;
                }
            }
        }
        var f = ctx.form();
        for (int i = 0; i < 3; i++) {
            if (!showControl(ctx, i)) continue;
            if (!control(i).contains(x, y) || button != 0) continue;
            if (i == 0)
                ctx.setForm(
                        new StarmapPatternForm(
                                f.type(),
                                ObjectLists.emptyList(),
                                ObjectLists.emptyList(),
                                f.options()));
            else if (crafting) {
                var opts = f.options();
                String name = i == 1 ? "substitute" : "fluids";
                opts.setBoolean(name, !opts.getBoolean(name));
                ctx.setForm(new StarmapPatternForm(f.type(), f.inputs(), f.outputs(), opts));
            } else if (i == 2) {
                screen.getContainer().toggleProcessingMerge();
            } else {
                var outputs = new ObjectArrayList<>(f.outputs());
                outputs.removeIf(Objects::isNull);
                if (outputs.size() > 1) {
                    if (GuiScreen.isShiftKeyDown()) outputs.size(1);
                    else outputs.add(outputs.removeFirst());
                    ctx.setForm(new StarmapPatternForm(f.type(), f.inputs(), outputs, f.options()));
                }
            }
            return true;
        }
        var slot = slotAt(x, y);
        if (!editable(slot, ctx)) return false;
        var old = get(ctx, slot);
        if (button == 2 && !crafting && old != null) {
            editing = slot;
            amount = new GuiTextField(0, mc.fontRenderer, 11, 24, 101, 9);
            amount.setEnableBackgroundDrawing(false);
            amount.setTextColor(0xffeeeeee);
            amount.setMaxStringLength(19);
            amount.setValidator(text -> text != null && text.chars().allMatch(Character::isDigit));
            amount.setText(Long.toString(old.amount()));
            amount.setFocused(true);
            amount.setSelectionPos(0);
        } else if (button == 0 || button == 1) {
            dragged = slot;
            applyHand(ctx, slot, button, false);
        }
        return true;
    }

    private void applyHand(Context ctx, FakeSlot slot, int button, boolean drag) {
        var hand = mc.player.inventory.getItemStack();
        var inventory = syncSlot(ctx, slot);
        InventoryAction action;
        if (button == 0) action = InventoryAction.PICKUP_OR_SET_DOWN;
        else if (!crafting && FakeSlotFilterSupport.getEmptyingAction(slot, hand) != null) action = InventoryAction.EMPTY_ITEM;
        else action = drag ? InventoryAction.PLACE_SINGLE : InventoryAction.SPLIT_OR_PLACE_SINGLE;
        slot.applyAction(action, hand);
        var value = inventory.getDelegate().getStack(slot.getSlotIndex());
        if (crafting && value != null) {
            if (!(value.what() instanceof AEItemKey)) return;
            value = new GenericStack(value.what(), 1);
        }
        put(ctx, slot, value);
    }

    @Override
    public boolean mouseDragged(Context ctx, int x, int y, int button, long elapsed) {
        if (scrolling) {
            positionSlots(Math.round((y - 10) * maxRow() / 45f));
            return true;
        }
        var slot = slotAt(x, y);
        if (amount == null
                && dragged != null
                && editable(slot, ctx)
                && !slot.equals(dragged)
                && !mc.player.inventory.getItemStack().isEmpty()) {
            dragged = slot;
            applyHand(ctx, slot, button, true);
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseReleased(Context ctx, int x, int y, int button) {
        boolean used = scrolling || dragged != null;
        scrolling = false;
        dragged = null;
        return used;
    }

    @Override
    public boolean mouseScrolled(Context ctx, int x, int y, int delta) {
        if (crafting || amount != null) return false;
        positionSlots(row - Integer.signum(delta));
        return true;
    }

    @Override
    public boolean typing(Context ctx) {
        return amount != null && amount.isFocused();
    }

    @Override
    public boolean keyTyped(Context ctx, char typed, int key) {
        if (amount == null) return false;
        if (ctx.readOnly() || key == Keyboard.KEY_ESCAPE) closeAmount();
        else if (key == Keyboard.KEY_RETURN || key == Keyboard.KEY_NUMPADENTER) acceptAmount(ctx);
        else amount.textboxKeyTyped(typed, key);
        return true;
    }

    @Override
    public GenericStack ingredientAt(Context ctx, int x, int y) {
        var slot = slotAt(x, y);
        return slot == null || amount != null ? null : get(ctx, slot);
    }

    @Override
    public List<String> tooltip(Context ctx, int x, int y) {
        var ingredient = ingredientAt(ctx, x, y);
        var lines = new ObjectArrayList<String>();
        if (ingredient != null) {
            for (var text : AEKeyRendering.getTooltip(ingredient.what()))
                lines.add(text.getFormattedText());
            if (!crafting && !ctx.readOnly())
                lines.add(I18n.format("gui.ae2.StarmapEditor.changeAmount"));
        } else if (amount == null) {
            for (var button : amounts) {
                if (button.getTooltipArea().contains(x, y)) {
                    for (var text : button.getTooltipMessage()) lines.add(text.getFormattedText());
                }
            }
            for (int i = 0; i < 3; i++) {
                if (!showControl(ctx, i)) continue;
                if (!crafting && i == 2 && control(i).contains(x, y)) {
                    lines.add(Tooltips.HeiProcessingMerge.text().getFormattedText());
                    continue;
                }
                if (control(i).contains(x, y))
                    lines.add(
                            I18n.format(
                                    "gui.ae2.StarmapEditor."
                                            + (i == 0
                                                    ? "clear"
                                                    : !crafting
                                                            ? "rotate"
                                                            : i == 1
                                                                    ? "substitute"
                                                                    : "fluidSubstitute")));
            }
        }
        return lines;
    }

    @Override
    public List<Rectangle> ghostAreas(Context ctx, GenericStack ingredient) {
        var areas = new ObjectArrayList<Rectangle>();
        if (amount != null || (crafting && !(ingredient.what() instanceof AEItemKey))) return areas;
        for (var slot : slots) if (editable(slot, ctx)) areas.add(new Rectangle(slot.xPos, slot.yPos, 16, 16));
        return areas;
    }

    @Override
    public boolean placeGhost(Context ctx, int x, int y, GenericStack ingredient) {
        var slot = slotAt(x, y);
        if (amount != null
                || !editable(slot, ctx)
                || (crafting && !(ingredient.what() instanceof AEItemKey))) return false;
        put(ctx, slot, crafting ? new GenericStack(ingredient.what(), 1) : ingredient);
        return true;
    }
}

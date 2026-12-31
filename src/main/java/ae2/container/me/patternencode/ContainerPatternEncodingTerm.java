package ae2.container.me.patternencode;

import ae2.api.config.Settings;
import ae2.api.config.YesNo;
import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.GenericStack;
import ae2.api.storage.ILinkStatus;
import ae2.api.storage.StorageHelper;
import ae2.container.ContainerConstants;
import ae2.container.GuiIds;
import ae2.container.SlotSemantics;
import ae2.container.crafting.DeferredRecipeLookup;
import ae2.container.crafting.RecipeSelection;
import ae2.container.guisync.GuiSync;
import ae2.container.implementations.PatternModifierPanel;
import ae2.container.me.patternencode.PatternProviderUploadService.ProcessingPatternUploadPreparation;
import ae2.container.me.patternencode.PatternProviderUploadService.ProcessingPatternUploadResult;
import ae2.container.slot.FakeSlot;
import ae2.container.slot.PatternTermSlot;
import ae2.container.slot.RestrictedInputSlot;
import ae2.container.slot.SlotBackgroundIcon;
import ae2.core.AELog;
import ae2.core.definitions.AEItems;
import ae2.core.localization.ButtonToolTips;
import ae2.core.localization.PlayerMessages;
import ae2.core.network.NetworkPacketHelper;
import ae2.crafting.CraftingEventSimulation;
import ae2.crafting.pattern.AECraftingPattern;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.IPatternTerminalGuiHost;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.helpers.patternprovider.PatternInventory.Transfer;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.me.service.ActivePatternProviderDirectory.ProviderKey;
import ae2.parts.encoding.EncodingMode;
import ae2.parts.encoding.PatternEncodingLogic;
import ae2.parts.encoding.ProcessingPatternAmountHelper;
import ae2.util.CollectionLoops;
import ae2.util.ConfigGuiInventory;
import ae2.util.ConfigInventory;
import ae2.util.ListIteration;
import it.unimi.dsi.fastutil.ints.IntArraySet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.shorts.ShortSet;
import net.minecraft.entity.item.EntityItem;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.InventoryPlayer;
import net.minecraft.inventory.InventoryCrafting;
import net.minecraft.inventory.Slot;
import net.minecraft.item.ItemStack;
import net.minecraft.item.crafting.CraftingManager;
import net.minecraft.item.crafting.IRecipe;
import net.minecraft.nbt.JsonToNBT;
import net.minecraft.nbt.NBTException;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import static ae2.container.me.patternencode.PatternProviderUploadService.findUploadSlot;

public class ContainerPatternEncodingTerm extends ContainerProviderSelection
    implements PatternModifierPanel.Host {
    private static final int CRAFTING_GRID_WIDTH = 3;
    private static final int CRAFTING_GRID_HEIGHT = 3;
    private static final int CRAFTING_GRID_SLOTS = CRAFTING_GRID_WIDTH * CRAFTING_GRID_HEIGHT;
    private static final short SYNC_CRAFTING_OUTPUT = 78;
    private static final short SYNC_RECIPE_REVISION = 79;
    private static final short SYNC_RECIPE_CONFLICT = 80;
    private static final short SYNC_SELECTED_RECIPE = 81;

    private static final String ACTION_SET_MODE = "setMode";
    private static final String ACTION_ENCODE = "encode";
    private static final String ACTION_CLEAR = "clear";
    private static final String ACTION_SET_CLEAR_ON_CLOSE = "setClearOnClose";
    private static final String ACTION_SET_SUBSTITUTION = "setSubstitution";
    private static final String ACTION_SET_FLUID_SUBSTITUTION = "setFluidSubstitution";
    private static final String ACTION_SET_HEI_PROCESSING_MERGE = "setHeiProcessingMerge";
    private static final String ACTION_CYCLE_PROCESSING_OUTPUT = "cycleProcessingOutput";
    private static final String ACTION_CLEAR_PROCESSING_SECONDARY_OUTPUTS = "clearProcessingSecondaryOutputs";
    private static final String ACTION_PROCESSING_MULTIPLY_2 = "processingMultiply2";
    private static final String ACTION_PROCESSING_MULTIPLY_3 = "processingMultiply3";
    private static final String ACTION_PROCESSING_MULTIPLY_5 = "processingMultiply5";
    private static final String ACTION_PROCESSING_DIVIDE_2 = "processingDivide2";
    private static final String ACTION_PROCESSING_DIVIDE_3 = "processingDivide3";
    private static final String ACTION_PROCESSING_DIVIDE_5 = "processingDivide5";
    private static final String ACTION_RENAME_PROCESSING_PATTERN_ITEM = "renameProcessingPatternItem";
    private static final String ACTION_SET_HEI_PROCESSING_RECIPE = "setHeiProcessingRecipe";
    private static final String ACTION_SET_HEI_CRAFTING_RECIPE = "setHeiCraftingRecipe";
    private static final String ACTION_SELECT_RECIPE = "selectRecipe";
    private static final String ACTION_UPLOAD_PATTERN = "uploadPattern";
    private static final String ACTION_UPLOAD_TARGET = "uploadTarget";
    private static final String ACTION_CLOSE_PROVIDER_SELECTION = "closeProviderSelection";
    private static final String ACTION_SET_PATTERN_MODIFIER_PANEL_VISIBLE = "setPatternModifierPanelVisible";
    private static final int MAX_RENAME_PROCESSING_PATTERN_ITEM_PAYLOAD_LENGTH = 512;
    private static final int MAX_SET_HEI_PROCESSING_RECIPE_PAYLOAD_LENGTH = 16384;
    private static final int MAX_CUSTOM_NAME_LENGTH = 32;
    private static final int MAX_HEI_PROCESSING_RECIPE_INPUT_SLOTS = AEProcessingPattern.MAX_INPUT_SLOTS;
    private static final int MAX_HEI_PROCESSING_RECIPE_CANDIDATES_PER_SLOT = 256;
    private static final int MAX_HEI_PROCESSING_RECIPE_TOTAL_CANDIDATES =
        MAX_HEI_PROCESSING_RECIPE_INPUT_SLOTS * MAX_HEI_PROCESSING_RECIPE_CANDIDATES_PER_SLOT;
    private static final int MAX_HEI_PROCESSING_RECIPE_KEY_TAG_LENGTH = 4096;

    public final IntSet slotsSupportingFluidSubstitution = new IntArraySet();
    private final PatternEncodingLogic encodingLogic;
    private final FakeSlot[] craftingGridSlots = new FakeSlot[CRAFTING_GRID_SLOTS];
    private final FakeSlot[] processingInputSlots = new FakeSlot[AEProcessingPattern.MAX_INPUT_SLOTS];
    private final FakeSlot[] processingOutputSlots = new FakeSlot[AEProcessingPattern.MAX_OUTPUT_SLOTS];
    private final PatternTermSlot craftOutputSlot;
    private final RestrictedInputSlot blankPatternSlot;
    private final RestrictedInputSlot encodedPatternSlot;
    private final ConfigInventory encodedInputsInv;
    private final ConfigInventory encodedOutputsInv;
    private final PatternModifierPanel patternModifierPanel;
    private final DeferredRecipeLookup deferredRecipeLookup = new DeferredRecipeLookup();
    @GuiSync(97)
    public EncodingMode mode;
    @GuiSync(96)
    public boolean substitute;
    @GuiSync(95)
    public boolean substituteFluids;
    @GuiSync(94)
    public YesNo autoFillPatterns = YesNo.NO;
    @GuiSync(93)
    public boolean patternModifierPanelAvailable;
    @GuiSync(92)
    public long networkBlankPatternCount;
    @GuiSync(82)
    public boolean mergeHeiProcessingInputs;
    @GuiSync(77)
    private @Nullable ITextComponent automaticUploadTarget;
    private long nextUploadTargetQuery;
    private boolean patternModifierPanelVisible;
    @Nullable
    private IRecipe currentRecipe;
    private List<RecipeSelection.Candidate> recipeCandidates = List.of();
    private boolean recipeCandidatesInitialized;
    @Nullable
    private ItemStack[] lastCraftingIngredients;
    private boolean craftingCandidatesValid;
    private boolean fluidSubstitutionSupportKnown;
    @Nullable
    private InventoryCrafting craftingInventory;
    @Nullable
    private ResourceLocation lastResolvedRecipeId;
    @GuiSync(SYNC_RECIPE_CONFLICT)
    private boolean recipeConflict;
    @GuiSync(SYNC_RECIPE_REVISION)
    private long recipeCandidatesRevision;
    @GuiSync(SYNC_SELECTED_RECIPE)
    @Nullable
    private ResourceLocation selectedRecipeId;
    @Nullable
    private HeiProcessingRecipeSnapshot heiProcessingRecipeSnapshot;
    private boolean changingEncodedPatternSlotInternally;
    private boolean clearOnClose;
    @Nullable
    private Transfer providerSelectionPattern;
    @GuiSync(SYNC_CRAFTING_OUTPUT)
    @Nullable
    private GenericStack syncedCraftingOutput;

    public ContainerPatternEncodingTerm(InventoryPlayer ip, IPatternTerminalGuiHost host) {
        this(GuiIds.GuiKey.PATTERN_ENCODING_TERMINAL, ip, host, true);
    }

    public ContainerPatternEncodingTerm(GuiIds.GuiKey guiKey, InventoryPlayer ip, IPatternTerminalGuiHost host,
                                        boolean bindInventory) {
        this(guiKey, ip, host, bindInventory, true);
    }

    protected ContainerPatternEncodingTerm(GuiIds.GuiKey guiKey, InventoryPlayer ip, IPatternTerminalGuiHost host,
                                           boolean bindInventory, boolean registerProviderSelectionActions) {
        super(guiKey, ip, host, bindInventory);
        this.encodingLogic = host.getLogic();
        this.encodedInputsInv = this.encodingLogic.getEncodedInputInv();
        this.encodedOutputsInv = this.encodingLogic.getEncodedOutputInv();
        this.mode = this.encodingLogic.getMode();
        this.substitute = this.encodingLogic.isSubstitution();
        this.substituteFluids = this.encodingLogic.isFluidSubstitution();
        this.mergeHeiProcessingInputs = this.encodingLogic.isMergeHeiProcessingInputs();

        ConfigGuiInventory encodedInputs = this.encodedInputsInv.createGuiWrapper();
        ConfigGuiInventory encodedOutputs = this.encodedOutputsInv.createGuiWrapper();

        for (int i = 0; i < this.craftingGridSlots.length; i++) {
            FakeSlot slot = new FakeSlot(encodedInputs, i, 0, 0);
            slot.setHideAmount(true);
            this.addSlot(this.craftingGridSlots[i] = slot, SlotSemantics.CRAFTING_GRID);
        }
        this.addSlot(this.craftOutputSlot = new PatternTermSlot(), SlotSemantics.CRAFTING_RESULT);

        for (int i = 0; i < this.processingInputSlots.length; i++) {
            this.addSlot(this.processingInputSlots[i] = new FakeSlot(encodedInputs, i, 0, 0),
                SlotSemantics.PROCESSING_INPUTS);
        }
        for (int i = 0; i < this.processingOutputSlots.length; i++) {
            this.addSlot(this.processingOutputSlots[i] = new FakeSlot(encodedOutputs, i, 0, 0),
                SlotSemantics.PROCESSING_OUTPUTS);
        }
        this.processingOutputSlots[0].setBackgroundIcon(SlotBackgroundIcon.PRIMARY_OUTPUT);

        this.addSlot(this.blankPatternSlot = new RestrictedInputSlot(RestrictedInputSlot.PlacableItemType.BLANK_PATTERN,
            this.encodingLogic.getBlankPatternInv(), 0), SlotSemantics.BLANK_PATTERN);
        this.addSlot(this.encodedPatternSlot = new RestrictedInputSlot(RestrictedInputSlot.PlacableItemType.ENCODED_PATTERN,
            this.encodingLogic.getEncodedPatternInv(), 0), SlotSemantics.ENCODED_PATTERN);
        this.encodedPatternSlot.setStackLimit(1);
        initProviderSelection(new ProviderHost() {
            private Runnable refund;

            @Override
            public boolean validatesSelectedUpload() {
                // Both upload paths resolve the current key, pattern and destination slot on click.
                return true;
            }

            @Override
            public ItemStack getEncodedPattern() {
                var current = currentUploadPattern();
                return current != null && providerSelectionPattern != null && current.key().equals(providerSelectionPattern.key())
                    ? current.key().toStack() : ItemStack.EMPTY;
            }

            @Override
            public boolean canUploadToAssembler(PatternContainer provider, ActivePatternProviderDirectory.Scan scan) {
                return mode != EncodingMode.PROCESSING && providerSelectionPattern != null
                    && !provider.containsPattern(providerSelectionPattern.key())
                    && findUploadSlot(provider.getGrid(), provider, providerSelectionPattern, scan) != null;
            }

            @Override
            public boolean consumeUploadSource(ItemStack pattern) {
                refund = payForUpload(pattern);
                return refund != null;
            }

            @Override
            public void restoreUploadSource() {
                if (refund != null) refund.run();
                refund = null;
            }

            @Override
            public void boundUploadComplete() {
                refund = null;
            }

            @Override
            public ProcessingPatternUploadResult uploadProcessingPattern(ItemStack encodedPattern, IGrid grid,
                                                                         ProviderKey target) {
                if (encodedPattern.isEmpty()) {
                    getPlayer().sendStatusMessage(PlayerMessages.PatternUploadInvalidRecipe.text(), false);
                    return ProcessingPatternUploadResult.NO_ENCODED_PATTERN;
                }
                var provider = grid.getService(ActivePatternProviderDirectory.class)
                                   .resolveSelectableProvider(target, mode != EncodingMode.PROCESSING);
                if (provider != null) return uploadToProvider(encodedPattern, grid, provider);
                getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNoTarget.text(), false);
                return ProcessingPatternUploadResult.NO_PROVIDER_TARGET;
            }

            @Override
            public ProcessingPatternUploadPreparation prepareProcessingPatternUpload(ItemStack encodedPattern,
                                                                                     IGrid grid,
                                                                                     ProviderKey target) {
                return PatternProviderUploadService.prepareProcessingPatternUpload(
                    ContainerPatternEncodingTerm.this.getPlayer(),
                    (IPatternTerminalGuiHost) ContainerPatternEncodingTerm.this.getHost(), grid, target, encodedPattern);
            }
        });

        registerClientAction(ACTION_ENCODE, Boolean.class, this::encode);
        registerClientAction(ACTION_CLEAR, this::clear);
        registerClientAction(ACTION_SET_CLEAR_ON_CLOSE, Boolean.class, this::setClearOnClose);
        registerClientAction(ACTION_SET_MODE, EncodingMode.class, this::changeMode);
        registerClientAction(ACTION_SET_SUBSTITUTION, Boolean.class, this::changeSubstitution);
        registerClientAction(ACTION_SET_FLUID_SUBSTITUTION, Boolean.class, this::changeFluidSubstitution);
        registerClientAction(ACTION_SET_HEI_PROCESSING_MERGE, Boolean.class, this::changeMergeHeiProcessingInputs);
        registerClientAction(ACTION_CYCLE_PROCESSING_OUTPUT, this::cycleProcessingOutput);
        registerClientAction(ACTION_CLEAR_PROCESSING_SECONDARY_OUTPUTS, this::clearProcessingSecondaryOutputs);
        registerClientAction(ACTION_PROCESSING_MULTIPLY_2,
            () -> modifyProcessingPatternAmounts(ProcessingPatternAmountHelper.Operation.MULTIPLY_2));
        registerClientAction(ACTION_PROCESSING_MULTIPLY_3,
            () -> modifyProcessingPatternAmounts(ProcessingPatternAmountHelper.Operation.MULTIPLY_3));
        registerClientAction(ACTION_PROCESSING_MULTIPLY_5,
            () -> modifyProcessingPatternAmounts(ProcessingPatternAmountHelper.Operation.MULTIPLY_5));
        registerClientAction(ACTION_PROCESSING_DIVIDE_2,
            () -> modifyProcessingPatternAmounts(ProcessingPatternAmountHelper.Operation.DIVIDE_2));
        registerClientAction(ACTION_PROCESSING_DIVIDE_3,
            () -> modifyProcessingPatternAmounts(ProcessingPatternAmountHelper.Operation.DIVIDE_3));
        registerClientAction(ACTION_PROCESSING_DIVIDE_5,
            () -> modifyProcessingPatternAmounts(ProcessingPatternAmountHelper.Operation.DIVIDE_5));
        registerClientAction(ACTION_RENAME_PROCESSING_PATTERN_ITEM, RenamePatternItemRequest.class,
            MAX_RENAME_PROCESSING_PATTERN_ITEM_PAYLOAD_LENGTH,
            this::renameProcessingPatternItem);
        registerClientAction(ACTION_SET_HEI_PROCESSING_RECIPE, HeiProcessingRecipeRequest.class,
            MAX_SET_HEI_PROCESSING_RECIPE_PAYLOAD_LENGTH,
            this::setHeiProcessingRecipe);
        registerClientAction(ACTION_SET_HEI_CRAFTING_RECIPE, String.class, 256,
            this::setHeiCraftingRecipeFromClient);
        registerClientAction(ACTION_SELECT_RECIPE, String.class, 256, this::selectRecipeFromClient);
        registerClientAction(ACTION_UPLOAD_PATTERN, Boolean.class, this::uploadPattern);
        registerClientAction(ACTION_UPLOAD_TARGET, this::updateUploadTarget);
        registerClientAction(ACTION_SET_PATTERN_MODIFIER_PANEL_VISIBLE, Boolean.class,
            this::setPatternModifierPanelVisibleFromClient);
        if (registerProviderSelectionActions) {
            registerProviderSelectionActions();
            registerClientAction(ACTION_CLOSE_PROVIDER_SELECTION, Integer.class, nonce -> {
                if (nonce != null && this.providerSelectionSession.dismiss(nonce)) this.providerSelectionPattern = null;
            });
        }
        this.patternModifierPanel = new PatternModifierPanel(this);
        this.patternModifierPanelAvailable = this.patternModifierPanel.isAvailable();

        updateSlotVisibility();
        restoreSelectedRecipeFromEncodedPattern();
        if (isServerSide() && this.mode == EncodingMode.CRAFTING) {
            markCraftingRecipeDirty();
        }

        tryAutoFillBlankPatterns();
    }

    private static String actionForProcessingAmountOperation(ProcessingPatternAmountHelper.Operation operation) {
        return switch (operation) {
            case MULTIPLY_2 -> ACTION_PROCESSING_MULTIPLY_2;
            case MULTIPLY_3 -> ACTION_PROCESSING_MULTIPLY_3;
            case MULTIPLY_5 -> ACTION_PROCESSING_MULTIPLY_5;
            case DIVIDE_2 -> ACTION_PROCESSING_DIVIDE_2;
            case DIVIDE_3 -> ACTION_PROCESSING_DIVIDE_3;
            case DIVIDE_5 -> ACTION_PROCESSING_DIVIDE_5;
        };
    }

    private static void collectProcessingStacks(ConfigInventory inventory, List<GenericStack> stacks) {
        for (int slot = 0; slot < inventory.size(); slot++) {
            stacks.add(inventory.getStack(slot));
        }
    }

    private static void applyProcessingAmountOperation(ConfigInventory inventory,
                                                       ProcessingPatternAmountHelper.Operation operation) {
        for (int slot = 0; slot < inventory.size(); slot++) {
            inventory.setStack(slot, ProcessingPatternAmountHelper.apply(inventory.getStack(slot), operation));
        }
    }

    private static ItemStack[] copyCraftingIngredients(ItemStack[] ingredients) {
        ItemStack[] copy = new ItemStack[ingredients.length];
        for (int i = 0; i < ingredients.length; i++) {
            copy[i] = ingredients[i].copy();
        }
        return copy;
    }

    private static List<RecipeSelection.Candidate> simulateCandidateOutputs(List<RecipeSelection.Candidate> candidates,
                                                                            InventoryCrafting input, World world) {
        var processed = new ObjectArrayList<RecipeSelection.Candidate>(candidates.size());
        for (var candidate : candidates) {
            try {
                processed.add(new RecipeSelection.Candidate(candidate.id(), candidate.recipe(),
                    CraftingEventSimulation.processCraftingResult(candidate.output(), input, world)));
            } catch (RuntimeException ignored) {
                // The simulation failed for this candidate, so it cannot be encoded.
            }
        }
        return processed;
    }

    private static boolean matchesSlots(ConfigInventory inventory, List<GenericStack> slots) {
        for (int i = 0; i < Math.max(inventory.size(), slots.size()); i++) {
            if (!Objects.equals(i < inventory.size() ? inventory.getStack(i) : null,
                i < slots.size() ? slots.get(i) : null)) return false;
        }
        return true;
    }

    private static boolean fitsHeiProcessingRecipePayload(String recipeTypeUid,
                                                          @Nullable List<List<String>> inputCandidateKeyTags) {
        long estimate = 128L + 2L * recipeTypeUid.length();
        if (inputCandidateKeyTags != null) {
            for (List<String> candidates : inputCandidateKeyTags) {
                if (candidates == null) {
                    continue;
                }
                for (String candidate : candidates) {
                    if (candidate != null) {
                        estimate += 4L + 2L * candidate.length();
                    }
                }
            }
        }
        return estimate <= MAX_SET_HEI_PROCESSING_RECIPE_PAYLOAD_LENGTH;
    }

    @Nullable
    private static AEKey parseKey(@Nullable String serializedKey) {
        if (serializedKey == null || serializedKey.isEmpty()
            || serializedKey.length() > MAX_HEI_PROCESSING_RECIPE_KEY_TAG_LENGTH) {
            return null;
        }

        try {
            return AEKey.fromTagGeneric(JsonToNBT.getTagFromJson(serializedKey));
        } catch (NBTException | RuntimeException e) {
            NetworkPacketHelper.warnMalformedPacket(e, "hei-processing-recipe-key",
                "Ignoring malformed HEI processing recipe key");
            return null;
        }
    }

    @Override
    public void broadcastChanges() {
        if (isServerSide()) {
            resolveDeferredCraftingRecipe();
            this.providerSelectionSession.onBroadcastChanges();
        }
        super.broadcastChanges();
        if (isServerSide()) {
            this.mode = this.encodingLogic.getMode();
            this.substitute = this.encodingLogic.isSubstitution();
            this.substituteFluids = this.encodingLogic.isFluidSubstitution();
            this.mergeHeiProcessingInputs = this.encodingLogic.isMergeHeiProcessingInputs();
            this.autoFillPatterns = getHost().getConfigManager().getSetting(Settings.PATTERN_AUTO_FILL);
            this.patternModifierPanelAvailable = this.patternModifierPanel.isAvailable();
            this.networkBlankPatternCount = this.autoFillPatterns == YesNo.YES ? computeNetworkBlankPatternCount() : 0;
        }
    }

    @Override
    public void onServerDataSync(ShortSet updatedFields) {
        super.onServerDataSync(updatedFields);
        updateSlotVisibility();
        if (updatedFields.contains(SYNC_CRAFTING_OUTPUT) || updatedFields.contains(SYNC_RECIPE_REVISION)
            || updatedFields.contains(SYNC_RECIPE_CONFLICT) || updatedFields.contains(SYNC_SELECTED_RECIPE)
            || updatedFields.contains((short) 97)) {
            updateClientCraftingRecipe();
        }
    }

    private void updateClientCraftingRecipe() {
        if (this.mode != EncodingMode.CRAFTING) {
            clearClientCraftingRecipeState();
            return;
        }

        ResourceLocation recipeId = this.selectedRecipeId;
        if (recipeId == null) {
            clearClientCraftingRecipeState();
            return;
        }

        IRecipe recipe = CraftingManager.REGISTRY.getObject(recipeId);
        if (recipe == null || !recipeId.equals(recipe.getRegistryName())) {
            AELog.error("Server synchronized unknown crafting recipe %s", recipeId);
            clearClientCraftingRecipeState();
            return;
        }

        this.currentRecipe = recipe;
        this.lastResolvedRecipeId = recipeId;
        this.craftingCandidatesValid = false;
        this.craftingInventory = null;
        this.lastCraftingIngredients = null;
        this.recipeCandidates = List.of();
        this.recipeCandidatesInitialized = false;
        this.craftOutputSlot.setResultItem(toCraftingOutput(this.syncedCraftingOutput));
    }

    private void clearClientCraftingRecipeState() {
        this.currentRecipe = null;
        this.craftingCandidatesValid = false;
        this.craftingInventory = null;
        this.recipeCandidates = List.of();
        this.recipeCandidatesInitialized = false;
        this.lastCraftingIngredients = null;
        this.lastResolvedRecipeId = null;
        this.craftOutputSlot.setResultItem(ItemStack.EMPTY);
        this.slotsSupportingFluidSubstitution.clear();
        this.fluidSubstitutionSupportKnown = true;
    }

    private ItemStack toCraftingOutput(@Nullable GenericStack output) {
        if (output == null) {
            return ItemStack.EMPTY;
        }
        if (!(output.what() instanceof AEItemKey itemKey)
            || output.amount() <= 0 || output.amount() > Integer.MAX_VALUE) {
            AELog.error("Server synchronized invalid crafting output %s", output);
            return ItemStack.EMPTY;
        }
        return itemKey.toStack((int) output.amount());
    }

    @Override
    public void onSlotChange(Slot slot) {
        if (slot == this.encodedPatternSlot) {
            if (this.changingEncodedPatternSlotInternally) {
                return;
            }
            restoreSelectedRecipeFromEncodedPattern();
            markCraftingRecipeDirty();
        } else if (isCraftingGridSlot(slot)) {
            // Keep the last successful recipe as the common preference for the deferred lookup.
            // It is discarded only when it no longer matches the final matrix.
            markCraftingRecipeDirty();
        }
    }

    private void restoreSelectedRecipeFromEncodedPattern() {
        ItemStack encodedPattern = this.encodedPatternSlot.getStack();
        if (!PatternDetailsHelper.isEncodedPattern(encodedPattern)) {
            this.selectedRecipeId = null;
            return;
        }

        try {
            IPatternDetails details = PatternDetailsHelper.decodePattern(encodedPattern, this.getPlayer().world);
            this.selectedRecipeId = details instanceof AECraftingPattern craftingPattern
                ? craftingPattern.getRecipeId()
                : null;
        } catch (RuntimeException e) {
            this.selectedRecipeId = null;
            AELog.warn(e, "Failed to restore the selected crafting recipe from an encoded pattern");
        }
    }

    private void updateSlotVisibility() {
        boolean crafting = this.mode == EncodingMode.CRAFTING;
        boolean processing = this.mode == EncodingMode.PROCESSING;
        for (FakeSlot slot : this.craftingGridSlots) {
            slot.setActive(crafting);
        }
        this.craftOutputSlot.setActive(crafting);
        for (FakeSlot slot : this.processingInputSlots) {
            slot.setActive(processing);
        }
        for (FakeSlot slot : this.processingOutputSlots) {
            slot.setActive(processing);
        }
        this.patternModifierPanel.updateSlotState(this.patternModifierPanelVisible && this.patternModifierPanelAvailable);
    }

    private boolean isCraftingGridSlot(@Nullable Slot slot) {
        if (slot == null) {
            return false;
        }
        for (FakeSlot craftingGridSlot : this.craftingGridSlots) {
            if (craftingGridSlot == slot) {
                return true;
            }
        }
        return false;
    }

    private void resolveCraftingRecipe() {
        this.deferredRecipeLookup.clear();
        if (this.mode != EncodingMode.CRAFTING) {
            clearCraftingRecipeState();
            return;
        }

        ItemStack[] ingredients = new ItemStack[CRAFTING_GRID_SLOTS];
        boolean invalidIngredient = false;
        boolean hasIngredient = false;
        for (int i = 0; i < ingredients.length; i++) {
            ingredients[i] = getEncodedCraftingIngredient(i);
            if (ingredients[i] == null) {
                invalidIngredient = true;
                break;
            }
            hasIngredient |= !ingredients[i].isEmpty();
        }

        if (invalidIngredient || !hasIngredient) {
            clearCraftingRecipeState();
            return;
        }

        boolean ingredientsChanged = !areCraftingIngredientsEqual(ingredients);
        boolean selectedRecipeChanged = !Objects.equals(this.lastResolvedRecipeId, this.selectedRecipeId);
        if (!this.craftingCandidatesValid || ingredientsChanged || selectedRecipeChanged) {
            this.craftingInventory = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, CRAFTING_GRID_WIDTH,
                CRAFTING_GRID_HEIGHT);
            for (int i = 0; i < ingredients.length; i++) {
                this.craftingInventory.setInventorySlotContents(i, ingredients[i]);
            }
            this.recipeCandidates = List.of();
            this.recipeCandidatesInitialized = false;
            this.lastCraftingIngredients = copyCraftingIngredients(ingredients);
            this.craftingCandidatesValid = true;
            this.recipeConflict = false;
            this.recipeCandidatesRevision++;
            RecipeSelection.Selection selection = RecipeSelection.findFirstCandidateAndConflict(this.craftingInventory,
                this.getPlayer().world, this.selectedRecipeId);
            RecipeSelection.Candidate selected = simulateCandidateOutput(selection.candidate());
            IRecipe previousRecipe = this.currentRecipe;
            this.currentRecipe = selected == null ? null : selected.recipe();
            this.selectedRecipeId = selected == null ? null : selected.id();
            this.lastResolvedRecipeId = this.selectedRecipeId;
            this.recipeConflict = selection.conflict();
            setCraftingOutput(selected == null ? ItemStack.EMPTY : selected.output());
            if (ingredientsChanged || this.currentRecipe != previousRecipe) {
                this.slotsSupportingFluidSubstitution.clear();
                this.fluidSubstitutionSupportKnown = false;
            }
        }

        if (this.currentRecipe == null) {
            setCraftingOutput(ItemStack.EMPTY);
        }

    }

    private void markCraftingRecipeDirty() {
        if (!isServerSide()) {
            return;
        }

        if (this.deferredRecipeLookup.markDirty(this.getPlayer().world.getTotalWorldTime())) {
            invalidateCraftingCandidates();
        }
    }

    private void resolveDeferredCraftingRecipe() {
        if (this.deferredRecipeLookup.isDue(this.getPlayer().world.getTotalWorldTime())) {
            resolveCraftingRecipe();
        }
    }

    private void clearCraftingRecipeState() {
        this.currentRecipe = null;
        this.recipeCandidates = List.of();
        this.recipeCandidatesInitialized = false;
        this.lastCraftingIngredients = null;
        invalidateCraftingCandidates();
        this.craftingInventory = null;
        this.lastResolvedRecipeId = null;
        this.selectedRecipeId = null;
        this.deferredRecipeLookup.clear();
        setCraftingOutput(ItemStack.EMPTY);
        this.slotsSupportingFluidSubstitution.clear();
        this.fluidSubstitutionSupportKnown = true;
    }

    private void invalidateCraftingCandidates() {
        this.craftingCandidatesValid = false;
        this.recipeConflict = false;
        this.recipeCandidatesRevision++;
    }

    private void setCraftingOutput(ItemStack output) {
        ItemStack copy = output.copy();
        this.craftOutputSlot.setResultItem(copy);
        if (isServerSide()) {
            this.syncedCraftingOutput = GenericStack.fromItemStack(copy);
        }
    }

    private boolean areCraftingIngredientsEqual(ItemStack[] ingredients) {
        if (this.lastCraftingIngredients == null || this.lastCraftingIngredients.length != ingredients.length) {
            return false;
        }
        for (int i = 0; i < ingredients.length; i++) {
            if (!ItemStack.areItemStacksEqual(Objects.requireNonNull(this.lastCraftingIngredients[i]), ingredients[i])) {
                return false;
            }
        }
        return true;
    }

    private void checkFluidSubstitutionSupport() {
        this.slotsSupportingFluidSubstitution.clear();
        if (this.currentRecipe == null) {
            return;
        }

        ItemStack encodedPattern = encodeCraftingPattern();
        if (encodedPattern == null) {
            return;
        }

        IPatternDetails decodedPattern = PatternDetailsHelper.decodePattern(encodedPattern, this.getPlayer().world);
        if (decodedPattern instanceof AECraftingPattern craftingPattern) {
            for (int i = 0; i < craftingPattern.getSparseInputs().size(); i++) {
                if (craftingPattern.getValidFluid(i) != null) {
                    this.slotsSupportingFluidSubstitution.add(i);
                }
            }
        }
    }

    public void ensureFluidSubstitutionSupport() {
        if (!this.fluidSubstitutionSupportKnown) {
            this.fluidSubstitutionSupportKnown = true;
            checkFluidSubstitutionSupport();
        }
    }

    private void ensureRecipeCandidates() {
        if (this.recipeCandidatesInitialized || this.mode != EncodingMode.CRAFTING) {
            return;
        }

        ItemStack[] ingredients = new ItemStack[CRAFTING_GRID_SLOTS];
        boolean hasIngredient = false;
        for (int i = 0; i < ingredients.length; i++) {
            ingredients[i] = getEncodedCraftingIngredient(i);
            if (ingredients[i] == null) {
                this.recipeCandidatesInitialized = true;
                return;
            }
            hasIngredient |= !ingredients[i].isEmpty();
        }
        if (!hasIngredient) {
            this.recipeCandidatesInitialized = true;
            return;
        }

        InventoryCrafting craftingInventory = this.craftingInventory;
        if (craftingInventory == null || !areCraftingIngredientsEqual(ingredients)) {
            craftingInventory = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, CRAFTING_GRID_WIDTH, CRAFTING_GRID_HEIGHT);
            this.craftingInventory = craftingInventory;
        }
        for (int i = 0; i < ingredients.length; i++) {
            craftingInventory.setInventorySlotContents(i, ingredients[i]);
        }
        this.recipeCandidates = simulateCandidateOutputs(
            RecipeSelection.findCandidates(craftingInventory, this.getPlayer().world), craftingInventory,
            this.getPlayer().world);
        this.recipeCandidatesInitialized = true;
    }

    /**
     * Runs the crafting-event simulation over a candidate's output so the displayed preview matches what gets
     * baked into the encoded pattern. Returns null when the simulation fails, which marks the candidate as not
     * encodable.
     */
    @Nullable
    private RecipeSelection.Candidate simulateCandidateOutput(@Nullable RecipeSelection.Candidate candidate) {
        if (candidate == null) {
            return null;
        }
        try {
            var output = CraftingEventSimulation.processCraftingResult(candidate.output(), this.craftingInventory,
                this.getPlayer().world);
            return new RecipeSelection.Candidate(candidate.id(), candidate.recipe(), output);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public boolean hasRecipeConflict() {
        return this.mode == EncodingMode.CRAFTING && this.recipeConflict;
    }

    public long getRecipeCandidatesRevision() {
        return this.recipeCandidatesRevision;
    }

    public void encode() {
        encode(false);
    }

    public void encode(boolean preferModifierAndInventory) {
        if (isClientSide()) {
            sendClientAction(ACTION_ENCODE, preferModifierAndInventory);
            return;
        }

        tryAutoFillBlankPatterns();
        ItemStack encodedPattern = encodePattern();
        if (encodedPattern == null) {
            if (this.mode == EncodingMode.CRAFTING && this.deferredRecipeLookup.isDirty()) {
                return;
            }
            clearPattern();
            return;
        }

        ItemStack encodedOutput = this.encodedPatternSlot.getStack();
        if (!encodedOutput.isEmpty()
            && !PatternDetailsHelper.isEncodedPattern(encodedOutput)
            && !AEItems.BLANK_PATTERN.is(encodedOutput)) {
            return;
        }

        boolean usedOutputPattern = !encodedOutput.isEmpty();
        if (encodedOutput.isEmpty()) {
            if (!consumeBlankPatternForEncoding()) {
                return;
            }
        }

        if (preferModifierAndInventory && insertEncodedPatternIntoModifierOrInventory(encodedPattern.copy())) {
            if (usedOutputPattern) {
                putEncodedPatternStackFromContainer(ItemStack.EMPTY);
            }
            return;
        }

        insertEncodedPatternIntoOutputSlot(encodedPattern.copy());
    }

    private boolean insertEncodedPatternIntoModifierOrInventory(ItemStack encodedPattern) {
        ItemStack remaining = this.patternModifierPanel.insertPattern(encodedPattern, false);
        if (remaining.isEmpty()) {
            return true;
        }

        ItemStack inventoryRemainder = remaining.copy();
        return this.getPlayerInventory().addItemStackToInventory(inventoryRemainder);
    }

    private void insertEncodedPatternIntoOutputSlot(ItemStack encodedPattern) {
        putEncodedPatternStackFromContainer(encodedPattern);
    }

    public ITextComponent uploadTargetTooltip() {
        long now = System.currentTimeMillis();
        if (now >= nextUploadTargetQuery) {
            nextUploadTargetQuery = now + 500;
            sendClientAction(ACTION_UPLOAD_TARGET);
        }
        return automaticUploadTarget == null ? ButtonToolTips.PatternUploadResolvingTarget.text()
            : automaticUploadTarget.getUnformattedText().isEmpty() ? ButtonToolTips.PatternUploadNoTarget.text()
            : ButtonToolTips.PatternUploadTarget.text(automaticUploadTarget);
    }

    private void updateUploadTarget() {
        automaticUploadTarget = new TextComponentString("");
        var grid = getProviderSelectionGrid();
        if (grid == null) return;
        var pattern = currentUploadPattern();
        if (pattern == null) return;
        ObjectArrayList<PatternContainer> candidates;
        ActivePatternProviderDirectory.Scan scan = null;
        if (pattern.details() instanceof AEProcessingPattern processing) {
            scan = grid.getService(ActivePatternProviderDirectory.class).beginScan();
            candidates = PatternProviderUploadService.processingTargets(grid, getPlayer().world,
                processing.getRecipeTypeUid(), scan);
        } else if (pattern.isAssembler() && !grid.getCraftingService().isKnownPattern(pattern.key())) {
            candidates = collectAssemblerPatternContainers(grid);
        } else {
            return;
        }
        Object[] entries = candidates.elements();
        for (int i = 0, size = candidates.size(); i < size; i++) {
            var target = (PatternContainer) entries[i];
            if (!target.containsPattern(pattern.key()) && findUploadSlot(grid, target, pattern, scan) != null) {
                automaticUploadTarget = target.getTerminalGroup().name();
                return;
            }
        }
    }

    public void uploadPattern(boolean chooseProvider) {
        if (isClientSide()) {
            sendClientAction(ACTION_UPLOAD_PATTERN, chooseProvider);
            return;
        }

        ILinkStatus linkStatus = getHost().getLinkStatus();
        if (!linkStatus.connected()) {
            if (linkStatus.statusDescription() != null) {
                getPlayer().sendStatusMessage(Objects.requireNonNull(linkStatus.statusDescription()), false);
            }
            return;
        }

        var transfer = currentUploadPattern();
        if (chooseProvider) providerSelectionPattern = transfer;
        if (this.mode == EncodingMode.PROCESSING && chooseProvider) {
            openProcessingPatternProviderSelection("", transfer != null && transfer.details() instanceof AEProcessingPattern pattern
                ? pattern.getRecipeTypeUid() : getValidHeiProcessingRecipeTypeUid());
            return;
        }

        if (transfer == null) {
            getPlayer().sendStatusMessage(PlayerMessages.PatternUploadInvalidRecipe.text(), false);
            return;
        }

        IGrid grid = getProviderSelectionGrid();
        if (this.mode == EncodingMode.PROCESSING) {
            if (!(transfer.details() instanceof AEProcessingPattern processingPattern)) {
                getPlayer().sendStatusMessage(PlayerMessages.PatternUploadProcessingOnly.text(), false);
                return;
            }

            uploadProcessingPattern(transfer, processingPattern, grid);
            return;
        }

        if (!transfer.isAssembler()) {
            getPlayer().sendStatusMessage(PlayerMessages.PatternUploadAssemblerOnly.text(), false);
            return;
        }

        if (grid == null) {
            getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNoTarget.text(), false);
            return;
        }

        if (chooseProvider) {
            this.providerSelectionSession.open("", "", true);
        } else {
            uploadAssemblerPattern(transfer, grid);
        }
    }

    private void uploadAssemblerPattern(Transfer transfer, IGrid grid) {
        var patternKey = transfer.key();
        var encodedPattern = patternKey.toStack();
        if (grid.getCraftingService().isKnownPattern(patternKey)) {
            handleDuplicateUploadFailure(encodedPattern, PlayerMessages.PatternUploadDuplicateInNetwork);
            return;
        }

        var candidates = collectAssemblerPatternContainers(grid);
        boolean duplicateInContainer = false;
        boolean nonDuplicateCandidateFound = false;
        Object[] entries = candidates.elements();
        for (int i = 0, size = candidates.size(); i < size; i++) {
            var container = (PatternContainer) entries[i];
            if (container.containsPattern(patternKey)) {
                duplicateInContainer = true;
                continue;
            }

            nonDuplicateCandidateFound = true;
            var slot = findUploadSlot(grid, container, transfer);
            if (slot != null) {
                commitUpload(slot, encodedPattern);
                return;
            }
        }

        if (duplicateInContainer && !nonDuplicateCandidateFound) {
            handleDuplicateUploadFailure(encodedPattern, PlayerMessages.PatternUploadDuplicateInContainer);
            return;
        }

        getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNoTarget.text(), false);
    }

    private void uploadProcessingPattern(Transfer transfer, AEProcessingPattern processingPattern,
                                         @Nullable IGrid grid) {
        if (grid != null) {
            var scan = grid.getService(ActivePatternProviderDirectory.class).beginScan();
            var candidates = PatternProviderUploadService.processingTargets(grid, getPlayer().world,
                processingPattern.getRecipeTypeUid(), scan);
            Object[] entries = candidates.elements();
            for (int i = 0, size = candidates.size(); i < size; i++) {
                var provider = (PatternContainer) entries[i];
                if (provider.containsPattern(transfer.key())) continue;
                var slot = findUploadSlot(grid, provider, transfer, scan);
                if (slot == null) continue;
                var result = tryCommitUpload(slot, transfer.key().toStack());
                if (result != ProcessingPatternUploadResult.NO_PROVIDER_TARGET) return;
                // A failed insertion or refund may have reconfigured the remaining providers.
                scan = null;
            }
        }
        getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
    }

    @SuppressWarnings("SameParameterValue")
    protected void openProcessingPatternProviderSelection(@Nullable String initialSearchText, @Nullable String initialMappingText) {
        openProviderSelection(initialSearchText, initialMappingText);
    }

    protected ProcessingPatternUploadResult uploadProcessingPatternToProvider(ItemStack pattern, IGrid grid,
                                                                              PatternContainer target) {
        return commitUpload(PatternProviderUploadService.prepareProcessingPatternUpload(getPlayer(),
            (IPatternTerminalGuiHost) getHost(), grid, target, pattern), pattern);
    }

    private ProcessingPatternUploadResult uploadToProvider(ItemStack pattern, IGrid grid, PatternContainer target) {
        if (mode == EncodingMode.PROCESSING) return uploadProcessingPatternToProvider(pattern, grid, target);
        var transfer = Transfer.decode(pattern, getPlayer().world, grid);
        if (transfer != null && !target.containsPattern(transfer.key())) {
            var slot = findUploadSlot(grid, target, transfer);
            if (slot != null) return commitUpload(slot, pattern);
        }
        getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNoTarget.text(), false);
        return ProcessingPatternUploadResult.NO_PROVIDER_TARGET;
    }

    private ProcessingPatternUploadResult commitUpload(ProcessingPatternUploadPreparation target, ItemStack pattern) {
        if (!target.ready()) return target.result();
        var result = tryCommitUpload(target, pattern);
        if (result == ProcessingPatternUploadResult.NO_PROVIDER_TARGET) {
            getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNoTarget.text(), false);
        }
        return result;
    }

    private ProcessingPatternUploadResult tryCommitUpload(ProcessingPatternUploadPreparation target, ItemStack pattern) {
        Runnable refund = payForUpload(pattern);
        if (refund == null) return ProcessingPatternUploadResult.NO_ENCODED_PATTERN;
        try {
            if (target.commit()) return ProcessingPatternUploadResult.SUCCESS;
        } catch (RuntimeException e) {
            AELog.warn(e, "Failed to insert pattern into upload target");
        }
        if (target.containsUploadedPattern()) return ProcessingPatternUploadResult.SUCCESS;
        try {
            target.restoreTargetSlot();
        } catch (RuntimeException e) {
            AELog.warn(e, "Failed to restore provider slot after rejected upload");
        }
        refund.run();
        return ProcessingPatternUploadResult.NO_PROVIDER_TARGET;
    }

    @Override
    public void closeProviderSelection() {
        if (isClientSide()) sendClientAction(ACTION_CLOSE_PROVIDER_SELECTION, getProviderSelectionOverlayRequestNonce());
    }

    private void openProviderSelection(@Nullable String initialSearchText, @Nullable String initialMappingText) {
        if (isClientSide()) {
            return;
        }

        this.providerSelectionSession.open(initialSearchText, initialMappingText);
    }

    @Nullable
    protected IGrid getProviderSelectionGrid() {
        if (!getHost().getLinkStatus().connected()) {
            return null;
        }
        IGridNode node = getGridNode();
        if (node == null || !node.isActive()) {
            return null;
        }

        return node.grid();
    }

    @Nullable
    protected IGrid requireProviderSelectionGrid() {
        ILinkStatus linkStatus = getHost().getLinkStatus();
        if (!linkStatus.connected()) {
            getPlayer().sendStatusMessage(linkStatus.statusDescription() != null
                ? Objects.requireNonNull(linkStatus.statusDescription())
                : PlayerMessages.PatternUploadNoProviderTarget.text(), false);
            return null;
        }
        IGrid grid = getProviderSelectionGrid();
        if (grid == null) {
            getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
        }
        return grid;
    }

    private static ObjectArrayList<PatternContainer> collectAssemblerPatternContainers(IGrid grid) {
        var containers = new ObjectArrayList<PatternContainer>();
        ListIteration.forEach(grid.getService(ActivePatternProviderDirectory.class).getActiveProviders(), container -> {
            if (container.isVisibleInTerminal() && container.isAssemblerPatternContainer()) containers.add(container);
        });
        containers.sort(Comparator.comparingLong(PatternContainer::getTerminalSortOrder));
        return containers;
    }

    private void handleDuplicateUploadFailure(ItemStack encodedPattern, PlayerMessages message) {
        if (!ItemStack.areItemStacksEqual(encodedPattern, this.encodedPatternSlot.getStack())) {
            getPlayer().sendStatusMessage(message.text(), false);
            return;
        }

        ItemStack blankPattern = AEItems.BLANK_PATTERN.stack(encodedPattern.getCount());
        putEncodedPatternStackFromContainer(ItemStack.EMPTY);
        blankPattern = insertBlankPatternIntoBlankSlot(blankPattern);
        blankPattern = insertBlankPatternIntoPlayerInventory(blankPattern);
        blankPattern = insertBlankPatternIntoNetwork(blankPattern);
        if (!blankPattern.isEmpty()) {
            dropBlankPattern(blankPattern);
        }
        getPlayer().sendStatusMessage(message.text(), false);
    }

    private ItemStack insertBlankPatternIntoBlankSlot(ItemStack blankPattern) {
        return this.blankPatternSlot.getSlotInv().addItems(blankPattern);
    }

    private ItemStack insertBlankPatternIntoPlayerInventory(ItemStack blankPattern) {
        if (blankPattern.isEmpty()) {
            return ItemStack.EMPTY;
        }

        ItemStack remaining = blankPattern.copy();
        if (getPlayerInventory().addItemStackToInventory(remaining)) {
            return ItemStack.EMPTY;
        }
        return remaining;
    }

    private ItemStack insertBlankPatternIntoNetwork(ItemStack blankPattern) {
        if (blankPattern.isEmpty()) {
            return ItemStack.EMPTY;
        }

        AEItemKey blankPatternKey = AEItemKey.of(blankPattern);
        if (blankPatternKey == null) {
            return blankPattern;
        }

        long inserted = StorageHelper.poweredInsert(this.energySource, this.storage, blankPatternKey,
            blankPattern.getCount(), getActionSource());
        if (inserted <= 0) {
            return blankPattern;
        }

        ItemStack remaining = blankPattern.copy();
        remaining.shrink((int) inserted);
        return remaining;
    }

    private void dropBlankPattern(ItemStack blankPattern) {
        if (blankPattern.isEmpty() || getPlayer().world == null) {
            return;
        }

        EntityItem drop = getPlayer().dropItem(blankPattern, false);
        if (drop != null) {
            drop.setNoPickupDelay();
        }
    }

    private @Nullable InternalInventory findEncodingBlank() {
        return AEItems.BLANK_PATTERN.is(blankPatternSlot.getStack())
            ? blankPatternSlot.getSlotInv() : patternModifierPanel.findBlankPatternSlot();
    }

    private boolean consumeBlankPatternForEncoding() {
        var slot = findEncodingBlank();
        return slot != null && !slot.extractItem(0, 1, false).isEmpty();
    }

    private @Nullable Runnable payForUpload(ItemStack pattern) {
        ItemStack output = encodedPatternSlot.getStack();
        if (!output.isEmpty() && (ItemStack.areItemStacksEqual(output, pattern) || AEItems.BLANK_PATTERN.is(output))) {
            var before = output.copy();
            putEncodedPatternStackFromContainer(ItemStack.EMPTY);
            return () -> putEncodedPatternStackFromContainer(before);
        }
        tryAutoFillBlankPatterns();
        var blank = findEncodingBlank();
        if (blank != null) {
            var before = blank.getStackInSlot(0).copy();
            if (!blank.extractItem(0, 1, false).isEmpty()) return () -> blank.setItemDirect(0, before);
        }
        getPlayer().sendStatusMessage(PlayerMessages.PatternUploadNeedsBlank.text(), false);
        return null;
    }

    @Nullable
    private Transfer currentUploadPattern() {
        ItemStack encoded = encodePattern();
        if (encoded == null) return null;
        ItemStack output = encodedPatternSlot.getStack();
        var level = getPlayer().world;
        var grid = getProviderSelectionGrid();
        if (!ItemStack.areItemsEqual(encoded, output)) return Transfer.decode(encoded, level, grid);
        var existing = Transfer.decode(output, level, grid);
        var details = existing == null ? null : existing.details();
        if (details instanceof AEProcessingPattern processing) {
            String category = getValidHeiProcessingRecipeTypeUid();
            if ((category == null || category.equals(processing.getRecipeTypeUid()))
                && matchesSlots(encodedInputsInv, processing.getSparseInputs())
                && matchesSlots(encodedOutputsInv, processing.getSparseOutputs())) return existing;
        } else if (details instanceof AECraftingPattern crafting) {
            var recipeTag = encoded.getTagCompound();
            var outputTag = output.getTagCompound();
            if (recipeTag != null && outputTag != null && CollectionLoops.allMatch(recipeTag.getKeySet(),
                key -> Objects.equals(recipeTag.getTag(key), outputTag.getTag(key)))) return existing;
            // A legacy bucket pattern and its new fluid encoding have different NBT. Reuse the
            // loaded pattern only if both its editable grid and its actual resource demands agree.
            if (crafting.isFluidInputEnabled()
                && PatternDetailsHelper.decodePattern(encoded, level) instanceof AECraftingPattern updated
                && updated.isFluidInputEnabled() && updated.canSubstitute() == crafting.canSubstitute()
                && updated.getRecipeId().equals(crafting.getRecipeId())
                && updated.getRecipeInputs().equals(crafting.getRecipeInputs())
                && updated.getSparseInputs().equals(crafting.getSparseInputs())
                && updated.getOutputs().equals(crafting.getOutputs())) return existing;
        }
        return Transfer.decode(encoded, level, grid);
    }

    private void tryAutoFillBlankPatterns() {
        if (!shouldAutoFillBlankPatterns()) {
            return;
        }

        ItemStack currentStack = this.blankPatternSlot.getStack();
        if (!currentStack.isEmpty() && !AEItems.BLANK_PATTERN.is(currentStack)) {
            return;
        }

        ItemStack blankPatternPrototype = AEItems.BLANK_PATTERN.stack(1);
        int maxStackSize = currentStack.isEmpty() ? blankPatternPrototype.getMaxStackSize()
            : currentStack.getMaxStackSize();
        int missing = maxStackSize - currentStack.getCount();
        if (missing <= 0) {
            return;
        }

        AEItemKey blankPatternKey = AEItemKey.of(blankPatternPrototype);
        if (blankPatternKey == null) {
            return;
        }

        long extracted = StorageHelper.poweredExtraction(this.energySource, this.storage, blankPatternKey, missing,
            getActionSource());
        if (extracted <= 0) {
            return;
        }

        if (currentStack.isEmpty()) {
            this.blankPatternSlot.putStack(AEItems.BLANK_PATTERN.stack((int) extracted));
            return;
        }

        ItemStack updatedStack = currentStack.copy();
        updatedStack.grow((int) extracted);
        this.blankPatternSlot.putStack(updatedStack);
    }

    private boolean shouldAutoFillBlankPatterns() {
        return isServerSide()
            && getHost().getConfigManager().getSetting(Settings.PATTERN_AUTO_FILL) == YesNo.YES;
    }

    private void clearPattern() {
        ItemStack encodedPattern = this.encodedPatternSlot.getStack();
        if (PatternDetailsHelper.isEncodedPattern(encodedPattern)) {
            putEncodedPatternStackFromContainer(AEItems.BLANK_PATTERN.stack(encodedPattern.getCount()));
        }
    }

    private void putEncodedPatternStackFromContainer(ItemStack stack) {
        Objects.requireNonNull(stack, "stack");
        if (this.changingEncodedPatternSlotInternally) {
            throw new IllegalStateException("Nested encoded pattern slot mutation");
        }
        this.changingEncodedPatternSlotInternally = true;
        try {
            this.encodedPatternSlot.putStack(stack);
        } finally {
            this.changingEncodedPatternSlotInternally = false;
        }
    }

    @Nullable
    private ItemStack encodePattern() {
        return switch (this.mode) {
            case CRAFTING -> encodeCraftingPattern();
            case PROCESSING -> encodeProcessingPattern();
        };
    }

    @Nullable
    private ItemStack encodeCraftingPattern() {
        ItemStack[] ingredients = new ItemStack[CRAFTING_GRID_SLOTS];
        boolean valid = false;
        for (int i = 0; i < ingredients.length; i++) {
            ingredients[i] = getEncodedCraftingIngredient(i);
            if (ingredients[i] == null) {
                return null;
            }
            if (!ingredients[i].isEmpty()) {
                valid = true;
            }
        }
        if (!valid) {
            return null;
        }

        if (this.deferredRecipeLookup.isDirty()) {
            return null;
        }
        ItemStack result = this.craftOutputSlot.getStack();
        if (this.currentRecipe == null || result.isEmpty()) {
            return null;
        }

        return PatternDetailsHelper.encodeCraftingPattern(this.currentRecipe, ingredients, result, isSubstitute(),
            isSubstituteFluids());
    }

    @Nullable
    private ItemStack encodeProcessingPattern() {
        GenericStack[] inputs = new GenericStack[this.encodedInputsInv.size()];
        boolean valid = false;
        for (int slot = 0; slot < this.encodedInputsInv.size(); slot++) {
            inputs[slot] = this.encodedInputsInv.getStack(slot);
            if (inputs[slot] != null) {
                valid = true;
            }
        }
        if (!valid) {
            return null;
        }

        GenericStack[] outputs = new GenericStack[this.encodedOutputsInv.size()];
        for (int slot = 0; slot < this.encodedOutputsInv.size(); slot++) {
            outputs[slot] = this.encodedOutputsInv.getStack(slot);
        }
        if (outputs[0] == null) {
            return null;
        }

        String recipeTypeUid = getValidHeiProcessingRecipeTypeUid();
        return PatternDetailsHelper.encodeProcessingPattern(Arrays.asList(inputs), Arrays.asList(outputs),
            recipeTypeUid);
    }

    @Nullable
    private String getValidHeiProcessingRecipeTypeUid() {
        if (this.mode != EncodingMode.PROCESSING || this.heiProcessingRecipeSnapshot == null) {
            return null;
        }

        List<List<AEKey>> candidatesBySlot = this.heiProcessingRecipeSnapshot.inputCandidatesBySlot;
        int nonEmptyInputs = 0;
        for (int slot = 0; slot < this.encodedInputsInv.size(); slot++) {
            AEKey currentKey = this.encodedInputsInv.getKey(slot);
            if (currentKey == null) {
                continue;
            }

            if (slot >= candidatesBySlot.size() || !candidatesBySlot.get(slot).contains(currentKey)) {
                return null;
            }
            nonEmptyInputs++;
        }

        return nonEmptyInputs == candidatesBySlot.size() ? this.heiProcessingRecipeSnapshot.recipeTypeUid : null;
    }

    @Nullable
    private ItemStack getEncodedCraftingIngredient(int slot) {
        AEKey what = this.encodedInputsInv.getKey(slot);
        if (what == null) {
            return ItemStack.EMPTY;
        }
        if (what instanceof AEItemKey itemKey) {
            return itemKey.toStack(1);
        }
        return null;
    }

    @Nullable
    private HeiProcessingRecipeSnapshot parseHeiProcessingRecipeSnapshot(@Nullable HeiProcessingRecipeRequest request) {
        if (request == null || request.recipeTypeUid == null || request.recipeTypeUid.isEmpty()
            || request.inputCandidateKeyTags == null || request.inputCandidateKeyTags.isEmpty()) {
            return null;
        }
        if (request.inputCandidateKeyTags.size() > MAX_HEI_PROCESSING_RECIPE_INPUT_SLOTS) {
            return null;
        }

        List<List<AEKey>> candidatesBySlot = new ArrayList<>(request.inputCandidateKeyTags.size());
        int totalCandidates = 0;
        for (List<String> candidateTags : request.inputCandidateKeyTags) {
            if (candidateTags == null || candidateTags.isEmpty()) {
                return null;
            }
            if (candidateTags.size() > MAX_HEI_PROCESSING_RECIPE_CANDIDATES_PER_SLOT) {
                return null;
            }
            totalCandidates += candidateTags.size();
            if (totalCandidates > MAX_HEI_PROCESSING_RECIPE_TOTAL_CANDIDATES) {
                return null;
            }

            List<AEKey> candidates = new ArrayList<>(candidateTags.size());
            for (String candidateTag : candidateTags) {
                AEKey key = parseKey(candidateTag);
                if (key != null && !candidates.contains(key)) {
                    candidates.add(key);
                }
            }
            if (candidates.isEmpty()) {
                return null;
            }
            candidatesBySlot.add(candidates);
        }

        return new HeiProcessingRecipeSnapshot(request.recipeTypeUid, candidatesBySlot);
    }

    public void clear() {
        if (isClientSide()) {
            sendClientAction(ACTION_CLEAR);
            return;
        }

        this.encodedInputsInv.clear();
        this.encodedOutputsInv.clear();
        clearCraftingRecipeState();
        this.broadcastChanges();
    }

    public void setClearOnClose(boolean clearOnClose) {
        if (isClientSide()) {
            sendClientAction(ACTION_SET_CLEAR_ON_CLOSE, clearOnClose);
            return;
        }

        this.clearOnClose = clearOnClose;
    }

    public EncodingMode getMode() {
        return this.mode;
    }

    public void setMode(EncodingMode mode) {
        if (this.mode == mode) {
            return;
        }
        if (isClientSide()) {
            sendClientAction(ACTION_SET_MODE, mode);
        }
        changeMode(mode);
    }

    public List<RecipeSelection.Candidate> getRecipeCandidates() {
        ensureRecipeCandidates();
        return this.recipeCandidates;
    }

    @Nullable
    public ResourceLocation getSelectedRecipeId() {
        return this.selectedRecipeId;
    }

    public void selectRecipe(ResourceLocation recipeId) {
        if (isClientSide()) {
            sendClientAction(ACTION_SELECT_RECIPE, recipeId.toString());
            return;
        }
        applyRecipeSelection(recipeId);
    }

    private void selectRecipeFromClient(String recipeId) {
        try {
            if (this.deferredRecipeLookup.isDirty()) {
                return;
            }
            applyRecipeSelection(new ResourceLocation(recipeId));
        } catch (RuntimeException e) {
            AELog.warn(e, "Ignoring invalid crafting recipe selection '%s'", recipeId);
        }
    }

    private void applyRecipeSelection(ResourceLocation recipeId) {
        ensureRecipeCandidates();
        RecipeSelection.Candidate selected = RecipeSelection.select(this.recipeCandidates, recipeId);
        if (selected == null || !selected.id().equals(recipeId)) {
            return;
        }
        IRecipe previousRecipe = this.currentRecipe;
        this.selectedRecipeId = selected.id();
        this.currentRecipe = selected.recipe();
        this.lastResolvedRecipeId = selected.id();
        setCraftingOutput(selected.output());
        if (this.currentRecipe != previousRecipe) {
            this.slotsSupportingFluidSubstitution.clear();
            this.fluidSubstitutionSupportKnown = false;
        }
    }

    private void changeMode(EncodingMode mode) {
        this.mode = mode;
        this.currentRecipe = null;
        this.fluidSubstitutionSupportKnown = false;
        if (isServerSide()) {
            markCraftingRecipeDirty();
        }
        updateSlotVisibility();
        if (isServerSide()) {
            this.encodingLogic.setMode(mode);
            if (mode == EncodingMode.CRAFTING) {
                markCraftingRecipeDirty();
            } else {
                clearCraftingRecipeState();
            }
        }
    }

    public boolean isSubstitute() {
        return this.substitute;
    }

    public void setSubstitute(boolean substitute) {
        if (isClientSide()) {
            sendClientAction(ACTION_SET_SUBSTITUTION, substitute);
        }
        changeSubstitution(substitute);
    }

    private void changeSubstitution(boolean substitute) {
        this.substitute = substitute;
        if (isServerSide()) {
            this.encodingLogic.setSubstitution(substitute);
        }
        this.currentRecipe = null;
        this.fluidSubstitutionSupportKnown = false;
        if (isServerSide()) {
            markCraftingRecipeDirty();
        }
    }

    public boolean isSubstituteFluids() {
        return this.substituteFluids;
    }

    public void setSubstituteFluids(boolean substituteFluids) {
        if (isClientSide()) {
            sendClientAction(ACTION_SET_FLUID_SUBSTITUTION, substituteFluids);
        }
        changeFluidSubstitution(substituteFluids);
    }

    public YesNo getAutoFillPatterns() {
        return this.autoFillPatterns;
    }

    public boolean isBlankPatternSlot(@Nullable Slot slot) {
        return slot == this.blankPatternSlot;
    }

    public long getSyncedNetworkBlankPatternCount() {
        return this.networkBlankPatternCount;
    }

    private long computeNetworkBlankPatternCount() {
        AEItemKey blankPatternKey = AEItemKey.of(AEItems.BLANK_PATTERN.stack(1));
        if (blankPatternKey == null) {
            return 0;
        }
        return getPreviousAvailableStacks().get(blankPatternKey);
    }

    public boolean isPatternModifierPanelAvailable() {
        return this.patternModifierPanelAvailable;
    }

    public PatternModifierPanel getPatternModifierPanel() {
        return this.patternModifierPanel;
    }

    @Override
    public void registerPatternModifierPanelAction(String action, Runnable runnable) {
        registerClientAction(action, runnable);
    }

    @Override
    public void sendPatternModifierPanelAction(String action) {
        sendClientAction(action);
    }

    @Override
    public void lockPatternModifierPlayerInventorySlot(int slot) {
        lockPlayerInventorySlot(slot);
    }

    public void updatePatternModifierPanelVisibleSlots(boolean visible) {
        if (isClientSide() && this.patternModifierPanelVisible != visible) {
            sendClientAction(ACTION_SET_PATTERN_MODIFIER_PANEL_VISIBLE, visible);
        }
        applyPatternModifierPanelVisible(visible);
    }

    private void setPatternModifierPanelVisibleFromClient(boolean visible) {
        applyPatternModifierPanelVisible(visible);
    }

    private void applyPatternModifierPanelVisible(boolean visible) {
        this.patternModifierPanelVisible = visible;
        this.patternModifierPanel.updateSlotState(visible && this.patternModifierPanelAvailable);
    }

    private void changeFluidSubstitution(boolean substituteFluids) {
        this.substituteFluids = substituteFluids;
        if (isServerSide()) {
            this.encodingLogic.setFluidSubstitution(substituteFluids);
        }
        this.currentRecipe = null;
        this.fluidSubstitutionSupportKnown = false;
    }

    @Override
    protected int transferStackToContainer(ItemStack input) {
        int initialCount = input.getCount();

        if (this.blankPatternSlot.isItemValid(input)) {
            input = this.blankPatternSlot.getSlotInv().addItems(input);
            if (input.isEmpty()) {
                return initialCount;
            }
        }

        if (this.encodedPatternSlot.isItemValid(input)) {
            input = this.encodedPatternSlot.getSlotInv().addItems(input);
            if (input.isEmpty()) {
                return initialCount;
            }
        }

        int transferred = initialCount - input.getCount();
        return transferred + super.transferStackToContainer(input);
    }

    public FakeSlot[] getCraftingGridSlots() {
        return this.craftingGridSlots;
    }

    public void setHeiProcessingRecipe(String recipeTypeUid, List<List<String>> inputCandidateKeyTags) {
        if (isClientSide()) {
            if (recipeTypeUid == null || recipeTypeUid.isEmpty()) {
                return;
            }
            if (!fitsHeiProcessingRecipePayload(recipeTypeUid, inputCandidateKeyTags)) {
                AELog.warn("HEI processing recipe type %s was not sent because the candidate payload is too large",
                    recipeTypeUid);
                return;
            }
            sendClientAction(ACTION_SET_HEI_PROCESSING_RECIPE,
                new HeiProcessingRecipeRequest(recipeTypeUid, inputCandidateKeyTags));
        }
    }

    public void setHeiCraftingRecipe(@Nullable ResourceLocation recipeId) {
        if (isClientSide()) {
            sendClientAction(ACTION_SET_HEI_CRAFTING_RECIPE, recipeId == null ? "" : recipeId.toString());
        }
    }

    private void setHeiCraftingRecipeFromClient(String serializedRecipeId) {
        if (!isServerSide()) {
            return;
        }
        if (serializedRecipeId == null || serializedRecipeId.isEmpty()) {
            markCraftingRecipeDirty();
            return;
        }

        ResourceLocation recipeId;
        try {
            recipeId = new ResourceLocation(serializedRecipeId);
        } catch (RuntimeException e) {
            AELog.warn(e, "HEI supplied a malformed crafting recipe id '%s'", serializedRecipeId);
            markCraftingRecipeDirty();
            return;
        }

        if (!applyHeiCraftingRecipe(recipeId)) {
            AELog.warn("HEI crafting recipe %s is not registered or does not match the imported ingredients; falling back to recipe lookup",
                recipeId);
            markCraftingRecipeDirty();
        }
    }

    private boolean applyHeiCraftingRecipe(ResourceLocation recipeId) {
        if (this.mode != EncodingMode.CRAFTING) {
            return false;
        }

        ItemStack[] ingredients = new ItemStack[CRAFTING_GRID_SLOTS];
        boolean hasIngredient = false;
        for (int i = 0; i < ingredients.length; i++) {
            ingredients[i] = getEncodedCraftingIngredient(i);
            if (ingredients[i] == null) {
                return false;
            }
            hasIngredient |= !ingredients[i].isEmpty();
        }
        if (!hasIngredient) {
            return false;
        }

        InventoryCrafting input = new InventoryCrafting(ContainerConstants.EMPTY_CONTAINER, CRAFTING_GRID_WIDTH, CRAFTING_GRID_HEIGHT);
        for (int i = 0; i < ingredients.length; i++) {
            input.setInventorySlotContents(i, ingredients[i]);
        }

        RecipeSelection.Candidate selected;
        try {
            selected = RecipeSelection.findCandidateById(input, this.getPlayer().world, recipeId);
        } catch (RuntimeException | LinkageError e) {
            AELog.warn(e, "HEI crafting recipe %s failed while validating imported ingredients", recipeId);
            return false;
        }
        if (selected == null) {
            return false;
        }

        IRecipe previousRecipe = this.currentRecipe;
        this.craftingInventory = input;
        this.lastCraftingIngredients = copyCraftingIngredients(ingredients);
        this.craftingCandidatesValid = true;
        this.recipeCandidates = List.of(selected);
        this.recipeCandidatesInitialized = true;
        this.currentRecipe = selected.recipe();
        this.selectedRecipeId = selected.id();
        this.lastResolvedRecipeId = selected.id();
        this.recipeConflict = false;
        this.recipeCandidatesRevision++;
        setCraftingOutput(selected.output());
        this.deferredRecipeLookup.clear();
        if (this.currentRecipe != previousRecipe) {
            this.slotsSupportingFluidSubstitution.clear();
            this.fluidSubstitutionSupportKnown = false;
        }
        return true;
    }

    public boolean isMergeHeiProcessingInputs() {
        return this.mergeHeiProcessingInputs;
    }

    public void setMergeHeiProcessingInputs(boolean merge) {
        if (isClientSide()) {
            sendClientAction(ACTION_SET_HEI_PROCESSING_MERGE, merge);
        }
        changeMergeHeiProcessingInputs(merge);
    }

    private void changeMergeHeiProcessingInputs(boolean merge) {
        this.mergeHeiProcessingInputs = merge;
        if (isServerSide()) {
            this.encodingLogic.setMergeHeiProcessingInputs(merge);
        }
    }

    private void setHeiProcessingRecipe(HeiProcessingRecipeRequest request) {
        if (isClientSide()) {
            return;
        }

        this.heiProcessingRecipeSnapshot = parseHeiProcessingRecipeSnapshot(request);
    }

    @Override
    public void onContainerClosed(@NotNull EntityPlayer player) {
        if (isServerSide()) {
            this.providerSelectionSession.close();
        }
        if (isServerSide() && this.clearOnClose) {
            clear();
        }
        super.onContainerClosed(player);
    }

    public void renameProcessingPatternItem(int slotNumber, String name) {
        if (isClientSide()) {
            sendClientAction(ACTION_RENAME_PROCESSING_PATTERN_ITEM, new RenamePatternItemRequest(slotNumber, name));
        }
    }

    private void renameProcessingPatternItem(RenamePatternItemRequest request) {
        if (isClientSide() || request == null) {
            return;
        }

        Slot slot = getSlotByNumber(request.slotNumber);
        if (slot == null) {
            return;
        }
        if (!isProcessingPatternItemSlot(slot)) {
            return;
        }

        GenericStack stack = getProcessingStack(slot);
        if (stack == null || !(stack.what() instanceof AEItemKey itemKey)) {
            return;
        }

        ItemStack renamed = itemKey.toStack();
        if (request.name != null && request.name.length() > MAX_CUSTOM_NAME_LENGTH) {
            return;
        }
        if (request.name == null || request.name.isEmpty()) {
            renamed.clearCustomName();
        } else {
            renamed.setStackDisplayName(request.name);
        }
        setProcessingStack(slot, new GenericStack(AEItemKey.of(renamed), stack.amount()));
        broadcastChanges();
    }

    public boolean isProcessingPatternItemSlot(@Nullable Slot slot) {
        if (slot == null || this.mode != EncodingMode.PROCESSING) {
            return false;
        }

        GenericStack stack = getProcessingStack(slot);
        return stack != null && stack.what() instanceof AEItemKey;
    }

    public FakeSlot[] getProcessingInputSlots() {
        return this.processingInputSlots;
    }

    public FakeSlot[] getProcessingOutputSlots() {
        return this.processingOutputSlots;
    }

    public void cycleProcessingOutput() {
        if (isClientSide()) {
            sendClientAction(ACTION_CYCLE_PROCESSING_OUTPUT);
            return;
        }
        if (this.mode != EncodingMode.PROCESSING) {
            return;
        }

        ItemStack[] newOutputs = new ItemStack[this.processingOutputSlots.length];
        Arrays.fill(newOutputs, ItemStack.EMPTY);
        for (int i = 0; i < this.processingOutputSlots.length; i++) {
            ItemStack current = this.processingOutputSlots[i].getStack();
            if (current.isEmpty()) {
                continue;
            }
            for (int j = 1; j < this.processingOutputSlots.length; j++) {
                ItemStack next = this.processingOutputSlots[(i + j) % this.processingOutputSlots.length].getStack();
                if (!next.isEmpty()) {
                    newOutputs[i] = next.copy();
                    break;
                }
            }
        }

        for (int i = 0; i < newOutputs.length; i++) {
            this.processingOutputSlots[i].putStack(newOutputs[i]);
        }
    }

    public void clearProcessingSecondaryOutputs() {
        if (isClientSide()) {
            sendClientAction(ACTION_CLEAR_PROCESSING_SECONDARY_OUTPUTS);
            return;
        }
        if (this.mode != EncodingMode.PROCESSING) {
            return;
        }

        for (int slot = 1; slot < this.encodedOutputsInv.size(); slot++) {
            this.encodedOutputsInv.setStack(slot, null);
        }
        broadcastChanges();
    }

    public void modifyProcessingPatternAmounts(ProcessingPatternAmountHelper.Operation operation) {
        if (isClientSide()) {
            sendClientAction(actionForProcessingAmountOperation(operation));
            return;
        }
        if (this.mode != EncodingMode.PROCESSING) {
            return;
        }

        List<GenericStack> stacks = new ArrayList<>(this.encodedInputsInv.size() + this.encodedOutputsInv.size());
        collectProcessingStacks(this.encodedInputsInv, stacks);
        collectProcessingStacks(this.encodedOutputsInv, stacks);
        if (!ProcessingPatternAmountHelper.canApply(stacks, operation)) {
            return;
        }

        applyProcessingAmountOperation(this.encodedInputsInv, operation);
        applyProcessingAmountOperation(this.encodedOutputsInv, operation);
        broadcastChanges();
    }

    public boolean canCycleProcessingOutputs() {
        if (this.mode != EncodingMode.PROCESSING) {
            return false;
        }
        long nonEmpty = 0;
        for (FakeSlot slot : this.processingOutputSlots) {
            if (!slot.getStack().isEmpty()) {
                nonEmpty++;
                if (nonEmpty > 1) {
                    return true;
                }
            }
        }
        return false;
    }

    public boolean canModifyAmountForSlot(@Nullable Slot slot) {
        if (!isProcessingPatternSlot(slot)) {
            return false;
        }
        assert slot != null;
        return slot.getHasStack();
    }

    public boolean isProcessingPatternSlot(@Nullable Slot slot) {
        if (slot == null || this.mode != EncodingMode.PROCESSING) {
            return false;
        }

        for (FakeSlot processingInputSlot : this.processingInputSlots) {
            if (processingInputSlot == slot) {
                return true;
            }
        }
        for (FakeSlot processingOutputSlot : this.processingOutputSlots) {
            if (processingOutputSlot == slot) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private GenericStack getProcessingStack(Slot slot) {
        for (int i = 0; i < this.processingInputSlots.length; i++) {
            if (this.processingInputSlots[i] == slot) {
                return this.encodedInputsInv.getStack(i);
            }
        }
        for (int i = 0; i < this.processingOutputSlots.length; i++) {
            if (this.processingOutputSlots[i] == slot) {
                return this.encodedOutputsInv.getStack(i);
            }
        }
        return null;
    }

    private void setProcessingStack(Slot slot, @Nullable GenericStack stack) {
        for (int i = 0; i < this.processingInputSlots.length; i++) {
            if (this.processingInputSlots[i] == slot) {
                this.encodedInputsInv.setStack(i, stack);
                return;
            }
        }
        for (int i = 0; i < this.processingOutputSlots.length; i++) {
            if (this.processingOutputSlots[i] == slot) {
                this.encodedOutputsInv.setStack(i, stack);
                return;
            }
        }
    }

    private Slot getSlotByNumber(int slotNumber) {
        for (Slot slot : this.inventorySlots) {
            if (slot.slotNumber == slotNumber) {
                return slot;
            }
        }
        return null;
    }

    @SuppressWarnings("ClassCanBeRecord")
    private static final class RenamePatternItemRequest {
        private final int slotNumber;
        private final String name;

        private RenamePatternItemRequest(int slotNumber, String name) {
            this.slotNumber = slotNumber;
            this.name = name;
        }
    }

    @SuppressWarnings("ClassCanBeRecord")
    private static final class HeiProcessingRecipeRequest {
        private final String recipeTypeUid;
        private final List<List<String>> inputCandidateKeyTags;

        private HeiProcessingRecipeRequest(String recipeTypeUid, List<List<String>> inputCandidateKeyTags) {
            this.recipeTypeUid = recipeTypeUid;
            this.inputCandidateKeyTags = inputCandidateKeyTags;
        }
    }

    private record HeiProcessingRecipeSnapshot(String recipeTypeUid, List<List<AEKey>> inputCandidatesBySlot) {
    }
}

package ae2.container.me.patternencode;

import ae2.api.crafting.IAssemblerPattern;
import ae2.api.crafting.IPatternDetails;
import ae2.api.crafting.PatternDetailsHelper;
import ae2.api.inventories.InternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.storage.ILinkStatus;
import ae2.core.AELog;
import ae2.core.localization.PlayerMessages;
import ae2.core.worlddata.PatternProviderMappingData;
import ae2.core.worlddata.PatternProviderMappingData.ProviderReference;
import ae2.crafting.pattern.AEProcessingPattern;
import ae2.helpers.IPatternTerminalGuiHost;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.helpers.patternprovider.PatternInventory;
import ae2.helpers.patternprovider.PatternInventory.Transfer;
import ae2.me.service.ActivePatternProviderDirectory;
import ae2.me.service.ActivePatternProviderDirectory.ProviderKey;
import ae2.me.service.ActivePatternProviderDirectory.Scan;
import it.unimi.dsi.fastutil.objects.Object2LongLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemStack;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiPredicate;

public final class PatternProviderUploadService {
    private static final long WARNING_INTERVAL_NANOS = 10_000_000_000L;
    private static final int MAX_PROVIDER_ACTION_WARNING_KEYS = 256;
    private static final ProviderActionWarningLimiter PROVIDER_ACTION_WARNING_LIMITER =
        new ProviderActionWarningLimiter(MAX_PROVIDER_ACTION_WARNING_KEYS, WARNING_INTERVAL_NANOS);
    private static final VarHandle LAST_PROVIDER_SCAN_WARNING;
    private static final VarHandle LAST_PROVIDER_UPLOAD_WARNING;
    // Updated atomically through the VarHandles above.
    @SuppressWarnings("FieldMayBeFinal")
    private static volatile long lastProviderScanWarning = Long.MIN_VALUE;
    @SuppressWarnings("FieldMayBeFinal")
    private static volatile long lastProviderUploadWarning = Long.MIN_VALUE;

    static {
        try {
            var lookup = MethodHandles.lookup();
            LAST_PROVIDER_SCAN_WARNING = lookup.findStaticVarHandle(PatternProviderUploadService.class,
                "lastProviderScanWarning", long.class);
            LAST_PROVIDER_UPLOAD_WARNING = lookup.findStaticVarHandle(PatternProviderUploadService.class,
                "lastProviderUploadWarning", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private PatternProviderUploadService() {
    }

    public static List<String> collectProcessingPatternRecipeTypeUids(PatternContainer container, World world) {
        Objects.requireNonNull(container, "container");
        Objects.requireNonNull(world, "world");

        return collectProcessingPatternRecipeTypeUids(container, world, container.getTerminalPatternInventory());
    }

    private static List<String> collectProcessingPatternRecipeTypeUids(PatternContainer container, World world,
                                                                       InternalInventory inventory) {
        Set<String> recipeTypes = new ObjectLinkedOpenHashSet<>();
        for (int slot = 0, size = inventory.size(); slot < size; slot++) {
            IPatternDetails details;
            try {
                if (inventory instanceof PatternInventory.Active active) {
                    details = active.getPatternDetails(slot);
                } else {
                    ItemStack stack = inventory.getStackInSlot(slot);
                    if (stack.isEmpty()) continue;
                    details = PatternDetailsHelper.decodePattern(stack, world);
                }
            } catch (RuntimeException e) {
                warnProviderScanFailure(e, container, slot);
                continue;
            }
            if (!(details instanceof AEProcessingPattern processingPattern)) {
                continue;
            }

            String recipeTypeUid = processingPattern.getRecipeTypeUid();
            if (recipeTypeUid != null && !recipeTypeUid.isEmpty()) {
                recipeTypes.add(recipeTypeUid);
            }
        }
        return Collections.unmodifiableList(new ObjectArrayList<>(recipeTypes));
    }

    /**
     * Rebuilds persisted mappings from every currently selectable provider in the active directory.
     */
    public static void rebuildMappingsFromActiveProviders(PatternProviderMappingData mappingData, World world,
                                                          IGrid grid) {
        Objects.requireNonNull(mappingData, "mappingData");
        Objects.requireNonNull(world, "world");
        Objects.requireNonNull(grid, "grid");

        ActivePatternProviderDirectory directory = grid.getService(ActivePatternProviderDirectory.class);
        var scan = directory.beginScan();
        var descriptors = scan.selectable(false);
        var replacements = new ObjectArrayList<ProviderMappingReplacement>(descriptors.size());
        for (int i = 0, size = descriptors.size(); i < size; i++) {
            var descriptor = descriptors.get(i);
            ProviderReference reference = descriptor.reference();
            PatternContainer container = directory.resolveSelectableProvider(descriptor.providerKey());
            if (reference != null && container != null) {
                replacements.add(new ProviderMappingReplacement(reference,
                    collectProcessingPatternRecipeTypeUids(container, world, scan.inventory(container))));
            }
        }

        Object[] entries = replacements.elements();
        for (int i = 0, size = replacements.size(); i < size; i++) {
            var replacement = (ProviderMappingReplacement) entries[i];
            mappingData.replaceProviderMappings(replacement.reference(), replacement.recipeTypes());
        }
    }

    @SuppressWarnings("unused")
    public static List<PatternContainer> findProcessingPatternUploadTargets(PatternProviderMappingData mappingData,
                                                                            IGrid grid,
                                                                            String recipeTypeUid) {
        Objects.requireNonNull(mappingData, "mappingData");
        Objects.requireNonNull(grid, "grid");
        Objects.requireNonNull(recipeTypeUid, "recipeTypeUid");

        if (!PatternProviderMappingData.isMappingEnabled()) {
            return List.of();
        }

        List<ProviderReference> mappedReferences = mappingData.getReferences(recipeTypeUid);
        if (mappedReferences.isEmpty()) {
            return List.of();
        }

        return Collections.unmodifiableList(processingUploadCandidates(grid, mappedReferences, false, null));
    }

    public static Iterable<PatternContainer> processingUploadCandidates(IGrid grid, World world, @Nullable String category) {
        return Collections.unmodifiableList(processingTargets(grid, world, category));
    }

    static ObjectArrayList<PatternContainer> processingTargets(IGrid grid, World world, @Nullable String category) {
        return processingTargets(grid, world, category, null);
    }

    public static ObjectArrayList<PatternContainer> processingTargets(IGrid grid, World world, @Nullable String category,
                                                                    @Nullable Scan scan) {
        var mappings = category != null && !category.isEmpty() && PatternProviderMappingData.isMappingEnabled()
            ? PatternProviderMappingData.get(world).getReferences(category) : List.<ProviderReference>of();
        return processingUploadCandidates(grid, mappings, true, scan);
    }

    private static ObjectArrayList<PatternContainer> processingUploadCandidates(IGrid grid,
                                                                                List<ProviderReference> mappings,
                                                                                boolean includeUnmapped,
                                                                                @Nullable Scan scan) {
        Set<ProviderReference> exact = mappings.isEmpty() ? Collections.emptySet() : new ObjectOpenHashSet<>(mappings);
        var preferred = new ObjectArrayList<PatternContainer>();
        var fallback = new ObjectArrayList<PatternContainer>();
        var directory = grid.getService(ActivePatternProviderDirectory.class);
        var descriptors = scan == null ? directory.getSelectableProviderDescriptors() : scan.selectable(false);
        for (int i = 0, size = descriptors.size(); i < size; i++) {
            var descriptor = descriptors.get(i);
            if (descriptor.emptySlots() == 0) continue;
            boolean mapped = descriptor.reference() != null && exact.contains(descriptor.reference());
            if (!mapped && !includeUnmapped) continue;
            var provider = directory.resolveSelectableProvider(descriptor.providerKey());
            if (provider != null && !provider.isReadOnly()) {
                (mapped ? preferred : fallback).add(provider);
            }
        }
        preferred.addAll(fallback);
        return preferred;
    }

    @SuppressWarnings("unused")
    public static boolean hasAvailableProvider(IGrid grid) {
        Objects.requireNonNull(grid, "grid");

        var descriptors = grid.getService(ActivePatternProviderDirectory.class).getSelectableProviderDescriptors();
        for (int i = 0, size = descriptors.size(); i < size; i++) {
            if (descriptors.get(i).emptySlots() > 0) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unused")
    public static ProcessingPatternUploadResult tryUploadProcessingPatternToProvider(EntityPlayer player,
                                                                                     @Nullable IPatternTerminalGuiHost host,
                                                                                     @Nullable IGrid grid,
                                                                                     ProviderKey providerKey,
                                                                                     ItemStack encodedPattern) {
        PatternContainer container = resolveSelectableProvider(player, grid, providerKey);
        return container == null ? ProcessingPatternUploadResult.NO_PROVIDER_TARGET
            : tryUploadProcessingPatternToProvider(player, host, grid, container, encodedPattern);
    }

    public static ProcessingPatternUploadResult tryUploadProcessingPatternToProvider(EntityPlayer player,
                                                                                     @Nullable IPatternTerminalGuiHost host,
                                                                                     @Nullable IGrid grid,
                                                                                     PatternContainer container,
                                                                                     ItemStack encodedPattern) {
        ProcessingPatternUploadPreparation preparation = prepareProcessingPatternUpload(
            player, host, grid, container, encodedPattern);
        if (!preparation.ready()) {
            return preparation.result();
        }

        try {
            if (!preparation.commit()) {
                preparation.restoreTargetSlot();
                warnProviderUploadFailure(null, container,
                    "Provider rejected a processing pattern after accepting the simulated insertion");
                player.sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
                return ProcessingPatternUploadResult.NO_PROVIDER_TARGET;
            }
            Objects.requireNonNull(host, "host").getLogic().getEncodedPatternInv().setItemDirect(0, ItemStack.EMPTY);
            return ProcessingPatternUploadResult.SUCCESS;
        } catch (RuntimeException e) {
            preparation.restoreTargetSlotAfterFailure(e);
            warnProviderUploadFailure(e, container, "Failed to upload processing pattern to provider");
            player.sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
            return ProcessingPatternUploadResult.NO_PROVIDER_TARGET;
        }
    }

    public static ProcessingPatternUploadPreparation prepareProcessingPatternUpload(EntityPlayer player,
                                                                                    @Nullable IPatternTerminalGuiHost host,
                                                                                    @Nullable IGrid grid,
                                                                                    ProviderKey providerKey,
                                                                                    ItemStack encodedPattern) {
        PatternContainer container = resolveSelectableProvider(player, grid, providerKey);
        return container == null ? ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.NO_PROVIDER_TARGET)
            : prepareProcessingPatternUpload(player, host, grid, container, encodedPattern);
    }

    public static ProcessingPatternUploadPreparation prepareProcessingPatternUpload(EntityPlayer player,
                                                                                    @Nullable IPatternTerminalGuiHost host,
                                                                                    @Nullable IGrid grid,
                                                                                    PatternContainer container,
                                                                                    ItemStack encodedPattern) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(container, "container");
        Objects.requireNonNull(encodedPattern, "encodedPattern");

        if (host == null) {
            player.sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
            return ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.NO_PROVIDER_TARGET);
        }

        ILinkStatus linkStatus = host.getLinkStatus();
        if (!linkStatus.connected()) {
            if (linkStatus.statusDescription() != null) {
                player.sendStatusMessage(Objects.requireNonNull(linkStatus.statusDescription()), false);
            }
            return ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.NO_PROVIDER_TARGET);
        }

        if (container.isReadOnly() || grid == null || !grid.getService(ActivePatternProviderDirectory.class).isSelectableActiveProvider(container)) {
            player.sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
            return ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.NO_PROVIDER_TARGET);
        }

        if (encodedPattern.getCount() != 1 || !PatternDetailsHelper.isEncodedPattern(encodedPattern)) {
            player.sendStatusMessage(PlayerMessages.PatternUploadNoEncodedPattern.text(), false);
            return ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.NO_ENCODED_PATTERN);
        }

        Transfer transfer;
        try {
            transfer = Transfer.decode(encodedPattern, player.world, grid);
        } catch (RuntimeException e) {
            warnProviderUploadFailure(e, container, "Failed to decode processing pattern before provider upload");
            player.sendStatusMessage(PlayerMessages.PatternUploadProcessingOnly.text(), false);
            return ProcessingPatternUploadPreparation.failure(
                ProcessingPatternUploadResult.PROCESSING_PATTERN_REQUIRED);
        }
        if (transfer == null || transfer.isAssembler()) {
            player.sendStatusMessage(PlayerMessages.PatternUploadProcessingOnly.text(), false);
            return ProcessingPatternUploadPreparation.failure(
                ProcessingPatternUploadResult.PROCESSING_PATTERN_REQUIRED);
        }

        if (container.containsPattern(transfer.key())) {
            player.sendStatusMessage(PlayerMessages.PatternUploadDuplicateInContainer.text(), false);
            return ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.DUPLICATE_IN_CONTAINER);
        }

        var target = findUploadSlot(grid, container, transfer);
        if (target != null) return target;
        player.sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
        return ProcessingPatternUploadPreparation.failure(ProcessingPatternUploadResult.NO_PROVIDER_TARGET);
    }

    @Nullable
    static ProcessingPatternUploadPreparation findUploadSlot(@Nullable IGrid grid, PatternContainer container, Transfer transfer) {
        return findUploadSlot(grid, container, transfer, (Scan) null);
    }

    @Nullable
    static ProcessingPatternUploadPreparation findUploadSlot(@Nullable IGrid grid, PatternContainer container,
            Transfer transfer, @Nullable Scan scan) {
        return findUploadSlot(grid, container, transfer, scan,
            (provider, details) -> provider.isAssemblerPatternContainer() == (details instanceof IAssemblerPattern));
    }

    /** Encoder-specific acceptance is checked both during simulation and after the source is charged. */
    @Nullable
    public static ProcessingPatternUploadPreparation findUploadSlot(@Nullable IGrid grid, PatternContainer container,
            Transfer transfer, BiPredicate<PatternContainer, IPatternDetails> acceptsPattern) {
        return findUploadSlot(grid, container, transfer, null, acceptsPattern);
    }

    @Nullable
    public static ProcessingPatternUploadPreparation findUploadSlot(@Nullable IGrid grid, PatternContainer container,
            Transfer transfer, @Nullable Scan scan, BiPredicate<PatternContainer, IPatternDetails> acceptsPattern) {
        if (grid == null || container.isReadOnly() || !acceptsPattern.test(container, transfer.details())) {
            return null;
        }
        var inventory = scan == null ? container.getTerminalPatternInventory() : scan.inventory(container);
        for (int slot = 0, size = inventory.size(); slot < size; slot++) {
            if (!inventory.getStackInSlot(slot).isEmpty()) continue;
            try {
                boolean accepts = inventory instanceof PatternInventory.Active active
                    ? active.canInsert(slot, transfer)
                    : inventory.insertItem(slot, transfer.key().toStack(), true).isEmpty();
                if (accepts) {
                    return new ProcessingPatternUploadPreparation(ProcessingPatternUploadResult.SUCCESS,
                        grid, container, inventory, slot, transfer, transfer.key().getReadOnlyStack(), acceptsPattern);
                }
            } catch (RuntimeException e) {
                warnProviderUploadFailure(e, container, "Failed to simulate pattern insertion into provider");
            }
        }
        return null;
    }

    public static ProviderMappingValidationResult validateProviderMapping(IGrid grid, ProviderKey providerKey,
                                                                          ProviderReference reference,
                                                                          String recipeType) {
        Objects.requireNonNull(grid, "grid");
        Objects.requireNonNull(providerKey, "providerKey");
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(recipeType, "recipeType");

        PatternContainer container = grid.getService(ActivePatternProviderDirectory.class)
                                         .resolveSelectableProvider(providerKey);
        if (container == null || !ActivePatternProviderDirectory.matchesReference(container, reference)) {
            return ProviderMappingValidationResult.NO_PROVIDER_TARGET;
        }

        if (container.isAssemblerPatternContainer()) {
            warnProviderAction("mapping-assembler:" + reference,
                "Cannot bind processing pattern provider mapping to assembler provider: %s", reference);
            return ProviderMappingValidationResult.ASSEMBLER_PROVIDER;
        }

        return ProviderMappingValidationResult.SUCCESS;
    }

    @Nullable
    private static PatternContainer resolveSelectableProvider(EntityPlayer player, @Nullable IGrid grid,
                                                              ProviderKey providerKey) {
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(providerKey, "providerKey");
        PatternContainer container = grid == null ? null
            : grid.getService(ActivePatternProviderDirectory.class).resolveSelectableProvider(providerKey);
        if (container == null) {
            player.sendStatusMessage(PlayerMessages.PatternUploadNoProviderTarget.text(), false);
        }
        return container;
    }

    public static void warnProviderAction(Object key, String message, Object... params) {
        Objects.requireNonNull(message, "message");
        if (PROVIDER_ACTION_WARNING_LIMITER.shouldLog(key, System.nanoTime())) {
            AELog.warn(message, params);
        }
    }

    private static void warnProviderScanFailure(RuntimeException exception, PatternContainer container, int slot) {
        if (shouldLog(LAST_PROVIDER_SCAN_WARNING)) {
            AELog.warn(exception, "Failed to decode processing pattern while scanning provider %s slot %d",
                container.getClass().getName(), slot);
        }
    }

    private static void warnProviderUploadFailure(@Nullable RuntimeException exception, PatternContainer container,
                                                  String message) {
        if (!shouldLog(LAST_PROVIDER_UPLOAD_WARNING)) {
            return;
        }
        if (exception == null) {
            AELog.warn("%s: %s", message, container.getClass().getName());
        } else {
            AELog.warn(exception, "%s: %s", message, container.getClass().getName());
        }
    }

    private static boolean shouldLog(VarHandle lastWarning) {
        Objects.requireNonNull(lastWarning, "lastWarning");
        long now = System.nanoTime();
        while (true) {
            long previous = (long) lastWarning.getVolatile();
            if (previous != Long.MIN_VALUE && now - previous < WARNING_INTERVAL_NANOS) {
                return false;
            }
            if (lastWarning.compareAndSet(previous, now)) {
                return true;
            }
        }
    }

    @SuppressWarnings("unused")
    public static UploadPlan getImmediateProcessingPatternUploadPlan(@Nullable String recipeTypeUid,
                                                                     @Nullable String recipeTypeTitle) {
        String recipeTypeUidOrEmpty = recipeTypeUid == null ? "" : recipeTypeUid;
        String initialSearchText = getInitialSearchText(recipeTypeUid, recipeTypeTitle);
        return recipeTypeUidOrEmpty.isEmpty()
            ? UploadPlan.openProviderSelection(recipeTypeUidOrEmpty, initialSearchText)
            : UploadPlan.continueAutomaticUpload(recipeTypeUidOrEmpty, initialSearchText);
    }

    public static UploadPlan getProcessingPatternFallbackPlan(@Nullable String recipeTypeUid,
                                                              @Nullable String recipeTypeTitle,
                                                              boolean hasAvailableProvider) {
        String recipeTypeUidOrEmpty = recipeTypeUid == null ? "" : recipeTypeUid;
        String initialSearchText = getInitialSearchText(recipeTypeUid, recipeTypeTitle);
        if (!hasAvailableProvider) {
            return UploadPlan.noProviderTarget(recipeTypeUidOrEmpty, initialSearchText);
        }
        return UploadPlan.openProviderSelection(recipeTypeUidOrEmpty, "",
            recipeTypeUid == null ? "" : recipeTypeUid);
    }

    @SuppressWarnings("unused")
    public static UploadPlan getProcessingPatternUploadTargetPlan(int uploadTargetCount,
                                                                  @Nullable String recipeTypeUid,
                                                                  @Nullable String recipeTypeTitle,
                                                                  boolean hasAvailableProvider) {
        if (uploadTargetCount < 0) {
            throw new IllegalArgumentException("uploadTargetCount must not be negative");
        }

        String recipeTypeUidOrEmpty = recipeTypeUid == null ? "" : recipeTypeUid;
        if (uploadTargetCount == 0) {
            return getProcessingPatternFallbackPlan(recipeTypeUid, recipeTypeTitle, hasAvailableProvider);
        }

        String initialSearchText = getInitialSearchText(recipeTypeUid, recipeTypeTitle);
        if (uploadTargetCount == 1) {
            return UploadPlan.continueAutomaticUpload(recipeTypeUidOrEmpty, initialSearchText);
        }
        if (!hasAvailableProvider) {
            return UploadPlan.noProviderTarget(recipeTypeUidOrEmpty, initialSearchText);
        }
        return UploadPlan.openProviderSelection(recipeTypeUidOrEmpty,
            getRecipeTypeUidSearchText(recipeTypeUid, recipeTypeTitle), "");
    }

    private static String getInitialSearchText(@Nullable String recipeTypeUid, @Nullable String recipeTypeTitle) {
        String title = trimText(recipeTypeTitle);
        return title.isEmpty() ? recipeTypeUid == null ? "" : recipeTypeUid : title;
    }

    private static String getRecipeTypeUidSearchText(@Nullable String recipeTypeUid,
                                                     @Nullable String recipeTypeTitle) {
        String recipeTypeUidOrEmpty = recipeTypeUid == null ? "" : recipeTypeUid;
        return recipeTypeUidOrEmpty.isEmpty() ? trimText(recipeTypeTitle) : recipeTypeUidOrEmpty;
    }

    private static String trimText(@Nullable String value) {
        return value == null ? "" : value.trim();
    }

    public enum ProcessingPatternUploadResult {
        SUCCESS,
        NO_ENCODED_PATTERN,
        PROCESSING_PATTERN_REQUIRED,
        DUPLICATE_IN_CONTAINER,
        NO_PROVIDER_TARGET
    }

    public enum ProviderMappingValidationResult {
        SUCCESS,
        NO_PROVIDER_TARGET,
        INVALID_RECIPE_TYPE,
        ASSEMBLER_PROVIDER
    }

    private record ProviderMappingReplacement(ProviderReference reference, List<String> recipeTypes) {
        private ProviderMappingReplacement {
            Objects.requireNonNull(reference, "reference");
            recipeTypes = Collections.unmodifiableList(Objects.requireNonNull(recipeTypes, "recipeTypes"));
        }
    }

    static final class ProviderActionWarningLimiter {
        private final int maximumTrackedKeys;
        private final long intervalNanos;
        private final Object2LongLinkedOpenHashMap<Object> lastWarningNanos = new Object2LongLinkedOpenHashMap<>();

        ProviderActionWarningLimiter(int maximumTrackedKeys, long intervalNanos) {
            if (maximumTrackedKeys <= 0) {
                throw new IllegalArgumentException("maximumTrackedKeys must be positive");
            }
            if (intervalNanos <= 0) {
                throw new IllegalArgumentException("intervalNanos must be positive");
            }
            this.maximumTrackedKeys = maximumTrackedKeys;
            this.intervalNanos = intervalNanos;
        }

        synchronized boolean shouldLog(Object key, long nowNanos) {
            Objects.requireNonNull(key, "key");
            boolean known = this.lastWarningNanos.containsKey(key);
            if (known) {
                long elapsed = nowNanos - this.lastWarningNanos.getLong(key);
                if (elapsed >= 0 && elapsed < this.intervalNanos) {
                    return false;
                }
            }

            if (!known && this.lastWarningNanos.size() >= this.maximumTrackedKeys) {
                this.lastWarningNanos.removeFirstLong();
            }
            this.lastWarningNanos.putAndMoveToLast(key, nowNanos);
            return true;
        }

    }

    public record UploadPlan(String recipeTypeUid, String initialSearchText, String initialMappingText,
                             boolean openProviderSelection) {
        public UploadPlan {
            Objects.requireNonNull(recipeTypeUid, "recipeTypeUid");
            Objects.requireNonNull(initialSearchText, "initialSearchText");
            Objects.requireNonNull(initialMappingText, "initialMappingText");
            if (!openProviderSelection && !initialMappingText.isEmpty()) {
                throw new IllegalArgumentException("Automatic processing upload cannot carry provider mapping text");
            }
        }

        private static UploadPlan openProviderSelection(String recipeTypeUid, String initialSearchText) {
            return openProviderSelection(recipeTypeUid, initialSearchText, "");
        }

        private static UploadPlan openProviderSelection(String recipeTypeUid, String initialSearchText,
                                                        String initialMappingText) {
            return new UploadPlan(recipeTypeUid, initialSearchText, initialMappingText, true);
        }

        private static UploadPlan continueAutomaticUpload(String recipeTypeUid, String initialSearchText) {
            return new UploadPlan(recipeTypeUid, initialSearchText, "", false);
        }

        private static UploadPlan noProviderTarget(String recipeTypeUid, String initialSearchText) {
            return new UploadPlan(recipeTypeUid, initialSearchText, "", false);
        }
    }

    public static final class ProcessingPatternUploadPreparation {
        private final ProcessingPatternUploadResult result;
        private final PatternContainer container;
        private final IGrid grid;
        private final InternalInventory inventory;
        private final int slot;
        private final Transfer transfer;
        private final BiPredicate<PatternContainer, IPatternDetails> acceptsPattern;
        private final ItemStack encodedPattern;
        private boolean attempted;

        private ProcessingPatternUploadPreparation(ProcessingPatternUploadResult result, @Nullable IGrid grid,
                                                    @Nullable PatternContainer container,
                                                    @Nullable InternalInventory inventory, int slot,
                                                    @Nullable Transfer transfer, ItemStack encodedPattern,
                                                    @Nullable BiPredicate<PatternContainer, IPatternDetails> acceptsPattern) {
            this.result = result;
            this.container = container;
            this.grid = grid;
            this.inventory = inventory;
            this.slot = slot;
            this.transfer = transfer;
            this.acceptsPattern = acceptsPattern;
            this.encodedPattern = encodedPattern;
        }

        public static ProcessingPatternUploadPreparation failure(ProcessingPatternUploadResult result) {
            if (result == ProcessingPatternUploadResult.SUCCESS) {
                throw new IllegalArgumentException("Successful upload preparation requires a target slot");
            }
            return new ProcessingPatternUploadPreparation(result, null, null, null, 0, null, ItemStack.EMPTY, null);
        }

        public static ProcessingPatternUploadPreparation ready(InternalInventory targetSlot, ItemStack encodedPattern) {
            return new ProcessingPatternUploadPreparation(ProcessingPatternUploadResult.SUCCESS, null, null,
                Objects.requireNonNull(targetSlot), 0, null, encodedPattern.copy(), null);
        }

        public ProcessingPatternUploadResult result() {
            return this.result;
        }

        public boolean ready() {
            return this.inventory != null;
        }

        public boolean commit() {
            if (!ready()) {
                throw new IllegalStateException("Cannot commit an unsuccessful provider upload preparation");
            }
            if (attempted) return false;
            // Keep the view that accepted the simulation. A provider can wrap its buses on each access.
            if (container != null && !validTarget()) return false;
            if (slot >= inventory.size() || !inventory.getStackInSlot(slot).isEmpty()) return false;
            attempted = true;
            if (transfer != null && inventory instanceof PatternInventory.Active active) {
                return active.setPattern(slot, transfer, ItemStack.EMPTY);
            }
            return inventory.insertItem(slot, encodedPattern.copy(), false).isEmpty();
        }

        private boolean validTarget() {
            return grid != null && container.getGrid() == grid && container.isVisibleInTerminal()
                && !container.isReadOnly() && acceptsPattern.test(container, transfer.details())
                && grid.getService(ActivePatternProviderDirectory.class).isActiveProvider(container)
                && !container.containsPattern(transfer.key());
        }

        public boolean containsUploadedPattern() {
            return attempted && slot < inventory.size()
                && ItemStack.areItemStacksEqual(inventory.getStackInSlot(slot), encodedPattern);
        }

        public void restoreTargetSlot() {
            // All uploads reserve an empty slot. A rejection must never remove a concurrent replacement.
            if (containsUploadedPattern()) inventory.setItemDirect(slot, ItemStack.EMPTY);
        }

        public void restoreTargetSlotAfterFailure(RuntimeException originalFailure) {
            Objects.requireNonNull(originalFailure, "originalFailure");
            try {
                restoreTargetSlot();
            } catch (RuntimeException restoreFailure) {
                originalFailure.addSuppressed(restoreFailure);
            }
        }
    }

}

package ae2.me.service;

import ae2.api.implementations.blockentities.PatternContainerGroup;
import ae2.api.inventories.InternalInventory;
import ae2.api.inventories.VersionedInternalInventory;
import ae2.api.networking.IGrid;
import ae2.api.networking.IGridNode;
import ae2.api.networking.IGridService;
import ae2.api.networking.IGridServiceProvider;
import ae2.container.me.patternencode.ProviderDirectoryPage;
import ae2.container.me.patternencode.ProviderPageLimits;
import ae2.core.AELog;
import ae2.core.worlddata.PatternProviderMappingData;
import ae2.core.worlddata.PatternProviderMappingData.ProviderReference;
import ae2.helpers.patternprovider.PatternContainer;
import ae2.helpers.patternprovider.PatternProviderLogicHost;
import ae2.parts.AEBasePart;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMaps;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.util.text.TextComponentTranslation;
import org.jetbrains.annotations.Nullable;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Internal Grid directory for queryable pattern providers.
 *
 * <p>The directory is the sole owner of cached live {@link PatternContainer} instances. Consumers that need to retain
 * a provider across a request use {@link ProviderKey}; page and session data use {@link ProviderDescriptor}, neither
 * of which exposes a live machine object.</p>
 */
public final class ActivePatternProviderDirectory implements IGridService, IGridServiceProvider {
    private static final long WARNING_INTERVAL_NANOS = 10_000_000_000L;
    private static final VarHandle LAST_DIRECTORY_TEXT_WARNING;
    private static final Comparator<ProviderReference> PROVIDER_REFERENCE_ORDER = Comparator
        .comparingInt(ProviderReference::dimension)
        .thenComparingLong(ProviderReference::pos)
        .thenComparingInt(ProviderReference::side);
    private static final Comparator<ProviderDescriptor> PROVIDER_DESCRIPTOR_ORDER = Comparator
        .comparingLong(ProviderDescriptor::sortBy)
        .thenComparing(ProviderDescriptor::reference, Comparator.nullsLast(PROVIDER_REFERENCE_ORDER))
        .thenComparing(ProviderDescriptor::providerName)
        .thenComparing(ProviderDescriptor::providerClassName)
        .thenComparingLong(descriptor -> descriptor.providerKey().serial);
    // Updated through LAST_DIRECTORY_TEXT_WARNING; the backing field must remain writable.
    @SuppressWarnings("FieldMayBeFinal")
    private static volatile long lastDirectoryTextWarning = Long.MIN_VALUE;

    static {
        try {
            LAST_DIRECTORY_TEXT_WARNING = MethodHandles.lookup().findStaticVarHandle(ActivePatternProviderDirectory.class,
                "lastDirectoryTextWarning", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Reference2ObjectOpenHashMap<IGridNode, Candidate> candidates = new Reference2ObjectOpenHashMap<>();
    private final Reference2IntOpenHashMap<PatternContainer> candidateNodeCounts = new Reference2IntOpenHashMap<>();
    private final Reference2ObjectOpenHashMap<PatternContainer, ProviderKey> providerKeysByContainer =
        new Reference2ObjectOpenHashMap<>();
    private final Reference2ObjectOpenHashMap<ProviderKey, PatternContainer> providersByKey =
        new Reference2ObjectOpenHashMap<>();
    private final Reference2ObjectOpenHashMap<PatternContainer, EmptySlotCount> emptySlotCounts =
        new Reference2ObjectOpenHashMap<>();
    private long providerSetRevision;
    private long observedProviderSetRevision = Long.MIN_VALUE;
    private long nextProviderKey;
    private List<PatternContainer> activeProviders = List.of();

    public ActivePatternProviderDirectory(IGrid grid) {
        Objects.requireNonNull(grid, "grid");
    }

    private static int countEmptySlots(InternalInventory inventory, int size) {
        int emptySlots = 0;
        for (int slot = 0; slot < size; slot++) {
            if (inventory.getStackInSlot(slot).isEmpty()) {
                emptySlots++;
            }
        }
        return emptySlots;
    }

    private static boolean isSelectableProvider(PatternContainer container) {
        return container.isVisibleInTerminal() && !container.isAssemblerPatternContainer();
    }

    /**
     * Builds one bounded client page entry without exposing the underlying provider.
     */
    public static ProviderDirectoryPage.Entry createDirectoryPageEntry(long providerEntryId,
                                                                       ProviderDescriptor descriptor,
                                                                       PatternProviderMappingData mappingData,
                                                                       String query) {
        Objects.requireNonNull(descriptor, "descriptor");
        Objects.requireNonNull(mappingData, "mappingData");
        ProviderReference reference = descriptor.reference();
        var providerName = descriptor.group().name();
        if (providerName instanceof TextComponentString literal
            && literal.getText().length() > ProviderPageLimits.MAX_PROVIDER_NAME_UTF16_LENGTH) {
            providerName = new TextComponentString(limitProviderName(literal.getText(), providerEntryId));
        }
        String normalized = query.trim().toLowerCase(Locale.ROOT);
        int recipeTypeCount = reference == null ? 0 : mappingData.getRecipeTypeCount(reference);
        List<String> recipeTypeUids = reference == null ? List.of()
            : mappingData.getRecipeTypePreview(reference, normalized);
        // The preview promotes matching UIDs, including those outside the usual first three.
        boolean matchesMetadata = !normalized.isEmpty() && (formatLocationSearchText(descriptor).contains(normalized)
            || !recipeTypeUids.isEmpty() && recipeTypeUids.getFirst().toLowerCase(Locale.ROOT).contains(normalized));
        return new ProviderDirectoryPage.Entry(providerEntryId, descriptor.group().icon(), providerName,
            matchesMetadata, descriptor.emptySlots(), recipeTypeCount, recipeTypeUids, descriptor.acceptsProcessingPatterns(),
            descriptor.hasLocation(), descriptor.locationDimension(), descriptor.locationPos(),
            descriptor.locationSide());
    }

    private static String formatLocationSearchText(ProviderDescriptor descriptor) {
        if (!descriptor.hasLocation()) {
            return "";
        }
        BlockPos pos = BlockPos.fromLong(descriptor.locationPos());
        String side = descriptor.locationSide() < 0
            ? ""
            : EnumFacing.VALUES[descriptor.locationSide()].getName().toLowerCase(Locale.ROOT);
        return (descriptor.locationDimension() + ":" + pos.getX() + "," + pos.getY() + "," + pos.getZ()
            + " " + descriptor.locationDimension() + " " + pos.getX() + " " + pos.getY() + " " + pos.getZ()
            + " " + side).toLowerCase(Locale.ROOT);
    }

    static String limitProviderName(String value, long providerEntryId) {
        // 256 UTF-16 units always fit the 1024-byte limit. Never split a surrogate pair.
        int end = ProviderPageLimits.MAX_PROVIDER_NAME_UTF16_LENGTH;
        if (value.length() <= end) return value;
        if (Character.isSurrogatePair(value.charAt(end - 1), value.charAt(end))) end--;
        if (shouldLogDirectoryWarning()) {
            AELog.warn("Truncated provider directory provider-name for provider entry %s to fit packet bounds",
                providerEntryId);
        }
        return value.substring(0, end);
    }

    private static boolean shouldLogDirectoryWarning() {
        long now = System.nanoTime();
        while (true) {
            long previous = lastDirectoryTextWarning;
            if (previous != Long.MIN_VALUE && now - previous < WARNING_INTERVAL_NANOS) {
                return false;
            }
            if (LAST_DIRECTORY_TEXT_WARNING.compareAndSet(previous, now)) {
                return true;
            }
        }
    }

    public static boolean matchesReference(PatternContainer container, ProviderReference reference) {
        var location = getProviderLocation(container);
        return location != null && location.dimensionId() == reference.dimension()
            && location.pos() == reference.pos() && location.side() == reference.side();
    }

    @Nullable
    private static ProviderLocation getProviderLocation(PatternContainer container) {
        if (container instanceof TileEntity tile) {
            return getProviderLocation(tile, null);
        }
        if (container instanceof AEBasePart part) {
            return getProviderLocation(part.getTileEntity(), part.getSide());
        }
        if (container instanceof PatternProviderLogicHost host) {
            return getProviderLocation(host.getTileEntity(), null);
        }
        return null;
    }

    @Nullable
    private static ProviderLocation getProviderLocation(@Nullable TileEntity tile, @Nullable EnumFacing side) {
        if (tile == null || tile.getWorld() == null) {
            return null;
        }
        return new ProviderLocation(tile.getWorld().provider.getDimension(), tile.getPos().toLong(),
            side == null ? -1 : side.ordinal());
    }

    /**
     * Returns the current server-only cache of active provider machines.
     */
    public List<PatternContainer> getActiveProviders() {
        refreshActiveProvidersIfNeeded();
        return this.activeProviders;
    }

    /**
     * Resolves a server-only key while its provider remains active and selectable.
     */
    @Nullable
    public PatternContainer resolveSelectableProvider(ProviderKey providerKey) {
        return resolveSelectableProvider(providerKey, false);
    }

    @Nullable
    public PatternContainer resolveSelectableProvider(ProviderKey providerKey, boolean assembler) {
        Objects.requireNonNull(providerKey, "providerKey");
        refreshActiveProvidersIfNeeded();
        PatternContainer container = this.providersByKey.get(providerKey);
        return container != null && container.isVisibleInTerminal() && container.isAssemblerPatternContainer() == assembler ? container : null;
    }

    /**
     * Returns whether a live provider remains active and eligible for Provider Selection.
     */
    public boolean isSelectableActiveProvider(PatternContainer container) {
        return isActiveProvider(container) && isSelectableProvider(container);
    }

    /** Membership only. Access terminals also operate on hidden providers and assemblers. */
    public boolean isActiveProvider(PatternContainer container) {
        refreshActiveProvidersIfNeeded();
        return this.providerKeysByContainer.containsKey(container);
    }

    /**
     * Creates freshly evaluated Provider Selection descriptors from the active-provider cache.
     *
     * <p>Selection metadata such as available slots and display names may change without changing Grid membership, so
     * these immutable descriptors are rebuilt on each query while discovery itself remains revision-cached.</p>
     */
    public List<ProviderDescriptor> getSelectableProviderDescriptors() {
        return getSelectableProviderDescriptors(false);
    }

    public List<ProviderDescriptor> getSelectableProviderDescriptors(boolean assemblers) {
        return getSelectableProviderDescriptors(assemblers, null);
    }

    private List<ProviderDescriptor> getSelectableProviderDescriptors(boolean assemblers, @Nullable Scan scan) {
        refreshActiveProvidersIfNeeded();

        var descriptors = new ObjectArrayList<ProviderDescriptor>();
        for (int i = 0, size = this.activeProviders.size(); i < size; i++) {
            var container = this.activeProviders.get(i);
            if (container.isVisibleInTerminal() && container.isAssemblerPatternContainer() == assemblers) {
                var key = this.providerKeysByContainer.get(container);
                descriptors.add(scan == null ? createDescriptor(container, key, null) : scan.describe(container, key));
            }
        }
        descriptors.sort(PROVIDER_DESCRIPTOR_ORDER);
        return Collections.unmodifiableList(descriptors);
    }

    private void refreshActiveProvidersIfNeeded() {
        if (this.providerSetRevision != this.observedProviderSetRevision) {
            refreshActiveProviders();
            this.observedProviderSetRevision = this.providerSetRevision;
        }
    }

    private void refreshActiveProviders() {
        var providers = new ObjectArrayList<PatternContainer>();
        Set<PatternContainer> seen = new ReferenceOpenHashSet<>();
        for (var it = Reference2ObjectMaps.fastIterator(this.candidates); it.hasNext(); ) {
            var candidate = it.next().getValue();
            if (candidate.active && seen.add(candidate.container)) {
                providers.add(candidate.container);
            }
        }

        this.providerKeysByContainer.keySet().removeIf(container -> !seen.contains(container));
        this.providersByKey.clear();
        Object[] elements = providers.elements();
        for (int i = 0, size = providers.size(); i < size; i++) {
            PatternContainer provider = (PatternContainer) elements[i];
            ProviderKey key = this.providerKeysByContainer.get(provider);
            if (key == null) {
                key = new ProviderKey(this.nextProviderKey++);
                this.providerKeysByContainer.put(provider, key);
            }
            this.providersByKey.put(key, provider);
        }
        this.activeProviders = Collections.unmodifiableList(providers);
    }

    @Override
    public void addNode(IGridNode gridNode, @Nullable NBTTagCompound savedData) {
        if (!(gridNode.getOwner() instanceof PatternContainer container)) {
            return;
        }
        if (this.candidates.putIfAbsent(gridNode, new Candidate(container, gridNode.isOnline())) != null) {
            throw new IllegalStateException("Pattern container node was added to the directory twice: " + gridNode);
        }
        this.candidateNodeCounts.addTo(container, 1);
        markProviderSetChanged();
    }

    @Override
    public void removeNode(IGridNode gridNode) {
        Candidate removed = this.candidates.remove(gridNode);
        if (removed != null) {
            if (this.candidateNodeCounts.addTo(removed.container, -1) == 1) {
                this.candidateNodeCounts.removeInt(removed.container);
                this.emptySlotCounts.remove(removed.container);
                ProviderKey key = this.providerKeysByContainer.remove(removed.container);
                if (key != null) {
                    this.providersByKey.remove(key);
                }
            }
            markProviderSetChanged();
        }
    }

    /**
     * Refreshes one candidate after its owning node receives a state notification.
     *
     * <p>Unknown nodes are ignored, which keeps notifications for unrelated grid machines from querying their
     * active state.</p>
     */
    // GridNode is in ae2.me, so this entry point must remain public to cross the package boundary.
    public void onNodeStateChanged(IGridNode gridNode) {
        Objects.requireNonNull(gridNode, "gridNode");
        Candidate candidate = this.candidates.get(gridNode);
        if (candidate == null) {
            return;
        }

        boolean active = gridNode.isOnline();
        if (candidate.active != active) {
            candidate.active = active;
            markProviderSetChanged();
        }
    }

    long getProviderSetRevision() {
        return this.providerSetRevision;
    }

    private void markProviderSetChanged() {
        this.providerSetRevision = Math.incrementExact(this.providerSetRevision);
        this.activeProviders = List.of();
    }

    public @Nullable ProviderDescriptor describeActive(PatternContainer provider) {
        refreshActiveProvidersIfNeeded();
        var key = this.providerKeysByContainer.get(provider);
        return key == null ? null : createDescriptor(provider, key, null);
    }

    /** One synchronous lookup only. Do not retain views across menu actions or inventory mutations. */
    public final class Scan {
        private final Reference2ObjectOpenHashMap<PatternContainer, View> views = new Reference2ObjectOpenHashMap<>();
        private long revision = providerSetRevision;

        private Scan() {
        }

        public List<ProviderDescriptor> selectable(boolean assemblers) {
            return getSelectableProviderDescriptors(assemblers, this);
        }

        public InternalInventory inventory(PatternContainer provider) {
            return view(provider).inventory;
        }

        public @Nullable ProviderDescriptor describeActive(PatternContainer provider) {
            refreshActiveProvidersIfNeeded();
            var key = providerKeysByContainer.get(provider);
            return key == null ? null : describe(provider, key);
        }

        private ProviderDescriptor describe(PatternContainer provider, ProviderKey key) {
            var view = view(provider);
            if (view.descriptor == null || view.descriptor.providerKey() != key) {
                view.descriptor = createDescriptor(provider, key, view.inventory);
            }
            return view.descriptor;
        }

        private View view(PatternContainer provider) {
            if (revision != providerSetRevision) {
                views.clear();
                revision = providerSetRevision;
            }
            var view = views.get(provider);
            if (view == null) {
                view = new View(provider.getTerminalPatternInventory());
                views.put(provider, view);
            }
            return view;
        }

        private static final class View {
            final InternalInventory inventory;
            ProviderDescriptor descriptor;

            View(InternalInventory inventory) {
                this.inventory = inventory;
            }
        }
    }

    public Scan beginScan() {
        return new Scan();
    }

    public @Nullable PatternContainer resolveActive(ProviderKey key) {
        refreshActiveProvidersIfNeeded();
        return this.providersByKey.get(key);
    }

    private ProviderDescriptor createDescriptor(PatternContainer container, ProviderKey providerKey,
                                                @Nullable InternalInventory inventory) {
        if (providerKey == null) {
            throw new IllegalStateException("Active pattern provider has no directory key");
        }
        ProviderLocation location = getProviderLocation(container);
        var group = container.getTerminalGroup();
        String sortName = switch (group.name()) {
            case TextComponentString text -> text.getText();
            case TextComponentTranslation translation -> translation.getKey();
            default -> "";
        };
        return new ProviderDescriptor(providerKey, container.getTerminalSortOrder(), group,
            getEmptySlots(container, inventory), !container.isAssemblerPatternContainer(),
            location == null ? null : new ProviderReference(location.dimensionId(), location.pos(), location.side()),
            location != null, location == null ? 0 : location.dimensionId(), location == null ? 0L : location.pos(),
            location == null ? -1 : location.side(), sortName, container.getClass().getName());
    }

    /**
     * Counts empty slots only on demand. Versioned inventories share the result across terminal sessions until
     * identity, size or contents version changes. Unversioned inventories are read on every request.
     * Must be called on the server thread for a provider still registered in this directory.
     */
    public int getEmptySlots(PatternContainer container) {
        return getEmptySlots(container, null);
    }

    /** Uses the same inventory view as the caller's current directory scan or transfer. */
    public int getEmptySlots(PatternContainer container, @Nullable InternalInventory inventory) {
        if (!this.candidateNodeCounts.containsKey(container)) {
            throw new IllegalArgumentException("Cannot query slots of an unregistered pattern provider");
        }
        if (inventory == null) inventory = container.getTerminalPatternInventory();
        int size = inventory.size();
        if (inventory instanceof VersionedInternalInventory versioned) {
            long version = versioned.getContentsVersion();
            var cached = this.emptySlotCounts.get(container);
            if (cached != null && cached.inventory == inventory && cached.size == size && cached.version == version) {
                return cached.emptySlots;
            }
            int emptySlots = countEmptySlots(inventory, size);
            this.emptySlotCounts.put(container, new EmptySlotCount(inventory, size, version, emptySlots));
            return emptySlots;
        }
        this.emptySlotCounts.remove(container);
        return countEmptySlots(inventory, size);
    }

    private static final class Candidate {
        private final PatternContainer container;
        private boolean active;

        private Candidate(PatternContainer container, boolean active) {
            this.container = container;
            this.active = active;
        }
    }

    private record EmptySlotCount(InternalInventory inventory, int size, long version, int emptySlots) {
    }

    /**
     * Opaque server-only identity for a currently active provider.
     */
    public static final class ProviderKey {
        private final long serial;

        private ProviderKey(long serial) {
            this.serial = serial;
        }
    }

    /**
     * Immutable provider metadata safe to retain in server-side sessions and page construction.
     */
    public record ProviderDescriptor(ProviderKey providerKey, long sortBy, PatternContainerGroup group, int emptySlots,
                                     boolean acceptsProcessingPatterns, @Nullable ProviderReference reference,
                                     boolean hasLocation, int locationDimension, long locationPos, int locationSide,
                                     String providerName, String providerClassName) {
        public ProviderDescriptor {
            Objects.requireNonNull(providerKey, "providerKey");
            Objects.requireNonNull(group, "group");
            Objects.requireNonNull(providerName, "providerName");
            Objects.requireNonNull(providerClassName, "providerClassName");
            if (emptySlots < 0) {
                throw new IllegalArgumentException("emptySlots must not be negative");
            }
            if (hasLocation && (locationSide < -1 || locationSide >= EnumFacing.VALUES.length)) {
                throw new IllegalArgumentException("Invalid provider location side: " + locationSide);
            }
        }
    }

    private record ProviderLocation(int dimensionId, long pos, int side) {
    }
}

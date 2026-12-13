package ae2.core.worlddata;

import ae2.core.AEConfig;
import ae2.core.AELog;
import ae2.integration.Integrations;

import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectMaps;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.World;
import net.minecraft.world.WorldServer;
import net.minecraft.world.storage.MapStorage;
import net.minecraftforge.common.util.Constants.NBT;
import org.jetbrains.annotations.NotNull;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public class PatternProviderMappingData extends AESavedData {
    public static final String ID = "ae2_pattern_provider_mappings";
    /**
     * Directory payloads expose only this many UIDs.
     */
    public static final int DIRECTORY_RECIPE_TYPE_PREVIEW_SIZE = 3;
    public static final int MAX_RECIPE_TYPE_UID_UTF16_LENGTH = 256;
    public static final int MAX_RECIPE_TYPE_UID_UTF8_BYTES = 1024;
    private static final String TAG_MAPPINGS = "mappings";
    private static final String TAG_RECIPE_TYPE = "recipeType";
    private static final String TAG_PROVIDERS = "providers";
    private static final String TAG_DIMENSION = "dimension";
    private static final String TAG_POSITION = "pos";
    private static final String TAG_SIDE = "side";
    private static final long INVALID_UID_WARNING_INTERVAL_NANOS = 10_000_000_000L;
    private static final VarHandle LAST_INVALID_UID_WARNING;
    private static final VarHandle LAST_MAPPING_INDEX_WARNING;
    // Updated atomically through the VarHandles above.
    @SuppressWarnings("FieldMayBeFinal")
    private static volatile long lastInvalidUidWarning = Long.MIN_VALUE;
    @SuppressWarnings("FieldMayBeFinal")
    private static volatile long lastMappingIndexWarning = Long.MIN_VALUE;

    static {
        try {
            var lookup = MethodHandles.lookup();
            LAST_INVALID_UID_WARNING = lookup.findStaticVarHandle(PatternProviderMappingData.class,
                "lastInvalidUidWarning", long.class);
            LAST_MAPPING_INDEX_WARNING = lookup.findStaticVarHandle(PatternProviderMappingData.class,
                "lastMappingIndexWarning", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Object2ObjectMap<ProviderReference, Set<String>> recipeTypesByProvider = new Object2ObjectLinkedOpenHashMap<>();
    private final Object2ObjectMap<String, Set<ProviderReference>> providersByRecipeType = new Object2ObjectLinkedOpenHashMap<>();
    private long revision;

    public PatternProviderMappingData() {
        this(ID);
    }

    public PatternProviderMappingData(String name) {
        super(name);
    }

    public static String normalizeRecipeTypeUid(String recipeTypeUid) {
        return requireRecipeTypeUid(Objects.requireNonNull(recipeTypeUid, "recipe type UID").trim());
    }

    public static String requireRecipeTypeUid(String recipeTypeUid) {
        Objects.requireNonNull(recipeTypeUid, "recipe type UID");
        if (recipeTypeUid.isEmpty()) {
            throw new IllegalArgumentException("Recipe type UID must not be empty");
        }
        if (recipeTypeUid.length() > MAX_RECIPE_TYPE_UID_UTF16_LENGTH) {
            throw new IllegalArgumentException("Recipe type UID exceeds " + MAX_RECIPE_TYPE_UID_UTF16_LENGTH
                + " UTF-16 characters");
        }
        if (recipeTypeUid.length() > MAX_RECIPE_TYPE_UID_UTF8_BYTES / 3
            && recipeTypeUid.getBytes(StandardCharsets.UTF_8).length > MAX_RECIPE_TYPE_UID_UTF8_BYTES) {
            throw new IllegalArgumentException("Recipe type UID exceeds " + MAX_RECIPE_TYPE_UID_UTF8_BYTES
                + " UTF-8 bytes");
        }
        return recipeTypeUid;
    }

    public static PatternProviderMappingData get(World world) {
        if (!(world instanceof WorldServer worldServer)) {
            throw new IllegalStateException("PatternProviderMappingData requires a server world");
        }

        MinecraftServer server = worldServer.getMinecraftServer();
        if (server == null) {
            throw new IllegalStateException("PatternProviderMappingData requires a server");
        }

        WorldServer overworld = server.getWorld(0);
        if (overworld == null) {
            throw new IllegalStateException("PatternProviderMappingData requires an overworld");
        }

        MapStorage storage = overworld.getMapStorage();
        if (storage == null) {
            throw new IllegalStateException("PatternProviderMappingData requires world storage");
        }

        PatternProviderMappingData result =
            (PatternProviderMappingData) storage.getOrLoadData(PatternProviderMappingData.class, ID);
        if (result == null) {
            result = new PatternProviderMappingData();
            storage.setData(ID, result);
        }
        return result;
    }

    private static void addMapping(Map<ProviderReference, Set<String>> recipeTypesByProvider,
                                   Map<String, Set<ProviderReference>> providersByRecipeType,
                                   String recipeType, ProviderReference reference) {
        boolean providerAdded = providersByRecipeType.computeIfAbsent(recipeType, ignored -> new ObjectLinkedOpenHashSet<>())
                                                     .add(reference);
        boolean recipeTypeAdded = recipeTypesByProvider.computeIfAbsent(reference, ignored -> new ObjectLinkedOpenHashSet<>())
                                                       .add(recipeType);
        if (providerAdded != recipeTypeAdded) {
            throw inconsistentIndexes(recipeType, reference);
        }
    }

    public static boolean isMappingEnabled() {
        return AEConfig.instance().getPatternProviderMappingLimit() > 0
            && Integrations.hei().isEnabled();
    }

    public static int getMappingLimit() {
        return AEConfig.instance().getPatternProviderMappingLimit();
    }

    private static boolean shouldLogInvalidUidWarning(long now) {
        return shouldLogWarning(LAST_INVALID_UID_WARNING, now);
    }

    private static boolean shouldLogWarning(VarHandle lastWarning, long now) {
        while (true) {
            long previous = (long) lastWarning.getVolatile();
            long elapsed = now - previous;
            if (previous != Long.MIN_VALUE && elapsed >= 0 && elapsed < INVALID_UID_WARNING_INTERVAL_NANOS) {
                return false;
            }
            if (lastWarning.compareAndSet(previous, now)) {
                return true;
            }
        }
    }

    private static IllegalStateException inconsistentIndexes(String recipeType, ProviderReference reference) {
        return new IllegalStateException(
            "Pattern provider mapping indexes disagree for recipe type " + recipeType + " and provider " + reference);
    }

    public BindResult bind(String recipeType, ProviderReference reference) {
        Objects.requireNonNull(reference, "reference");
        recipeType = normalizeRecipeTypeUid(recipeType);

        if (!isMappingEnabled()) {
            return BindResult.DISABLED;
        }

        if (containsMapping(recipeType, reference)) {
            return BindResult.ALREADY_BOUND;
        }

        Set<String> currentRecipeTypes = this.recipeTypesByProvider.get(reference);
        if (currentRecipeTypes != null) {
            validateProviderMappings(reference, currentRecipeTypes);
            if (currentRecipeTypes.size() >= getMappingLimit()) {
                return BindResult.LIMIT_REACHED;
            }
        }

        addMapping(this.recipeTypesByProvider, this.providersByRecipeType, recipeType, reference);
        recordChange();
        return BindResult.ADDED;
    }

    public boolean unbind(ProviderReference reference, String recipeType) {
        Objects.requireNonNull(reference, "reference");
        recipeType = normalizeRecipeTypeUid(recipeType);

        if (!removeMapping(recipeType, reference)) {
            return false;
        }

        recordChange();
        return true;
    }

    public boolean unbindAll(ProviderReference reference) {
        Objects.requireNonNull(reference, "reference");

        Set<String> recipeTypes = this.recipeTypesByProvider.get(reference);
        if (recipeTypes == null) {
            return false;
        }

        validateProviderMappings(reference, recipeTypes);
        removeProviderMappings(reference, recipeTypes);
        recordChange();
        return true;
    }

    public List<ProviderReference> getReferences(String recipeType) {
        Set<ProviderReference> references = this.providersByRecipeType.get(Objects.requireNonNull(recipeType,
            "recipe type UID"));
        return references == null ? Collections.emptyList() : List.copyOf(references);
    }

    public void replaceProviderMappings(ProviderReference reference, Collection<String> recipeTypes) {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(recipeTypes, "recipeTypes");

        if (!isMappingEnabled()) {
            return;
        }

        int mappingLimit = getMappingLimit();

        Set<String> replacementRecipeTypes = new ObjectLinkedOpenHashSet<>();
        for (String recipeType : recipeTypes) {
            if (replacementRecipeTypes.size() == mappingLimit) {
                AELog.warn("Truncating pattern provider mapping refresh at %d recipe types for provider %s",
                    mappingLimit, reference);
                break;
            }
            replacementRecipeTypes.add(normalizeRecipeTypeUid(recipeType));
        }

        Set<String> currentRecipeTypes = this.recipeTypesByProvider.get(reference);
        if ((currentRecipeTypes == null && replacementRecipeTypes.isEmpty())
            || (currentRecipeTypes != null && currentRecipeTypes.equals(replacementRecipeTypes))) {
            return;
        }

        if (currentRecipeTypes != null) {
            validateProviderMappings(reference, currentRecipeTypes);
            removeProviderMappings(reference, currentRecipeTypes);
        }
        for (String recipeType : replacementRecipeTypes) {
            addMapping(this.recipeTypesByProvider, this.providersByRecipeType, recipeType, reference);
        }
        recordChange();
    }

    public int getRecipeTypeCount(ProviderReference reference) {
        Objects.requireNonNull(reference, "reference");
        Set<String> recipeTypes = this.recipeTypesByProvider.get(reference);
        return recipeTypes == null ? 0 : recipeTypes.size();
    }

    public Set<String> getRecipeTypes(ProviderReference reference) {
        Objects.requireNonNull(reference, "reference");

        Set<String> recipeTypes = this.recipeTypesByProvider.get(reference);
        return recipeTypes == null
            ? Collections.emptySet()
            : Collections.unmodifiableSet(new ObjectLinkedOpenHashSet<>(recipeTypes));
    }

    public List<String> getRecipeTypeSnapshot(ProviderReference reference) {
        var types = this.recipeTypesByProvider.get(reference);
        return types == null ? List.of() : List.copyOf(types);
    }

    public boolean hasRecipeType(ProviderReference reference, String uid) {
        var types = this.recipeTypesByProvider.get(reference);
        return types != null && types.contains(uid);
    }

    public boolean matchesRecipeType(ProviderReference reference, String normalizedQuery) {
        var types = this.recipeTypesByProvider.get(reference);
        if (types == null) return false;
        for (var type : types) {
            if (type.toLowerCase(Locale.ROOT).contains(normalizedQuery)) return true;
        }
        return false;
    }

    /**
     * Returns a bounded preview, promoting UIDs that match the normalized query while retaining bind order.
     */
    public List<String> getRecipeTypePreview(ProviderReference reference, String normalizedQuery) {
        Objects.requireNonNull(reference, "reference");
        Objects.requireNonNull(normalizedQuery, "normalizedQuery");
        Set<String> recipeTypes = this.recipeTypesByProvider.get(reference);
        if (recipeTypes == null || recipeTypes.isEmpty()) {
            return List.of();
        }
        var preview = new ObjectArrayList<String>(DIRECTORY_RECIPE_TYPE_PREVIEW_SIZE);
        if (!normalizedQuery.isEmpty()) {
            for (String uid : recipeTypes) {
                if (uid.toLowerCase(Locale.ROOT).contains(normalizedQuery)) {
                    preview.add(uid);
                    if (preview.size() == DIRECTORY_RECIPE_TYPE_PREVIEW_SIZE) {
                        return Collections.unmodifiableList(preview);
                    }
                }
            }
        }
        for (String uid : recipeTypes) {
            if (!preview.contains(uid)) {
                preview.add(uid);
                if (preview.size() == DIRECTORY_RECIPE_TYPE_PREVIEW_SIZE) {
                    break;
                }
            }
        }
        return Collections.unmodifiableList(preview);
    }

    public long getRevision() {
        return this.revision;
    }

    private boolean containsMapping(String recipeType, ProviderReference reference) {
        Set<ProviderReference> providers = this.providersByRecipeType.get(recipeType);
        Set<String> recipeTypes = this.recipeTypesByProvider.get(reference);
        boolean providerIndexContains = providers != null && providers.contains(reference);
        boolean recipeTypeIndexContains = recipeTypes != null && recipeTypes.contains(recipeType);
        if (providerIndexContains != recipeTypeIndexContains) {
            throw inconsistentIndexes(recipeType, reference);
        }
        return providerIndexContains;
    }

    public List<String> getRecipeTypePage(ProviderReference reference, int page, int pageSize) {
        Objects.requireNonNull(reference, "reference");
        if (page < 0 || pageSize <= 0 || page > Integer.MAX_VALUE / pageSize) {
            throw new IllegalArgumentException("Invalid recipe type mapping page");
        }
        Set<String> recipeTypes = this.recipeTypesByProvider.get(reference);
        int from = page * pageSize;
        int size = recipeTypes == null ? 0 : recipeTypes.size();
        if (from >= size) {
            return List.of();
        }
        int count = Math.min(size - from, pageSize);
        var entries = new ObjectArrayList<String>(count);
        var iterator = recipeTypes.iterator();
        for (int i = 0; i < from; i++) iterator.next();
        for (int i = 0; i < count; i++) entries.add(iterator.next());
        return Collections.unmodifiableList(entries);
    }

    private void validateProviderMappings(ProviderReference reference, Set<String> recipeTypes) {
        for (String recipeType : recipeTypes) {
            Set<ProviderReference> providers = this.providersByRecipeType.get(recipeType);
            if (providers == null || !providers.contains(reference)) {
                throw inconsistentIndexes(recipeType, reference);
            }
        }
    }

    private boolean removeMapping(String recipeType, ProviderReference reference) {
        if (!containsMapping(recipeType, reference)) {
            return false;
        }

        Set<ProviderReference> providers = this.providersByRecipeType.get(recipeType);
        Set<String> recipeTypes = this.recipeTypesByProvider.get(reference);
        if (!Objects.requireNonNull(providers, "providers").remove(reference)
            || !Objects.requireNonNull(recipeTypes, "recipeTypes").remove(recipeType)) {
            throw inconsistentIndexes(recipeType, reference);
        }
        if (providers.isEmpty()) {
            this.providersByRecipeType.remove(recipeType);
        }
        if (recipeTypes.isEmpty()) {
            this.recipeTypesByProvider.remove(reference);
        }
        return true;
    }

    private void recordChange() {
        this.revision++;
        markDirty();
    }

    private void removeProviderMappings(ProviderReference reference, Set<String> recipeTypes) {
        for (String recipeType : recipeTypes) {
            Set<ProviderReference> providers = this.providersByRecipeType.get(recipeType);
            if (!Objects.requireNonNull(providers, "providers").remove(reference)) {
                throw inconsistentIndexes(recipeType, reference);
            }
            if (providers.isEmpty()) {
                this.providersByRecipeType.remove(recipeType);
            }
        }
        this.recipeTypesByProvider.remove(reference);
    }

    @Override
    public void readFromNBT(@NotNull NBTTagCompound nbt) {
        Objects.requireNonNull(nbt, "nbt");
        Map<ProviderReference, Set<String>> loadedRecipeTypesByProvider = new Object2ObjectLinkedOpenHashMap<>();
        Map<String, Set<ProviderReference>> loadedProvidersByRecipeType = new Object2ObjectLinkedOpenHashMap<>();
        NBTTagList mappingTags = nbt.getTagList(TAG_MAPPINGS, NBT.TAG_COMPOUND);
        int invalidRecipeTypeCount = 0;
        int cappedMappingCount = 0;
        for (int i = 0, count = mappingTags.tagCount(); i < count; i++) {
            NBTTagCompound mappingTag = mappingTags.getCompoundTagAt(i);
            if (!mappingTag.hasKey(TAG_RECIPE_TYPE, NBT.TAG_STRING)) {
                invalidRecipeTypeCount++;
                continue;
            }

            String storedRecipeType = mappingTag.getString(TAG_RECIPE_TYPE);
            String recipeType;
            try {
                recipeType = requireRecipeTypeUid(storedRecipeType);
            } catch (RuntimeException e) {
                invalidRecipeTypeCount++;
                continue;
            }

            NBTTagList providerTags = mappingTag.getTagList(TAG_PROVIDERS, NBT.TAG_COMPOUND);
            for (int j = 0, providerCount = providerTags.tagCount(); j < providerCount; j++) {
                ProviderReference reference = ProviderReference.read(providerTags.getCompoundTagAt(j));
                Set<String> loadedRecipeTypes = loadedRecipeTypesByProvider.get(reference);
                if (getMappingLimit() > 0
                    && loadedRecipeTypes != null
                    && !loadedRecipeTypes.contains(recipeType)
                    && loadedRecipeTypes.size() >= getMappingLimit()) {
                    cappedMappingCount++;
                    continue;
                }
                addMapping(loadedRecipeTypesByProvider, loadedProvidersByRecipeType, recipeType, reference);
            }
        }
        if ((invalidRecipeTypeCount > 0 || cappedMappingCount > 0)
            && shouldLogInvalidUidWarning(System.nanoTime())) {
            AELog.warn("Skipped %d invalid pattern provider mapping entries and %d entries over the per-provider limit",
                invalidRecipeTypeCount, cappedMappingCount);
        }

        if (!this.recipeTypesByProvider.equals(loadedRecipeTypesByProvider)
            || !this.providersByRecipeType.equals(loadedProvidersByRecipeType)) {
            this.recipeTypesByProvider.clear();
            this.recipeTypesByProvider.putAll(loadedRecipeTypesByProvider);
            this.providersByRecipeType.clear();
            this.providersByRecipeType.putAll(loadedProvidersByRecipeType);
            this.revision++;
        }
        if (invalidRecipeTypeCount > 0 || cappedMappingCount > 0) {
            markDirty();
        }
    }

    @Override
    public @NotNull NBTTagCompound writeToNBT(@NotNull NBTTagCompound compound) {
        var mappings = sanitizeIndexesForWrite();
        NBTTagList mappingTags = new NBTTagList();
        for (var it = Object2ObjectMaps.fastIterator(mappings); it.hasNext(); ) {
            var entry = it.next();
            String recipeType = entry.getKey();

            NBTTagCompound mappingTag = new NBTTagCompound();
            mappingTag.setString(TAG_RECIPE_TYPE, recipeType);

            NBTTagList providerTags = new NBTTagList();
            for (ProviderReference reference : entry.getValue()) {
                providerTags.appendTag(reference.write(new NBTTagCompound()));
            }
            mappingTag.setTag(TAG_PROVIDERS, providerTags);
            mappingTags.appendTag(mappingTag);
        }
        compound.setTag(TAG_MAPPINGS, mappingTags);
        return compound;
    }

    private Object2ObjectMap<String, Set<ProviderReference>> sanitizeIndexesForWrite() {
        var validMappings = new Object2ObjectLinkedOpenHashMap<String, Set<ProviderReference>>(this.providersByRecipeType.size());
        int skippedMappingCount = 0;
        for (var it = Object2ObjectMaps.fastIterator(this.providersByRecipeType); it.hasNext(); ) {
            var entry = it.next();
            String recipeType = entry.getKey();
            Set<ProviderReference> references = entry.getValue();
            if (recipeType == null || references == null || references.isEmpty()) {
                skippedMappingCount++;
                continue;
            }
            try {
                requireRecipeTypeUid(recipeType);
            } catch (RuntimeException e) {
                skippedMappingCount++;
                continue;
            }

            Set<ProviderReference> validReferences = new ObjectLinkedOpenHashSet<>();
            for (ProviderReference reference : references) {
                Set<String> recipeTypes = reference == null ? null : this.recipeTypesByProvider.get(reference);
                if (recipeTypes == null || !recipeTypes.contains(recipeType)) {
                    skippedMappingCount++;
                    continue;
                }
                validReferences.add(reference);
            }
            if (!validReferences.isEmpty()) {
                validMappings.put(recipeType, validReferences);
            } else {
                skippedMappingCount++;
            }
        }

        for (var it = Object2ObjectMaps.fastIterator(this.recipeTypesByProvider); it.hasNext(); ) {
            var entry = it.next();
            ProviderReference reference = entry.getKey();
            Set<String> recipeTypes = entry.getValue();
            if (reference == null || recipeTypes == null || recipeTypes.isEmpty()) {
                skippedMappingCount++;
                continue;
            }
            for (String recipeType : recipeTypes) {
                Set<ProviderReference> references = validMappings.get(recipeType);
                if (references == null || !references.contains(reference)) {
                    skippedMappingCount++;
                }
            }
        }

        if (skippedMappingCount == 0) {
            return validMappings;
        }

        if (shouldLogWarning(LAST_MAPPING_INDEX_WARNING, System.nanoTime())) {
            AELog.warn("Skipped %d inconsistent pattern provider mapping index entries while saving",
                skippedMappingCount);
        }

        this.providersByRecipeType.clear();
        this.recipeTypesByProvider.clear();
        for (var it = Object2ObjectMaps.fastIterator(validMappings); it.hasNext(); ) {
            var entry = it.next();
            for (ProviderReference reference : entry.getValue()) {
                addMapping(this.recipeTypesByProvider, this.providersByRecipeType, entry.getKey(), reference);
            }
        }
        recordChange();
        return validMappings;
    }

    public enum BindResult {
        DISABLED,
        ADDED,
        ALREADY_BOUND,
        LIMIT_REACHED
    }

    public record ProviderReference(int dimension, long pos, int side) {
        private static ProviderReference read(NBTTagCompound tag) {
            return new ProviderReference(tag.getInteger(TAG_DIMENSION), tag.getLong(TAG_POSITION),
                tag.getInteger(TAG_SIDE));
        }

        private NBTTagCompound write(NBTTagCompound tag) {
            tag.setInteger(TAG_DIMENSION, this.dimension);
            tag.setLong(TAG_POSITION, this.pos);
            tag.setInteger(TAG_SIDE, this.side);
            return tag;
        }
    }
}

package ae2.crafting;

import ae2.api.crafting.IPatternDetails;
import ae2.api.networking.IGridNode;
import ae2.api.networking.crafting.CalculationStrategy;
import ae2.api.networking.crafting.ICraftingPlan;
import ae2.api.networking.crafting.ICraftingProvider;
import ae2.api.networking.crafting.ICraftingService;
import ae2.api.networking.crafting.ICraftingSimulationRequester;
import ae2.api.networking.security.IActionSource;
import ae2.api.stacks.AEItemKey;
import ae2.api.stacks.AEKey;
import ae2.api.stacks.AEKeyType;
import ae2.api.stacks.GenericStack;
import ae2.api.stacks.KeyCounter;
import net.minecraft.nbt.NBTBase;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.ITextComponent;
import net.minecraft.util.text.TextComponentString;
import net.minecraft.world.World;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Future;

/**
 * Plans all targets against one inventory. The displayed recipe output is only a placeholder.
 */
public final class BatchCraftingRequest implements ICraftingSimulationRequester {
    public enum Mode {
        /** The caller has already accounted for stock. Each target is an additional quantity to produce. */
        PRODUCE,
        /** Fill the requested slots from storage first, then craft any shortfall. */
        FILL_SLOTS
    }

    private static final GenericStack OUTPUT = new GenericStack(new BatchKey(), 1);
    private final ICraftingSimulationRequester source;
    private final List<GenericStack> targets;
    private final TemporaryPseudoCraftingProvider provider;
    private final Root root;
    private final Mode mode;

    public BatchCraftingRequest(ICraftingSimulationRequester source, List<GenericStack> targets,
                                TemporaryPseudoCraftingProvider provider) {
        this(source, targets, provider, Mode.PRODUCE);
    }

    public BatchCraftingRequest(ICraftingSimulationRequester source, List<GenericStack> targets,
                                TemporaryPseudoCraftingProvider provider, Mode mode) {
        this.source = source;
        this.targets = List.copyOf(targets);
        this.provider = provider;
        this.root = new Root(provider.pattern());
        this.mode = Objects.requireNonNull(mode);
        var amounts = KeyCounter.checked();
        for (int i = 0, size = this.targets.size(); i < size; i++) {
            var target = this.targets.get(i);
            if (target.amount() <= 0) throw new IllegalArgumentException("Batch quantities must be positive");
            amounts.add(target.what(), target.amount());
        }
        for (var input : root.getInputs()) {
            var key = input.possibleInputs()[0].what();
            if (amounts.get(key) != input.getMultiplier()) {
                throw new IllegalArgumentException("Batch targets must match the delivery pattern");
            }
            amounts.remove(key);
        }
        if (!amounts.isEmpty()) throw new IllegalArgumentException("Batch targets missing from delivery pattern");
    }

    public Mode mode() {
        return mode;
    }

    List<GenericStack> targets() {
        return targets;
    }

    public Future<ICraftingPlan> begin(World world, ICraftingService service) {
        return service.beginCraftingCalculation(world, this, OUTPUT.what(), OUTPUT.amount(),
            CalculationStrategy.REPORT_MISSING_ITEMS);
    }

    BatchCraftingPlan finish(CraftingPlan plan) {
        return BatchCraftingPlan.fromJointPlan(plan, this.root, this.targets, this.provider, this.mode);
    }

    @Override
    public @Nullable IActionSource getActionSource() {
        return this.source.getActionSource();
    }

    @Override
    public @Nullable IGridNode getGridNode() {
        return this.source.getGridNode();
    }

    @Override
    public List<IPatternDetails> getAdditionalPatterns() {
        return List.of(this.root);
    }

    @Override
    public List<ICraftingProvider> getAdditionalProviders() {
        return List.of(this.provider);
    }

    // The processing pattern already holds the exact, condensed inputs. Only the CPU sees its pseudo outputs.
    private record Root(IPatternDetails placeholder) implements IPatternDetails {
        @Override
        public boolean supportsStaticExecution() {
            return true;
        }

        @Override
        public AEItemKey getDefinition() {
            return placeholder.getDefinition();
        }

        @Override
        public IInput[] getInputs() {
            return placeholder.getInputs();
        }

        @Override
        public List<GenericStack> getOutputs() {
            return List.of(OUTPUT);
        }
    }

    // A planner-only key, deliberately absent from the storage type registry and the network.
    private static final class BatchKey extends AEKey {
        private static final AEKeyType TYPE = new AEKeyType(new ResourceLocation("ae2", "batch"), BatchKey.class,
            new TextComponentString("Batch")) {
            @Override
            public @Nullable AEKey readFromPacket(PacketBuffer input) {
                return null;
            }

            @Override
            public @Nullable AEKey loadKeyFromTag(NBTTagCompound tag) {
                return null;
            }
        };

        @Override
        public AEKeyType getType() {
            return TYPE;
        }

        @Override
        public AEKey dropSecondary() {
            return this;
        }

        @Override
        public Object getPrimaryKey() {
            return this;
        }

        @Override
        public ResourceLocation getId() {
            return TYPE.getId();
        }

        @Override
        public NBTTagCompound toTag() {
            throw new UnsupportedOperationException("A batch planning key cannot be saved");
        }

        @Override
        public void writeToPacket(PacketBuffer data) {
            throw new UnsupportedOperationException("A batch planning key cannot be sent");
        }

        @Override
        public Object getReadOnlyStack() {
            return this;
        }

        @Override
        protected ITextComponent computeDisplayName() {
            return TYPE.getDescription();
        }

        @Override
        public @Nullable NBTBase get(String componentId) {
            return null;
        }
    }
}

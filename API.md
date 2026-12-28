---
title: Addon and Mod API
---

## Source Layout

This branch exposes AE2's public API from `src/main/java/ae2/api`. Optional integrations such as HEI/JEI are wired
through compile-time dependencies provided by the build, not through bundled stub sources.

Stable references to AE2's own content are available as constants in `ae2.api.ids` (`AEItemIds`, `AEBlockIds`,
`AEPartIds`, `AECreativeTabIds`) together with shared constants in `AEConstants`. Prefer these over re-creating
`ResourceLocation`s by hand.

## Mod Initialization

AE2 offers various extension points for your mod to hook into. The following table lists the API classes that are most
relevant during normal Forge mod initialization:

| Class                                                | Purpose                                                                                                                                 |
|------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------|
| `ae2.api.stacks.AEKeyTypes`                          | Addons can register custom storage types similar to `AEItemKey` and `AEFluidKey`.                                                       |
| `ae2.api.networking.GridServices`                    | Addons can register their own grid-wide services here.                                                                                  |
| `ae2.api.movable.BlockEntityMoveStrategies`          | Allows mods to register custom strategies for moving tile entities in and out of spatial storage.                                       |
| `ae2.api.features.GridLinkables`                     | For working with and adding items that can be linked to a specific grid, such as linking wireless terminals at a wireless access point. |
| `ae2.api.features.ChargeableItems`                   | For registering external item energy adapters handled by the AE2 charger.                                                               |
| `ae2.api.storage.StorageCells`                       | For working with and adding items that serve as storage cells for grids.                                                                |
| `ae2.api.features.Locatables`                        | For discovering quantum network bridges and other locatable objects based on their unique keys.                                         |
| `ae2.api.parts.PartModels`                           | For registering JSON block models used by custom cable bus parts.                                                                       |
| `ae2.api.features.P2PTunnelAttunement`               | For registering new items that attune P2P tunnels to specific types when right-clicked.                                                 |
| `ae2.api.client.StorageCellModels`                   | For customizing the models of storage cells when they are inserted into drives or ME chests.                                            |
| `ae2.api.upgrades.Upgrades`                          | For managing upgrade cards and associating them with upgradable items, parts, or blocks.                                                |
| `ae2.api.upgrades.UpgradeInventories`                | For creating upgrade inventories for upgradable machines and item-backed hosts.                                                         |
| `ae2.api.networking.extensions.GridLogicExtensions`  | Adds runtime behavior to supported AE2 grid logic instances without mixins.                                                             |
| `ae2.api.behaviors.GenericInternalInventoryAdapters` | Allows addons to expose AE2 generic inventories through Forge capabilities.                                                             |
| `ae2.api.crafting.cpu.ICraftingUnitRegistry`         | For adding custom crafting CPU unit blocks that reuse AE2's cluster logic.                                                              |
| `ae2.api.client.AEKeyRendering`                      | For registering the client-side GUI rendering of custom key types.                                                                      |
| `ae2.api.cellterminal.CellTerminalApi`               | For registering Cell Terminal scanners and live target resolvers.                                                                       |

In general, these registries are synchronized and may be used during mod loading. Finish registration before gameplay
starts using the affected systems. Changes after mod initialization can leave already-created grids, storage cells,
models, upgrade inventories, or charger inventories with stale assumptions.

## Meteorites on unpublished terrain

Use `ae2.api.features.MeteoriteTerrain` when a generator owns the pre-lighting terrain, storage transaction
and installation of a dimension. AE2 starts no executor. Without a binding, the independent Forge generator
and the configuration described in the next section remain in effect.

1. On the server thread call `open(world, persistentWorldKey, rulesVersion, minY, maxYExclusive)` once
   before natural generation. Keep the returned `Scope` for this session. A disabled dimension returns
   null. An existing standalone work journal must finish before switching producers. The binding disables
   natural Forge placement, hints and tick processing for that world even with a zero standalone budget.
   Capture `climate(biome)` while the biome registry is stable. Close with `close(world, scope)` at shutdown.
2. On any thread, `candidate(scope.seed(), targetX, targetZ)` returns the only possible horizontal plan for
   the target chunk. Null proves there is no natural source. Derive the source chunk with `centerX() >> 4`
   and `centerZ() >> 4`. Resolve its center biome at sea level. Share a single `survey(scope, sourceX,
   sourceZ, climate, columns)` across all targets. Alternatively, `sampleCenter` takes the same arguments
   and returns a `Center`. Use `center.visitRim(visitor)` to request only the required rim and
   `finishSurvey(center, columns)` to finish without sampling the center again. Null during either step
   means missing or stale input. Retry from the same frozen projection or invalidate the entire attempt.
3. Decide conflicts and event gates once per `Site`. It covers 81 slots, including empty targets.
   `site.targetX(i)`, `targetZ(i)` and `targetIndex(x,z)` map their stable identities. For each requested
   target call `prepare(site, targetX, targetZ, terrain)`. A missing input returns null. A valid `Slice`
   has zero or more final edits ordered by section, Y, Z and X. `before(i)` and `after(i)` belong to
   the absolute block position `x(i), y(i), z(i)`. A zero-edit slice can still have explicit water ticks.
   Apply into private sections before lighting. The writer maintains height, fluid, support, tile,
   optical and block-count metadata, including effects specific to custom hosts.
4. Choose one durable owner. With a native host ledger, store `site.write()` as the object and
   `slice.delivery().write()` with the target. Restore with `Site.read(scope, tag)` and
   `Delivery.read(site, tag)` after validating acceptance, input versions and completion. Otherwise use
   `decide(site, accepted)` and `decision.apply(slice, writer)`. A null result or exception discards the
   entire scratch page. Atomically replace the prior decision with `commit.decision()`, the page and
   `commit.delivery()`. Compare against the actual prior version to prevent lost completion bits.
   Restore with `Decision.read(scope, tag)` and `Delivery.read(decision, tag)`. Both formats reject
   incompatible or corrupt records. Keep the original generation inputs for unrequested targets.
5. Before sealing, call `delivery.retire(ordinal)` or `delivery.retireAt(x,y,z)` for displaced effects, even if a later edit restores
   the same block. `slice.sourceOrdinal(i)` is unique across all targets. At irrevocable installation,
   before chunk onLoad, call `install(world, chunk, delivery, sink, currentLease, limit)` on the owner.
   A false return leaves work pending or the lease invalid. Persist the updated cursor and effect receipts
   with the same chunk. The host checks instance generation, content version and authority in `currentLease`.
   The overload without the last two arguments assumes an uninterrupted exclusive lease.

All block coordinates use signed world Y. `Columns.surfaceY` is the result of the top-solid-or-liquid query
(above the highest movement blocker excluding leaves and foliage). `oceanFloorY` is the blocking cell itself,
scanning down from sea level to the lowest occupied section base. `minSectionY` uses chunk coordinates.
`Terrain.topY` is the highest occupied section's inclusive top. Use `EMPTY` for an empty section range and
`UNKNOWN` for a missing height. The optional `ColumnSource` helpers take the highest movement blocker plus
one, with EMPTY for no blocker. They handle an overhang above sea level by checking the private column.
`Terrain.get` and `climate` return null for missing input. Supply immutable worker-safe traits and protect
custom containers, stored fluids and unsupported copy hosts. Use a stable projection revision throughout
the survey, and the target's pre-feature revision for both terrain and writer. The host must validate its
full dependency set, including when using the default revision of zero.

The `CUBE` operation creates or reuses the tracking tile and indexes the supplied chunk. The four presses
drop on ordinary harvest. The host accepts `FLUID` boundary activation, `WATER_TICK` (delay zero),
`FALLING` and quartz-bud `SUPPORT` records in order. Persist and deduplicate each operation key before
acknowledging it. A retry can follow an interruption after acceptance. A later layer exposing previously
enclosed water owns the new boundary. Execution never needs to supply a neighbor. The original center XOR
and neighbor placement seeds are retained. The private lava enclosure uses a separate deterministic target
stream in place of shared game randomness. An explicit rejection is durable. A cancelled attempt grants
no generation or installation rights.

## Meteorite terrain hints and placement

Install one optional `ae2.api.features.MeteoriteWarmup.Handler` with `MeteoriteWarmup.setHandler(handler)`.
Pass `null` to disable it. The callback runs inline on the owning server thread.

```java
void offer(WorldServer world, MeteoriteWarmup.Phase phase,
           int originChunkX, int originChunkZ, int chunkX, int chunkZ)
```

Enqueue bounded preparation for the last two chunk coordinates and return immediately. Do not supply chunks,
populate terrain, wait, retain the world or access live world state on a worker. Cancel stale work on world unload.
The origin is the candidate chunk for `CENTER` and `RIM`, and the piece chunk for `PLACEMENT`. AE2 sends the hints
before the biome and center samples, after determining the actual center height and before rim sampling, and
before placement respectively. Placement includes the four direct neighbors that may receive notifications.
AE2 still makes the original world queries in order. A dropped or failed hint cannot veto generation.

For more lead time call `int MeteoriteWarmup.preview(WorldServer world, int chunkX, int chunkZ, int limit)`
on the server thread for an expected population origin. A delivered chunk can unlock itself and its west,
north and northwest neighbors. Preview predicts center samples without reading chunks or save data. It returns
the number of attempted offers, including speculative ones for previously generated chunks. All phases share
64 distinct targets per world and server tick. Compare `MeteoriteWarmup.diagnostics(world)` counts for
`center()`, `rim()`, `placement()` and `failures()` with the scheduler's own acceptance, hit and wait metrics.

When a terrain provider knows the delivered chunk instead of the population origin, it can call
`int MeteoriteWarmup.terrainReady(WorldServer world, int chunkX, int chunkZ, int limit)` on the server thread
before population or decoration. This checks all four possible origins and offers center targets first, then
the adjacent rim strips that `previewRim(world, originX, originZ, limit)` would offer. Both use the same budget.
The return value counts attempted offers. Calling this hook neither publishes private terrain nor registers
a meteorite. Without a handler it returns zero. The normal generator owns confirmation and placement.

`ae2.worldgen.MeteoriteWorldGen.plan(long seed, int chunkX, int chunkZ)` is a pure prediction. It returns
`null` on a failed candidate or spawn roll. The immutable plan exposes `centerX()`, `centerZ()`, `radius()`,
`scanRadius()` and `visitRim(int centerY, int seaLevel, ColumnVisitor visitor)`. The center square is inclusive,
x then z. The rim visitor receives block x and z in sampling order and returns true to stop. Predictions do not
check dimension rules, saved completion or live terrain.

The independent server option `worldGen.meteoritePlacementStepsPerTick` defaults to 0 for immediate generation.
Try 4096 to enable staged natural generation, including on a server with no terrain scheduler. The generator
records a successful seed roll and horizontal plan. On the owning server thread at world tick end, AE2 advances
one of three kinds of work. It samples up to 128 terrain steps in the original order, checks up to nine
positions in the 9 by 9 neighbor footprint, or advances one placement piece. Each slice also respects the
configured step count. The 2 ms soft limit is checked every eight survey steps or 16 placement steps.
An individual column, a block callback or the final compass scan can run longer.

The survey reads the actual biome, surface or ocean floor and tests the lake rim up to the first match.
It waits at missing columns and never assumes that unobserved terrain is empty. The center retains its
original XOR placement seed. Earlier neighbors are revisited in x then z order and later neighbors join
through normal population. A chunk load can raise the priority of pending work without doing any placement.
The journal stores at most one unfinished piece per meteorite and intersecting chunk. It grows with outstanding
work instead of forcing synchronous loads after 2048 pieces.

Before a potential write, the slice checks the loaded chunk table without requesting chunks or canceling unloads.
It requires the destination and chunks within two horizontal block steps of the cell, including the diagonal at
a corner. It also waits for any of the eight neighboring chunks already in the table to finish loading or unloading,
since vanilla lighting and log removal may read them. Other mods can still trigger more distant reads in callbacks.
A blocked piece stays pending at the same operation until the area is naturally ready. The queue probes up to
16 chunks per tick, passing over blocked work while preserving the order within each chunk. Inspect
`MeteoritesWorldData.get(world).placementDiagnostics()` on the server thread for total queued jobs, slices,
completed pieces, dormant ticks, last step count and peak slice time in nanoseconds since load. The retained
`synchronousFallbacks()` field is zero. `generationDiagnostics()` separates `pendingSurveys()`, `pendingBackfills()`
and `pendingPieces()` and reports `confirmed()`, `surveySteps()`, `neighborChecks()` and `blockedSurveys()`.
Use `hasPendingPlacement(x, z)` for a specific chunk. In sliced mode only unowned items spawned during crater
writes are cleaned up, protecting items left between ticks.
Delayed writes preserve existing tile-entity blocks such as chests and machines. Decay never copies a tile
without its contents. If another container occupies the intended cube position, it remains in place and the
compass uses the actual final block. Ordinary blocks can still change while a piece is pending.
The optional `pendingMeteoriteSurveys` and `pendingMeteoriteBackfills` tags save terrain progress and the next
neighbor. The existing `pendingMeteoritePlacements` tag holds ordered batches, the next operation and the chunk RNG.
Turning the option off drains saved work at 4096 steps per tick. Finish pending work before downgrading.
Other generators, players, fluid ticks and the shared world RNG can interleave with partial structures in this mode.
Normal save/reload resumes at slice boundaries. World data and chunk files do not form an atomic crash journal.

## Item and Fluid Keys

Item and fluid types are represented by keys in AE2. The `AEKey` class is the base for all keys, whether they represent
items (`AEItemKey`) or fluids (`AEFluidKey`). Most AE2 interfaces are generic in that they accept any `AEKey`, whether
it represents a fluid, item, or addon-provided key type.

Keys do not have counts because they represent a type of resource. The amount is carried separately by storage,
crafting, transfer, and display APIs. For items, an `AEItemKey` consists of the `Item`, the 1.12.2 metadata/damage
value, the maximum stack size captured from the original stack, and optional NBT. For fluids, an `AEFluidKey` consists
of the `Fluid` and optional `FluidStack` tag data.

To represent a stack of some key, AE2 provides `GenericStack`. It consists of a key and an amount. It can be converted
from `ItemStack` or `FluidStack`, serialized to NBT, written to packets, and wrapped into an `ItemStack` for display
or filtering.

Each type of key is represented by an instance of `AEKeyType`, accessible via `AEKey.getType()`. It stores properties
common to all keys of a type, such as amount formatting, bytes per amount, operation amount, the packet reader, and
the NBT reader. New key families are registered through `AEKeyTypes.register`.

Key types that cannot be delivered as crafting CPU output should override
`AEKeyType.isCraftingCpuInsertable()` to return `false`. AE2 will then neither prefer the crafting CPU storage mount
for the type nor forward inserts to crafting CPUs. This is appropriate for resource families such as externally
produced energy that may be stored in a network but are not valid crafting results. It does not disable pattern
registration or crafting-plan calculation for the key type.

Keys can be saved to NBT using `toTagGeneric`, which also stores a reference to their type so that
`AEKey.fromTagGeneric` can restore the key without the caller knowing the exact key class. The same mechanism can be
used for packets with `AEKey.writeKey`, `AEKey.writeOptionalKey`, `AEKey.readKey`, and `AEKey.readOptionalKey`.

Use `dropSecondary()` and `getPrimaryKey()` for fuzzy matching and indexing scenarios where the primary resource type
matters more than NBT or other secondary data. For items in this branch, damage is also exposed through
`getFuzzySearchValue()` so 1.12.2 durability-based fuzzy filtering can work.

Example when your code only supports item keys:

```java
if (key instanceof AEItemKey itemKey) {
    ItemStack stack = itemKey.toStack();
    // [...]
}
```

Example when your code only supports fluid keys:

```java
if (key instanceof AEFluidKey fluidKey) {
    FluidStack stack = fluidKey.toStack(1000);
    // [...]
}
```

## Custom Key Type Machine Integration

Registering an `AEKeyType` makes AE2 able to serialize, store, display, and route that family of keys internally. It
does not automatically teach Forge item or fluid pipes, or another mod's custom capability, how to move that resource.
Addon resource types normally need the following registrations during mod initialization:

* `AEKeyTypes.register(...)` for the key family.
* `GenericSlotCapacities.register(...)` for interface and pattern provider slot limits.
* `ExternalStorageStrategy.register(...)` so AE2 storage buses and pattern providers can wrap external inventories as
  `MEStorage`.
* `GenericInternalInventoryAdapters.register(...)` so AE2's own generic inventories, such as the ME interface and
  pattern provider return inventory, can be exposed through the addon's Forge capability.
* Optional behavior strategies such as `StackImportStrategy`, `StackExportStrategy`, `PlacementStrategy`,
  `PickupStrategy`, and `ContainerItemStrategy` when the key type should work with buses, planes, or container items.

AE2 automatically applies registered `GenericInternalInventoryAdapters` to AE2-owned hosts that expose
`AECapabilities.GENERIC_INTERNAL_INV`. This includes AE2's ME interfaces, pattern providers, and other generic
inventory hosts in this branch. It does not automatically modify another mod's tile entities or parts. If your mod owns
the external machine or capability provider, your mod remains responsible for exposing its own Forge capability or AE2
storage wrapper there.

Minimal adapter shape:

```java
GenericInternalInventoryAdapters.register(MY_CAPABILITY, MyCapabilityHandler::new);

final class MyCapabilityHandler implements IMyCapability {
    private final GenericInternalInventory inv;

    MyCapabilityHandler(GenericInternalInventory inv) {
        this.inv = inv;
    }

    // Convert between your resource stack and your custom AEKey,
    // then call inv.insert(...), inv.extract(...), inv.getKey(...), and inv.getAmount(...).
}
```

## Custom Key Rendering

Registering an `AEKeyType` only teaches AE2 how to store, serialize, and route your keys. Every key family also needs
a client-side render handler, otherwise AE2 GUIs such as terminals and cell viewers cannot display it.

Register one handler per key type on the client during mod initialization:

```java
AEKeyRendering.register(MY_KEY_TYPE, MyKey.class, new MyKeyRenderHandler());
```

`AEKeyRenderHandler<T>` requires the following methods:

* `drawInGui(Minecraft, x, y, key)` draws the key into a 16x16 GUI area. Implementations must balance their matrix
  operations and restore GL state they change beyond the AE2 GUI baseline: blending enabled, depth and lighting
  disabled, and color set to white. Callers do not repair state changed through raw OpenGL calls.
* `drawOnBlockFace(key, scale, combinedLight, world)` draws the key onto a block face, used by previews such as
  formation planes.
* `getDisplayName(key)` returns the translated display name used by terminals and tooltips.
* `getTooltip(key)` is optional and defaults to the display name plus the owning mod id.

Duplicate registration for the same key type throws an exception. AE2 registers its own item and fluid handlers
built-in; addons only register handlers for their own key types.

## Custom Crafting Units

The crafting CPU cluster logic is extensible through custom crafting unit definitions in `ae2.api.crafting.cpu`. A
unit definition (`ICraftingUnitDefinition`) describes one CPU block type that participates in crafting clusters:

| Method                      | Purpose                                                                     |
|-----------------------------|-----------------------------------------------------------------------------|
| `id()`                      | Stable identifier used for registration, model lookup, and persistence.     |
| `storageBytes()`            | Storage bytes contributed by one block of this type to its cluster.         |
| `acceleratorThreads()`      | Co-processor threads contributed by one block of this type to its cluster.  |
| `getItemRepresentation()`   | Item used as the block's item representation.                               |
| `getVisualDefinition()`     | Client rendering contract: unformed/formed model, ring and light textures.  |
| `getFamilyId()`             | Family identifier that gates cluster compatibility between implementations.  |

Register definitions and upgrade rules during mod initialization, before models are baked. Definitions can be
registered at any point during loading; duplicate ids are rejected with an exception:

```java
CraftingUnitRegistry.getInstance().register(MY_UNIT_DEFINITION);
CraftingUnitTransformationRegistry.getInstance()
    .register(MY_UNIT_BLOCK, MY_UPGRADED_BLOCK, MY_UPGRADE_ITEM);
```

The transformation registry drives right-click upgrading of a base unit block into its upgraded form, and the item
returned when the upgrade is removed again. Units whose `getFamilyId()` differs do not form a single crafting
cluster together, so addon units can be mixed freely with each other but stay separate from AE2's own units unless
they deliberately share a family id.

The client-side formed model is provided through `ae2.api.client.crafting.ICraftingUnitClientRegistry` during client
setup:

```java
CraftingUnitClientRegistry.getInstance().registerModelProvider(MY_UNIT_ID, MY_MODEL_PROVIDER);
```

The registry singletons currently live in `ae2.core.registries` (`CraftingUnitRegistry`,
`CraftingUnitTransformationRegistry`, `CraftingUnitClientRegistry`); the interfaces in `ae2.api.crafting.cpu` and
`ae2.api.client.crafting` are the stable contracts.

## Grids and Nodes

AE2's core systems work by building grids from grid nodes that are created and owned by in-game objects such as tile
entities or parts. Grids are never created directly. They form and disband automatically by creating grid nodes, and
connecting or disconnecting them through world adjacency or explicit virtual links.

**NOTE:** Grids are purely a server-side concept. They do not exist on the client.

### Node Owners and Listeners

Every node is owned by an in-game object. An owner can be a tile entity, part, item-backed host, or another object
that needs to participate in the network. The owner does not need to implement a dedicated API interface. This makes it
possible to integrate existing game objects with AE2 without forcing all host classes into the same inheritance model.

The node uses a listener (`IGridNodeListener<T>`) to interact with its owner. Both owner and listener are passed
together to `GridHelper.createManagedNode(owner, listener)`. Keeping the listener separate allows a single listener
instance to be reused while still having type-safe access to the owner.

The listener is responsible for adapting node events back into host behavior. Typical actions include marking a tile
entity dirty when node data changes, refreshing client rendering when visible connections change, and updating block
state when power, channel, or grid boot state changes.

**Example:**

```java
class MyTileListener implements IGridNodeListener<MyTileEntity> {
    static final MyTileListener INSTANCE = new MyTileListener();

    @Override
    public void onSaveChanges(MyTileEntity nodeOwner, IGridNode node) {
        nodeOwner.markDirty();
    }

    @Override
    public void onStateChanged(MyTileEntity nodeOwner, IGridNode node, State state) {
        // For example: update block state, refresh rendering, or sync the tile to clients.
    }
}
```

```java
class MyTileEntity extends TileEntity {
    private final IManagedGridNode mainNode =
        GridHelper.createManagedNode(this, MyTileListener.INSTANCE);
}
```

### Managed Grid Nodes

`IManagedGridNode` simplifies the lifecycle of creating and destroying grid nodes, and also centralizes the node's
configuration. Managed grid nodes can be constructed on both logical sides. On the client side they will never expose a
server grid node; on the server side they become ready after `create(World, BlockPos)` succeeds.

Your game object should notify the managed node about the following events:

* When your game object loads from NBT data, call `loadFromNBT`. This has to occur before `create(World, BlockPos)`.
* Call `create(World, BlockPos)` when the owner is in-world and ready to make outgoing connections. For tile entities,
  use `GridHelper.onFirstTick` to defer creation until the tile is in a ticking chunk.
* When your game object saves to NBT data, call `saveToNBT`.
* Call `destroy` when your game object is invalidated, removed, or unloaded.

Managed nodes also configure network behavior. Use `setFlags` for grid flags, `setIdlePowerUsage` for passive power
drain, `setGridColor` to restrict adjacent color connections, `setVisualRepresentation` for UI display, and
`setOwningPlayer` or `setOwningPlayerId` for security ownership.

### In-World Nodes

The main type of grid node is the in-world grid node. It needs its `World` and `BlockPos` when created with
`IManagedGridNode.create(World, BlockPos)`. AE2 automatically attempts external connections with adjacent in-world
grid nodes.

In-world nodes can be selectively exposed on specific sides, or on all sides. The exposed sides can be changed after
node creation through `setExposedOnSides(...)`, and the change will trigger repathing. Use `setInWorldNode(false)` for
nodes that should be attached to a grid but hidden from normal world adjacency.

To expose the actual `IGridNode` to other systems, return `IManagedGridNode.getNode()` through an appropriate
capability or host interface, such as `IInWorldGridNodeHost`.

### Virtual Nodes

Virtual nodes do not automatically form connections with nearby world nodes. They allow addons to build ME network
topologies that are not represented by normal block adjacency.

Virtual links must be created explicitly with `GridHelper.createConnection(IGridNode, IGridNode)`. A single link can be
removed by destroying its corresponding node. Integrations that remove several links at once should call
`GridHelper.destroyConnections(Collection<? extends IGridConnection>)` instead. The batch method validates all entries
before mutation, deduplicates repeated connection identities, detaches both endpoints before callbacks, and reconciles
the resulting connected components once per component. It is synchronous and must be called on the server thread.

### Node Services

A node owner can add services to a node through `IManagedGridNode.addService(...)`. Services are represented by
interfaces extending `IGridNodeService`. They allow nodes to opt into additional grid-managed behavior.

Node services are often consumed by grid services. For example, the ticking service looks for `IGridTickable`, the
storage service looks for `IStorageProvider`, and the crafting service looks for crafting provider node services.
This model keeps optional behavior attached to the nodes that need it.

### Grid Services

Each grid provides several services to machines connected to the grid.

AE2 provides its default services through `GridServices`. Addons can register their own grid-wide services there as
well. Services can be retrieved by calling `IGrid#getService` with the service interface. For AE2's default services,
`IGrid` also offers convenience methods such as `getStorageService()` and `getCraftingService()`.

#### Energy

**Service Interface:** `IEnergyService`  
**Convenience Getter:** `IGrid.getEnergyService()`

This service allows energy to be extracted from and injected into the grid's energy storage, including energy cells,
the grid's internal storage, and other grid-connected energy providers.

Energy providers implement `IAEPowerStorage`. `injectAEPower(...)` must return a finite, non-negative remainder no
greater than the requested amount; simulation must not mutate storage or emit events. Providers should override
`getExtractableAEPower(double)` and `getReceivableAEPower(double)` when they can calculate these values directly;
the defaults use simulation. Both queries must be side-effect free and return finite, non-negative values bounded by
their argument. Changes made outside an energy-service operation must post
`GridPowerStorageChanged(ChangeType.VALUES_CHANGED)`. Routing or capacity changes use
`ChangeType.ROUTING_CHANGED`. These callbacks are synchronous on the owning grid's server thread.

The energy service caches primitive contributions per registered provider and refreshes only the provider named by a
value-change event. Providers that report invalid values are isolated for that refresh and contribute zero until a
later valid change event; an invalid provider must not disable unrelated energy providers. The removed
`PowerStorageSnapshotBuilder` API must not be implemented by addons.

#### Ticking

**Service Interface:** `ITickManager`  
**Convenience Getter:** `IGrid.getTickManager()`

AE2 offers its grid-connected machines an advanced ticking system with the following features:

* Ticking without being a tickable tile entity
* Variable tick rates
* Putting devices to sleep if they run out of work
* Waking sleeping devices in reaction to some event, such as neighbor changes or new work becoming available

The grid's `ITickManager` service handles the per-grid aspects of this ticking system. It offers an API to manage the
sleep and wake status of grid nodes.

`ae2.api.networking.ticking.TickSnapshot` exposes the mutable timing totals used by the tick manager. Its
`cpuMax()` value is maintained lazily after removals or reductions, so reading it may perform a scan of the current
node timing entries. `reset()` clears all node and category timing data.

To participate in the ticking system, your grid node must provide the `IGridTickable` node service. The
`ITickManager` reacts to the presence of this service when your grid node joins the grid. `IGridTickable` returns a
`TickingRequest` to describe desired responsiveness, then returns `TickRateModulation` from each tick to speed up,
slow down, sleep, or keep the current rate.

#### Storage

**Service Interface:** `ae2.api.networking.storage.IStorageService`  
**Convenience Getter:** `IGrid.getStorageService()`

Storage in grids is organized as mounted `MEStorageMonitor` inventories. The storage service exposes the unified grid
inventory as an `MEStorageMonitor` through `getInventory()`, provides its shared aggregate `KeyCounter` through
`getCachedInventory()`, and manages `IStorageProvider` mounts from nodes and global providers.

`MEStorage.getEstimatedStackCount()` is an optional capacity hint for `getAvailableStacks()`. Return a cheap
estimate of the distinct primary keys, or zero when unknown. Do not refresh the inventory to compute it.
The hint only sizes the new `KeyCounter`; enumeration must still return all visible stacks.

The aggregate cache is built by enumerating all mounts on its first access. Later content changes update it
synchronously through signed `MEStorageChangeListener.onStackChange(...)` deltas. A full enumeration is only performed
again after the mount structure changes or a monitor calls `onListUpdate()`. The returned `KeyCounter` is shared and
must not be modified.

Consumers of `getInventory()` may register their own `MEStorageChangeListener`, enumerate once, and then apply the
synchronous signed deltas they receive. Positive deltas add to the amount of a key and negative deltas remove from it.
`onListUpdate()` means that an exact delta cannot describe a structural change and requests one new enumeration; it
must not replace `onStackChange(...)` for an ordinary content change.

Storage watcher nodes may additionally override
`IStorageWatcherNode.onStackChange(AEKey, long, long)` to receive both the new and previous absolute network amount.
The two-amount overload has a default implementation that delegates to the original callback, so existing watcher
implementations remain source-compatible. Both amounts are non-negative and describe the same synchronous update.

For large stable inventories, an implementation may also implement `ae2.api.inventories.VersionedInternalInventory`.
Its `getContentsVersion()` must be a monotonically increasing, side-effect-free value. The version must change for
every visible slot-content, count, NBT, or visibility change, including changes made through another facade;
simulation must not change it. Consumers may skip slot enumeration when the inventory identity, size, and version are
unchanged. The interface describes lifecycle ordering only and does not make inventory access thread-safe.

Node-backed storage should implement `IStorageProvider` as a node service. When the node joins or leaves a grid, the
storage service will mount or unmount it automatically by calling `mountInventories(...)`. Global storage providers
can be added with `IStorageService.addGlobalStorageProvider(...)` when the storage is provided by a grid service rather
than by an individual node.

`IStorageMounts.mount(...)` accepts only `MEStorageMonitor`. Every network-mounted inventory must synchronously report
each visible content change exactly once as a signed delta on the registering server thread. Network mounts that only
implement `MEStorage` are not supported. If a mount cannot express a structural change as exact deltas, it must call
`onListUpdate()` so the network performs one new authoritative enumeration.

When a storage provider needs to remove, add, or rebuild its mounts due to an external event or config change, call
`IStorageProvider.requestUpdate(managedNode)` for node providers, or `refreshGlobalStorageProvider(...)` for global
providers.

`StorageCell` extends `MEStorageMonitor`. Custom cells returned by an `ICellHandler` therefore have the same synchronous
signed-delta obligation as any other network mount. A `MODULATE` insertion or extraction must report the actual visible
amount added or removed exactly once; a `SIMULATE` operation must not report a change. Listener removal must stop all
later callbacks, and monitors must validate the registration token before dispatching.

External item or fluid handlers may additionally implement `ExternalStorageMonitor`. A storage bus then enumerates
that handler once while it is mounted and consumes exact signed deltas instead of polling it. The handler receives the
active `StorageFilter` when a listener is registered and must synchronously report every later content change on the
registering server thread. Structural changes that cannot be expressed as deltas use `onListUpdate()` and trigger one
new enumeration. This is an optional optimization only for adjacent Forge item or fluid handlers; handlers that do not
implement it continue to use the storage bus's adaptive periodic scan.

Network terminal hosts may override `ITerminalHost.getGridStorageService()` when they display the complete inventory of
one grid. Terminal containers use the returned service identity to subscribe to the shared network monitor instead of
enumerating the same grid independently on every tick. Local terminals such as portable cells and ME chests must keep
the default `null`; reconnectable hosts must return `null` while disconnected and their current service after
reconnecting.

#### Auto-Crafting

**Service Interface:** `ICraftingService`  
**Convenience Getter:** `IGrid.getCraftingService()`

This service provides access to craftable patterns, crafting CPUs, job calculation, job simulation, job submission,
and active-request tracking. Craftable keys are queried through this service rather than being reported as ordinary
stored network contents.

`ICraftingProvider` registration is lazy: registering or refreshing a provider records its reference without reading
patterns until a consumer first requests the crafting index or starts a calculation. Provider content and priority
snapshots are read synchronously on the server thread and must be complete, non-null snapshots. After initialization,
call `ICraftingProvider.requestUpdate(...)` for pattern, priority, or availability changes. Temporary grid booting must
not be used to remove an otherwise valid provider.

`getCraftablesVersion()` returns a monotonic revision that changes whenever the craftable resource set may have
changed. Consumers can retain the last observed revision and avoid calling `getCraftables(...)` again while it remains
unchanged. The value describes craftable-provider structure only; it is not a replacement for storage monitor changes.

##### Grouping CPUs in the Crafting Status List

A crafting CPU can declare that it belongs to a group, which keeps it adjacent to the other members of that group in
the crafting status CPU list. This is meant for machines that expose several CPUs backed by one physical multi-block,
so those CPUs stay visually together instead of scattering across the list.

Override `getCpuListGroup()` on the CPU and return a `CraftingCpuGroup`:

```java
@Override
public CraftingCpuGroup getCpuListGroup() {
    return new CraftingCpuGroup(this.groupId, this.memberOrdinal);
}
```

The `groupId` must be unique per group instance rather than per machine type, so two separate multi-blocks of the same
kind form two separate groups. `memberOrdinal` orders members within the group; equal ordinals keep the order the
active sort mode produced.

Grouping is applied after sorting on both the server and the client, so it is orthogonal to the player's sort mode:
the group as a whole takes the list position of whichever member sorts first, and grouping never reorders the list
beyond making each group contiguous. Returning `null`, the default, leaves a CPU ungrouped.

Group members can also be told apart visually by overriding `getUnfocusedCpuListBackgroundIcon()` and
`getFocusedCpuListBackgroundIcon()` to return icons registered through `Icon.register(...)`. Row background icons must
be registered and exactly 67x22 pixels.

#### Merged Pattern Push

Crafting providers can opt a pattern into a merged push path through
`ICraftingProvider.canMergePatternPush(IPatternDetails)`. This method only decides whether the CPU may use the special
batch path. If it returns `false`, the CPU must use the normal one-pattern dispatch attempt and must not call
`getMaxPatternPushMultiplier(...)`.

When `canMergePatternPush(...)` returns `true`, the CPU calls
`ICraftingProvider.getMaxPatternPushMultiplier(IPatternDetails, int maxMultiplier)`. Implementations must return a
value from `0` to `maxMultiplier`. Returning `0` means this provider is currently unavailable for that pattern in this
pass: the CPU will not extract inputs, will not spend energy, and will not fall back to a single-pattern push for that
provider during that pass.

Pushing `N` merged copies is equivalent to `N` consecutive successful one-pattern pushes for inputs, expected outputs,
and crafting CPU operation cost. Addon providers that cannot guarantee this equivalence should return `false` from
`canMergePatternPush(...)`.

Pattern providers that dispatch into adjacent machines may use
`ae2.api.implementations.blockentities.IPatternProviderBatchTarget` on the adjacent crafting machine to ask for a
direction-specific maximum receive count. Its `inputs` describe **one copy**. A probe must leave the machine unchanged.
The CPU can reduce the count to match its inventory, energy or operation budget, or abandon the attempt. A machine
without the batch interface can still receive one copy through `ICraftingMachine.pushPattern`.

The input counters passed to `pushPattern` contain **the entire batch**. Returning `false` means no resources were
accepted. The CPU can then reclaim all inputs without spending energy or recording expected outputs. After any
successful insertion the provider owns the whole batch and returns `true`. It keeps any unaccepted amounts, including
ingredients that were completely refused, and retries them on grid ticks. The CPU accounts for the batch once.

The built-in provider chooses all destinations before writing. It simulates shared slots and tanks together and
can route different key types to different faces in split mode. Each direct face and each P2P output has its own
queue. An unfinished delivery prevents new batches only on that destination. Other destinations remain available
for round-robin dispatch, subject to blocking mode and the provider's redstone and result locks. A split batch
requires an available destination for every ingredient type before the first write.

Retries stay on the original face. P2P retries also require the original input connection, frequency, output
dimension, position and face. A disconnected output keeps its queue. A retry never advances round-robin selection
or charges the CPU again. Reloading the world or cancelling a CPU job does not reclaim the queued inputs.

If an older save contains a tunnel delivery without a known output, the provider keeps the items when it detects
the ambiguous route. Breaking the provider recovers those inputs without sending them to a different machine.

#### Pattern Containers and Assembler Patterns

Pattern access terminal providers expose their pattern inventory through the public
`ae2.helpers.patternprovider.PatternContainer` type. The method `PatternContainer.isAssemblerPatternContainer()` is a
type boundary, not just a UI hint. Containers returning `true` accept and expose only assembler patterns. Containers
returning `false` accept and expose only non-assembler patterns. AE2 uses this boundary when collecting provider
inventories for the pattern access terminal, inserting patterns through the terminal, quick-moving patterns, checking
duplicate patterns, and publishing patterns to the crafting service.

Assembler patterns implement `ae2.api.crafting.IAssemblerPattern` and run inside machines such as the molecular
assembler. `canSubstitute()` allows recipe-compatible item alternatives, including variants declared by Forge ore
ingredients. The planner uses compatible stock first and crafts the shortfall. The complete grid must still produce
the encoded output.

The last argument of `PatternDetailsHelper.encodeCraftingPattern` enables direct fluid inputs. When draining a filled
container leaves exactly the empty item returned by the recipe, AE2 encodes the fluid key and amount in that slot.
Supply the fluid shown by `getInputs()` or `AECraftingPattern.getSparseInputs()`. The assembler consumes only that
fluid and returns no empty container. A recipe that consumes the vessel still requires the item.
`AECraftingPattern.getRecipeInputs()` preserves the editable item grid and `isFluidInputEnabled()` reports the editor
setting. `canSubstituteFluids()` describes a choice at execution time and returns `false` for AE2 crafting patterns.

This distinction matters for addon providers: ordinary pattern providers can assume non-assembler pattern inputs are
fixed keys and fixed key types when dispatching materials. If an addon pattern can substitute inputs, use an assembler
pattern implementation and expose it through an assembler pattern container.

#### Read-Only Pattern Containers

A pattern container can opt out of player edits by overriding `PatternContainer.isReadOnly()` and returning `true`:

```java
@Override
public boolean isReadOnly() {
    return true;
}
```

Use it for machines whose pattern inventory is generated, computed, or otherwise not player-owned, such as a provider
backed by an external machine's own recipe list. Such a container keeps its normal visibility, sorting, naming, and
grouping behavior, but every terminal treats its slots as read-only:

* Patterns cannot be inserted, extracted, swapped, or shift-clicked out of its slots in the pattern access terminal.
* Quick-moving a pattern into it is refused.
* Moving a whole region of patterns into it (`MOVE_REGION`) is refused as well.
* Uploading an encoded pattern into it from the pattern encoding terminal is refused.

All enforcement is server-side, so a modified client cannot bypass it. The flag is also sent to the client so the
pattern access terminal disables slot interaction and omits read-only providers as quick-move targets, which keeps the
GUI from offering actions the server would refuse.

When the pattern inventory is empty, the read-only container will not display. A container that is read-only and whose
`getTerminalPatternInventory()` holds no patterns is hidden from the pattern access terminal in every display mode,
including `ALL`. This keeps a machine with no generated patterns out of the terminal instead of showing an empty
provider. Instances that do have patterns are listed as usual, so this narrows visibility rather than hiding the
provider type outright. The provider must still be discoverable as an active provider on its grid for the terminal to
see it at all.

### Forced Start for Missing Crafting Ingredients

Crafting calculation can now produce submit-capable plans even when some ingredients are missing. This is primarily
used by the player crafting confirmation flow, and it is also available to automation through explicit opt-in.

`ICraftingPlan.missingItems()` always reports the missing ingredient totals for the calculated plan. A plan carrying
missing items can still be submit-capable. In that case, `ICraftingPlan.simulation()` remains `false`, and the missing
items are converted into CPU `waitingFor` requests once the job starts.

Use `CalculationStrategy.REPORT_MISSING_ITEMS` when you want the full requested amount to be planned, including the
missing branch. Use `CalculationStrategy.CRAFT_LESS` when you want AE2 to reduce the requested amount to what can be
crafted immediately.

`ICraftingService` exposes an overload for explicit forced submission:

```java
ICraftingSubmitResult submitJob(
    ICraftingPlan job,
    @Nullable ICraftingRequester requestingMachine,
    @Nullable ICraftingCPU target,
    boolean prioritizePower,
    IActionSource src,
    boolean forceStart);
```

When `forceStart` is `true`, a submit-capable plan with missing ingredients may be submitted. The crafting CPU will
extract all currently available inputs, place only the remaining missing amounts into its waiting list, and continue
when those items later arrive through normal crafting or external insertion.

The older `submitJob(...)` signature remains conservative and behaves as `forceStart = false`.

Automation can opt in by implementing `ae2.api.networking.crafting.ICraftingForceStartRequester`, which is a direct
extension of `ICraftingRequester`:

```java
public interface ICraftingForceStartRequester extends ICraftingRequester {
    boolean canForceStartCrafting(ICraftingPlan plan);
}
```

`MultiCraftingTracker` checks this interface after calculation completes. If the requester returns `true`, it forwards
`forceStart = true` to `ICraftingService.submitJob(...)`. Requesters that do not implement the interface, or return
`false`, keep the conservative behavior.

Current built-in automated requesters that implement this contract:

* `ae2.helpers.InterfaceLogic`
* `ae2.parts.automation.ExportBusPart`

Both use the installed AE2 crafting card upgrade to decide whether forced start is allowed. The requester only opts in
when it has a crafting card with its force-start mode enabled. This keeps normal automation conservative while still
allowing explicit machine-driven forced crafting.

#### Pathing

**Service Interface:** `IPathingService`  
**Convenience Getter:** `IGrid.getPathingService()`

This service provides channel and controller/pathing state for the grid. Nodes can use it to inspect whether the grid
is booting and whether channel requirements are currently satisfied.

The current channel allocation mode is returned by `IPathingService.channelMode()`.

#### Spatial I/O

**Service Interface:** `ISpatialService`  
**Convenience Getter:** `IGrid.getSpatialService()`

This service provides information about the currently defined spatial region, including bounds, validity, world, and
required power.

##### Optional spatial transaction host

Install `ae2.api.networking.spatial.SpatialStorageTransactions.Handler` before loading managed dimensions.
AE2 keeps its synchronous path in worlds with no handler. A managed port accepts built-in storage cells only.
It posts `GridSpatialEvent` once before submission and locks both slots while an operation is pending.
The host resolves an existing plot or reserves a fixed ID and origin before accepting the operation. Region bounds
include the pylons. The source interior extends from `min + 1` through `max - 1`, inclusive.

1. Journal `Operation.write()` under its UUID and fence the identified port, its input slot, both regions, and the
   plot. Background preparation takes detached data. Recovery resolves the journal before exposing affected chunks.
   `SpatialStorageTransactions.loadedPort` can rebind a ready port on the owner thread without loading its chunk.
2. On the final owner-thread fence, call `Port.prepareCommit(Operation)`. The port checks identity, slot revision
   and contents, owner, region and supply. A successful result contains complete tile NBT before and after the
   fixed slot `0` to slot `1` transfer, plus `Commit.power()`, a serializable debit using AE's storage routing order.
   Keep the same fence through publication and the live receipt. If anything changes, discard the prepared images
   and revalidate before publishing.
3. Use `SpatialEnergyStorage.matches` for fresh energy before-images, and `matchesApplied` when replay may have
   already installed the after-image. `patch` calculates the detached energy after-image. Include it, the two
   regions, the port and the plot row in the same durable transaction. Pin the source tile instance for old saves
   where its first transaction marker has not yet been written. After successful durability, install all live
   energy images with `apply`, then call `publish` to refresh routing. Never debit the grid again during replay.
4. Publish the exact plot row with `SpatialStoragePlotManager.applyCommittedPlot`, then deliver
   `Port.finish(operation, COMMITTED)` while on the owner thread. A negative decision certifies that none of the
   writes were committed. The host retains receipts until the port acknowledges them and keeps retired plot IDs
   from being reused. Administrative free/reset goes through `Handler.submitFree`.

The managed power adapter supports ordinary and dense energy cells and ME controllers. Creative or debug supply
produces an empty debit. If normal routing would draw from the grid's shared node buffer, a third-party provider
without a fixed supported address, or a store inside a swap or frame footprint, the operation cannot be prepared.
The live installer refreshes balances and routing. Transactional debits do not contribute to the rolling
extraction-rate statistic.

For publication that spans ticks, acquire `Port.tryAcquire(operation, commit)` and then call
`SpatialEnergyStorage.tryAcquire(world, change)` for each source in plan order on the owner thread. Check the port
and fresh energy before-images before committing. After durability, apply all energy leases, publish them, and
finish the port lease. The output remains locked until the port lease is closed. Release leases in reverse order
on success or failure. They protect local state and do not keep worlds or chunks loaded. The host still protects
the exact instances, owns recovery, and uses the recorded images on replay.

Use `BlockEntityMoveStrategies.capture(MoveId, TileEntity)` on a complete, pinned tile index and
`BlockEntityMoveStrategies.relocate(CapturedMove)` on detached NBT. Each move ID includes the operation UUID and both
directional endpoints. An unregistered or legacy-only mover, including the spatial anchor, blocks the managed swap
when its tile is present. Transactional movers opt in through `ITransactionalBlockEntityMoveStrategy` and supply
repeatable, side-effect-free relocation. A host must account for frame writes, scheduled ticks, entities and
notifications in its transaction or refuse the operation when it cannot account for them.

`BlockEntityMoveStrategies.tryAcquireNative(UUID, TileEntity)` reserves an audited built-in tile on its owner
thread. Recheck the source snapshot using the same operation ID after acquiring it. A private destination can
also be reserved after loading its NBT and setting its server world and position. Ordinary and cached inventory
and fluid handlers reject transfers during the lease. Reads return detached data. Call `retire()` on the source
after removing that exact instance from the tile index, then close the lease. Closing a destination or an aborted
source lease restores access. A retired instance stays disabled. The host owns chunk protection and publication.

## Adding New Upgrades or Making Upgradable Machines

Relevant APIs:

* `ae2.api.upgrades.Upgrades` for managing upgrade cards and associating them with machines
* `ae2.api.upgrades.UpgradeInventories` for creating upgrade inventories for use in upgradable machines or items
* `ae2.api.upgrades.IUpgradeInventory` for querying and iterating installed upgrades

### Custom Upgrade Cards

Each upgrade is uniquely identified by a registered item, called the upgrade card. To create a custom upgrade card
that behaves like AE2's own upgrade cards, use `Upgrades.createUpgradeCardItem()` to create an item for your card.
Register that item normally and provide its model and translation key.

AE2 handles the supported-machine tooltip and right-click insertion behavior for upgrade card items created this way.
Use `Upgrades.isUpgradeCardItem(...)` when you need to identify upgrade cards.

### Associating Upgrade Cards with Machines

For both cases where your addon adds a custom machine or a custom upgrade card, associate possible upgrades with
potential machines. `Upgrades.add(upgradeCard, upgradableObject, maxSupported)` links an upgrade card item with an
upgradable item, part item, or block item.

If several machines are treated equally for tooltip display, pass a translation key to the `tooltipGroup` parameter
through `Upgrades.add(upgradeCard, upgradableObject, maxSupported, tooltipGroup)`. When displaying the tooltip for an
upgrade card, all supported machines with the same `tooltipGroup` are merged into a single translated line. AE2 uses
this for related block/part forms and related item/fluid variants.

### Physical Upgrade Slots

The maximum number of copies of a card accepted by `Upgrades.add(...)` is independent from the number of physical
slots on a machine. A machine may deliberately expose fewer slots than the sum of all supported card maxima, requiring
the player to choose between compatible upgrades.

Addons can contribute physical slots to an existing machine with `Upgrades.addUpgradeSlots(...)`:

```java
ResourceLocation id = new ResourceLocation("examplemod", "high_voltage_slot");

Upgrades.add(HIGH_VOLTAGE_CARD, MY_MACHINE_ITEM, 1);
Upgrades.addUpgradeSlots(MY_MACHINE_ITEM, id, 1);
```

The contribution id is unique per machine item. Reusing an id, supplying a non-positive slot count, or registering
after the machine's upgrade-slot count has first been resolved throws an exception. Distinct addon ids are additive.
This makes a feature that adds a card and a slot explicit while retaining the machine author's base capacity and
upgrade trade-offs.

`UpgradeInventories.forMachine(machine, baseSlots, callback)` automatically includes registered contributions.
Custom machine inventories should call `UpgradeInventories.getMachineUpgradeSlots(machine, baseSlots)` exactly once
when constructing their inventory. Both methods freeze further slot contributions for that machine, so register them
during mod initialization before any instance of the machine can be created.

### Making Custom Machines or Items Upgradable

Use `UpgradeInventories` to create inventories for storing upgrade cards. These inventories use the provided machine
or item identity to decide which upgrade cards are accepted, and they prevent incompatible cards from being inserted.

They also offer convenience methods through `IUpgradeInventory` to quickly check if an upgrade is present, count how
many upgrades of a type are installed, and iterate over installed cards.

For the machine version created by `UpgradeInventories.forMachine`, save the inventory from the change callback. For
the item version created by `UpgradeInventories.forItem`, the upgrade inventory writes changes directly into the
provided `ItemStack` NBT. The item variant also accepts an optional change callback.

## Extending Built-In Grid Logic

`GridLogicExtensions` lets addons attach independent runtime behavior to supported AE2 grid logic without mixins,
access transformers, or references to private fields. The current built-in integration points are ME interfaces and
pattern providers, for both their block and part forms.

Register a factory for each machine item during mod initialization:

```java
ResourceLocation id = new ResourceLocation("examplemod", "network_monitor");
GridLogicExtensions.register(MY_MACHINE_ITEM, id, MyLogicExtension::new);
```

Registration ids are unique per machine item. Registrations for a machine are frozen when its first logic instance is
created; duplicate or late registrations throw an exception so a world cannot contain machines with different
extension sets.

The factory receives a `GridLogicContext`, which exposes the machine item, owning block entity or part, host tile,
managed grid node, action source, upgrade inventory, and a current snapshot of target sides. The host tile is the
containing `TileEntity`; for a part, the owner returned by `getOwner()` is the part while the host tile is normally the
cable bus tile. The host tile can be `null` while AE2 constructs a placement preview, so extensions must not require
it during factory construction or `initialize(...)`.

Implement `GridLogicExtension` for lifecycle callbacks:

```java
final class MyLogicExtension implements GridLogicExtension {
    private final GridLogicContext context;

    MyLogicExtension(GridLogicContext context) {
        this.context = context;
    }

    @Override
    public void initialize(GridLogicContext context) {
        context.getManagedNode().addService(IMyNodeService.class, new MyNodeService(context));
    }

    @Override
    public void onUpgradesChanged() {
        // Reconfigure behavior after AE2 has processed the upgrade change.
    }

    @Override
    public void onNeighborChanged(EnumFacing side) {
        // Invalidate state associated with this adjacent side.
    }
}
```

Factories create all extensions first. AE2 then calls `initialize(...)` after the complete extension list is attached
to the owning logic, so initialization can safely cause follow-up logic activity. `onUpgradesChanged()` is dispatched
after AE2's native upgrade handling. Neighbor callbacks are dispatched server-side for immediately adjacent block
changes; an extension should use `context.getTargetSides()` when it only handles current output sides, because a
pattern provider's selected side can change at runtime.

## Machine Settings

Machine-facing settings are modeled by `Setting<T>` constants in `ae2.api.config.Settings`, one per configurable
behavior (`REDSTONE_CONTROLLED`, `SORT_DIRECTION`, `PATTERN_AUTO_FILL`, and so on). The enum-backed option lists such
as `RedstoneMode` or `YesNo` also live in `ae2.api.config`.

Host machines expose their settings through `IConfigManager`, reachable from any object implementing
`ae2.api.util.IConfigurableObject`:

```java
public class MyMachine implements IConfigurableObject {
    private final IConfigManager configManager = IConfigManager.builder(this::onSettingChanged)
        .registerSetting(Settings.REDSTONE_CONTROLLED, RedstoneMode.HIGH_SIGNAL)
        .build();

    @Override
    public IConfigManager getConfigManager() {
        return this.configManager;
    }

    private void onSettingChanged(IConfigManager manager, Setting<?> setting) {
        // React to setting changes, mark the machine dirty, refresh the GUI, etc.
    }
}
```

`getSetting(...)` and `putSetting(...)` read and write individual values, `getSettings()` and `hasSetting(...)`
enumerate what the machine supports, and `writeToNBT(...)`/`readFromNBT(...)` persist the current values. Registering
an unregistered setting on a manager throws `UnsupportedSettingException`. Item-backed hosts such as portable and
wireless terminals build their manager with `IConfigManager.builder(ItemStack)`, which persists settings into the
item's NBT automatically.

## Wireless Terminals

Wireless terminals are registered through `AddWirelessTerminalEvent`. Register your handler during mod loading, before
AE2 finishes wireless terminal registration. Registration is frozen after AE2 runs the event; duplicate ids, missing
fields, invalid upgrade slot counts, and registrations after the event fail with an exception.

| Class                                                             | Purpose                                                                 |
|-------------------------------------------------------------------|-------------------------------------------------------------------------|
| `ae2.api.implementations.items.AddWirelessTerminalEvent`       | Registers terminal definitions during AE2 initialization.                |
| `ae2.api.implementations.items.WirelessTerminalDefinition`     | Read-only terminal definition used by hotkeys, universal terminals, and GUIs. |
| `ae2.api.implementations.items.WirelessTerminalDefinitionBuilder` | Builder for registering a wireless terminal definition.                  |
| `ae2.api.implementations.items.WirelessTerminalApi`            | Lookup helpers and universal terminal helpers.                           |
| `ae2.api.implementations.items.WirelessTerminalUpgradeHelper`  | Registers upgrade cards against all registered wireless terminals.       |

Definitions contain a unique id, the terminal item, an icon factory, a GUI opener, a host factory, a container
factory, a screen factory, a hotkey name, and the number of upgrade slots supported by that terminal. Terminal items
should extend `WirelessTerminalItem`. The container factory creates the server-side container for the terminal, and
the screen factory creates the client screen; this keeps external wireless terminals from having to reserve or depend
on an AE2 `GuiKey`. A builder overload that omits the GUI opener falls back to AE2's standard item-based opener.

`WirelessTerminalItem` subclasses can override `getTerminalSwitchButtonStyle()` and `getTerminalSwitchButtonIcon()`.
The wireless universal terminal uses these client-side hooks for the toolbar button and each terminal in the selector.
Return an `ae2.client.gui.Icon` for `TerminalSwitchButtonStyle.ICON`, an `AEKey` for `AEKEY`, or a
`WirelessTerminalIconRenderer` for `CUSTOM`. Non-item keys require a registered GUI renderer. The custom callback
draws from the top left of the icon area and receives Minecraft, the dimensions, partial ticks, and the hover and
enabled states. The default style is `AEKEY` and uses the terminal's registered item icon.

Example registration:

```java
AddWirelessTerminalEvent.register(event -> event.builder(
        "example",
        MY_WIRELESS_TERMINAL,
        (stackItem, terminalItem, player, locator, returnToMainContainer) -> {
            // Return your WirelessTerminalGuiHost implementation.
            return new MyWirelessTerminalGuiHost(stackItem, terminalItem, player, locator, returnToMainContainer);
        },
        (definition, inventory, host) -> new MyWirelessTerminalContainer(definition, inventory, host),
        (definition, container, inventory) -> new MyWirelessTerminalScreen(container, inventory),
        terminal -> new ItemStack(terminal))
    .hotkeyName("wireless_example_terminal")
    .upgradeSlots(2)
    .addTerminal());
```

Use `noUpgrades()` for terminals that do not accept upgrade cards. `upgradeCount(int)` is an alias for
`upgradeSlots(int)`.

`WirelessTerminalApi.wirelessTerminals()`, `ofId(...)`, `ofItem(...)`, and `ofStack(...)` expose the registered
definitions. `makeUniversalTerminal(...)`, `mergeUniversalTerminal(...)`, and `selectTerminal(...)` are helper methods
for working with the wireless universal terminal. Missing or unregistered terminal definitions are ignored by the
universal terminal selection UI and hotkey lookup.

To make an upgrade card available to every registered wireless terminal, call
`WirelessTerminalUpgradeHelper.addUpgradeToAllTerminals(upgradeCard, maxSupported)`. Pass `0` as `maxSupported` to use
each terminal definition's own upgrade slot count. The wireless universal terminal receives the combined supported
count for registered terminals.

### Pattern Access Terminal Quick Move Targets

The pattern access terminal can quick-move crafting patterns into compatible pattern providers.

For crafting patterns, compatibility is declared through
`ae2.api.implementations.items.ICraftingPatternQuickMoveHost`.

Implement this marker interface on either:

* an item, if the pattern provider group icon is a normal item
* a block, if the pattern provider group icon is represented by an `ItemBlock`

When AE2 evaluates a pattern provider group for crafting-pattern quick move, it first checks whether the group's icon
item implements `ICraftingPatternQuickMoveHost`. If not, and the icon item is an `ItemBlock`, it checks whether the
backing block implements the same interface.

This allows addons to opt custom machines into the pattern access terminal's crafting-pattern quick-move behavior
without hard-coding specific AE2 block ids.

## Pattern Starmap Dispatcher Encoders

Register an `ae2.api.starmap.StarmapEncoder` during common initialization on both client and server. Share its stable
ID with the client panel. The following example uses an addon's `CrystalEncoder` and `CrystalPanel` classes.

```java
// Common initialization. CrystalEncoder.id() returns CrystalEncoder.TYPE (example:crystal).
StarmapEncoders.register(new CrystalEncoder());

// Client initialization. CrystalEncoder.icon() returns ClientIcons.CRYSTAL on the client.
ClientIcons.CRYSTAL = Icon.register(CrystalEncoder.TYPE);
StarmapClientEditors.register(CrystalEncoder.TYPE, CrystalPanel::new);
```

Keep the icon and panel classes in client code and annotate the encoder's `icon()` override with `@SideOnly(Side.CLIENT)`.
The mode button and its right-click selector both display the single
`ae2.client.gui.Icon` returned by `icon()`. For this example, ship `assets/example/textures/guis/icons/crystal.png`
and the language key `starmap.encoder.example.crystal`. Left-click cycles through registration order.

- **Reading and writing.** `open(IPatternDetails)` returns a `StarmapPatternForm` for supported definitions and
  `null` for other types. Preserve selected inputs, output order, quantities and encoder-specific NBT options.
  `outputs().get(0)` is the primary output. In `encode(World, form)`, validate the submitted slots, amounts and
  options against the world's recipe rules. The client also calls `encode` to build the preview, so keep it free of
  inventory or world mutations. Return `ItemStack.EMPTY` on failure. A successful result must decode to
  a pattern whose definition matches the item and which this encoder can reopen.
- **JEI import.** Implement `importRecipe(category, recipeId, inputs, outputs)` to convert a supported category into a
  form with your encoder ID. Each slot carries ordered ingredient alternatives. The recipe ID can be null.
  Return `null` to let another adapter handle the recipe. JEI also probes for availability, so keep this method free
  of side effects.
- **Client panel.** Register a factory through `ae2.api.client.starmap.StarmapClientEditors`. A
  `StarmapEditorPanel` receives coordinates relative to its embedded area. Read `context.form()` and apply edits with
  `context.setForm(...)` when writable. Expose ingredients for recipe lookup via `ingredientAt`, and implement
  `ghostAreas` and `placeGhost` for virtual slot drops. Keep focus and transient widget state in the panel instance.
- **Provider and inventory actions.** `accepts(target, pattern)` specifies compatible providers. The dispatcher owns
  confirmation, upload and physical pattern extraction. The server checks the live targets and read-only state and
  consumes ME blank patterns when creating physical copies.

## Client Integration APIs

The following extension points integrate addon features into AE2 terminal GUIs. They are client-only: register them
from client setup, and never call them on a dedicated server.

### Pattern Import Priorities

When a recipe is imported from HEI/JEI into a pattern encoding terminal, every ingredient slot can contain several
candidate variants. `ae2.api.client.PatternImportPriorities.register(priority)` registers `PatternImportPriority`
implementations that decide which candidate is written into the terminal.

Implementations provide a stable id, a display name, optional tooltip lines, and a `matches(context, candidate)`
check. Priorities are evaluated in the player-configured order and the first matching implementation selects the
candidate. The `PatternImportPriorityContext` exposes the active terminal container, the client repo view, the HEI
bookmark snapshot, and convenience checks such as `isBookmarked(...)`, `isCraftable(...)`, and `isStored(...)`. AE2
ships built-in priorities for HEI bookmarks, craftables, and stored items; players reorder all priorities in the
pattern import priority settings screen.

### Terminal Settings Pages

`ae2.api.client.terminalsettings.TerminalSettingsPages.register(provider)` adds pages to the terminal settings GUI
without touching the host toolbar. The provider supplies a stable id, a toolbar icon, a localized title, and a
`isVisible(context)` check, and creates one `TerminalSettingsPage` per GUI instance. The page receives lifecycle
callbacks (`init`, `update`, `drawBackground`, `drawForeground`, `keyTyped`, `onClosed`) and builds its controls
through the context, which exposes checkbox, text field, button, and label factories. The host owns layout, toolbar
buttons, and page selection.

### Pattern Provider Toolbar Event

`ae2.api.client.PatternProviderGuiInitEvent` is posted on the Forge event bus after a pattern provider GUI has
created its built-in toolbar buttons. Addons append their own controls with `event.addToLeftToolbar(button)` and can
read the `PatternProviderLogicHost` from `event.getHost()`.

### Crafting Job State Event

`ae2.api.client.CraftingJobStateEvent` is posted on the Forge event bus when the client is told that a crafting job
started by the local player was started, cancelled, or finished. It exposes the job id, the crafted key, the
requested and remaining amounts, and a `CraftingJobState`.

```java
@SubscribeEvent
public void onCraftingJobState(CraftingJobStateEvent event) {
    if (event.getState() == CraftingJobState.FINISHED) {
        // React to the finished job.
    }
}
```

The event is posted before AE2 applies its own handling, such as the finished-job toast, so a listener observes the
update regardless of whether the player carries a wireless terminal. Only jobs owned by the local player are
reported, because the server sends these updates only to the requesting player, and the event never fires on a
dedicated server. Exceptions thrown by a listener are logged and swallowed so job tracking cannot be broken by a
faulty add-on.

### Pattern Recipe Transfer Event

`ae2.api.client.PatternRecipeTransferEvent` is posted on the Forge event bus once a recipe transfer into a pattern
encoding terminal has been resolved into the slots that are about to be written. It is posted on the client, after AE2
resolved the recipe and before any packet is sent to the server, so a listener can still change what is transferred.

`getRecipeCategoryUid()` and `getRecipeCategoryTitle()` describe the recipe type the transfer came from. The UID is the
HEI/JEI recipe category id, the title is resolved on the client and therefore already localized, and it is `null` when
the recipe category is unknown.

`getInputSlots()` and `getOutputSlots()` expose the ingredients that will be written. Each
`ae2.api.client.PatternRecipeTransferSlot` can be read and changed: `setStack(...)` replaces the ingredient of that
slot, while `setStack(null)` or `clear()` leaves it empty. The key of the written stack is always added to the slot's
candidate list, which is what keeps the recipe type attached to the encoded pattern. For a processing transfer the
slot index is the index of the encoded input or output slot, and empty slots are dropped and packed before writing.
For a crafting transfer `getInputSlots()` always has nine entries whose index is the 3x3 grid position,
`getOutputSlots()` is empty, and changing an ingredient makes AE2 fall back to a normal recipe lookup if the grid no
longer matches the transferred recipe.

```java
@SubscribeEvent
public void onPatternRecipeTransfer(PatternRecipeTransferEvent event) {
    if (!"my_mod.my_category".equals(event.getRecipeCategoryUid())) {
        return;
    }

    for (PatternRecipeTransferSlot slot : event.getInputSlots()) {
        if (slot.getStack() != null && slot.getStack().what().equals(MY_KEY)) {
            slot.setStack(new GenericStack(REPLACEMENT, slot.getStack().amount()));
        }
    }
}
```

A listener aborts the whole transfer with `event.setCanceled(true)`; AE2 then writes no slot, does not change the
terminal mode, and sends no packet. The event never fires on a dedicated server. Exceptions thrown by a listener are
logged and swallowed so a faulty add-on cannot break the transfer, and a cancellation requested before the exception
is still honored. The candidate list of a slot can be changed through `getCandidates()`; oversized candidate sets are
validated by the server, and AE2 drops the recipe type rather than failing the transfer when the payload would exceed
the network limit.

## Cell Terminal Integration

The Cell Terminal discovers storage targets, storage buses, and subnets through pluggable scanners. Addons register
their own scanners and target resolvers through `ae2.api.cellterminal.CellTerminalApi` during common setup:

```java
CellTerminalApi.registerStorageScanner(MY_STORAGE_SCANNER);
CellTerminalApi.registerStorageTargetResolver(MY_STORAGE_TARGET_RESOLVER);
```

Scanners implement one of the `CellTerminalScanner.Storage`, `.Bus`, or `.Subnet` variants and return the matching
`CellTerminalTarget` subtypes from `scan(grid)`. Targets carry a `CellTerminalTargetLocator` so server-side actions
can re-resolve the live world object later. Any scanner that exposes writable targets must register the matching
resolver kind, otherwise server-side GUI actions fail fast.

`CellTerminalCapability` enumerates optional target abilities (content preview, cell slot writes, partition and text
partition writes, auto partitioning, and more) so callers can decide which pages and actions to offer without
depending on AE2 implementation classes. Terminal hosts implement `CellTerminalContainerHost` to provide the grid
node, temporary cell storage, subnet metadata ledger, and link status consumed by the Cell Terminal container.

## Optional Mod Integrations

### In-World Part Tooltips

`ae2.api.integrations.igtooltip.PartTooltips` adds body lines and server data to the in-world tooltips that AE2
renders for its parts, shared by the built-in tooltip integrations:

```java
PartTooltips.addBody(MyPart.class, (part, context, tooltip) -> tooltip.addLine("..."));
PartTooltips.addServerData(MyPart.class, (player, part, serverData) -> serverData.setString("state", "..."));
```

Both methods accept an optional priority that controls ordering. This API is experimental and may still change.

### Block and Entity Tooltips and Common Elements

Declare `TooltipProvider` implementations in `META-INF/services/ae2.api.integrations.igtooltip.TooltipProvider`.
`registerCommon` supplies server data; `registerClient` supplies bodies. Despite the legacy name, TOP also loads and
invokes body providers on dedicated servers. Build labels and graphics from the same `TooltipContext.serverData()`
snapshot instead of re-reading live machine state.

| Target | Common registration | Body registration | Callback object |
| --- | --- | --- | --- |
| Tile entity | `addBlockEntityData(id, tileClass, provider)` | `addBlockEntityBody(tileClass, blockClass, id, provider[, priority])` | The tile entity |
| Block, including blocks without a tile entity | `addBlockData(id, blockClass, provider[, priority])` | `addBlockBody(blockClass, id, provider[, priority])` | `BlockTooltipTarget(world, pos, state, blockEntity)`; tile may be null |
| Entity | `addEntityData(id, entityClass, provider[, priority])` | `addEntityBody(entityClass, id, provider[, priority])` | The entity |

Class filters include subclasses. Lower priorities run first; equal priorities retain registration order. The default
is `TooltipProvider.DEFAULT_PRIORITY` (1000). Tile bodies check both the tile and block class. Data providers share
one compound per callback; use addon-specific NBT keys. TOP supports all these data and body paths. Waila supports
block and entity bodies and entity data, but this version of Hwyla does not request server NBT for blocks without tile
entities. Such Waila bodies cannot depend on server data; AE does not run server collectors on the client.

`TooltipBuilder` offers `horizontal/vertical`, `text`, `item`, `itemLabel`, `entity(String/Entity)`, `icon` and
`progress(long, long)`, each with a corresponding style overload. Layout methods return a child builder; elements
append to the current node. Keep the parent builder to continue appending to its node.

Styles in `ae2.api.integrations.igtooltip.styles` use fluent overrides, for example
`new ProgressStyle().width(120).numberFormat(NumberFormat.NONE)`. Unset properties inherit backend defaults at
insertion time; later style changes do not modify existing TOP elements.

* `LayoutStyle`: border color, spacing, `Alignment.TOP_LEFT/CENTER/BOTTOM_RIGHT`. `borderColor(null)` disables a border.
* `TextStyle`: backend default text style; formatting codes belong in the text itself.
* `ItemStyle`: item width/height. `EntityStyle`: entity width/height and float scale. `IconStyle`: destination and
  texture dimensions; `icon` arguments specify the source rectangle.
* `ProgressStyle`: width/height, border/background/two fill colors, text visibility, prefix/suffix,
  `FULL/COMPACT/COMMAS/NONE` number format, life and armor bar flags.

TOP receives both long values unchanged, without int or double conversion. Waila flattens layouts in insertion
order and displays progress as prefix + formatted current value + suffix; `showText(false)` omits that text. It
preserves text and item labels, omitting graphical item/entity/texture images. Existing third-party builders inherit
these text fallbacks. Use a complete label with `NumberFormat.NONE` to show the same label in both backends:

```java
long value = context.serverData().getLong("addon:progress");
long maximum = context.serverData().getLong("addon:maximum");
String percent = maximum > 0
    ? java.math.BigDecimal.valueOf(value).multiply(java.math.BigDecimal.valueOf(100))
        .divide(java.math.BigDecimal.valueOf(maximum), 2, java.math.RoundingMode.HALF_UP).toPlainString()
    : "0.00";
String label = tooltip.localize("addon.workstation.progress") + " " + percent + "%";
tooltip.progress(value, maximum, new ProgressStyle().prefix(label).numberFormat(NumberFormat.NONE));
```

Energy stores can likewise pass the actual long stored energy and capacity from NBT directly to `progress`.

### Full Native TOP Integration

Verified dependency: Minecraft 1.12.2, `curse.maven:the-one-probe-245211:2667280`.
Implement `ae2.api.integrations.theoneprobe.TopIntegration` and list implementation names in
`META-INF/services/ae2.api.integrations.theoneprobe.TopIntegration`. AE discovers and instantiates this separate
service only after receiving the loaded TOP mod's IMC callback. Each service receives `register(ITheOneProbe top)`
once in ServiceLoader discovery order; duplicate IMC callbacks do not register again. Common `TooltipProvider`,
`TooltipBuilder` and Waila do not need to load TOP classes.

The actual native `ITheOneProbe` exposes the complete API:

| Capability | Native entry points |
| --- | --- |
| Blocks with or without tiles; entities; modes and hits | `registerProvider`, `registerEntityProvider`; targets may implement `IProbeInfoAccessor/IProbeInfoEntityAccessor` |
| Standard titles, preserving the boolean result | `registerBlockDisplayOverride`, `registerEntityDisplayOverride` |
| Target-specific RF, tank and vanilla hint configuration | `createProbeConfig` (a default configuration copy), `registerProbeConfigProvider` |
| Custom elements | `registerElementFactory` returns the runtime ID; `getElementFactory`; `IProbeInfo.element`; `IElementFactory.createElement(ByteBuf)`; `IElement` serialization, measurement and rendering |
| Independent HUD | `getOverlayRenderer().createProbeInfo/createDefaultStyle/render`; `IOverlayStyle` location, background, border color, thickness and offset |

Register element factories in the same order on clients and dedicated servers, without physical-side conditions:
TOP 1.12.2 serializes runtime integer IDs. Store the assigned ID in the factory or an associated object and return it
from `IElement.getID()`; never hard-code it. Keep Minecraft client fonts, textures and GL out of service constructors,
factory initialization and body assembly. Put drawing in the client `IElement.render` path, and render independent
HUDs only from client rendering events.

In body callbacks, `tooltip.extension(TopBlockContext.class)` or `tooltip.extension(TopEntityContext.class)` exposes
the actual mode (`NORMAL/EXTENDED/DEBUG`), player, world, target and original native hit. Block hits preserve side,
hit vector and pick stack. `info()` is the current layout node, including on arbitrarily nested child builders:

```java
var row = tooltip.horizontal(new LayoutStyle().spacing(2));
row.text(label);
row.extension(TopBlockContext.class).ifPresent(top -> top.info().element(myElement));
```

Contexts and child builders are valid only for this body callback; do not cache them across ticks or threads.
Builders without that context return `Optional.empty()`. Addons that also run without TOP should isolate these native
class references in a separate TOP integration class and check that TOP is loaded before calling it from common
body code. TOP-only addons can register native providers directly through `TopIntegration.register`.

Acceptance paths cover an ordinary block without a tile entity, an entity title override, a nested row containing a
custom element, and an independent HUD. Automated tests cover registration order and deduplication, native contexts,
long values, element serialization, boolean override results, HUD access and Waila class loading without TOP.
Verify actual font, texture and GL rendering in the game client.

### HEI Ingredient Converters

When HEI is installed, `ae2.api.integrations.hei.IngredientConverters.register(converter)` teaches AE2's ghost-slot
drag-and-drop how to convert a third-party HEI ingredient type into an AE2 `GenericStack` and back. A converter
declares its `IIngredientType`, and one converter per ingredient type is accepted: AE2's built-in item and fluid
converters are registered first, and later registrations for an already-covered ingredient type are ignored.

## Porting from Older AE2 APIs

This branch uses the key-based storage and crafting API. Older addons built around `IAEStack`, `IAEItemStack`,
`IAEFluidStack`, and channel-specific inventories need to move to the current model.

`IAEStack`, `IAEItemStack`, and `IAEFluidStack` have been replaced by an API that separates the "what" from the "how
much". `AEKey` identifies what is being transferred or stored, while a separate method argument or `GenericStack`
stores the amount.

The mapping is roughly as follows:

| Older Class or Idea        | Current API                                  |
|----------------------------|----------------------------------------------|
| `IAEStack`                 | `GenericStack`, `AEKey`                      |
| `IAEItemStack`             | `GenericStack`, `AEItemKey`                  |
| `IAEFluidStack`            | `GenericStack`, `AEFluidKey`                 |
| `IStorageChannel`          | `AEKeyType`                                  |
| `StorageChannels`          | `AEKeyTypes`                                 |
| `StorageChannels.items()`  | `AEKeyType.items()`                          |
| `StorageChannels.fluids()` | `AEKeyType.fluids()`                         |
| `IMEInventory`             | `MEStorage`                                  |
| `IMEMonitorable`           | `IStorageService.getInventory()` or storage watchers |
| `ICraftingMedium`          | `ICraftingMachine`                           |
| `ICellProvider`            | `IStorageProvider`                           |
| `getUnitsPerByte`          | `getAmountPerByte`                           |
| `transferFactor`           | `getAmountPerOperation`                      |

The network inventory is no longer channel-specific. It contains items, fluids, and addon-provided key types at the
same time. Use `AEKeyFilter.none()` as the no-op filter when you want all key types, `AEItemKey.filter()` for items,
and `AEFluidKey.filter()` for fluids.

Stack watching now sends keys for which the stored amount has changed. Treat the key and amount as separate values in
your addon code.

Craftable items are provided by `grid.getCraftingService().getCraftables()` and related crafting APIs. They are
modeled by the crafting service instead of ordinary network storage.

The crafting service also tracks exact encoded pattern definitions provided by the network. Use
`ICraftingService.isKnownPattern(AEItemKey patternDefinition)` to check whether an encoded pattern item is already
known to the grid.

Mounting storage into the network storage has changed. Since storage is unified across key types, the storage service
calls `mountInventories` on `IStorageProvider` services provided by grid nodes and allows each provider to mount
`MEStorageMonitor` inventories into the network. `IStorageMounts.mount(...)` no longer accepts a plain `MEStorage`.
When the node wants to remove or add storage due to an external event or config change, it can request the mounting
process again by calling `IStorageProvider.requestUpdate(managedNode)`. This replaces sending cell-array refresh events
directly.

For item-opened GUIs, this branch uses `IGuiItem` and `ItemGuiHost`.

## Internal APIs

The following internal-facing changes may still be useful to addons that depend on AE2 implementation details.

Items that open AE GUIs are represented by `IGuiItem`. `ItemGuiHost` can be used as a convenient host for terminals
and other item-opened screens.

The priority and crafting-confirm flows use `ISubGuiHost` so hosts can return to the previous screen after a nested
screen closes.

Custom storage cells are based on the unified key-storage model. Addon cells must expose `StorageCell`, which extends
`MEStorageMonitor`, through the appropriate cell APIs and must synchronously report signed content deltas. They should
use key filters to restrict accepted key types when needed. Item and fluid storage math can still differ, so prefer the
public cell APIs in `ae2.api.storage.cells` over depending on AE2 implementation classes.

The grid statistics events in `ae2.api.networking.events.statistics` exist for statistics reporting but are explicitly
subject to change and not a stable API surface yet.

`ae2.api.networking.crafting.ICraftingCpuProvider` lets a grid node owner contribute several crafting CPUs at once,
which `ICraftingCPUTileEntity` cannot express because it models exactly one CPU per block entity. It is intended for
machines that run multiple concurrent jobs out of a shared pool of storage.

```java
public class MyMachineTile extends AENetworkedTile implements ICraftingCpuProvider {
    @Override
    public Collection<? extends CraftingCPUCluster> getProvidedCraftingCpus() {
        return this.myCluster.getMyCpus(); // your own CPUs, each extending CraftingCPUCluster
    }
}
```

Whenever the returned set would change, post `GridCraftingCpuChange` on the grid; the crafting service only re-reads
providers when that event marks its CPU list dirty, and does not poll every tick. `getProvidedCraftingCpus()` must be
a pure query, because it is called while the service rebuilds its list. For a multi-block where every block owns a
node, all of those nodes may return the same CPUs: the service de-duplicates by identity.

This is an internal-facing extension point. Its contract type is the implementation class `CraftingCPUCluster` rather
than the `ICraftingCPU` interface, because the crafting service depends on behavior that `ICraftingCPU` does not
expose, so provided CPUs must extend `CraftingCPUCluster`. Expect this signature to change if that internal type is
ever generalized.

## Crank

The crank uses `ICrankable` to inject energy into the block it is attached to when the player turns the crank.

On Forge 1.12.2, expose `AECapabilities.CRANKABLE` on your tile entity. You can limit which sides of your block a
crank is allowed on by only returning a non-null `ICrankable` for the allowed sides. AE2 also provides
`ICrankable.get(World, BlockPos, EnumFacing)` as a lookup helper.

Example:

```java
@Nullable
private ICrankable getCrankable(EnumFacing side) {
    if (side == EnumFacing.UP || side == EnumFacing.DOWN) {
        return new ICrankable() {
            @Override
            public boolean canTurn() {
                return getStoredPower() < getMaxStoredPower();
            }

            @Override
            public void applyTurn() {
                injectExternalPower(...);
            }
        };
    }

    return null;
}
```

## Recipe transfer integration

`ae2.api.integrations.recipetransfer` exposes the optional customization points for AE's common JEI/HEI transfer
pipeline. A target does not need to implement an AE container interface. `IRecipeTransferCustomization` can replace the
server source, read-only availability view, quantity policy, target input protocol, and recipe ID, and receives a
`RecipeTransferReceipt` after normal input has been applied. These API types contain no JEI/HEI layout or client GUI
classes. Template/configuration handlers should keep using their existing write protocol and should not create a
material source or a crafting request.

For standard `IRecipeTransferInfo` registrations, JEI or HEI handles both preview and transfer when the player carries
no wireless terminal. With a terminal, AE can supplement the player inventory from the network. Transfers involving
other inventories, fluid inputs or rearranging occupied slots still use the installed handler.
The client sends the window, mapped slots, recipe quantities, item candidates and any restrictions on player inventory
slots. The server checks the open window, carried stack, accessible source slots, target contents and capacity.
AE inserts items through the target container's normal `PICKUP` operation. If a configuration or ghost slot only
copies the offered stack, AE returns the unconsumed items to the source.
Holding Ctrl presents the missing-material calculation in an overlay in the target GUI. Confirming it starts the
selected or automatic CPU job; cancelling clears only the pending delivery and keeps already inserted items. The same
normal input operation is retried as materials become available, and the client receives translucent, non-interactive placeholders. A new transfer, changed window, rejected
slot, or closed target invalidates the old request. Explicit custom handlers and template handlers remain responsible
for their own protocols. When a usable AE network exposes a craftable missing item, the server starts one waiting craft
calculation for that missing amount; the resulting output is delivered through the same finite request.

Targets that need an additional server-side source, recipe identity, quantity policy, or input protocol can register a
factory with `RecipeTransferCustomizationRegistry`; ordinary containers need no registration.

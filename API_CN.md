---
title: 附属与模组 API
---

## 源码布局

本分支的公开 API 位于 `src/main/java/ae2/api`。HEI/JEI 等可选集成由构建脚本提供的编译期依赖接入，而不是通过内置的桩源码。

AE2 自身内容的稳定引用以常量形式提供，位于 `ae2.api.ids`（`AEItemIds`、`AEBlockIds`、`AEPartIds`、`AECreativeTabIds`），共享常量位于 `AEConstants`。请优先使用这些常量，而不是手动构造 `ResourceLocation`。

## 模组初始化

AE2 为你的模组提供了多种扩展点。下表列出了在常规 Forge 模组初始化期间最相关的 API 类：

| 类                                                   | 用途                                                                                           |
|------------------------------------------------------|------------------------------------------------------------------------------------------------|
| `ae2.api.stacks.AEKeyTypes`                          | 附加模组可以注册自定义存储类型，类似 `AEItemKey` 与 `AEFluidKey`。                             |
| `ae2.api.networking.GridServices`                    | 附加模组可以在此注册自己的网络级服务。                                                         |
| `ae2.api.movable.BlockEntityMoveStrategies`          | 允许模组注册自定义策略，用于在空间存储的移入移出过程中移动方块实体。                           |
| `ae2.api.features.GridLinkables`                     | 用于处理以及添加可绑定到特定网络的物品，例如在ME无线访问点处绑定无线终端。                     |
| `ae2.api.features.ChargeableItems`                   | 用于注册由 AE2 充能器处理的外部物品能量适配器。                                                |
| `ae2.api.storage.StorageCells`                       | 用于处理以及添加可作为网络存储元件的物品。                                                     |
| `ae2.api.features.Locatables`                        | 用于依据唯一键发现量子桥及其他可定位对象。                                                     |
| `ae2.api.parts.PartModels`                           | 用于注册自定义线缆总线部件所需的 JSON 方块模型。                                               |
| `ae2.api.features.P2PTunnelAttunement`               | 用于注册新的物品，使 P2P 隧道在右键时调谐到特定类型。                                          |
| `ae2.api.client.StorageCellModels`                   | 用于自定义存储元件插入ME驱动器或ME箱子时的模型。                                               |
| `ae2.api.upgrades.Upgrades`                          | 用于管理升级卡，并将其与可升级的物品、部件或方块关联。                                         |
| `ae2.api.upgrades.UpgradeInventories`                | 用于为可升级机器与物品宿主创建升级物品栏。                                                     |
| `ae2.api.networking.extensions.GridLogicExtensions`  | 无需 Mixin 即可为受支持的 AE2 网络逻辑附加运行时行为。                                         |
| `ae2.api.behaviors.GenericInternalInventoryAdapters` | 允许附加模组通过 Forge Capability 暴露 AE2 通用物品栏。                                        |
| `ae2.api.crafting.cpu.ICraftingUnitRegistry`         | 用于添加复用 AE2 集群逻辑的自定义合成 CPU 单元方块。                                           |
| `ae2.api.client.AEKeyRendering`                      | 用于注册自定义键类型的客户端 GUI 渲染。                                                        |
| `ae2.api.cellterminal.CellTerminalApi`               | 用于注册存储管理终端的扫描器与实时目标解析器。                                                 |

一般来说，这些注册表都是同步（线程安全）的，可以在模组加载期间使用。请在受影响系统开始参与游戏之前完成注册。模组初始化之后的更改，可能使已经创建的网络、存储元件、模型、升级物品栏或充能器物品栏保留过时的假设。

## 在未发布地形中生成陨石

拥有私有地形、持久事务和区块安装权的生成器可接入 `ae2.api.features.MeteoriteTerrain`。AE2 不创建调度线程。未接管的世界继续使用下一节的独立 Forge 生成器及其配置。

1. 在服务端主线程、自然生成开始前调用一次 `open(world, persistentWorldKey, rulesVersion, minY, maxYExclusive)`。持久世界键在重启后保持不变，返回的 `Scope` 仅用于本次会话。禁用维度返回 null。尚有独立模式待办时拒绝切换。接管后即使独立预算为零，也会停用该世界的旧自然生成、预热和分步队列。群系注册稳定时调用 `climate(biome)` 冻结气候。关闭时调用 `close(world, scope)`。
2. 工作线程用 `candidate(scope.seed(), targetX, targetZ)` 从目标区块反查唯一自然候选，null 代表确定没有来源。用 `centerX() >> 4`、`centerZ() >> 4` 得到来源区块。取中心海平面处的群系，所有目标共享同一次 `survey(scope, sourceX, sourceZ, climate, columns)`。也可用相同参数调用 `sampleCenter`，通过 `center.visitRim(visitor)` 提前请求准确湖缘，再用 `finishSurvey(center, columns)` 继续。勘察阶段返回 null 代表缺少输入或版本已失效，应保留待办。
3. 每个 `Site` 只裁决一次冲突和事件门。`site.targetX(i)`、`targetZ(i)`、`targetIndex(x,z)` 描述固定的 81 个目标位，包含空片。调用 `prepare(site, targetX, targetZ, terrain)` 只读取该目标的原始生成视图。null 表示待输入。有效 `Slice` 按区段、Y、Z、X 排列最终差量，`x(i), y(i), z(i)` 为绝对坐标，`before(i)` 和 `after(i)` 为原值和结果。零差量片也可能有显式水刻。首次光照前写入独占私有页，同时维护高度、含水、支撑、方块实体、光学、区段计数和特殊宿主效果。
4. 只选一套完成记录。宿主已有裁决及目标位图时，用 `site.write()` 保存对象，`slice.delivery().write()` 随目标保存。核对接受结果、输入版本和完成证明后用 `Site.read(scope, tag)` 和 `Delivery.read(site, tag)` 恢复。也可使用 `decide(site, accepted)` 和 `decision.apply(slice, writer)`，返回 null 或抛异常时丢弃整个临时页。以原决定版本为前提，将 `commit.decision()`、目标页、`commit.delivery()` 在同一事务中持久化。用 `Decision.read(scope, tag)` 和 `Delivery.read(decision, tag)` 恢复。两种格式均拒绝损坏和不相容记录。未请求的目标保留其生成时输入。
5. 封口前对被后续层覆盖的效果调用 `delivery.retire(ordinal)` 或 `delivery.retireAt(x,y,z)`，即使该处后来又换回相同方块也应撤销旧效果。需要整个来源唯一的序号时使用 `slice.sourceOrdinal(i)`。获得不可撤销的安装权后，在区块 onLoad 前由主线程调用 `install(world, chunk, delivery, sink, currentLease, limit)`。返回 false 表示仍有待办或安装权失效。宿主用 `currentLease` 核对实例代次、内容版本和权限。省略末两项的重载仅用于不会中断的独占安装。效果回执和游标随区块共同保存。

方块坐标使用有符号世界 Y。`Columns.surfaceY` 是最高挡移动且非树叶、非枝叶方块上方一格。`oceanFloorY` 从海平面含该格向下找挡移动方块本身，最低查到当前区块最低非空区段的底部。`minSectionY` 接受区块坐标。`Terrain.topY` 是目标最高非空段顶格。空区段范围用 `EMPTY`，未知高度用 `UNKNOWN`。可选的 `ColumnSource` 辅助方法接受最高挡移动格上方 Y，无命中传 EMPTY。海面上方若有悬空岩层，会查私有列确认海床。`Terrain.get`、`climate` 缺输入时返回 null。只提供工作线程可安全读取的冻结属性，保护自定义容器、存液和不可复制的宿主。勘察时保持生成投影版本一致，目标视图与写入器使用同一前序版本。宿主仍需校验完整依赖，尤其是版本取默认值零时。

`CUBE` 创建或复用追踪方块实体并更新指南针，四个压印模板由正常采掘掉落。宿主按顺序接收 `FLUID` 流体边界、`WATER_TICK` 零延迟水刻、`FALLING` 重力方块和 `SUPPORT` 石英芽支撑记录。确认接收前应按操作键持久去重，避免接收后中断导致重复。后续地物若打开封闭水体，由该层维护新增边界。原中心异或种子和邻片种子保持不变，私有熔岩围堤使用独立且确定的目标随机序列。明确否决可以落盘，撤销任务不会产生生成或安装权限。

## 陨石地形预热与分步放置

在初始化时调用 `ae2.api.features.MeteoriteWarmup.setHandler(handler)` 注册单个可选处理器，传入 `null` 即关闭。回调在所属服务端主线程内同步调用。

```java
void offer(WorldServer world, MeteoriteWarmup.Phase phase,
           int originChunkX, int originChunkZ, int chunkX, int chunkZ)
```

处理器只为最后两个参数指定的目标区块提交有界的预热任务，随即返回。不要同步供块、填充、等待或持有世界引用，不要在工作线程访问活世界。世界卸载时应取消过期任务。`CENTER` 和 `RIM` 的原点是陨石候选区块，分别在读取群系及中心地表之前、确定真实中心高度后查询环带之前触发。`PLACEMENT` 的原点是待写入区块，提示包括可能收到通知的四个正交邻块。收到或丢弃提示都不会替代真实查询。

服务端可以对预计要填充的原点提前调用 `int MeteoriteWarmup.preview(WorldServer world, int chunkX, int chunkZ, int limit)`。一次交付可能解锁本块、西、北、西北四个填充原点。预览只预测中心采样，不读取区块和存档，可能覆盖已生成区域。返回值是本次尝试发出的提示数。所有阶段共享每世界每服务器 tick 64 个去重目标。可在服务端线程读取 `MeteoriteWarmup.diagnostics(world)` 的 `center()`、`rim()`、`placement()` 和 `failures()`，并与调度器的接收、命中和等待数据对照。

如果地形提供方知道刚就绪的区块坐标，可以在服务端主线程、进入填充或装饰前调用 `int MeteoriteWarmup.terrainReady(WorldServer world, int chunkX, int chunkZ, int limit)`。它检查上述四个可能的填充原点，先提示中心，再用剩余预算提示 `previewRim(world, originX, originZ, limit)` 所覆盖的外围条带。返回值是尝试发出的提示数，未注册处理器时返回零。这个可选入口不会发布私有地形或登记陨石，真实地形确认和放置由生成器负责。

纯值方法 `ae2.worldgen.MeteoriteWorldGen.plan(long seed, int chunkX, int chunkZ)` 在候选或概率判定失败时返回 `null`。计划提供 `centerX()`、`centerZ()`、`radius()` 和 `scanRadius()`。中心采样覆盖正负半径的闭区间，先 x 后 z。`visitRim(int centerY, int seaLevel, ColumnVisitor visitor)` 按原序传入候选列的方块 x、z，访问器返回 true 即停止。纯值计划不检查维度、完成记录或现场地形。

服务端配置 `worldGen.meteoritePlacementStepsPerTick` 默认 0，即时生成。设为正值（可先试 4096）即开启独立的自然生成分步模式，无需额外调度器。生成器登记通过概率判定的候选及水平位置。每世界在服务端 tick 末轮流推进一项工作，最多采样 128 步地形、检查 9 个邻区位置或放置一个区块的部分结构，同时遵守配置的步数上限。地形每 8 步、放置每 16 步检查一次 2 毫秒软时限。单列采样、方块回调和末尾指南针扫描仍可能超时。

候选按原序读取真实群系、地表或海床，在湖缘第一个匹配位置停止。缺块时停在当前列，等待自然加载。中心保留原来的异或放置种子，已生成邻区按先 x 后 z 的顺序检查 9×9 范围，晚到的邻区由正常填充入口接续。区块加载回调只调整优先级。每处陨石在每个相交区块最多保留一份待放置记录，待办随未完成区域增长，超过 2048 片时也不会强制同步供块。

分片在可能写入方块前只查已加载区块表，不请求区块或取消卸载。本块及从写入位置沿水平方向最多走两格可达的区块必须就绪，角点包括相应的斜角块。考虑到原版光照和树干移除还会读取更远的位置，周围八块中已在表内但尚未加载完成或已排队卸载的区块也会让本次写入暂停。其他模组的回调仍可能读取更远的区块。暂停期间保留待办和当前步骤，所需区域自然就绪后继续。队列每 tick 最多探测 16 个区块，跳过暂时无法推进的区块，同一区块内的放置顺序保持不变。

服务端可用 `MeteoritesWorldData.get(world).pendingPlacementCount()` 查询总待办，`hasPendingPlacement(x, z)` 查询已入队的候选或分片。`placementDiagnostics()` 提供总待办、切片数、已完成分片、休眠 tick 数、上次步数和最高切片耗时（纳秒），保留的 `synchronousFallbacks()` 返回零。`generationDiagnostics()` 分列 `pendingSurveys()`、`pendingBackfills()`、`pendingPieces()`，并记录本次加载以来的 `confirmed()`、`surveySteps()`、`neighborChecks()` 和 `blockedSurveys()`。坑面清理只处理当前写入产生且未被其他处理器改变的无归属方块掉落物。

分片写入保留箱子、机器等已有方块实体，衰变也不会把它们复制成空容器。神秘方块的位置如果已有其他容器，保留该容器，由指南针按最终实际方块建索引。普通方块在待办期间仍可能改变。

存档仅在有待办时写入 `pendingMeteoriteSurveys`、`pendingMeteoriteBackfills` 和原有的 `pendingMeteoritePlacements`，分别保存地形采样进度、邻区检查位置和放置批次、游标及区块随机数。关闭开关后仍按每 tick 4096 步恢复旧任务，降级前应等待待办清零。开启后其他生成器、玩家、流体和世界共享随机数可能在部分结构已放置时介入。正常保存重载按切片边界恢复，世界数据文件和区块文件之间没有崩溃原子性保证。

## 物品与流体键

在 AE2 中，物品与流体类型由键（key）表示。`AEKey` 是所有键的基类，无论是表示物品（`AEItemKey`）还是流体（`AEFluidKey`）。AE2 的大多数接口都是通用的：它们接受任意 `AEKey`，无论它表示流体、物品还是附加模组提供的键类型。

键本身不包含数量，因为键只表示一种资源类型。数量由存储、合成、传输和显示 API 单独携带。对本分支中的物品而言，`AEItemKey` 由 `Item`、1.12.2 的元数据/损伤值、从原始堆栈捕获的最大堆叠数以及可选的 NBT 组成；对流体而言，`AEFluidKey` 由 `Fluid` 和可选的 `FluidStack` 标签数据组成。

要表示某个键的一组资源，AE2 提供 `GenericStack`，它由一个键和一个数量组成。它可以从 `ItemStack` 或 `FluidStack` 转换而来，可序列化为 NBT、写入数据包，也可以包装成 `ItemStack` 用于显示或过滤。

每类键都由一个 `AEKeyType` 实例表示，可通过 `AEKey.getType()` 访问。它保存该类型所有键共有的属性，例如数量格式化、每字节资源量、每次操作资源量、数据包读取器和 NBT 读取器。新的键家族通过 `AEKeyTypes.register` 注册。

不能作为合成 CPU 产物交付的键类型，应重写 `AEKeyType.isCraftingCpuInsertable()` 并返回 `false`。此时 AE2 既不会优先把合成 CPU 的存储挂载点用于该类型，也不会向合成 CPU 转发插入操作。这适用于诸如外部产生的能量之类的资源家族——它们可以存入网络，但不是有效的合成产物。该设置不会禁用该键类型的样板注册或合成计划计算。

键可以使用 `toTagGeneric` 保存到 NBT，它同时会保存自身类型的引用，因此 `AEKey.fromTagGeneric` 可以在调用方不知道具体键类的情况下恢复键。同样的机制也适用于数据包：`AEKey.writeKey`、`AEKey.writeOptionalKey`、`AEKey.readKey` 与 `AEKey.readOptionalKey`。

在模糊匹配与索引这类主要关注主资源类型而非 NBT 或其他次要数据的场景中，使用 `dropSecondary()` 和 `getPrimaryKey()`。对本分支中的物品，损伤值还会通过 `getFuzzySearchValue()` 暴露，使基于 1.12.2 耐久的模糊过滤可以生效。

当你的代码只支持物品键时的示例：

```java
if (key instanceof AEItemKey itemKey) {
    ItemStack stack = itemKey.toStack();
    // [...]
}
```

当你的代码只支持流体键时的示例：

```java
if (key instanceof AEFluidKey fluidKey) {
    FluidStack stack = fluidKey.toStack(1000);
    // [...]
}
```

## 自定义键类型的机器集成

注册 `AEKeyType` 只是让 AE2 能够在内部序列化、存储、显示和路由这一键家族。它不会自动让 Forge 的物品或流体管道，或其他模组的自定义 Capability 学会传输这种资源。附加模组的资源类型通常需要在模组初始化期间完成以下注册：

* `AEKeyTypes.register(...)` 注册键家族。
* `GenericSlotCapacities.register(...)` 设置接口与样板供应器的槽位上限。
* `ExternalStorageStrategy.register(...)` 让 AE2 的存储总线和样板供应器能把外部物品栏包装为 `MEStorage`。
* `GenericInternalInventoryAdapters.register(...)` 让 AE2 自己的通用物品栏（例如 ME接口与样板供应器的回收物品栏）能通过附加模组的 Forge Capability 暴露。
* 可选的行为策略，例如 `StackImportStrategy`、`StackExportStrategy`、`PlacementStrategy`、`PickupStrategy` 与 `ContainerItemStrategy`，用于让该键类型支持各类总线、成型面板或容器物品。

AE2 会自动将已注册的 `GenericInternalInventoryAdapters` 应用于暴露 `AECapabilities.GENERIC_INTERNAL_INV` 的 AE2 自有宿主，包括本分支中 AE2 的 ME接口、样板供应器以及其他通用物品栏宿主。它不会自动修改其他模组的方块实体或部件。如果你的模组拥有外部机器或 Capability 提供方，则由你的模组负责在其上暴露自己的 Forge Capability 或 AE2 存储包装器。

最小适配器形态：

```java
GenericInternalInventoryAdapters.register(MY_CAPABILITY, MyCapabilityHandler::new);

final class MyCapabilityHandler implements IMyCapability {
    private final GenericInternalInventory inv;

    MyCapabilityHandler(GenericInternalInventory inv) {
        this.inv = inv;
    }

    // 在你的资源堆栈与自定义 AEKey 之间进行转换，
    // 然后调用 inv.insert(...)、inv.extract(...)、inv.getKey(...) 与 inv.getAmount(...)。
}
```

## 自定义键渲染

注册 `AEKeyType` 只是教会了 AE2 如何存储、序列化和路由你的键。每个键家族还需要一个客户端渲染处理器，否则 AE2 的终端与元件查看器等 GUI 无法显示它。

在模组初始化期间于客户端为每种键类型注册一个处理器：

```java
AEKeyRendering.register(MY_KEY_TYPE, MyKey.class, new MyKeyRenderHandler());
```

`AEKeyRenderHandler<T>` 需要实现以下方法：

* `drawInGui(Minecraft, x, y, key)` 把键绘制到 16x16 的 GUI 区域中。实现必须平衡矩阵操作，并恢复超出 AE2 GUI 基线的 GL 状态更改：混合启用、深度与光照禁用、颜色为白色。调用方不会修复通过原生 OpenGL 调用改变的状态。
* `drawOnBlockFace(key, scale, combinedLight, world)` 把键绘制到方块面上，供成型面板预览等场景使用。
* `getDisplayName(key)` 返回终端与悬浮提示使用的翻译后显示名称。
* `getTooltip(key)` 为可选方法，默认返回显示名称加上所属模组 id。

同一键类型的重复注册会抛出异常。AE2 内置注册了自己的物品与流体处理器；附加模组只需为自己的键类型注册处理器。

## 自定义合成单元

合成 CPU 集群逻辑可以通过 `ae2.api.crafting.cpu` 中的自定义合成单元定义进行扩展。单元定义（`ICraftingUnitDefinition`）描述一种参与合成集群的 CPU 方块类型：

| 方法                        | 用途                                                                 |
|-----------------------------|----------------------------------------------------------------------|
| `id()`                      | 用于注册、模型查找与持久化的稳定标识。                               |
| `storageBytes()`            | 该类型一个方块为其集群贡献的存储字节数。                             |
| `acceleratorThreads()`      | 该类型一个方块为其集群贡献的并行处理单元数。                         |
| `getItemRepresentation()`   | 用作方块物品表示的物品。                                             |
| `getVisualDefinition()`     | 客户端渲染契约：未成形/已成形模型、环与光照贴图。                    |
| `getFamilyId()`             | 用于限定不同实现之间集群兼容性的家族标识。                           |

在模组初始化期间、模型烘焙之前注册定义与升级规则。定义可以在加载期间的任意时点注册；重复 id 会以异常拒绝：

```java
CraftingUnitRegistry.getInstance().register(MY_UNIT_DEFINITION);
CraftingUnitTransformationRegistry.getInstance()
    .register(MY_UNIT_BLOCK, MY_UPGRADED_BLOCK, MY_UPGRADE_ITEM);
```

转换注册表驱动把基础单元方块右键升级为升级形态的规则，以及拆除升级时返还的物品。`getFamilyId()` 不同的单元不会共同组成一个合成集群，因此附加模组的单元可以彼此自由混用，但除非刻意共享家族 id，否则与 AE2 自身的单元相互独立。

客户端的已成形模型通过 `ae2.api.client.crafting.ICraftingUnitClientRegistry` 在客户端初始化阶段提供：

```java
CraftingUnitClientRegistry.getInstance().registerModelProvider(MY_UNIT_ID, MY_MODEL_PROVIDER);
```

注册表单例目前位于 `ae2.core.registries`（`CraftingUnitRegistry`、`CraftingUnitTransformationRegistry`、`CraftingUnitClientRegistry`）；`ae2.api.crafting.cpu` 与 `ae2.api.client.crafting` 中的接口是稳定契约。

## 网络与节点

AE2 核心系统的工作方式是：把由方块实体或部件等游戏内对象创建并持有的网络节点组装成网络。网络永远不会被直接创建；它们随着网络节点的创建，以及通过世界相邻关系或显式虚拟连接进行的连接与断开而自动形成和解散。

**注意：** 网络纯粹是服务端概念，客户端上不存在网络。

### 节点所有者与监听器

每个节点都由一个游戏内对象拥有。所有者可以是方块实体、部件、物品宿主，或其他需要参与网络的对象。所有者不需要实现专用的 API 接口，这使得把既有游戏对象接入 AE2 成为可能，而不必把所有宿主类强行纳入同一个继承模型。

节点通过监听器（`IGridNodeListener<T>`）与其所有者交互。所有者与监听器一起传给 `GridHelper.createManagedNode(owner, listener)`。把监听器独立出来，既允许单个监听器实例被复用，又能对所有者保持类型安全访问。

监听器负责把节点事件适配回宿主行为。典型动作包括：节点数据变化时把方块实体标记为脏、可见连接变化时刷新客户端渲染，以及能量、频道或网络引导状态变化时更新方块状态。

**示例：**

```java
class MyTileListener implements IGridNodeListener<MyTileEntity> {
    static final MyTileListener INSTANCE = new MyTileListener();

    @Override
    public void onSaveChanges(MyTileEntity nodeOwner, IGridNode node) {
        nodeOwner.markDirty();
    }

    @Override
    public void onStateChanged(MyTileEntity nodeOwner, IGridNode node, State state) {
        // 例如：更新方块状态、刷新渲染，或将方块实体同步到客户端。
    }
}
```

```java
class MyTileEntity extends TileEntity {
    private final IManagedGridNode mainNode =
        GridHelper.createManagedNode(this, MyTileListener.INSTANCE);
}
```

### 托管网络节点

`IManagedGridNode` 简化了网络节点的创建与销毁生命周期，并集中管理节点配置。托管网络节点可以在两个逻辑侧构造：客户端侧永远不会暴露服务端网络节点；服务端侧在 `create(World, BlockPos)` 成功后变为就绪。

你的游戏对象应在以下事件时通知托管节点：

* 当游戏对象从 NBT 数据加载时调用 `loadFromNBT`。这必须发生在 `create(World, BlockPos)` 之前。
* 当所有者已进入世界且可以建立对外连接时调用 `create(World, BlockPos)`。对方块实体，使用 `GridHelper.onFirstTick` 把创建推迟到方块实体位于正在 tick 的区块中。
* 当游戏对象保存到 NBT 数据时调用 `saveToNBT`。
* 当游戏对象失效、被移除或卸载时调用 `destroy`。

托管节点还负责配置网络行为：用 `setFlags` 设置网络标志，用 `setIdlePowerUsage` 设置被动能耗，用 `setGridColor` 限制相邻同色连接，用 `setVisualRepresentation` 设置 UI 展示，用 `setOwningPlayer` 或 `setOwningPlayerId` 设置安全所有权。

### 世界内节点

最主要的网络节点类型是世界内网络节点。它在通过 `IManagedGridNode.create(World, BlockPos)` 创建时需要 `World` 与 `BlockPos`。AE2 会自动尝试与相邻的世界内网络节点建立外部连接。

世界内节点可以有选择地暴露在特定面或所有面上。暴露面可以在节点创建后通过 `setExposedOnSides(...)` 更改，更改会触发重新寻路。对于需要挂到网络上、但对常规世界邻接隐藏的节点，使用 `setInWorldNode(false)`。

要把实际的 `IGridNode` 暴露给其他系统，可通过合适的 Capability 或宿主接口（例如 `IInWorldGridNodeHost`）返回 `IManagedGridNode.getNode()`。

### 虚拟节点

虚拟节点不会自动与附近的世界节点建立连接。它允许附加模组构建不由常规方块邻接表示的 ME 网络拓扑。

虚拟连接必须通过 `GridHelper.createConnection(IGridNode, IGridNode)` 显式创建。单条连接可以通过销毁对应节点移除；附加模组一次移除多条连接时，应使用 `GridHelper.destroyConnections(Collection<? extends IGridConnection>)`。批量入口会在修改前校验参数，对重复连接按身份去重，在回调前解绑两端，并对最终连通分量各处理一次。该操作同步执行，必须在服务端线程调用。

### 节点服务

节点所有者可以通过 `IManagedGridNode.addService(...)` 向节点添加服务。服务以继承 `IGridNodeService` 的接口表示，让节点可以选择加入额外的网络托管行为。

节点服务通常由网络服务消费。例如：刻调度服务寻找 `IGridTickable`，存储服务寻找 `IStorageProvider`，合成服务寻找合成提供方节点服务。这种模型把可选行为附着在需要它的节点上。

### 网络服务

每个网络为连接到它的机器提供若干服务。

AE2 通过 `GridServices` 提供默认服务，附加模组也可以在那里注册自己的网络级服务。服务可通过 `IGrid#getService` 传入服务接口获取。对 AE2 的默认服务，`IGrid` 还提供 `getStorageService()`、`getCraftingService()` 等便捷方法。

#### 能量

**服务接口：** `IEnergyService`  
**便捷获取：** `IGrid.getEnergyService()`

该服务允许从网络的能量存储中取出能量或向其中注入能量，包括能量元件、网络内部存储以及其他接入网络的能源提供方。

能源提供方实现 `IAEPowerStorage`。`injectAEPower(...)` 必须返回有限、非负且不大于请求量的剩余量；模拟操作不得修改存储或发出事件。若实现可以直接计算容量或传输限制，应覆盖 `getExtractableAEPower(double)` 与 `getReceivableAEPower(double)`；默认实现使用模拟操作。这两个查询必须无副作用，并返回不超过参数的有限非负值。能源服务操作之外的数值变化必须发送 `GridPowerStorageChanged(ChangeType.VALUES_CHANGED)`；路由或容量变化使用 `ChangeType.ROUTING_CHANGED`。这些回调必须在所属网络的服务端线程同步执行。

能源服务按已注册提供方缓存原始数值贡献，数值变化事件只刷新事件指出的来源。某个提供方返回非法值时，仅该来源在本次刷新中被隔离并按零贡献处理，不得使其他能源提供方失效；后续有效变化事件可以使其恢复。已删除的 `PowerStorageSnapshotBuilder` API 不应由附加模组实现。

#### 刻调度

**服务接口：** `ITickManager`  
**便捷获取：** `IGrid.getTickManager()`

AE2 为接入网络的机器提供了先进的刻调度系统，具备以下特性：

* 无需是可 tick 的方块实体即可被调度
* 可变 tick 频率
* 设备没有工作时休眠
* 在某些事件（如邻块变化或有新工作可用）时唤醒休眠设备

网络的 `ITickManager` 服务处理该调度系统的网络侧部分，提供管理网络节点休眠与唤醒状态的 API。

`ae2.api.networking.ticking.TickSnapshot` 暴露刻管理使用的可变计时汇总。节点移除或最大耗时降低后，`cpuMax()` 会延迟重算，因此读取它可能遍历当前节点计时条目；`reset()` 会清除所有节点及分类计时数据。

要参与刻调度系统，你的网络节点必须提供 `IGridTickable` 节点服务。`ITickManager` 在你的节点加入网络时对该服务的存在做出反应。`IGridTickable` 返回 `TickingRequest` 描述期望的响应速度，然后每次 tick 返回 `TickRateModulation` 来加速、减速、休眠或保持当前频率。

#### 存储

**服务接口：** `ae2.api.networking.storage.IStorageService`  
**便捷获取：** `IGrid.getStorageService()`

网络中的存储以挂载的 `MEStorageMonitor` 物品栏形式组织。存储服务通过 `getInventory()` 把统一的网络物品栏暴露为 `MEStorageMonitor`，通过 `getCachedInventory()` 提供其共享的聚合 `KeyCounter`，并管理来自节点与全局提供方的 `IStorageProvider` 挂载。

`MEStorage.getEstimatedStackCount()` 可为 `getAvailableStacks()` 提供容量估计。优先返回能直接取得的主键种类数，未知时返回 0，不要为此刷新库存。估计值仅用于预分配新的 `KeyCounter`，枚举仍须返回全部可见条目。

聚合缓存在首次访问时通过枚举全部挂载构建。之后的内容变化通过 `MEStorageChangeListener.onStackChange(...)` 的带符号增量同步更新。只有在挂载结构变化或某个监视器调用 `onListUpdate()` 之后，才会重新进行一次完整枚举。返回的 `KeyCounter` 是共享的，调用方不得修改。

`getInventory()` 的使用方可以注册自己的 `MEStorageChangeListener`，先完整枚举一次，然后应用收到的同步带符号增量。正增量表示某个键的数量增加，负增量表示减少。`onListUpdate()` 表示无法用精确增量描述的结构性变化，会请求一次新的完整枚举；对普通内容变化而言，它不能替代 `onStackChange(...)`。

存储监听节点还可以覆盖 `IStorageWatcherNode.onStackChange(AEKey, long, long)`，同时接收变化后的绝对网络数量与变化前的绝对网络数量。该重载默认调用原有回调，因此既有监听器仍保持源码兼容。两个数量均为非负值，并描述同一次同步更新。

对于稳定且较大的内部物品栏，可以额外实现 `ae2.api.inventories.VersionedInternalInventory`。`getContentsVersion()` 必须是单调递增、无副作用的版本值；可见槽内容、数量、NBT 或槽位可见性每次真实变化（包括通过其他 facade 的变化）都必须递增，模拟操作不得递增。消费者可以在物品栏对象、大小和版本均未变化时跳过槽位枚举。该接口只规定生命周期顺序，不使物品栏访问变为线程安全。

由节点提供的存储应以节点服务的形式实现 `IStorageProvider`。节点加入或离开网络时，存储服务会自动调用 `mountInventories(...)` 挂载或卸载它。当存储由某个网络服务而非单个节点提供时，可以通过 `IStorageService.addGlobalStorageProvider(...)` 添加全局存储提供方。

`IStorageMounts.mount(...)` 只接受 `MEStorageMonitor`。每个挂载到网络上的物品栏，都必须在注册的服务端线程上，把每次可见内容变化作为带符号增量恰好同步上报一次。只实现 `MEStorage` 的网络挂载不受支持。如果某个挂载无法把结构性变化表示为精确增量，必须调用 `onListUpdate()`，让网络重新进行一次权威枚举。

当存储提供方因外部事件或配置更改而需要移除、添加或重建挂载时，节点提供方调用 `IStorageProvider.requestUpdate(managedNode)`，全局提供方调用 `refreshGlobalStorageProvider(...)`。

`StorageCell` 继承自 `MEStorageMonitor`。因此由 `ICellHandler` 返回的自定义元件与任何其他网络挂载一样，承担同步上报带符号增量的义务。一次 `MODULATE` 插入或抽取必须把实际可见的增加或减少量恰好上报一次；`SIMULATE` 操作不得上报变化。移除监听器后必须停止后续所有回调，监视器在分发回调前必须校验注册令牌。

外部物品或流体处理器可以额外实现 `ExternalStorageMonitor`。存储总线会在挂载时枚举该处理器一次，之后改为消费精确的带符号增量而不是轮询它。处理器在监听器注册时会收到处于激活状态的 `StorageFilter`，之后必须在注册的服务端线程上同步上报每次内容变化。无法用增量表达的结构性变化使用 `onListUpdate()` 并触发一次新的枚举。这只是针对相邻 Forge 物品或流体处理器的可选优化；未实现该接口的处理器继续使用存储总线的自适应周期扫描。

展示整个网络物品栏的网络终端宿主可以重写 `ITerminalHost.getGridStorageService()`。终端容器使用返回的服务标识订阅共享的网络监视器，而不是每个刻独立枚举同一网络。便携元件、ME箱子等本地终端必须保持默认的 `null`；可重连的宿主在断开时应返回 `null`，重连后返回当前服务。

#### 自动合成

**服务接口：** `ICraftingService`  
**便捷获取：** `IGrid.getCraftingService()`

该服务提供对可合成样板、合成 CPU、任务计算、任务模拟、任务提交与活动请求跟踪的访问。可合成键通过该服务查询，而不是作为普通的网络存储内容上报。

`getCraftablesVersion()` 返回一个单调递增的版本号，每当可合成资源集合可能发生变化时它都会改变。使用方可以记录上次观察到的版本号，在版本号不变期间避免再次调用 `getCraftables(...)`。该值只描述可合成提供方的结构，不能替代存储监视器的变化通知。

##### 在合成状态列表中分组 CPU

合成 CPU 可以声明自己属于某个分组，从而在合成状态 CPU 列表中与同组成员保持相邻。它面向那些由同一个物理多方块结构承载多台 CPU 的机器，使这些 CPU 在视觉上聚在一起，而不是散落在列表各处。

在 CPU 上覆盖 `getCpuListGroup()` 并返回 `CraftingCpuGroup`：

```java
@Override
public CraftingCpuGroup getCpuListGroup() {
    return new CraftingCpuGroup(this.groupId, this.memberOrdinal);
}
```

`groupId` 必须按分组实例而非机器类型保持唯一，这样同种机器的两个独立多方块结构才会形成两个独立分组。`memberOrdinal` 决定组内成员的顺序；序号相同的成员保持当前排序模式产生的相对顺序。

分组在服务端与客户端都是在排序之后应用的，因此与玩家选择的排序模式相互正交：整个分组占据其中排序最靠前的那个成员的位置，除了让各分组连续之外，分组不会改变列表的其他顺序。返回默认值 `null` 表示该 CPU 不参与分组。

也可以通过覆盖 `getUnfocusedCpuListBackgroundIcon()` 与 `getFocusedCpuListBackgroundIcon()`，返回经 `Icon.register(...)` 注册的图标，从视觉上区分分组成员。行背景图标必须已注册且尺寸恰好为 67x22 像素。

#### 合并样板推送

合成提供方可以通过 `ICraftingProvider.canMergePatternPush(IPatternDetails)` 将某个样板加入合并推送路径。该方法只决定 CPU 是否可以使用特殊的批处理路径；若返回 `false`，CPU 必须使用常规的单样板分发尝试，且不得调用 `getMaxPatternPushMultiplier(...)`。

当 `canMergePatternPush(...)` 返回 `true` 时，CPU 会调用 `ICraftingProvider.getMaxPatternPushMultiplier(IPatternDetails, int maxMultiplier)`。实现必须返回 `0` 到 `maxMultiplier` 之间的值。返回 `0` 表示该提供方在本轮对该样板当前不可用：CPU 不会提取输入、不会消耗能量，也不会在该轮为该提供方回退到单样板推送。

合并推送 `N` 份，在输入、预期产物和合成 CPU 操作能耗上等价于 `N` 次连续成功的单样板推送。无法保证这一等价性的附加模组提供方应从 `canMergePatternPush(...)` 返回 `false`。

相邻合成机器可以实现 `ae2.api.implementations.blockentities.IPatternProviderBatchTarget`，按接收面报告最大接收份数。探测时的 `inputs` 只包含**一份样板**的原料，探测不得改变机器状态。CPU 可以根据库存、能量和操作预算缩小批次，也可以放弃本次尝试。没有批量接口的机器仍可通过 `ICraftingMachine.pushPattern` 接收单份样板。

实际调用 `pushPattern` 时，输入计数器包含**整批原料**。返回 `false` 表示没有接收任何原料，CPU 会收回全部输入，不扣能量，也不登记预期产物。只要实际接收了任意原料，供应器就承担整批交付责任并返回 `true`。未送达的差额和完全被拒收的其他原料会进入缓存，随网络调度定时补发。CPU 只为这批任务记账一次。

内置供应器在写入前确定所有目标，联合模拟共享的物品槽和流体罐。每个普通出料面和每个 P2P 出口各自维护待发缓存。某个目标有余料时，只暂停向该目标发配新批次，其他目标继续参与轮询。阻挡模式仍按设置生效，红石锁和产物返回锁仍作用于整个供应器。分面模式下，所有原料类型都找到可用目标后才开始投料。

补发沿用原出料面。P2P 补发还会核对原输入端、频率、出口维度、坐标和朝向。出口断线时保留余料，重连后继续补发。补发不推进轮询，也不重复消耗 CPU 操作次数或能量。重载世界或取消 CPU 任务不会收回已交付给供应器的原料。

部分旧存档的 P2P 待发记录缺少原出口信息。供应器识别到这种歧义时会保留原料，避免误投到其他机器。拆除供应器即可取回这部分原料。

#### 样板容器与组装样板

样板管理终端的提供方通过公开的 `ae2.helpers.patternprovider.PatternContainer` 类型暴露其样板物品栏。`PatternContainer.isAssemblerPatternContainer()` 是类型边界，而不只是 UI 提示。返回 `true` 的容器只接受并只展示组装样板；返回 `false` 的容器只接受并只展示非组装样板。AE2 在为样板管理终端收集提供方物品栏、通过终端插入样板、快速移动样板、检查重复样板以及向合成服务发布样板时，都会使用这一边界。

组装样板实现 `ae2.api.crafting.IAssemblerPattern`，由分子装配室等机器在内部执行。`canSubstitute()` 允许使用配方接受的替代物品，包括配方通过 Forge 矿物词典声明的候选物品。规划器优先使用可用库存，再合成缺少的部分。整张合成表仍须能产出样板记录的物品。

`PatternDetailsHelper.encodeCraftingPattern` 的最后一个参数控制直接流体输入。如果排空装液容器得到的空容器与配方在该槽位返还的物品完全一致，AE2 会在编码时将流体键和用量写入样板。供应器应按 `getInputs()` 或 `AECraftingPattern.getSparseInputs()` 提供流体。该槽位只消耗指定流体，不返还空容器。会消耗容器本身的配方仍需提供实物。`AECraftingPattern.getRecipeInputs()` 保留编辑用的物品格，`isFluidInputEnabled()` 记录编辑器开关。`canSubstituteFluids()` 表示执行时能否在流体和实物容器之间选择，AE2 自带的合成样板始终返回 `false`。

这一区分对附加模组提供方很重要：普通样板供应器可以假设非组装样板的输入是固定的键和固定的键类型。如果附加模组的样板需要替换输入，应使用组装样板实现，并通过组装样板容器暴露。

#### 只读样板容器

样板容器可以通过重写 `PatternContainer.isReadOnly()` 并返回 `true` 来退出玩家编辑：

```java
@Override
public boolean isReadOnly() {
    return true;
}
```

它适用于样板物品栏是生成得来、计算得来，或以其他方式并非玩家所有的机器，例如样板由外部机器自身配方列表支撑的供应器。这类容器保留其常规的可见性、排序、命名与分组行为，但所有终端都会将其槽位视为只读：

* 在样板管理终端中，无法向槽位插入、从槽位提取、交换样板，也无法用 Shift 点击移出样板。
* 无法向其中快速移动样板。
* 无法向其中移动整片区域的样板（`MOVE_REGION`）。
* 无法从样板编码终端向其中上传编码样板。

所有限制都在服务端执行，因此被修改的客户端无法绕过。该标记同时会下发到客户端，使样板管理终端禁用槽位交互、并在快速移动时跳过只读提供方，从而不会向玩家提供会被服务端拒绝的操作。

样板槽为空时只读容器不会显示。一个既是只读、其 `getTerminalPatternInventory()` 又不含任何样板的容器，会在所有显示模式下从样板管理终端中隐藏，包括 `ALL`。这能让尚无生成样板的机器不出现在终端里，而不是显示一个空供应器。确实拥有样板的实例会照常列出，因此这只是收窄可见性，而不是彻底隐藏该类供应器。要让终端看到它，该供应器仍必须能在其网络上被发现为活跃提供方。

### 缺失合成原料时的强制启动

合成计算现在可以产出即使缺少部分原料也具备提交条件的计划。这主要被玩家的合成确认流程使用，同时也可通过显式选择加入向自动化开放。

`ICraftingPlan.missingItems()` 始终报告计划缺失原料的总量。带有缺失物品的计划仍可具备提交条件；此时 `ICraftingPlan.simulation()` 保持 `false`，任务开始后缺失物品会被转换为 CPU 的 `waitingFor` 请求。

希望按完整的请求量进行规划（包括缺失分支）时，使用 `CalculationStrategy.REPORT_MISSING_ITEMS`；希望 AE2 把请求量缩减为当前可立即合成的量时，使用 `CalculationStrategy.CRAFT_LESS`。

`ICraftingService` 为显式强制提交提供了重载：

```java
ICraftingSubmitResult submitJob(
    ICraftingPlan job,
    @Nullable ICraftingRequester requestingMachine,
    @Nullable ICraftingCPU target,
    boolean prioritizePower,
    IActionSource src,
    boolean forceStart);
```

`forceStart` 为 `true` 时，允许提交带有缺失原料但具备提交条件的计划。合成 CPU 会提取当前所有可用的输入，把剩余缺失量放入等待列表，并在这些物品稍后通过正常合成或外部插入到达时继续任务。

旧的 `submitJob(...)` 签名保持保守，行为等同 `forceStart = false`。

自动化可以通过实现 `ae2.api.networking.crafting.ICraftingForceStartRequester`（`ICraftingRequester` 的直接扩展）选择加入：

```java
public interface ICraftingForceStartRequester extends ICraftingRequester {
    boolean canForceStartCrafting(ICraftingPlan plan);
}
```

`MultiCraftingTracker` 在计算完成后检查该接口。如果请求方返回 `true`，它会向 `ICraftingService.submitJob(...)` 传递 `forceStart = true`。未实现该接口或返回 `false` 的请求方保持保守行为。

当前实现该契约的内置自动化请求方：

* `ae2.helpers.InterfaceLogic`
* `ae2.parts.automation.ExportBusPart`

两者都使用已安装的 AE2 合成卡升级来决定是否允许强制启动。只有当请求方装有启用了强制启动模式的合成卡时才会选择加入。这让常规自动化保持保守，同时仍允许显式的机器驱动强制合成。

#### 寻路

**服务接口：** `IPathingService`  
**便捷获取：** `IGrid.getPathingService()`

该服务提供网络的频道与控制器/寻路状态。节点可以用它检查网络是否正在引导，以及频道需求当前是否满足。

当前频道分配模式通过 `IPathingService.channelMode()` 获取。

#### 空间 I/O

**服务接口：** `ISpatialService`  
**便捷获取：** `IGrid.getSpatialService()`

该服务提供当前定义的空间区域的信息，包括边界、有效性、世界和所需能量。

##### 可选空间事务宿主

在载入受管维度前注册 `SpatialStorageTransactions.Handler`。未受管的世界保留 AE2 原有同步交换。受管端口仅接受内建空间元件，递交前发送一次可取消的 `GridSpatialEvent`，并在有待处理操作时锁住两个槽位。宿主负责解析存量 plot 或预留固定 ID 和原点。区域坐标包含塔的边界，实际搬运范围为 `min + 1` 到 `max - 1`，包含端点。

1. 以 `Operation.write()` 和操作 UUID 记录事务，保护端口实例、输入槽、两个区域和 plot。后台仅使用脱离世界的数据。重启后先恢复受影响区块的日志，再让世界使用这些区块。`SpatialStorageTransactions.loadedPort` 可在主线程重新找到已就绪的端口。
2. 在最终提交时调用 `Port.prepareCommit(Operation)`。它复核端口与槽位版本、输入物品、所有者、区域和供电，返回固定从槽 0 转入槽 1 的端口前后像以及 `Commit.power()`。从核对到发布并送达回执期间，宿主必须持续保护这批状态。状态变化时丢弃旧快照并重新核对。
3. 能源前像使用 `SpatialEnergyStorage.matches` 校验。恢复时也可用 `matchesApplied` 检查已安装的后像。`patch` 生成脱离世界的能源后像，同两个区域、端口和 plot 元数据一并持久提交。旧储能源首次写入事务版本前须保护原方块实体实例。落盘后先逐项 `apply`，整批安装完成再 `publish` 刷新供电路由。恢复时不重新抽能。
4. 通过 `SpatialStoragePlotManager.applyCommittedPlot` 发布固定 plot 行，再回传 `Port.finish(operation, COMMITTED)`。拒绝回执表示所有差量都未提交。宿主须保留未确认回执、禁止复用已释放的 plot ID，并通过 `Handler.submitFree` 处理受管 free/reset。

受管能源支持普通及致密能源元件和 ME 控制器。创意及调试供电无需扣能。如果正常供电顺序需要使用网格内部缓冲、无法固定寻址的第三方储能源，或交换体积及外框内的储能源，受管提交会拒绝。托管扣能会刷新余额和路由，暂不计入滚动耗能速率统计。

跨 tick 发布时，在服务端主线程先调用 `Port.tryAcquire(operation, commit)`，再按供电计划的顺序用 `SpatialEnergyStorage.tryAcquire(world, change)` 取得各储能源的租约。落盘前核对端口和能源前像，落盘后先安装全部能源后像，再发布能源更新并调用端口租约的 `finish()`。输出槽在端口租约关闭前保持锁定。成功或失败都按逆序关闭租约。宿主负责保护世界、区块和方块实体实例，恢复时沿用已记录的后像。

可搬方块实体由 `BlockEntityMoveStrategies.capture(MoveId, TileEntity)` 在完整且受保护的源索引上捕获，由 `relocate(CapturedMove)` 纯转换为目标 NBT。其键包含操作 UUID 和有方向的两个端点。通过 `ITransactionalBlockEntityMoveStrategy` 声明可重复且无副作用的转换。未经声明的旧策略和空间锚会阻止受管交换。宿主必须处理外框写入、计划刻、实体和通知的事务语义，无法处理时应拒绝。

`BlockEntityMoveStrategies.tryAcquireNative(UUID, TileEntity)` 在服务端主线程锁住已审计的内建实例。取租后，用同一个操作 UUID 重新核对源 NBT。私有目的实例在装入 NBT 并设置服务端世界和坐标后也可取租。持有期间，库存和流体处理器拒绝转移，先前缓存的处理器也受限，读取得到独立数据。旧源从实体索引移除后调用 `retire()`，再关闭租约。关闭目的或放弃搬运的源租约会恢复访问，已退休实例则保持失效。区块保护和发布由宿主负责。

## 新增升级卡或让机器可升级

相关 API：

* `ae2.api.upgrades.Upgrades` 用于管理升级卡，并将其与机器关联
* `ae2.api.upgrades.UpgradeInventories` 用于创建升级物品栏，供可升级机器或物品使用
* `ae2.api.upgrades.IUpgradeInventory` 用于查询与遍历已安装的升级

### 自定义升级卡

每个升级由一个已注册物品唯一标识，称为升级卡。要创建行为类似 AE2 自带升级卡的自定义升级卡，使用 `Upgrades.createUpgradeCardItem()` 为你的卡创建物品。随后正常注册该物品，并提供它的模型与翻译键。

对于以这种方式创建的升级卡物品，AE2 会处理"受支持机器"的悬浮提示与右键插入行为。需要识别升级卡时，使用 `Upgrades.isUpgradeCardItem(...)`。

### 将升级卡与机器关联

无论你的附加模组添加的是自定义机器还是自定义升级卡，都需要把可能的升级与潜在的机器关联起来。`Upgrades.add(upgradeCard, upgradableObject, maxSupported)` 将升级卡物品与可升级的物品、部件物品或方块物品关联。

如果若干机器在悬浮提示中应被同等对待，通过 `Upgrades.add(upgradeCard, upgradableObject, maxSupported, tooltipGroup)` 传入翻译键作为 `tooltipGroup` 参数。显示升级卡的悬浮提示时，所有具有相同 `tooltipGroup` 的受支持机器会合并为一行翻译文本。AE2 对相关联的方块/部件形态以及相关联的物品/流体变体就使用了这一机制。

### 物理升级槽位

`Upgrades.add(...)` 接受的某张卡的最大数量，与机器上物理槽位的数量相互独立。机器可以故意暴露比所有受支持卡片上限之和更少的槽位，迫使玩家在兼容升级之间做取舍。

附加模组可以通过 `Upgrades.addUpgradeSlots(...)` 为现有机器贡献物理槽位：

```java
ResourceLocation id = new ResourceLocation("examplemod", "high_voltage_slot");

Upgrades.add(HIGH_VOLTAGE_CARD, MY_MACHINE_ITEM, 1);
Upgrades.addUpgradeSlots(MY_MACHINE_ITEM, id, 1);
```

贡献 id 对每个机器物品唯一。复用 id、提供非正的槽位数，或在机器的升级槽数量首次被解析之后再注册，都会抛出异常。不同附加模组的贡献 id 之间是累加的。这让"添加一张卡并附带一个槽位"的功能变得显式，同时保留机器作者的基础容量与升级取舍。

`UpgradeInventories.forMachine(machine, baseSlots, callback)` 会自动包含已注册的贡献。自定义机器物品栏应在构建物品栏时恰好调用一次 `UpgradeInventories.getMachineUpgradeSlots(machine, baseSlots)`。这两个方法都会冻结该机器后续的槽位贡献，因此请在模组初始化期间、任何机器实例被创建之前完成注册。

### 让自定义机器或物品可升级

使用 `UpgradeInventories` 创建存放升级卡的物品栏。这些物品栏使用提供的机器或物品标识决定接受哪些升级卡，并阻止不兼容的卡被插入。

它们还通过 `IUpgradeInventory` 提供便捷方法，用于快速检查某升级是否存在、统计某类升级的安装数量，以及遍历已安装的卡。

对于 `UpgradeInventories.forMachine` 创建的机器版本，请在变更回调中保存物品栏。对于 `UpgradeInventories.forItem` 创建的物品版本，升级物品栏会把更改直接写入提供的 `ItemStack` NBT。物品版本还接受可选的变更回调。

## 扩展内置网络逻辑

`GridLogicExtensions` 让附加模组在不使用 Mixin、Access Transformer 或私有字段引用的情况下，为受支持的 AE2 网络逻辑附加独立的运行时行为。当前的内置集成点是 ME接口与样板供应器的方块和部件形态。

在模组初始化期间为每个机器物品注册一个工厂：

```java
ResourceLocation id = new ResourceLocation("examplemod", "network_monitor");
GridLogicExtensions.register(MY_MACHINE_ITEM, id, MyLogicExtension::new);
```

注册 id 对每个机器物品唯一。某台机器的注册会在它的第一个逻辑实例被创建时冻结；重复或迟到的注册会抛出异常，以避免同一世界里存在扩展集不同的机器。

工厂会收到一个 `GridLogicContext`，它暴露机器物品、拥有的方块实体或部件、宿主方块、托管网络节点、动作来源、升级物品栏，以及当前目标面的快照。宿主方块是包含它的 `TileEntity`；对于部件，`getOwner()` 返回的所有者是部件本身，而宿主方块通常是线缆总线的方块实体。AE2 构建放置预览时宿主方块可能为 `null`，因此扩展不得在工厂构造或 `initialize(...)` 中依赖它。

实现 `GridLogicExtension` 以获得生命周期回调：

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
        // 在 AE2 完成升级处理后重新配置行为。
    }

    @Override
    public void onNeighborChanged(EnumFacing side) {
        // 使与该相邻面关联的状态失效。
    }
}
```

工厂先创建全部扩展；AE2 随后在完整的扩展列表挂载到所属逻辑之后调用 `initialize(...)`，因此初始化可以安全地引发后续逻辑活动。`onUpgradesChanged()` 在 AE2 原生的升级处理之后派发。邻居回调在服务端为紧邻方块的更改派发；如果扩展只处理当前输出面，应使用 `context.getTargetSides()`，因为样板供应器选中的面可能在运行时改变。

## 机器设置

机器相关的可切换设置由 `ae2.api.config.Settings` 中的 `Setting<T>` 常量建模，每个可配置行为对应一个常量（`REDSTONE_CONTROLLED`、`SORT_DIRECTION`、`PATTERN_AUTO_FILL` 等）。`RedstoneMode`、`YesNo` 等枚举形式的选项列表同样位于 `ae2.api.config`。

宿主机器通过 `IConfigManager` 暴露设置，任何实现 `ae2.api.util.IConfigurableObject` 的对象都可以获取它：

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
        // 响应设置变化：标记机器为脏、刷新 GUI 等。
    }
}
```

`getSetting(...)` 与 `putSetting(...)` 读取和写入单个值，`getSettings()` 与 `hasSetting(...)` 枚举机器支持的设置，`writeToNBT(...)`/`readFromNBT(...)` 持久化当前值。向管理器注册未注册的设置会抛出 `UnsupportedSettingException`。便携终端与无线终端等物品宿主使用 `IConfigManager.builder(ItemStack)` 构建管理器，设置会自动持久化到物品的 NBT 中。

## 无线终端

无线终端通过 `AddWirelessTerminalEvent` 注册。请在模组加载期间、AE2 完成无线终端注册之前注册你的处理器。AE2 运行完该事件后注册即被冻结；重复 id、缺少必填字段、无效的升级槽数量以及事件之后的注册都会以异常失败。

| 类                                                              | 用途                                                            |
|-------------------------------------------------------------------|-----------------------------------------------------------------|
| `ae2.api.implementations.items.AddWirelessTerminalEvent`       | 在 AE2 初始化期间注册终端定义。                                 |
| `ae2.api.implementations.items.WirelessTerminalDefinition`     | 供热键、通用终端与 GUI 使用的只读终端定义。                     |
| `ae2.api.implementations.items.WirelessTerminalDefinitionBuilder` | 注册无线终端定义的构建器。                                    |
| `ae2.api.implementations.items.WirelessTerminalApi`            | 查找辅助方法与通用终端辅助方法。                                 |
| `ae2.api.implementations.items.WirelessTerminalUpgradeHelper`  | 向所有已注册无线终端注册升级卡。                                 |

定义包含唯一 id、终端物品、图标工厂、GUI 打开器、宿主工厂、容器工厂、界面工厂、热键名称，以及该终端支持的升级槽位数。终端物品应继承 `WirelessTerminalItem`。容器工厂创建终端的服务端容器，界面工厂创建客户端界面；这使外部无线终端不必保留或依赖 AE2 的 `GuiKey`。省略 GUI 打开器的构建器重载会回退到 AE2 标准的基于物品的打开器。

`WirelessTerminalItem` 的子类可覆盖 `getTerminalSwitchButtonStyle()` 和 `getTerminalSwitchButtonIcon()`。客户端为无线通用终端的工具栏入口和弹窗中的各终端按钮调用这两个方法。`ICON` 返回 `ae2.client.gui.Icon`，`AEKEY` 返回 `AEKey`，`CUSTOM` 返回 `WirelessTerminalIconRenderer`。非物品类型的 `AEKey` 需要已注册的 GUI 渲染器。自绘回调以图标区域的左上角为原点，收到 Minecraft 实例、图标区域宽高、帧插值和按钮的悬停、启用状态。默认使用 `AEKEY` 和终端注册的物品图标。

注册示例：

```java
AddWirelessTerminalEvent.register(event -> event.builder(
        "example",
        MY_WIRELESS_TERMINAL,
        (stackItem, terminalItem, player, locator, returnToMainContainer) -> {
            // 返回你的 WirelessTerminalGuiHost 实现。
            return new MyWirelessTerminalGuiHost(stackItem, terminalItem, player, locator, returnToMainContainer);
        },
        (definition, inventory, host) -> new MyWirelessTerminalContainer(definition, inventory, host),
        (definition, container, inventory) -> new MyWirelessTerminalScreen(container, inventory),
        terminal -> new ItemStack(terminal))
    .hotkeyName("wireless_example_terminal")
    .upgradeSlots(2)
    .addTerminal());
```

不接受升级卡的终端使用 `noUpgrades()`。`upgradeCount(int)` 是 `upgradeSlots(int)` 的别名。

`WirelessTerminalApi.wirelessTerminals()`、`ofId(...)`、`ofItem(...)` 与 `ofStack(...)` 暴露已注册的定义。`makeUniversalTerminal(...)`、`mergeUniversalTerminal(...)` 与 `selectTerminal(...)` 是处理无线通用终端的辅助方法。缺失或未注册的终端定义会被通用终端选择界面与热键查找忽略。

要让一张升级卡对所有已注册的无线终端可用，调用 `WirelessTerminalUpgradeHelper.addUpgradeToAllTerminals(upgradeCard, maxSupported)`。`maxSupported` 传 `0` 表示使用各终端定义自身的升级槽位数。无线通用终端获得各已注册终端受支持数量的合计值。

### 样板管理终端快速移动目标

样板管理终端可以把合成样板快速移动到兼容的样板供应器。

对合成样板而言，兼容性通过 `ae2.api.implementations.items.ICraftingPatternQuickMoveHost` 声明。

在以下两者之一上实现该标记接口：

* 物品——当样板供应器组的图标是普通物品时
* 方块——当样板供应器组的图标由 `ItemBlock` 表示时

AE2 在评估某个样板供应器组能否进行合成样板快速移动时，先检查该组图标物品是否实现 `ICraftingPatternQuickMoveHost`；若未实现且图标物品是 `ItemBlock`，再检查其背后的方块是否实现同一接口。

这让附加模组可以把自定义机器选择加入样板管理终端的合成样板快速移动行为，而无需硬编码具体的 AE2 方块 id。

## 样板星图调度台的编码类型

在客户端和服务端的公共初始化阶段注册 `ae2.api.starmap.StarmapEncoder`。编码器和客户端面板共用同一个稳定的类型 ID。以下示例中的 `CrystalEncoder` 和 `CrystalPanel` 由附属提供。

```java
// 公共初始化。CrystalEncoder.id() 返回 CrystalEncoder.TYPE（example:crystal）。
StarmapEncoders.register(new CrystalEncoder());

// 客户端初始化。CrystalEncoder.icon() 在客户端返回 ClientIcons.CRYSTAL。
ClientIcons.CRYSTAL = Icon.register(CrystalEncoder.TYPE);
StarmapClientEditors.register(CrystalEncoder.TYPE, CrystalPanel::new);
```

图标和面板类放在客户端代码中，编码器的 `icon()` 覆写方法标记为 `@SideOnly(Side.CLIENT)`。模式按钮和右键选择器共用 `icon()` 返回的一个 `ae2.client.gui.Icon`，左键按注册顺序循环。示例图标的资源路径为 `assets/example/textures/guis/icons/crystal.png`，模式名称的语言键为 `starmap.encoder.example.crystal`。

- **读取与编码。** `open(IPatternDetails)` 将支持的样板读为 `StarmapPatternForm`，遇到其他类型返回 `null`。保留选定输入、输出顺序、数量及编码器专用的 NBT 选项。`outputs().get(0)` 是主产物。`encode(World, form)` 应按当前世界的配方规则校验提交的槽位、数量和选项，失败时返回 `ItemStack.EMPTY`。客户端也会调用此方法生成预览，因此该方法应保持世界与库存状态不变。成功返回的物品必须能被解码，其样板定义与物品匹配，且本编码器能通过 `open` 读回。
- **JEI 导入。** 在 `importRecipe(category, recipeId, inputs, outputs)` 中将支持的配方类别转为带有本类型 ID 的表单。每个槽位携带有序的候选材料，配方 ID 可能为 `null`。返回 `null` 会交由后续适配器处理。JEI 查询导入按钮是否可用时也会调用此方法，适配器应保持无副作用。
- **客户端面板。** 通过 `ae2.api.client.starmap.StarmapClientEditors` 注册面板工厂。`StarmapEditorPanel` 收到的坐标以嵌入区左上角为原点。通过 `context.form()` 读取表单，可写时用 `context.setForm(...)` 提交本地修改。`ingredientAt` 提供指针下可查询配方的材料，`ghostAreas` 和 `placeGhost` 处理虚拟槽位拖入。焦点和临时控件状态由面板实例保存。
- **供应器和库存操作。** `accepts(target, pattern)` 指定适用的供应器。确定、上传和取出实体样板由调度台统一处理。服务端复核实际目标和只读状态，新增实体副本时从 ME 库存扣除空白样板。

## 客户端集成 API

以下扩展点把附加模组的功能集成进 AE2 终端 GUI。它们仅限客户端：请从客户端初始化阶段注册，并且绝不要在专用服务器上调用。

### 样板导入优先级

从 HEI/JEI 向样板编码终端导入配方时，每个原料槽可能包含多个候选变体。`ae2.api.client.PatternImportPriorities.register(priority)` 注册的 `PatternImportPriority` 实现决定把哪个候选写入终端。

实现需要提供稳定 id、显示名称、可选的悬浮提示行，以及 `matches(context, candidate)` 判定。优先级按玩家配置的顺序求值，第一个命中的实现选中该候选。`PatternImportPriorityContext` 暴露活动终端容器、客户端 repo 视图、HEI 书签快照，以及 `isBookmarked(...)`、`isCraftable(...)`、`isStored(...)` 等便捷判定。AE2 内置了 HEI 书签、可合成与已存储三个优先级；玩家可以在样板导入优先级设置界面对所有优先级重新排序。

### 终端设置页面

`ae2.api.client.terminalsettings.TerminalSettingsPages.register(provider)` 在不触碰宿主工具栏的情况下，为终端设置 GUI 添加页面。提供方提供稳定 id、工具栏图标、本地化标题和 `isVisible(context)` 判定，并为每个 GUI 实例创建一个 `TerminalSettingsPage`。页面接收生命周期回调（`init`、`update`、`drawBackground`、`drawForeground`、`keyTyped`、`onClosed`），并通过上下文构建控件；上下文暴露复选框、文本框、按钮与标签工厂。布局、工具栏按钮与页面选择由宿主负责。

### 样板供应器工具栏事件

`ae2.api.client.PatternProviderGuiInitEvent` 在样板供应器 GUI 创建完内置工具栏按钮后发布到 Forge 事件总线。附加模组通过 `event.addToLeftToolbar(button)` 追加自己的控件，并可通过 `event.getHost()` 读取 `PatternProviderLogicHost`。

### 合成任务状态事件

当客户端收到本地玩家发起的合成任务已开始、已取消或已完成的通知时，`ae2.api.client.CraftingJobStateEvent` 会发布到 Forge 事件总线。它提供任务 id、合成目标键、请求数量与剩余数量，以及一个 `CraftingJobState`。

```java
@SubscribeEvent
public void onCraftingJobState(CraftingJobStateEvent event) {
    if (event.getState() == CraftingJobState.FINISHED) {
        // 对完成的任务作出响应。
    }
}
```

该事件在 AE2 执行自身处理（例如完成提示 toast）之前发布，因此无论玩家是否携带无线终端，监听方都能收到通知。由于服务端只会把这些更新发送给发起请求的玩家，事件仅上报本地玩家所拥有的任务，并且永远不会在专用服务器上触发。监听方抛出的异常会被记录并吞掉，以免有缺陷的附加模组破坏任务跟踪。

### 配方转移事件

当向样板编码终端的配方转移已被解析成将要写入的槽位之后，`ae2.api.client.PatternRecipeTransferEvent` 会发布到 Forge 事件总线。事件在客户端发布，位于 AE2 解析完配方之后、任何数据包发往服务端之前，因此监听方仍能改写本次转移的内容。

`getRecipeCategoryUid()` 与 `getRecipeCategoryTitle()` 描述配方类型：UID 是 HEI/JEI 的配方分类 id，标题在客户端解析、已经是本地化文本，分类未知时为 `null`。

`getInputSlots()` 与 `getOutputSlots()` 暴露将要写入的 ingredient。每个 `ae2.api.client.PatternRecipeTransferSlot` 都可读写：`setStack(...)` 替换该槽的 ingredient，`setStack(null)` 或 `clear()` 将其留空；写入 stack 的 key 总会并入该槽的候选列表，这正是配方类型得以保留的原因。处理样板转移时，槽位下标就是编码后的输入/输出槽下标，空槽在写入前会被丢弃并打包；合成样板转移时 `getInputSlots()` 恒为 9 项、下标即 3×3 合成格位置，`getOutputSlots()` 为空，改写 ingredient 后若格子与服务端配方不再匹配，AE2 会回落到正常配方查找。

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

监听方可以用 `event.setCanceled(true)` 放弃整次转移：AE2 不写任何槽位、不切换终端模式、不发任何数据包。该事件永远不会在专用服务器上触发。监听方抛出的异常会被记录并吞掉，不会破坏转移；异常之前设置的取消状态依然生效。槽位的候选列表可以通过 `getCandidates()` 增删；过大的候选集会交由服务端校验，若载荷超出网络上限，AE2 会丢弃配方类型而不是让转移失败。

## 存储管理终端集成

存储管理终端通过可插拔的扫描器发现存储目标、存储总线和子网。附加模组在通用初始化阶段通过 `ae2.api.cellterminal.CellTerminalApi` 注册自己的扫描器与目标解析器：

```java
CellTerminalApi.registerStorageScanner(MY_STORAGE_SCANNER);
CellTerminalApi.registerStorageTargetResolver(MY_STORAGE_TARGET_RESOLVER);
```

扫描器实现 `CellTerminalScanner.Storage`、`.Bus` 或 `.Subnet` 变体之一，并从 `scan(grid)` 返回对应的 `CellTerminalTarget` 子类型。目标携带 `CellTerminalTargetLocator`，以便服务端动作稍后重新解析当前存活的世界对象。任何暴露可写目标的扫描器都必须注册对应种类的解析器，否则服务端 GUI 动作会快速失败。

`CellTerminalCapability` 枚举了目标的可选能力（内容预览、元件槽写入、分区与文本分区写入、自动分区等），调用方据此决定提供哪些页面与动作，而无需依赖 AE2 实现类。终端宿主实现 `CellTerminalContainerHost`，为存储管理终端容器提供网络节点、临时元件存储、子网元数据账本与连接状态。

## 可选模组集成

### 世界内部件悬浮提示

`ae2.api.integrations.igtooltip.PartTooltips` 为 AE2 为其部件渲染的世界内悬浮提示添加正文行与服务端数据，由内置的提示集成共享：

```java
PartTooltips.addBody(MyPart.class, (part, context, tooltip) -> tooltip.addLine("..."));
PartTooltips.addServerData(MyPart.class, (player, part, serverData) -> serverData.setString("state", "..."));
```

两个方法都接受可选的优先级参数，用于控制顺序。该 API 仍处于实验阶段，可能发生变化。

### 方块、实体正文和通用绘制元素

通过 `META-INF/services/ae2.api.integrations.igtooltip.TooltipProvider` 声明 `TooltipProvider` 实现。
`registerCommon` 注册服务端数据，`registerClient` 注册正文；虽然后者沿用原有名称，TOP 也会在专用服务端加载并调用正文提供方。
正文应从 `TooltipContext.serverData()` 的当次快照同时生成标签和图形，不要再次查询机器进度。

| 注册对象 | 服务端数据入口 | 正文入口 | 回调目标 |
| --- | --- | --- | --- |
| TileEntity | `addBlockEntityData(id, tileClass, provider)` | `addBlockEntityBody(tileClass, blockClass, id, provider[, priority])` | 指定 TileEntity 子类 |
| 普通方块（包括无 TileEntity 方块） | `addBlockData(id, blockClass, provider[, priority])` | `addBlockBody(blockClass, id, provider[, priority])` | `BlockTooltipTarget(world, pos, state, blockEntity)`，其中 `blockEntity` 可为 null |
| 实体 | `addEntityData(id, entityClass, provider[, priority])` | `addEntityBody(entityClass, id, provider[, priority])` | 指定 Entity 子类 |

类型筛选包含子类。优先级越小越先调用，相同优先级保持注册顺序；默认值为 `TooltipProvider.DEFAULT_PRIORITY`（1000）。
TileEntity 正文同时检查 TileEntity 类型与方块类型。数据提供方共享本次的 NBT，请使用附加模组自己的键名。
TOP 对上述三类目标均支持数据采集及正文。Waila 支持上述正文和实体数据；本分支所用的 1.12.2 Hwyla 不为无 TileEntity 的方块请求服务端 NBT，
因此此类目标的 Waila 正文不能依赖服务端数据。Waila 不会在客户端补跑服务端采集器。

`TooltipBuilder` 增加 `horizontal/vertical`、`text`、`item`、`itemLabel`、`entity(String/Entity)`、`icon` 和 `progress(long, long)`，
每个方法都有接收对应样式的重载。布局返回子 builder，元素写入当前节点；保留父 builder 可继续向父节点追加元素。
样式位于 `ae2.api.integrations.igtooltip.styles`，使用 `new ProgressStyle().width(120).numberFormat(NumberFormat.NONE)` 这样的链式设置。
未设置的属性采用后端默认值，每次插入元素时应用；修改样式不会修改已经插入的 TOP 元素。

* `LayoutStyle`：边框色、间距及 `Alignment.TOP_LEFT/CENTER/BOTTOM_RIGHT`；`borderColor(null)` 明确关闭边框。
* `TextStyle`：使用后端默认文本样式；文本本身支持格式化代码。
* `ItemStyle`：物品宽高。`EntityStyle`：实体宽高与 `scale(float)`。`IconStyle`：目标宽高和纹理宽高，`icon` 参数指定源矩形。
* `ProgressStyle`：宽高、边框色、背景色、填充色、交替填充色、文本开关、前后缀、`FULL/COMPACT/COMMAS/NONE` 数字格式、生命和护甲样式。

TOP 原样接收两个 long 参数，不经 int 或 double 转换。Waila 按插入顺序展开布局，以文本显示进度的前缀、格式化当前值和后缀；
`showText(false)` 不输出文字。Waila 保留文本和物品名称，省略物品、实体及纹理图片。旧的 builder 实现也可继承这些文本回退行为。
完整标签可放在前缀并使用 `NumberFormat.NONE`，从而在两个后端显示相同标签。例如在工位正文中：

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

能源仓同样可把 NBT 中的真实 long 电量和容量直接传给 `progress`，无需把数值转换成百分比。

### TOP 完整原生接口

核对依赖：Minecraft 1.12.2，`curse.maven:the-one-probe-245211:2667280`。
实现 `ae2.api.integrations.theoneprobe.TopIntegration` 并把实现类名逐行写入
`META-INF/services/ae2.api.integrations.theoneprobe.TopIntegration`。AE 只在收到已加载 TOP 的 IMC 回调后发现和实例化该服务，
按 ServiceLoader 发现顺序对每个实现调用一次 `register(ITheOneProbe top)`，重复 IMC 回调不会重复注册。
这个独立服务不要求普通 `TooltipProvider`、通用 builder 或 Waila 加载 TOP 类型。

扩展拿到的是实际的 `ITheOneProbe`，可直接使用全部原生入口：

| 能力 | 原生入口 |
| --- | --- |
| 普通方块、TileEntity、实体及模式和命中参数 | `registerProvider`、`registerEntityProvider`；目标也可实现 `IProbeInfoAccessor/IProbeInfoEntityAccessor` |
| 标准标题替换，保留 boolean 返回值 | `registerBlockDisplayOverride`、`registerEntityDisplayOverride` |
| 按目标调整 RF、储罐和原版提示配置 | `createProbeConfig`（读取默认配置副本）、`registerProbeConfigProvider` |
| 自定义元素 | `registerElementFactory` 返回运行时 ID；`getElementFactory`；`IProbeInfo.element`；`IElementFactory.createElement(ByteBuf)`；`IElement` 编码、测量和绘制 |
| 独立 HUD | `getOverlayRenderer().createProbeInfo/createDefaultStyle/render`；通过 `IOverlayStyle` 设置屏幕位置、背景、边框、粗细及偏移 |

元素工厂必须在客户端和专用服务端以相同顺序注册，不得按物理侧跳过工厂；TOP 1.12.2 以分配的整数 ID 编解码元素。
把返回的 ID 保存在工厂或其关联对象中，并由 `IElement.getID()` 返回，不要写死 ID。元素的正文组装、工厂和服务构造器不得调用 Minecraft 客户端字体、纹理或 GL；
这些调用放入客户端的 `IElement.render` 路径，独立 HUD 的 `render` 也只在客户端绘制事件中调用。

正文中 `tooltip.extension(TopBlockContext.class)` 或 `tooltip.extension(TopEntityContext.class)` 返回实际的 TOP 回调参数，
包含 `NORMAL/EXTENDED/DEBUG` 模式、玩家、世界、目标和原始 hit（方块的面、命中向量、pick stack 均保留）。
`info()` 始终指向当前节点，嵌套子 builder 返回子容器的 `IProbeInfo`，可在同一行混排通用元素与原生元素：

```java
var row = tooltip.horizontal(new LayoutStyle().spacing(2));
row.text(label);
row.extension(TopBlockContext.class).ifPresent(top -> top.info().element(myElement));
```

上下文和子 builder 只在本次正文回调内有效，不可缓存到后续 tick 或跨线程使用。没有对应上下文的 builder 返回 `Optional.empty()`。
需要支持未安装 TOP 的附加模组，应把这些 TOP 类引用放在独立的 TOP 集成类中；从公共正文调用此类前先检查 TOP 是否已加载。
只需要 TOP 的扩展可完全通过 `TopIntegration.register` 注册原生提供器，不必使用通用注册 API。

验收路径包括：无 TileEntity 普通方块、实体标准标题替换、混有自定义元素的嵌套行，以及独立 HUD。
自动化测试验证注册顺序与去重、命中上下文、long 传递、元素编解码、原生 boolean 结果、HUD 入口，以及不含 TOP 的 Waila 类加载。
实际字体、纹理和 GL 的视觉效果需在游戏客户端验收。

### HEI 材料转换器

安装 HEI 后，`ae2.api.integrations.hei.IngredientConverters.register(converter)` 教会 AE2 的幽灵槽拖放如何把第三方 HEI 材料类型与 AE2 `GenericStack` 相互转换。转换器声明其 `IIngredientType`，每种材料类型只接受一个转换器：AE2 内置的物品与流体转换器先注册，之后针对已被覆盖类型的注册会被忽略。

## 从旧版 AE2 API 迁移

本分支使用基于键的存储与合成 API。围绕 `IAEStack`、`IAEItemStack`、`IAEFluidStack` 与分频道物品栏构建的旧版附加模组需要迁移到当前模型。

`IAEStack`、`IAEItemStack` 与 `IAEFluidStack` 已被"是什么"与"有多少"相分离的 API 取代。`AEKey` 标识被传输或存储的是什么，而单独的方法参数或 `GenericStack` 表示数量。

对应关系大致如下：

| 旧类或概念                  | 当前 API                                              |
|----------------------------|----------------------------------------------|
| `IAEStack`                 | `GenericStack`、`AEKey`                      |
| `IAEItemStack`             | `GenericStack`、`AEItemKey`                  |
| `IAEFluidStack`            | `GenericStack`、`AEFluidKey`                 |
| `IStorageChannel`          | `AEKeyType`                                  |
| `StorageChannels`          | `AEKeyTypes`                                 |
| `StorageChannels.items()`  | `AEKeyType.items()`                          |
| `StorageChannels.fluids()` | `AEKeyType.fluids()`                         |
| `IMEInventory`             | `MEStorage`                                  |
| `IMEMonitorable`           | `IStorageService.getInventory()` 或存储监视器 |
| `ICraftingMedium`          | `ICraftingMachine`                           |
| `ICellProvider`            | `IStorageProvider`                           |
| `getUnitsPerByte`          | `getAmountPerByte`                           |
| `transferFactor`           | `getAmountPerOperation`                      |

网络物品栏不再按频道划分。物品、流体与附加模组提供的键类型同时存在于其中。想要所有键类型时，使用 `AEKeyFilter.none()` 作为无操作过滤器；物品使用 `AEItemKey.filter()`，流体使用 `AEFluidKey.filter()`。

堆栈监视现在发送的是存储数量发生变化的键。请在附加模组代码中把键与数量作为两个独立的值处理。

可合成物品由 `grid.getCraftingService().getCraftables()` 及相关合成 API 提供。它们由合成服务建模，而不是作为普通网络存储。

合成服务还跟踪网络提供的精确编码样板定义。使用 `ICraftingService.isKnownPattern(AEItemKey patternDefinition)` 检查某个编码样板物品是否已被网络知晓。

向网络存储挂载存储的方式发生了变化。由于存储跨键类型统一，存储服务会对网络节点提供的 `IStorageProvider` 服务调用 `mountInventories`，并允许每个提供方向网络挂载 `MEStorageMonitor` 物品栏。`IStorageMounts.mount(...)` 不再接受普通 `MEStorage`。当节点因外部事件或配置更改需要移除或添加存储时，可以调用 `IStorageProvider.requestUpdate(managedNode)` 再次请求挂载过程。这取代了直接发送元件数组刷新事件的做法。

对于由物品打开的 GUI，本分支使用 `IGuiItem` 与 `ItemGuiHost`。

## 内部 API

以下面向内部的变更，对依赖 AE2 实现细节的附加模组可能仍然有用。

打开 AE GUI 的物品由 `IGuiItem` 表示。`ItemGuiHost` 可以作为终端及其他由物品打开的界面的便捷宿主。

优先级与合成确认流程使用 `ISubGuiHost`，使宿主能在嵌套界面关闭后返回上一个界面。

自定义存储元件基于统一的键存储模型。附加模组元件必须通过相应的元件 API 暴露 `StorageCell`（它继承 `MEStorageMonitor`），并且必须同步上报带符号的内容增量。需要时应使用键过滤器限制接受的键类型。物品与流体的存储计算仍可能不同，因此请优先使用 `ae2.api.storage.cells` 中的公开元件 API，而不是依赖 AE2 实现类。

`ae2.api.networking.events.statistics` 中的网络统计事件仅用于统计上报，明确可能变化，尚不是稳定的 API 面。

`ae2.api.networking.crafting.ICraftingCpuProvider` 允许一个网络节点的所有者一次性提供多台合成 CPU，这是 `ICraftingCPUTileEntity` 无法表达的——后者把「一个方块实体」建模为「恰好一台 CPU」。它面向那些以共享存储池同时运行多个任务的机器。

```java
public class MyMachineTile extends AENetworkedTile implements ICraftingCpuProvider {
    @Override
    public Collection<? extends CraftingCPUCluster> getProvidedCraftingCpus() {
        return this.myCluster.getMyCpus(); // 你自己的 CPU，每个都继承 CraftingCPUCluster
    }
}
```

每当返回的集合将要发生变化时，都必须在网络上发布 `GridCraftingCpuChange`；合成服务只有在该事件把 CPU 列表标记为脏之后才会重新读取提供方，并不会每 tick 轮询。`getProvidedCraftingCpus()` 必须是纯查询，因为它会在服务重建列表的过程中被调用。对于每个方块都拥有独立节点的多方块结构，这些节点可以全部返回同一组 CPU：服务会按对象标识去重。

这是一个面向内部的扩展点。它的契约类型是实现类 `CraftingCPUCluster` 而非 `ICraftingCPU` 接口，因为合成服务依赖了 `ICraftingCPU` 未暴露的行为，所以提供的 CPU 必须继承 `CraftingCPUCluster`。如果将来该内部类型被泛化，本签名预期会随之变化。

## 曲柄

玩家转动曲柄时，曲柄通过 `ICrankable` 向其连接的方块注入能量。

在 Forge 1.12.2 上，在你的方块实体上暴露 `AECapabilities.CRANKABLE`。你可以只为允许的一侧返回非空 `ICrankable`，从而限制曲柄可以安装在你方块的哪些面上。AE2 还提供 `ICrankable.get(World, BlockPos, EnumFacing)` 作为查找辅助方法。

示例：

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

## 配方转移集成

`ae2.api.integrations.recipetransfer` 提供统一 JEI/HEI 转移链路的可选定制点。目标容器不需要实现 AE 接口。
`IRecipeTransferCustomization` 可以替换服务端来源、只读库存视图、数量策略、目标正常输入协议和配方 ID，并在正常输入完成后接收 `RecipeTransferReceipt`。这些 API 不包含 JEI/HEI 布局或客户端 GUI 类型。模板/配置处理器应继续使用自己的写入协议，不能因此创建实物来源或合成请求。

对于标准 `IRecipeTransferInfo` 注册，玩家未携带无线终端时，预览和转移都由已安装的 JEI 或 HEI 处理。携带终端时，AE 可以从网络补充背包材料。涉及其他来源库存、流体输入或需要重排已占用槽位的转移仍由原处理器执行。

客户端发送窗口编号、容器槽位映射、每槽配方数量、候选物品和背包来源槽限制。服务端重新检查当前窗口、手持物品、可提取的来源槽、目标槽内容和容量。实物通过目标容器的正常 `PICKUP` 操作置入。配置槽或幽灵槽只复制配置时，未消耗的实物会返还来源。

按住 Ctrl 时会在目标 GUI 内显示缺料与合成 CPU 的确认覆盖层；确认后才提交合成，取消只清除等待交付并保留已经放入的实物。材料可获得后，服务端继续使用同一个正常输入路径逐槽回填，并同步半透明、不可交互的占位显示。
新转移、窗口变化、槽拒绝或关闭目标都会使旧请求失效。显式自定义处理器和模板处理器仍然保留自己的协议。需要额外网络来源、配方 ID、数量策略或输入协议的目标可以用 `RecipeTransferCustomizationRegistry` 注册服务端工厂；普通容器无需注册。可用的 AE 网络存在可合成缺料时，服务端会按缺口数量 启动等待缺料的合成计算，产物仍通过同一个有限回填请求交付。

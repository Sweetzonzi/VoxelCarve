<p align="center">
  <img src="docs/media/icon_512.png" width="160" alt="VoxelCarve Logo" />
</p>

# VoxelCarve — 地形微体素破坏库

![Minecraft](https://img.shields.io/badge/Minecraft-1.21.1-green)
![NeoForge](https://img.shields.io/badge/NeoForge-21.1.219-blue)
![Java](https://img.shields.io/badge/Java-21-orange)
![License](https://img.shields.io/badge/License-LGPL%203.0-blue)

[English](README.en.md) | [Forge 1.20.1 版](https://github.com/Sweetzonzi/VoxelCarve/tree/1.20.1-forge)

---

## 简介

**VoxelCarve** 是一个面向 Minecraft 的轻量级、**纯 Java、零第三方运行期依赖**的 `16×16×16` 地形微体素破坏基础库，专为枪械、火炮、载具、爆炸与激光类模组设计。

它把方块级粗糙破坏细化到单个方块的 `4096`（`16³`）个微体素，兼顾高精度弹孔视觉、穿孔射线判定、`2×2×2` 半格实体碰撞与光照透射、异步物理/弹道线程无锁接入以及低带宽确定性同步。

## 实机效果展示

### 多口径与破坏风格对比

> 从左至右：7.62mm 冷动能步枪弹孔（橡木） → 30mm 机炮穿甲连射（石砖） → 125mm APFSDS 变径锥孔与余温（红砖） → 高能热能光束白炽熔孔（铁块） → 120mm HE 高爆弹坑与两级外缘烟熏外晕（红砖）

![不同口径与破坏风格对比](docs/media/caliber_comparison.png)

### 平滑基准与三种切面实拍对比（`CLEAN / STANDARD / CHIPPED / BLOCKY`）

| 球形坑（`carveSphere`，r = 2.12，seed = 42） | 自由双腔（`VoxelFieldCarve.fromCorners`，seed = 42） |
| :---: | :---: |
| ![球形坑四风格对比](docs/media/surface_styles_sphere.png) | ![自由双腔四风格对比](docs/media/surface_styles_field.png) |
| 同一平滑石体块上的四种切面对比，清晰区分光滑基准、细毛刺、成片崩裂与块状剥落 | 共享角点体积场跨方块零接缝，支持任意非球形/多腔复合破口 |

### 红热余温冷却与世界时钟渐进愈合

| 红热 → 冷却（黄昏实机） | 世界时钟向心渐进愈合（加速演示） |
| :---: | :---: |
| ![红热余温冷却演示](docs/media/heat_cooling.gif) | ![微体素向心渐进恢复演示](docs/media/progressive_recovery.gif) |
| 炽白黄 → 亮橙 → 炽红 → 暗余烬 → 焦黑，全程零区块重烘焙 | 6-邻域位并行向心逐层生长 + 焦黑淡化 + 实体占位防卡死顺延 |

### 穿孔射线 / 慢速箭矢与 `2×2×2` 半格通行

| 慢速箭矢穿过微体素孔洞命中红石靶 | 第三人称步入半格破洞（无窒息、全天光） |
| :---: | :---: |
| ![慢速箭矢穿孔演示](docs/media/arrow_passthrough.gif) | ![玩家钻半格破洞演示](docs/media/half_voxel_walkthrough.gif) |
| 统一拦截原版与第三方射线/箭矢，平滑穿孔命中后方目标 | `2×2×2` 降采样碰撞自动形成可通行门槛与门楣，天光正常透入 |

### 光影兼容性实测（`Sodium + Iris + BSL` 同场景确定性对照）

> 左：原版光照（`Sodium 0.6.13`）｜右：光影开启（`Iris 1.8.8 + BSL v8.2.09`）——同一确定性破口与穿孔，完整兼容 16³ 微体素实时阴影、穿孔透光光斑、红热 HDR 泛光与由外向内异步冷却。

![原版光照与 Iris+BSL 光影同场景对比](docs/media/shader_compat_bsl.gif)

## 核心特性

- **多种 `16³` 微体素雕刻原语**：支持球形、单方块球形、逐方块变半径球壳（适用于带掩体衰减的爆炸）、等径圆柱通道与变径圆台穿透，带跨方块无缝 3D 分形边缘毛刺。
- **零 GC 射线截面采样**：`VoxelMath.walkSolidSlices` 按严格由近到远顺序遍历路径上的 `16³` 截面切片（无体素列表分配），支持大口径多体素足迹、跨材质接缝计数与实心占比积分，用于精准计算穿深消耗。
- **多线程引擎友好**：提供与具体物理引擎解耦的无锁收集器 `VoxelCarveCollector`（支持粗粒度原语与预计算掩码双路径）、纯静态线程安全数学核 `VoxelMath`、可选工作线程读己所写叠加层 `ThreadVoxelOverlay` 以及脏 Section 监听回调 `VoxelDamageListener`。
- **高压缩确定性同步**：实时雕刻与渐进恢复通过紧凑确定性操作原语同步（`SectionVoxelOpsPayload`，低至 `2–4 B/块`）；区块首次加载走游程编码位图快照（`SectionVoxelDamagePayload`）。
- **碰撞、射线、光照与悬空清理**：
  - `2×2×2` 半格降采样碰撞（256 项预烘焙 `VoxelShape` 查表）、防钻洞窒息、防第一人称全屏黑屏遮挡、天光/方块光透射重算；
  - 统一拦截原版射线（`BlockGetter.clip`、慢速箭矢）与第三方射线模组（如 TaCZ、SuperbWarfare）；
  - 6-邻域位并行悬空孤岛与单格毛刺自动剪枝。
- **破坏视觉风格与世界时钟渐进恢复**：
  - 静态焦黑烟熏着色（`scorch`）+ 外表面两级孔口烟熏外晕；
  - 区块零重烘的 60fps 黑体辐射红热余温叠画（`heat`，带视锥剔除、零热路径临时 GC、冷却余烟）；
  - 按世界时钟统一节拍的 6-邻域向心渐进恢复（默认受击静置 30 秒后每秒向心生长 1 层，带实体占位防卡死顺延保护）。

## 接入方式（Maven）

```groovy
repositories {
    maven { url = 'https://maven.sighs.cc/repository/maven-releases/' }
}

dependencies {
    implementation 'io.github.sweetzonzi:voxel_carve-1.21.1-neoforge:1.4.0'
    // 可选：通过 NeoForge Jar-in-Jar 随模组打包（保持独立子 JAR 边界即可满足 LGPL-3.0 要求）
    jarJar 'io.github.sweetzonzi:voxel_carve-1.21.1-neoforge:1.4.0'
}
```

VoxelCarve 1.4.0 的地表刮面使用网络协议 6，客户端与服务端都需要使用协议 6 的构建。

## 快速上手

### 1. 主线程雕刻与破坏风格

```java
// 冷动能弹丸穿透（小口径，无烧灼）
VoxelCarveProfile bullet = VoxelCarveProfile.rough(0.30f, seed);
TerrainVoxelDamage.carveTunnel(serverLevel, entryPos, exitPos, 0.06f, bullet);

// 高速穿甲弹 / 热能光束（变径圆台 + 焦黑 + 红热余温）
VoxelCarveProfile apfsds = VoxelCarveProfile.rough(0.35f, seed)
    .withScorch(0.40f)
    .withHeat(0.85f);
TerrainVoxelDamage.carveCone(serverLevel, entryPos, exitPos, 0.12f, 0.22f, apfsds);

// 爆炸冲击坑（带掩体衰减的逐方块半径 + 重度焦黑与红热）
TerrainVoxelDamage.carveSpherePerBlock(serverLevel, blastCenter, perBlockRadii, VoxelCarveProfile.blast(0.65f, seed));
```

### 地表浅槽与静默反馈（1.2.1）

```java
var rut = VoxelCarveProfile.rough(0.75f, 0).withScorch(4f / 15)
    .withImpactEffects(VoxelCarveProfile.ImpactEffects.NONE);
TerrainVoxelDamage.carveSurfaceStroke(serverLevel, start, end, 0.35f, 0.125f, targets, rut);
```

在服务端主线程传入同高顶面端点与 `Map<BlockPos, BlockState> targets`。调用方只列出允许切削的平顶地块及其预期状态。全宽上限 2 格，深度上限半格，每段长至多 8 格，目标至多 64 块。切面只在宽深范围内扰动，分段共用种子。`ImpactEffects.NONE` 仅关闭该次雕刻的命中声与碎屑。只传 `ImpactEffects` 的重载使用 `CLEAN` 轮廓。

### 凸多边形刮面（1.4.0）

```java
var outline = List.of(a, b, c, d);
TerrainVoxelDamage.carveSurfacePatch(serverLevel, outline, 1f / 16, targets,
    rut.withSurface(VoxelSurfaceStyle.CHIPPED));
```

按顺时针或逆时针传入 3～64 个同高的世界坐标 `Vec3`，首点只写一次。Y 对齐 1/16 格，XZ 按 1/256 格量化后须严格凸，每轴跨度最多 8 格。调用方可对同一个凸子形状的相邻两次投影求凸包。不同支脚、不同高度和离地前后的轮廓分别提交。

服务端主线程使用与浅槽相同的授权表和深度上限。深度从未损顶面向下量取，重复盖印不加深。切面按世界格网采样，仅在轮廓内侧扰动。支持完整的 `VoxelCarveProfile` 或仅指定 `ImpactEffects` 的平整切面重载。无效轮廓返回空结果。

### 履带板压纹（1.3.0）

```java
var tread = VoxelTread.of(0.203375246, 0);
TerrainVoxelDamage.carveTreadStroke(serverLevel, start, end, 0.60f, 1f / 16, targets, rut, tread);
var next = tread.advance(start, end);
```

`pitch` 为节距（1/8～1 格），`phase` 为起点距板中心的有向距离（格）。两端截平，板间土脊高一个微体素。每条带单独保留 `next` 供后续段使用，原路折返用 `next.reversed()`。零长段无压纹。强滑移时可用连续浅槽抹平横纹。目标授权、轮廓和段长限制与普通浅槽一致。每段每区段只多 4 字节，见 [压纹几何与同步](docs/plan/已实现/地表履带板压纹一期计划.md)。

### 通用切面与自由空腔

球、单块球、逐块球、直孔、变径孔、地表浅槽、刮面和自由空腔都接收 `VoxelCarveProfile`。默认切面为 `STANDARD`。`CLEAN` 是粗糙度、种子、焦黑和余热均为零的 `STANDARD` 预设，使用默认命中反馈。焦黑和余热分别占用 `styleByte` 的高、低四位。

| 想要的效果 | 轮廓 |
| --- | --- |
| 平滑基准 | `VoxelCarveProfile.CLEAN` |
| 常规毛刺 | `VoxelCarveProfile.rough(0.55f, seed)` |
| 成片崩裂 | `profile.withSurface(VoxelSurfaceStyle.CHIPPED)` |
| 块状剥落 | `profile.withSurface(VoxelSurfaceStyle.BLOCKY)` |

`BLOCKY` 按世界格网分组，宽度为 1、2、4、8 个微体素。粗糙度为零时仍保留方形台阶。球和圆台按半径限制组宽，通道保留端面裁剪和中心线。逐块球仍服从各块自己的半径，连续不规则坑壁可用共享角点场。

```java
var profile = VoxelCarveProfile.blast(0.55f, seed).withSurface(VoxelSurfaceStyle.BLOCKY);
var field = VoxelFieldCarve.fromVolume(footprint, 1.0f, 0.20f)
    .targets(rim)
    .assumeEmpty(confirmedCore)
    .origin(blastCenter)
    .build();
var result = TerrainVoxelDamage.carveField(serverLevel, field, profile);
```

- `footprint` 是调用方已筛选的整格体积，包含核心和外壳。平滑半径取 0 到 4 格，正内缩减小空腔。孤立薄层可能低于整格采样精度。
- `targets` 唯一可写。可选的 `assumeEmpty` 只移除本轮邻面支撑，必须与目标互斥，调用方负责实际清空。`result.handled(pos)` 包括已接管但有意保留的方块，`result.stats()` 只统计实际破坏。
- 已有空间求解器时可改用 `VoxelFieldCarve.fromCorners((x, y, z) -> (topY - y) + 0.25f)`。格点余量以格为单位，正值挖除。先用整数或双精度做坐标差，避免远坐标的浮点精度损失。每个唯一角点只采样一次，以 1/64 格量化并饱和到 ±127，双端从同一份角点插值。
- `VoxelMath.computeFieldDelta` 只算单块新增位。异步调用 `VoxelCarveCollector.enqueueField` 时，主线程在合入时读取实时世界。预计算球和圆台掩码时请用 `new VoxelCarveOpMeta.Sphere(center, qRadius, profile)` 或 `new VoxelCarveOpMeta.Cone(start, end, r0, r1, profile)`。只传 `styleByte` 会丢失切面类型。
- 服务端先应用原始挖除与初次坍塌，再固定邻面并统一修剪一轮。客户端只需目标方块原有的实心和孔洞基线。常见修剪模式复用区段索引的空闲位，特殊支撑组合增加 2 字节，必要时每个局部接触面再加 32 字节。无需等待邻区段或传输修剪结果。初次追踪仍走快照。

### 2. 射线穿深切片遍历

```java
TerrainVoxelDamage.walkSolidSlices(level, rayStart, rayEnd, caliberRadius, slice -> {
    double effectiveMeters = slice.thickness() * slice.solidFillRatio();
    // 可通过 slice.entryCount() / slice.blockState(i) / slice.solidVoxelCount(i) 区分接缝处多种材质
    remainingPenetration -= effectiveMeters * armorFactorOf(slice.blockState(0));
    return remainingPenetration > 0.0; // 返回 false 立即中止遍历
});
```

### 3. 异步物理 / 弹道线程接入

```java
// 在工作线程无锁提交（主线程 tick 开始与结束时自动排空，也可在同步窗口主动调用 drainPending）
VoxelCarveCollector.enqueueCone(serverLevel, start, end, r0, r1, profile);

// 若工作线程已自行计算 deltaMask，可直接投递零重算增量：
VoxelCarveCollector.enqueueBlockDelta(serverLevel, pos, state, deltaMask, scorchLevel, opMeta);
```

## 服务端与客户端配置

| 配置文件 | 配置项 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `voxel_carve-server.toml` | `enabled` | `true` | 微体素破坏总开关 |
| `voxel_carve-server.toml` | `collapseRemainingRatio` | `0.12` | 剩余实心比例 ≤ 此值时整块崩塌 |
| `voxel_carve-server.toml` | `dropItemsOnCollapse` | `false` | 整块崩塌时是否掉落物品 |
| `voxel_carve-server.toml` | `recoveryDelayTicks` | `600`（30 秒） | 末次受击后开始恢复的静置延迟（`0` = 永久保留） |
| `voxel_carve-server.toml` | `recoveryStepTicks` | `20`（1 秒/层） | 向心逐层生长节拍间隔（`0` = 到期一次性瞬间复原） |
| `voxel_carve-server.toml` | `maxDamagedBlocksPerChunk` | `512` | 单区块受损方块存储上限 |
| `voxel_carve-server.toml` | `halfVoxelCollisionThreshold` | `0.20` | `2×2×2` 半格象限清空比例阈值（`0` = 禁用半格碰撞） |
| `voxel_carve-server.toml` | `useBlockWhitelist` | `false` | `false` 为黑名单模式（排除 `#voxel_carve:uncarvable`）；`true` 为白名单模式（仅允许 `#voxel_carve:carvable`） |
| `voxel_carve-client.toml` | `clientRebuildIntervalTicks` | `2` | 客户端区块重烘合并节流间隔（tick） |
| `voxel_carve-client.toml` | `heatCoolingTimeConstantSeconds` | `4.0` | 红热余温基础冷却时间常数 τ₀（秒，按材质热惯性、破口尺度与腔体遮挡解析缩放；`0.0` 禁用红热发光） |

> 数据包方块标签（支持 `/reload` 热重载）：`data/voxel_carve/tags/block/uncarvable.json`（黑名单，优先级最高）与 `data/voxel_carve/tags/block/carvable.json`（白名单）。

## 性能基准

在 Java 21 环境下通过 `.\gradlew.bat --offline benchmark` 预热后实测（`ThreadMXBean` 精确分配统计 + Anvil GZip 压缩）：

| 指标 | 实测结果 |
| :--- | :--- |
| **射线切片遍历（16m 无损墙，O(1) 跳跃）** | `0.33 us/op`（零内部堆分配） |
| **射线切片遍历（4m 受损墙，K=13，64 切片）** | `3.16 us/op` |
| **单块雕刻（`computeConeDelta`，步枪 / APFSDS）** | `20.8 us` / `50.7 us`（仅 `528 B` 结果位图） |
| **单块爆炸雕刻（`computeSphereDelta`，r=0.95m，毛刺 0.65）** | `96.1 us`（`528 B` 结果位图；40 块 HE 弹壳 ≈ `3.8 ms`） |
| **悬空剪枝 / 向心渐进恢复（单步）** | `2.21 us/块` / `0.75 us/块`（40 块同步波 ≈ `0.03 ms/秒`） |
| **`2×2×2` 半格碰撞 / `16³` 孔洞射线求交** | `95 ns`（`0 B/op`） / `97 ns`（`0 B/op`） |
| **客户端外表面裁剪（无烟熏 8 面 / 两级烟熏 24 面）** | `2.40 us` / `5.56 us`（**0 B 临时 GC**） |
| **客户端内壁直写（步枪 4 面 / 爆炸 508 面）** | `1.73 us` / `57.9 us`（**0 B 临时 GC**） |
| **客户端红热面片提取（561 面） / 黑体色温采样** | `56.0 us`（单紧凑 `float[]`，0 面片对象） / `16.7 ns`（`0 B/op`，带视锥剔除） |
| **堆内存占用（单块 / 512 块单区块上限）** | `~640 B` / `~416 KB`（默认 30s + ~8s 恢复后降至 `0 B`） |
| **区块 NBT 磁盘体积（Anvil GZip，50 / 512 块）** | `1.34 KB`（`27.4 B/块`） / `9.42 KB`（`18.8 B/块`） |
| **网络同步（1 发 125mm APFSDS 贯穿 3 块）** | `77 B`（相比原始 `512 B/块` 节省 **19.9×**） |
| **网络同步（1 发 120mm HE 炸 40 块）** | `199 B`（相比原始 `20.5 KB` 节省 **102.9×**） |
| **网络同步（40 块世界时钟向心恢复波）** | `87 B/步`（节省 **235.4×**；8 秒完全复原总计约 `696 B`） |

## 开源协议与致谢

本项目基于 **GNU LGPL 3.0** 协议开源（详见 [LICENSE](LICENSE)）。

- 地形 `16×16×16` 微体素破坏的概念灵感致谢并参考了开源项目 [TaCZ-Ballistic](https://github.com/b121918/TaCZ-Ballistic)（GPL-3.0）；本项目为独立从零编写的纯 Java 洁净实现，重新设计了核心算法、网格构建、确定性原语同步、半格碰撞/光照、世界时钟渐进恢复、焦黑红热风格与多线程收集器架构。
- MIT、Apache-2.0、BSD 等协议的模组可以通过标准 NeoForge/Forge **Jar-in-Jar (JiJ)** 依赖或随包分发 `VoxelCarve` 而**无需更改自身开源协议**，只需保证随包的 `voxel_carve` JAR 保持为独立可替换子 JAR（不要 shadow/shade 合并其类文件到你的主 JAR 中），并在致谢/说明中保留署名与仓库链接。

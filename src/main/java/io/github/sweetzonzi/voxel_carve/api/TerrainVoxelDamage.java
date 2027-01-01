package io.github.sweetzonzi.voxel_carve.api;

import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.SurfacePatch;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelSliceWalker;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import io.github.sweetzonzi.voxel_carve.core.VoxelSpaceRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 地形 {@code 16×16×16} 微体素破坏的主线程对外统一入口。
 * <p>
 * 每个方块按 {@code 16×16×16}（每体素边长 {@code 1/16 = 0.0625} 米，共 {@code 4096} 个微体素）细分，
 * 所有距离与半径参数均以<b>米（方块边长）</b>为单位。
 * <p>
 * <b>线程安全契约：</b>
 * <ul>
 *     <li>{@link #isEnabled()} 与 {@link #getCollapseRemainingRatio()} <b>任意线程安全</b>；</li>
 *     <li>只读查询（{@link #hasDamage}、{@link #getRemainingSolidRatio}、{@link #walkSolidSlices}）
 *         支持服务端或客户端，但必须在对应 {@link Level} 所属的<b>主线程</b>调用；</li>
 *     <li>写入挖掘方法（{@link #carveSphere}、{@link #carveSphereInBlock}、{@link #carveSpherePerBlock}、
 *         {@link #carveTunnel}、{@link #carveCone}、{@link #carveSurfaceStroke}、{@link #carveSurfacePatch}、
 *         {@link #carveTreadStroke}、{@link #clearBlock}）<b>仅限服务端主线程</b>调用。</li>
 * </ul>
 * <p>
 * 跨线程调用方（如独立物理引擎线程、异步投射物/爆炸求解线程）请改用
 * {@link io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector}、
 * {@link io.github.sweetzonzi.voxel_carve.api.async.ThreadVoxelOverlay} 与 {@link VoxelMath}。
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * // 1) 在服务端主线程挖出一个带焦黑与红热的球形弹坑（半径 0.45m）
 * VoxelCarveProfile profile = VoxelCarveProfile.blast(0.35f, level.random.nextInt());
 * VoxelCarveResult result = TerrainVoxelDamage.carveSphere(serverLevel, hitPos, 0.45f, profile);
 *
 * // 2) 沿射线从近到远逐片采样剩余实心体素（零 GC）
 * TerrainVoxelDamage.walkSolidSlices(level, rayStart, rayEnd, 0.05f, slice -> {
 *     double thicknessMeters = slice.thickness();
 *     float fill = slice.solidFillRatio(); // (0, 1]
 *     return shouldContinuePenetrating(thicknessMeters, fill);
 * });
 * }</pre>
 */
public final class TerrainVoxelDamage {

    private TerrainVoxelDamage() {
    }

    // ==================== 非恒等空间映射与区块同步维护 ====================

    /**
     * 注册全局非恒等空间映射提供者（幂等去重，支持多个模组共存）。
     * <p>
     * 多个提供者按注册顺序依次查询，命中首个非 {@code null} {@link VoxelSpaceProvider.ChunkTransform} 即返回。
     * <p>
     * <b>线程安全：</b>任意线程安全（内部使用并发写时复制列表）；建议在模组通用初始化阶段注册。
     *
     * @param provider 空间映射提供者（不可为 {@code null}）
     */
    public static void registerSpaceProvider(@NotNull VoxelSpaceProvider provider) {
        VoxelSpaceRegistry.register(provider);
    }

    /**
     * 注销已注册的全局非恒等空间映射提供者。
     * <p>
     * <b>线程安全：</b>任意线程安全。
     *
     * @param provider 待注销的空间映射提供者（不可为 {@code null}）
     */
    public static void unregisterSpaceProvider(@NotNull VoxelSpaceProvider provider) {
        VoxelSpaceRegistry.unregister(provider);
    }

    /**
     * 服务端主线程向指定玩家全量同步某个已加载区块内现存的微体素损伤快照。
     * <p>
     * 适用于绕过原版 {@code PlayerChunkSender} / {@code ChunkWatchEvent.Sent} 的子空间或移动结构
     * （如玩家重登或进入追踪范围时补发初始损伤）。区块未加载、无微体素损伤或玩家当前不在 {@code level} 所属维度时为空操作。
     * <p>
     * <b>关键时序要求：</b>调用方必须在对应区块的方块数据包已经发送给 {@code player} <b>之后</b>再调用本方法；
     * 若先于方块数据包到达，客户端按空气计算半格碰撞掩码将导致碰撞与光照更新失效。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用；跨线程调用将抛出 {@link IllegalStateException}。
     *
     * @param level    目标服务端世界（不可为 {@code null}）
     * @param player   接收快照的服务端玩家（不可为 {@code null}）
     * @param chunkPos 目标区块坐标（不可为 {@code null}）
     * @throws IllegalStateException 在非服务端主线程调用时抛出
     */
    public static void syncChunkToPlayer(
        @NotNull ServerLevel level,
        @NotNull ServerPlayer player,
        @NotNull ChunkPos chunkPos
    ) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(chunkPos, "chunkPos");
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("syncChunkToPlayer must be called on the server main thread");
        }
        if (player.serverLevel() != level) return;
        LevelVoxelDamageManager.get(level).syncChunkToPlayer(chunkPos, player);
    }

    /**
     * 服务端主线程向指定玩家全量同步指定 {@link LevelChunk} 内现存的微体素损伤快照。
     * <p>
     * 当调用方在发包钩子中已持有目标区块实例时，可优先使用本重载以避免重复查区块缓存。
     * 无微体素损伤或玩家当前不在 {@code level} 所属维度时为空操作。
     * <p>
     * <b>关键时序要求：</b>必须在 {@code chunk} 的方块数据包已经发送给 {@code player} <b>之后</b>调用。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用；跨线程调用将抛出 {@link IllegalStateException}。
     *
     * @param level  目标服务端世界（不可为 {@code null}）
     * @param player 接收快照的服务端玩家（不可为 {@code null}）
     * @param chunk  目标已加载区块（不可为 {@code null}，且必须属于 {@code level}）
     * @throws IllegalStateException    在非服务端主线程调用时抛出
     * @throws IllegalArgumentException 当 {@code chunk} 不属于 {@code level} 时抛出
     */
    public static void syncChunkToPlayer(
        @NotNull ServerLevel level,
        @NotNull ServerPlayer player,
        @NotNull LevelChunk chunk
    ) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(player, "player");
        Objects.requireNonNull(chunk, "chunk");
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("syncChunkToPlayer must be called on the server main thread");
        }
        if (chunk.getLevel() != level) {
            throw new IllegalArgumentException("Chunk does not belong to the given ServerLevel");
        }
        if (player.serverLevel() != level) return;
        LevelVoxelDamageManager.get(level).sendChunkToPlayer(chunk, player);
    }

    /**
     * 客户端主线程清理指定区块在客户端缓存中的微体素损伤、表面焦痕与红热条目，并在存在碰撞缩减方块时通知客户端碰撞监听器。
     * <p>
     * 适用于未触发原版 {@code ChunkEvent.Unload} 的子空间或移动结构离场清理。
     * 在服务端调用、未初始化客户端桥接或传入非当前活跃客户端世界（如虚拟预览世界）时均为空操作。
     * <p>
     * <b>渲染边界说明：</b>本方法仅清理客户端缓存状态，不会触发区块网格重烘焙或光照刷新，
     * 因此仅适用于区块卸载或离场清理，不可用于仍在渲染中的区块清空损伤。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用；在活跃客户端世界下跨线程调用将抛出 {@link IllegalStateException}。
     *
     * @param level    目标客户端世界（不可为 {@code null}）
     * @param chunkPos 待清理的区块坐标（不可为 {@code null}）
     * @throws IllegalStateException 在活跃客户端世界的非主线程调用时抛出
     */
    public static void clearClientChunk(@NotNull Level level, @NotNull ChunkPos chunkPos) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(chunkPos, "chunkPos");
        if (!level.isClientSide()) return;
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        if (bridge != null) {
            bridge.clearChunk(level, chunkPos);
        }
    }

    // ==================== 全局规则只读查询 ====================

    /**
     * 查询当前世界配置是否启用了微体素破坏。
     * <p>
     * <b>线程安全：</b>任意线程安全（读取易失配置缓存）。
     *
     * @return {@code true} 表示微体素破坏已启用；{@code false} 表示全局禁用
     */
    public static boolean isEnabled() {
        return io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings.isEnabled();
    }

    /**
     * 查询当前世界配置的整块崩塌剩余实心比例阈值。
     * <p>
     * 当方块剩余实心微体素占比 {@code <=} 该阈值时，整块触发崩塌破坏。
     * <p>
     * <b>线程安全：</b>任意线程安全，可供独立物理线程在预测性 {@code markRemoved} 时与服务端阈值保持一致。
     *
     * @return 崩塌阈值，范围 {@code [0.0, 0.9]}
     */
    public static float getCollapseRemainingRatio() {
        return io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings.collapseRemainingRatio();
    }

    /**
     * 判断指定位置与状态的方块当前是否允许进行微体素雕刻（综合空气、方块实体、世界边界、硬度与数据驱动黑白名单标签）。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level 目标服务端世界
     * @param pos   方块坐标
     * @param state 方块状态
     * @return 允许雕刻返回 {@code true}
     */
    public static boolean isBlockCarvable(@NotNull ServerLevel level, @NotNull BlockPos pos, @NotNull BlockState state) {
        return LevelVoxelDamageManager.isBlockCarvable(level, pos, state);
    }

    /**
     * 判断指定位置的方块当前是否允许进行微体素雕刻（仅限服务端主线程调用）。
     *
     * @param level 目标服务端世界
     * @param pos   方块坐标
     * @return 允许雕刻返回 {@code true}
     */
    public static boolean isBlockCarvable(@NotNull ServerLevel level, @NotNull BlockPos pos) {
        return LevelVoxelDamageManager.isBlockCarvable(level, pos, level.getBlockState(pos));
    }

    // ==================== 只读查询（主线程） ====================

    /**
     * {@code O(1)} 快速判断指定方块是否存在微体素空洞损伤。
     * <p>
     * <b>线程安全：</b>仅限对应 {@code level} 所属主线程（服务端主线程或客户端渲染/逻辑主线程）调用。
     *
     * @param level 所在世界（不可为 {@code null}）
     * @param pos   方块世界坐标（不可为 {@code null}）
     * @return {@code true} 表示该方块存在至少一个被挖空的微体素；否则返回 {@code false}
     */
    public static boolean hasDamage(@NotNull Level level, @NotNull BlockPos pos) {
        if (level instanceof ServerLevel serverLevel) {
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
            return mgr != null && mgr.hasDamage(pos);
        }
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        return bridge != null && bridge.hasDamage(level, pos);
    }

    /**
     * 获取指定方块的剩余实心微体素比例。
     * <p>
     * <b>线程安全：</b>仅限对应 {@code level} 所属主线程调用。
     *
     * @param level 所在世界（不可为 {@code null}）
     * @param pos   方块世界坐标（不可为 {@code null}）
     * @return 剩余实心占比，范围 {@code [0.0, 1.0]}；未受损实心方块返回 {@code 1.0f}，空气或无碰撞方块返回 {@code 0.0f}
     */
    public static float getRemainingSolidRatio(@NotNull Level level, @NotNull BlockPos pos) {
        if (level instanceof ServerLevel serverLevel) {
            return LevelVoxelDamageManager.get(serverLevel).getRemainingSolidRatio(pos);
        }
        BlockState state = level.getBlockState(pos);
        int totalSolid = VoxelSolidMaskCache.getSolidCount(state);
        if (totalSolid <= 0) return 0f;
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        long[] holes = bridge != null ? bridge.getHoleMask(level, pos.getX(), pos.getY(), pos.getZ()) : null;
        if (holes == null) return 1f;
        int remaining = VoxelBitMath.countRemainingSolid(VoxelSolidMaskCache.getMask(state), holes);
        return (float) remaining / (float) totalSolid;
    }

    /**
     * 沿 {@code start → end} 逐片吐出含实心微体素的横向切片（严格从近到远，零 GC）。
     * <p>
     * <b>线程安全：</b>仅限对应 {@code level} 所属主线程调用；若需在异步或物理线程遍历，请使用
     * {@link VoxelMath#walkSolidSlices(VoxelBlockProvider, Vec3, Vec3, float, VoxelSliceVisitor)}。
     *
     * @param level       所在世界（主线程，不可为 {@code null}）
     * @param start       射线起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end         射线终点（世界坐标，单位：米，不可为 {@code null}）
     * @param probeRadius 探测截面半径（单位：米，非负）：{@code 0} 表示中心细线；大口径弹丸或粗光束传入实际半径
     * @param visitor     切片回调（不可为 {@code null}），返回 {@code false} 立即终止遍历
     */
    public static void walkSolidSlices(
        @NotNull Level level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float probeRadius,
        @NotNull VoxelSliceVisitor visitor
    ) {
        if (level instanceof ServerLevel serverLevel) {
            LevelVoxelDamageManager.get(serverLevel).walkSolidSlices(start, end, probeRadius, visitor);
            return;
        }
        VoxelSliceWalker.walk(new ClientReadOnlyProvider(level), start, end, probeRadius, visitor);
    }

    // ==================== 点挖洞（球形 / 弹坑，仅服务端主线程） ====================

    /**
     * 以 {@code center} 为球心挖出球形缺口（自动跨越受影响的相邻方块边界）。
     * <p>
     * 适用于跳弹凹坑、表面撞击坑、爆炸边缘削切；受影响方块会自动执行悬空微体素剪枝、
     * 崩塌判定、半格碰撞更新与客户端增量同步。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level   服务端世界（不可为 {@code null}）
     * @param center  球心世界坐标（单位：米，不可为 {@code null}）
     * @param radius  球形半径（单位：米，需 {@code > 0} 且有限；非法值或功能禁用时返回 {@link VoxelCarveResult#EMPTY}）
     * @param profile 边缘毛刺与焦黑/红热视觉轮廓（不可为 {@code null}）
     * @return 本次挖掘的聚合统计结果（永不为 {@code null}）
     */
    public static @NotNull VoxelCarveResult carveSphere(
        @NotNull ServerLevel level,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveSphere(center, radius, profile);
    }

    /**
     * 单方块限定版球形挖洞（严格限定在 {@code blockPos} 内，不越界波及相邻方块）。
     * <p>
     * 适用于爆炸结算按方块分桶做边缘削切的场景。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level    服务端世界（不可为 {@code null}）
     * @param blockPos 目标方块世界坐标（不可为 {@code null}）
     * @param center   球心世界坐标（单位：米，不可为 {@code null}）
     * @param radius   球形半径（单位：米，需 {@code > 0} 且有限）
     * @param profile  边缘毛刺与焦黑/红热视觉轮廓（不可为 {@code null}）
     * @return 本次挖掘的聚合统计结果（永不为 {@code null}）
     */
    public static @NotNull VoxelCarveResult carveSphereInBlock(
        @NotNull ServerLevel level,
        @NotNull BlockPos blockPos,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveSphereInBlock(blockPos, center, radius, profile);
    }

    /**
     * 批量逐块球壳雕刻（严格限定在 {@code blockRadii} 键集合内，不越界波及列表外的相邻方块）。
     * <p>
     * 适用于带有掩体遮挡与混合材质差异的爆炸薄壳：所有方块共享同一爆心 {@code origin} 与随机种子，
     * 并在实时网络同步时按 Section 合并为极轻量的确定性原语（每块仅 4 字节：2 字节局部索引 + 2 字节量化半径）。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level      服务端世界（不可为 {@code null}）
     * @param origin     公共球心/爆心世界坐标（单位：米，不可为 {@code null}）
     * @param blockRadii 方块坐标到该方块独立雕刻半径（单位：米，建议范围 {@code (0, 32.7675]}）的映射（不可为 {@code null}）
     * @param profile    边缘毛刺与焦黑/红热视觉轮廓（不可为 {@code null}）
     * @return 本次批量挖掘的聚合统计结果（永不为 {@code null}）
     */
    public static @NotNull VoxelCarveResult carveSpherePerBlock(
        @NotNull ServerLevel level,
        @NotNull Vec3 origin,
        @NotNull Map<BlockPos, Float> blockRadii,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveSpherePerBlock(origin, blockRadii, profile);
    }

    // ==================== 线挖洞（圆柱 / 变径圆台，仅服务端主线程） ====================

    /**
     * 沿 {@code start → end} 挖出等半径圆柱通道（自动跨越受影响的相邻方块边界）。
     * <p>
     * 适用于击穿、半穿透盲孔、跳弹擦痕、光束切割。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level   服务端世界（不可为 {@code null}）
     * @param start   线段起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end     线段终点（世界坐标，单位：米，不可为 {@code null}）
     * @param radius  圆柱通道半径（单位：米，需 {@code > 0} 且有限）
     * @param profile 边缘毛刺与焦黑/红热视觉轮廓（不可为 {@code null}）
     * @return 本次挖掘的聚合统计结果（永不为 {@code null}）
     */
    public static @NotNull VoxelCarveResult carveTunnel(
        @NotNull ServerLevel level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveTunnel(start, end, radius, profile);
    }

    /**
     * 沿 {@code start → end} 挖出变径圆台/锥形通道（入口半径 {@code startRadius} 线性过渡到出口半径 {@code endRadius}）。
     * <p>
     * 适用于大口径穿甲弹“入口紧致 + 背面崩落扩口”、聚能射流等效果。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level       服务端世界（不可为 {@code null}）
     * @param start       线段起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end         线段终点（世界坐标，单位：米，不可为 {@code null}）
     * @param startRadius 起点处截面半径（单位：米，非负且有限）
     * @param endRadius   终点处截面半径（单位：米，非负且有限；与 {@code startRadius} 至少其一 {@code > 0}）
     * @param profile     边缘毛刺与焦黑/红热视觉轮廓（不可为 {@code null}）
     * @return 本次挖掘的聚合统计结果（永不为 {@code null}）
     */
    public static @NotNull VoxelCarveResult carveCone(
        @NotNull ServerLevel level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveCone(start, end, startRadius, endRadius, profile);
    }

    /**
     * 使用平整、无焦黑和余热的浅槽，只指定命中反馈。仅限服务端主线程。
     * @param level 服务端世界
     * @param start 起点世界坐标，顶高对齐 1/16 格
     * @param end 终点世界坐标，段长至多 8 格
     * @param width 全宽，单位为格，范围 (0, 2]
     * @param depth 深度，单位为格，范围 (0, 0.5]
     * @param targets 允许切削的坐标与预期方块状态，至多 64 项。状态失配的方块跳过
     * @param impactEffects 本条指令的雕刻命中声与碎屑选项
     * @return 实际变化统计，几何无效或超限返回空结果
     */
    public static @NotNull VoxelCarveResult carveSurfaceStroke(
        @NotNull ServerLevel level, @NotNull Vec3 start, @NotNull Vec3 end, float width, float depth,
        @NotNull Map<BlockPos, BlockState> targets, @NotNull VoxelCarveProfile.ImpactEffects impactEffects
    ) {
        return carveSurfaceStroke(level, start, end, width, depth, targets,
            VoxelCarveProfile.CLEAN.withImpactEffects(impactEffects));
    }

    /**
     * 沿同高平顶扫出下半椭圆浅槽。仅限服务端主线程。调用方负责授权、表面外露检查与跨高差分段。
     * 两端重合可挖点坑。切面在指定宽深内按世界坐标采样，同种子共线分段可接续，重复盖印不加深。
     * @param level 服务端世界
     * @param start 起点世界坐标，顶高对齐 1/16 格
     * @param end 终点世界坐标，段长至多 8 格
     * @param width 全宽上限，单位为格，范围 (0, 2]
     * @param depth 相对未受损顶面的下切深度，单位为格，范围 (0, 0.5]
     * @param targets 允许切削的坐标与预期方块状态，至多 64 项。状态失配的方块跳过
     * @param profile 切面、粗糙度、种子、焦黑、余热和命中反馈
     * @return 实际变化统计，几何无效或超限返回空结果
     */
    public static @NotNull VoxelCarveResult carveSurfaceStroke(
        @NotNull ServerLevel level, @NotNull Vec3 start, @NotNull Vec3 end, float width, float depth,
        @NotNull Map<BlockPos, BlockState> targets, @NotNull VoxelCarveProfile profile
    ) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Surface carving needs the server thread");
        return LevelVoxelDamageManager.get(level).carveSurfaceStroke(start, end, width, depth, targets, profile);
    }

    /**
     * 在同高平顶按凸轮廓切出等深刮面，使用平整无焦黑、无余热的切面。仅限服务端主线程。
     * @param level 服务端世界
     * @param vertices 世界轮廓，3 至 64 个同高顶点，按周向排列，不重复首点
     * @param depth 相对未损顶面的绝对深度，单位格，范围 (0, 0.5]
     * @param targets 已授权位置与预期状态，至多 64 项
     * @param impactEffects 本次命中声与碎屑选项
     * @return 实际变化统计，无效或超限时返回空结果
     */
    public static @NotNull VoxelCarveResult carveSurfacePatch(
        @NotNull ServerLevel level, @NotNull List<Vec3> vertices, float depth,
        @NotNull Map<BlockPos, BlockState> targets, @NotNull VoxelCarveProfile.ImpactEffects impactEffects
    ) {
        return carveSurfacePatch(level, vertices, depth, targets, VoxelCarveProfile.CLEAN.withImpactEffects(impactEffects));
    }

    /**
     * 在同高平顶切出凸多边形刮面。仅限服务端主线程。调用方负责授权、外露检查和按高差分段。
     * 相邻位姿可取同一凸子形状两次投影的凸包。切面只向外轮廓内侧扰动，重复盖印不叠加深度。
     * @param level 服务端世界
     * @param vertices 顺时针或逆时针的 3 至 64 个世界顶点，不重复首点。Y 同高并对齐 1/16 格，
     *                 XZ 量化到 1/256 格后须严格凸，各轴跨度均不超过 8 格
     * @param depth 相对未损顶面的绝对深度，单位格，范围 (0, 0.5]
     * @param targets 已授权位置与预期状态，至多 64 项，状态失配的方块跳过
     * @param profile 切面、粗糙度、种子、焦黑、余热和命中反馈
     * @return 实际变化统计，几何无效、超限或无增量时返回空结果
     */
    public static @NotNull VoxelCarveResult carveSurfacePatch(
        @NotNull ServerLevel level, @NotNull List<Vec3> vertices, float depth,
        @NotNull Map<BlockPos, BlockState> targets, @NotNull VoxelCarveProfile profile
    ) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Surface carving needs the server thread");
        var patch = SurfacePatch.of(vertices, depth);
        if (patch == null) return VoxelCarveResult.EMPTY;
        return LevelVoxelDamageManager.get(level).carveSurface(patch, targets, profile);
    }

    /**
     * 在同高平顶压出与行进方向垂直的周期性板纹。仅限服务端主线程。
     * 两端截平，板间土脊较板底高一个微体素。调用方负责地表授权、外露检查和按高差分段。
     * 连续轨迹用 {@link VoxelTread#advance(Vec3, Vec3)} 从本段起点推进到终点。
     *
     * @param level 服务端世界
     * @param start 起点世界坐标，顶高对齐 1/16 格
     * @param end 终点世界坐标，同高且量化后段长在 (0, 8] 格内
     * @param width 全宽上限，单位格，范围 (0, 2]
     * @param depth 板下相对未损顶面的最大深度，单位格，范围 (0, 0.5]
     * @param targets 允许切削的坐标与预期方块状态，至多 64 项，跳过状态失配的块
     * @param profile 切面、粗糙度、种子、焦黑、余热和命中反馈
     * @param tread 节距与起点相位
     * @return 实际变化统计，无有效增量、几何无效或超限时返回空结果
     */
    public static @NotNull VoxelCarveResult carveTreadStroke(
        @NotNull ServerLevel level, @NotNull Vec3 start, @NotNull Vec3 end, float width, float depth,
        @NotNull Map<BlockPos, BlockState> targets, @NotNull VoxelCarveProfile profile, @NotNull VoxelTread tread
    ) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Surface carving needs the server thread");
        return LevelVoxelDamageManager.get(level).carveSurfaceStroke(start, end, width, depth, targets, profile,
            java.util.Objects.requireNonNull(tread, "tread"));
    }

    /**
     * 清除指定方块的微体素损伤记录（方块替换或破坏时由 Mixin 自动调用，也可按需手动清理）。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level 服务端世界（不可为 {@code null}）
     * @param pos   待清理的方块世界坐标（不可为 {@code null}）
     */
    public static void clearBlock(@NotNull ServerLevel level, @NotNull BlockPos pos) {
        LevelVoxelDamageManager.get(level).clearBlock(pos);
    }

    private static final class ClientReadOnlyProvider implements VoxelBlockProvider {
        private final Level level;
        private final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();

        ClientReadOnlyProvider(Level level) {
            this.level = level;
        }

        @Override
        public @Nullable BlockState getSolidBlockState(int bx, int by, int bz) {
            cursor.set(bx, by, bz);
            if (!level.isLoaded(cursor)) return null;
            BlockState state = level.getBlockState(cursor);
            return VoxelSolidMaskCache.getSolidCount(state) > 0 ? state : null;
        }

        @Override
        public long @NotNull [] getOriginalSolidMask(@NotNull BlockState state) {
            return VoxelSolidMaskCache.getMask(state);
        }

        @Override
        public boolean isFullSolidCube(@NotNull BlockState state) {
            return VoxelSolidMaskCache.isFullCube(state);
        }

        @Override
        public boolean hasHoleDamage(int bx, int by, int bz) {
            LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
            return bridge != null && bridge.getHoleMask(level, bx, by, bz) != null;
        }

        @Override
        public boolean isHoleBitSet(int bx, int by, int bz, int localIndex) {
            LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
            long[] mask = bridge != null ? bridge.getHoleMask(level, bx, by, bz) : null;
            return mask != null && VoxelBitMath.isBitSet(mask, localIndex);
        }
    }

    /**
     * 服务端主线程一次提交跨方块空腔。只接管通过权限、区块与容量检查的目标。
     * @param level 服务端世界
     * @param field 量化几何、可写集合与本轮支撑上下文
     * @param profile 几何切面、粗糙度、种子和视觉参数
     * @return 实际破坏统计和接管集合，包括保留的零增量目标
     */
    public static @NotNull VoxelFieldResult carveField(
        @NotNull ServerLevel level, @NotNull VoxelFieldCarve field, @NotNull VoxelCarveProfile profile
    ) {
        return LevelVoxelDamageManager.get(level).carveField(field, profile);
    }
}

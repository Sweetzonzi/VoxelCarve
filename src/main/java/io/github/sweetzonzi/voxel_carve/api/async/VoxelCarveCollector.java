package io.github.sweetzonzi.voxel_carve.api.async;

import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.PendingBlockCarve;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * 跨线程微体素雕刻收集器与双向同步入口。
 * <p>
 * 面向独立物理线程、异步投射物/爆炸计算线程提供无锁入队、主线程可控排空、
 * Section 权威掩码拉取与脏 Section 监听注册，完全不依赖任何特定物理引擎。
 *
 * <h2>两种跨线程使用模式</h2>
 * <ol>
 *     <li><b>粗粒度原语投递</b>：工作线程直接调用 {@link #enqueueSphere} / {@link #enqueueCone} /
 *         {@link #enqueueTunnel} / {@link #enqueueSpherePerBlock}，主线程在下次同步窗口自动排空执行；</li>
 *     <li><b>预计算掩码投递（推荐物理引擎）</b>：工作线程使用 {@link io.github.sweetzonzi.voxel_carve.api.VoxelMath}
 *         算完单块 {@code deltaMask} 后，立即 OR 进自有本地叠加缓存（或 {@link ThreadVoxelOverlay}）以实现同一步内
 *         Read-Your-Own-Writes，再调用 {@link #enqueueBlockDelta} 投递；主线程核对 {@code expectedState}
 *         后零重算直接合入，并按 {@link VoxelCarveOpMeta} 向客户端发轻量确定性原语包。</li>
 * </ol>
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * // 工作线程：粗粒度原语异步入队（任意线程安全）
 * VoxelCarveCollector.enqueueTunnel(serverLevel, start, end, 0.12f, VoxelCarveProfile.rough(0.3f, seed));
 *
 * // 主线程同步窗口（如物理线程 IDLE 间隙）：先排空，再拉取脏 Section 的权威快照
 * VoxelCarveCollector.drainPending(serverLevel);
 * Int2ObjectOpenHashMap<long[]> holes = VoxelCarveCollector.copySectionHoleMasks(serverLevel, sectionPos);
 * overlay.replaceSectionSyncedHoles(sectionPos.asLong(), holes);
 * }</pre>
 *
 * <h2>线程安全契约</h2>
 * <ul>
 *     <li>所有 {@code enqueue*} 方法与 {@link #registerListener}/{@link #unregisterListener}：<b>任意线程安全</b>；</li>
 *     <li>{@link #drainPending} 与 {@link #copySectionHoleMasks}：<b>仅限服务端主线程</b>调用；</li>
 *     <li>{@link #copySectionCollisionHalfMasks}：<b>仅限对应 {@link Level} 所属主线程</b>调用（服务端或客户端）。</li>
 * </ul>
 */
public final class VoxelCarveCollector {

    private VoxelCarveCollector() {
    }

    // ==================== 工作线程无锁入队（任意线程安全） ====================

    /**
     * 跨线程投递球形雕刻请求（粗粒度原语，主线程排空时执行完整球形雕刻）。
     * <p>
     * <b>线程安全：</b>任意线程安全（内部无锁队列入队）。
     *
     * @param level   目标服务端世界（不可为 {@code null}）
     * @param center  球心世界坐标（单位：米，不可为 {@code null}）
     * @param radius  球形半径（单位：米，需 {@code > 0} 且有限）
     * @param profile 挖掘轮廓（不可为 {@code null}）
     */
    public static void enqueueSphere(
        @NotNull ServerLevel level,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        LevelVoxelDamageManager.get(level).enqueueAsyncPrimitive(
            new LevelVoxelDamageManager.AsyncPrimitiveCarve.Sphere(center, radius, profile)
        );
    }

    /**
     * 跨线程投递逐块变半径球壳雕刻请求（适合异步爆炸遮挡计算结果回传）。
     * <p>
     * 内部会对 {@code blockRadii} 做不可变浅拷贝（空映射直接忽略），避免调用方后续复用原 {@code Map} 引发竞态。
     * <p>
     * <b>线程安全：</b>任意线程安全。
     *
     * @param level      目标服务端世界（不可为 {@code null}）
     * @param origin     公共球心/爆心世界坐标（单位：米，不可为 {@code null}）
     * @param blockRadii 方块坐标到该方块独立雕刻半径（单位：米）的映射（不可为 {@code null}）
     * @param profile    挖掘轮廓（不可为 {@code null}）
     */
    public static void enqueueSpherePerBlock(
        @NotNull ServerLevel level,
        @NotNull Vec3 origin,
        @NotNull Map<BlockPos, Float> blockRadii,
        @NotNull VoxelCarveProfile profile
    ) {
        if (blockRadii.isEmpty()) return;
        LevelVoxelDamageManager.get(level).enqueueAsyncPrimitive(
            new LevelVoxelDamageManager.AsyncPrimitiveCarve.PerBlockSphere(origin, Map.copyOf(blockRadii), profile)
        );
    }

    /**
     * 跨线程投递等半径圆柱雕刻请求（粗粒度原语，等价于 {@code startRadius == endRadius} 的圆台）。
     * <p>
     * <b>线程安全：</b>任意线程安全。
     *
     * @param level   目标服务端世界（不可为 {@code null}）
     * @param start   线段起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end     线段终点（世界坐标，单位：米，不可为 {@code null}）
     * @param radius  圆柱半径（单位：米，需 {@code > 0} 且有限）
     * @param profile 挖掘轮廓（不可为 {@code null}）
     */
    public static void enqueueTunnel(
        @NotNull ServerLevel level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        enqueueCone(level, start, end, radius, radius, profile);
    }

    /**
     * 跨线程投递变径圆台/锥形雕刻请求（粗粒度原语）。
     * <p>
     * <b>线程安全：</b>任意线程安全。
     *
     * @param level       目标服务端世界（不可为 {@code null}）
     * @param start       线段起点（世界坐标，单位：米，不可为 {@code null}）
     * @param end         线段终点（世界坐标，单位：米，不可为 {@code null}）
     * @param startRadius 起点半径（单位：米，非负）
     * @param endRadius   终点半径（单位：米，非负）
     * @param profile     挖掘轮廓（不可为 {@code null}）
     */
    public static void enqueueCone(
        @NotNull ServerLevel level,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile
    ) {
        LevelVoxelDamageManager.get(level).enqueueAsyncPrimitive(
            new LevelVoxelDamageManager.AsyncPrimitiveCarve.Cone(start, end, startRadius, endRadius, profile)
        );
    }

    /**
     * 跨线程投递工作线程已预计算的单方块增量掩码（零重复几何计算）。
     * <p>
     * <b>线程安全：</b>任意线程安全（内部无锁入队）。传入的 {@code deltaMask} 入队后不得再被调用方原地修改。
     *
     * @param level         目标服务端维度（不可为 {@code null}）
     * @param pos           方块世界坐标（内部自动 {@code immutable()}，不可为 {@code null}）
     * @param expectedState 工作线程快照中看到的方块状态（主线程合入时核对，防换块串孔，不可为 {@code null}）
     * @param deltaMask     本次新挖的 {@code long[64]} 位图（位序 {@code lx + (ly << 4) + (lz << 8)}，不可为 {@code null}）
     * @param scorchLevel   无原语时的静态焦黑等级，范围 {@code 0..15}。有原语时以其风格字节为准
     * @param opMeta        可选确定性原语元数据；非空时主线程按 Section 聚合发送轻量原语包，为 {@code null} 时走回退位图同步
     */
    public static void enqueueBlockDelta(
        @NotNull ServerLevel level,
        @NotNull BlockPos pos,
        @NotNull BlockState expectedState,
        long @NotNull [] deltaMask,
        int scorchLevel,
        @Nullable VoxelCarveOpMeta opMeta
    ) {
        LevelVoxelDamageManager.get(level).enqueuePendingDelta(
            new PendingBlockCarve(pos.immutable(), expectedState, deltaMask, opMeta, scorchLevel)
        );
    }

    // ==================== 主线程同步窗口排空与快照拉取（仅主线程调用） ====================

    /**
     * 在主线程空闲同步窗口主动排空全部跨线程待合入雕刻（含预计算掩码与粗粒度原语）。
     * <p>
     * 若调用方不手动调用，VoxelCarve 也会在每 tick 的 {@code LevelTickEvent.Pre} 自动排空；
     * 独立物理引擎（如 Spark-Core）可在物理线程 IDLE 后、下一次快照构建前主动调用以做到严格帧对齐。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level 目标服务端世界（不可为 {@code null}）
     */
    public static void drainPending(@NotNull ServerLevel level) {
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        if (mgr != null) {
            mgr.drainAsyncQueue();
        }
    }

    /**
     * 在主线程同步窗口深拷贝指定 Section 当前全部权威微体素空洞掩码。
     * <p>
     * 返回映射的键为 Section 内方块局部索引 {@code lx + (ly << 4) + (lz << 8)}（范围 {@code 0..4095}），
     * 值为独立拷贝的 {@code long[64]} 完整空洞位图，可直接移交给工作线程独占读取。
     * <p>
     * <b>线程安全：</b>仅限服务端主线程调用。
     *
     * @param level      目标服务端世界（不可为 {@code null}）
     * @param sectionPos 目标 Section 坐标（不可为 {@code null}）
     * @return {@code localIdx -> long[64]} 拷贝映射；若该 Section 当前无任何受损方块则返回 {@code null}
     */
    public static @Nullable Int2ObjectOpenHashMap<long[]> copySectionHoleMasks(
        @NotNull ServerLevel level,
        @NotNull SectionPos sectionPos
    ) {
        LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(level);
        return mgr != null ? mgr.copySectionHoleMasks(sectionPos) : null;
    }

    /**
     * 在主线程同步窗口拷贝指定 Section 当前全部已发生 {@code 2×2×2} 半格碰撞变形的方块掩码。
     * <p>
     * 返回映射的键为 Section 内方块局部索引 {@code lx + (ly << 4) + (lz << 8)}（范围 {@code 0..4095}），
     * 值为 8-bit 有效半格掩码（范围 {@code 0..254}，位序 {@code (sy << 2) | (sz << 1) | sx}）。
     * 双端统一支持：服务端查权威管理器，客户端查客户端状态表。
     * <p>
     * <b>线程安全：</b>仅限对应 {@code level} 所属主线程调用。
     *
     * @param level      所在世界（服务端或客户端，不可为 {@code null}）
     * @param sectionPos 目标 Section 坐标（不可为 {@code null}）
     * @return {@code localIdx -> effectiveHalfMask (0..254)} 映射；无变形方块或半格碰撞功能禁用时返回 {@code null}
     */
    public static @Nullable Int2IntOpenHashMap copySectionCollisionHalfMasks(
        @NotNull Level level,
        @NotNull SectionPos sectionPos
    ) {
        if (level instanceof ServerLevel serverLevel) {
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
            return mgr != null ? mgr.copySectionCollisionHalfMasks(sectionPos) : null;
        }
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        return bridge != null ? bridge.buildSectionCollisionHalfMasks(sectionPos) : null;
    }

    // ==================== 脏 Section 监听器注册 ====================

    /**
     * 注册全局微体素变更监听器（通常在模组初始化阶段注册）。
     * <p>
     * <b>线程安全：</b>任意线程安全（内部使用并发安全集合）。
     *
     * @param listener 监听器实例（不可为 {@code null}）
     */
    public static void registerListener(@NotNull VoxelDamageListener listener) {
        LevelVoxelDamageManager.registerListener(listener);
    }

    /**
     * 注销已注册的全局微体素变更监听器。
     * <p>
     * <b>线程安全：</b>任意线程安全。
     *
     * @param listener 待注销的监听器实例（不可为 {@code null}）
     */
    public static void unregisterListener(@NotNull VoxelDamageListener listener) {
        LevelVoxelDamageManager.unregisterListener(listener);
    }

    /**
     * 任意线程提交不可变几何，合入时依主线程最新的方块与损伤状态重新计算。
     * @param level 服务端世界
     * @param field 已量化的不可变场
     * @param profile 轮廓参数
     */
    public static void enqueueField(
        @NotNull ServerLevel level, @NotNull VoxelFieldCarve field, @NotNull VoxelCarveProfile profile
    ) {
        LevelVoxelDamageManager.get(level).enqueueAsyncPrimitive(
            new LevelVoxelDamageManager.AsyncPrimitiveCarve.Field(field, profile)
        );
    }
}

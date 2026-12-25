package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.config.VoxelCarveClientConfig;
import io.github.sweetzonzi.voxel_carve.config.VoxelCarveServerConfig;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 地形微体素破坏的全局策略读取器（纯 JVM 单测自动回退默认值，支持测试期显式覆写）。
 * <p>
 * 线程安全契约：所有读取方法均线程安全，返回的 {@link Snapshot} 为不可变值对象；
 * 测试覆写槽位使用 {@code volatile} 发布，保证跨线程立即可见。
 */
public final class VoxelDamageSettings {

    /**
     * 单次读取冻结的不可变配置快照。
     *
     * @param enabled                     微体素破坏功能总开关
     * @param collapseRemainingRatio      剩余实心微体素比例低于等于该阈值时整块坍塌移除
     * @param dropItemsOnCollapse         方块坍塌时是否按破坏掉落物品
     * @param recoveryDelayTicks          末次受击后等待开始自动恢复的延迟刻数（{@code <= 0} 表示禁用自动恢复）
     * @param recoveryStepTicks           渐进向心恢复的同步节拍间隔刻数（{@code <= 0} 表示一次性清零）
     * @param maxDamagedBlocksPerChunk    单个区块允许同时追踪的受损方块数量上限
     * @param clientRebuildIntervalTicks  客户端网格重烘节流间隔刻数
     * @param halfVoxelCollisionThreshold 2×2×2 半格象限剩余实心比例低于该值时清空对应碰撞象限（{@code <= 0} 表示禁用碰撞变形）
     * @param useBlockWhitelist           是否启用方块白名单模式（{@code true} 时仅 {@code #voxel_carve:carvable} 允许雕刻）
     * @param heatCoolingTimeConstantSeconds 红热余温基准冷却时间常数 {@code τ₀}（秒，{@code <= 0} 表示关闭红热叠画）
     */
    public record Snapshot(
        boolean enabled,
        float collapseRemainingRatio,
        boolean dropItemsOnCollapse,
        int recoveryDelayTicks,
        int recoveryStepTicks,
        int maxDamagedBlocksPerChunk,
        int clientRebuildIntervalTicks,
        float halfVoxelCollisionThreshold,
        boolean useBlockWhitelist,
        float heatCoolingTimeConstantSeconds
    ) {
        /**
         * 构造默认红热时间常数（{@code 4.0s}）的配置快照（兼容 1.1.0 早期签名）。
         */
        public Snapshot(
            boolean enabled,
            float collapseRemainingRatio,
            boolean dropItemsOnCollapse,
            int recoveryDelayTicks,
            int recoveryStepTicks,
            int maxDamagedBlocksPerChunk,
            int clientRebuildIntervalTicks,
            float halfVoxelCollisionThreshold,
            boolean useBlockWhitelist
        ) {
            this(
                enabled, collapseRemainingRatio, dropItemsOnCollapse,
                recoveryDelayTicks, recoveryStepTicks, maxDamagedBlocksPerChunk,
                clientRebuildIntervalTicks, halfVoxelCollisionThreshold, useBlockWhitelist, 4.0f
            );
        }

        /**
         * 构造默认黑名单模式（{@code useBlockWhitelist = false}）的配置快照（兼容 1.0.0 签名）。
         */
        public Snapshot(
            boolean enabled,
            float collapseRemainingRatio,
            boolean dropItemsOnCollapse,
            int recoveryDelayTicks,
            int recoveryStepTicks,
            int maxDamagedBlocksPerChunk,
            int clientRebuildIntervalTicks,
            float halfVoxelCollisionThreshold
        ) {
            this(
                enabled, collapseRemainingRatio, dropItemsOnCollapse,
                recoveryDelayTicks, recoveryStepTicks, maxDamagedBlocksPerChunk,
                clientRebuildIntervalTicks, halfVoxelCollisionThreshold, false, 4.0f
            );
        }

        /** 未加载配置文件（例如纯 JVM 单元测试环境）时的默认策略快照。 */
        public static final Snapshot DEFAULTS = new Snapshot(true, 0.12f, false, 600, 20, 512, 2, 0.20f, false, 4.0f);
    }

    private static volatile @Nullable Snapshot testOverride = null;

    private VoxelDamageSettings() {
    }

    /**
     * 设置或清除测试期策略覆写快照；传入 {@code null} 后恢复读取 NeoForge 配置文件或默认值。
     *
     * @param override 要生效的测试快照，或 {@code null} 以解除覆写
     */
    public static void setTestOverride(@Nullable Snapshot override) {
        testOverride = override;
    }

    /**
     * 读取当前生效的不可变策略快照。
     * <p>
     * 优先级：测试期覆写 &gt; 已加载的 NeoForge 服务端/客户端配置 &gt; {@link Snapshot#DEFAULTS}。
     *
     * @return 当前全局微体素破坏配置快照
     */
    public static @NotNull Snapshot current() {
        Snapshot ov = testOverride;
        if (ov != null) return ov;
        boolean serverLoaded = VoxelCarveServerConfig.SPEC.isLoaded();
        boolean clientLoaded = VoxelCarveClientConfig.SPEC.isLoaded();
        if (!serverLoaded && !clientLoaded) return Snapshot.DEFAULTS;
        return new Snapshot(
            serverLoaded ? VoxelCarveServerConfig.ENABLED.get() : Snapshot.DEFAULTS.enabled(),
            serverLoaded ? VoxelCarveServerConfig.COLLAPSE_RATIO.get().floatValue() : Snapshot.DEFAULTS.collapseRemainingRatio(),
            serverLoaded ? VoxelCarveServerConfig.DROP_ON_COLLAPSE.get() : Snapshot.DEFAULTS.dropItemsOnCollapse(),
            serverLoaded ? VoxelCarveServerConfig.RECOVERY_TICKS.get() : Snapshot.DEFAULTS.recoveryDelayTicks(),
            serverLoaded ? VoxelCarveServerConfig.RECOVERY_STEP_TICKS.get() : Snapshot.DEFAULTS.recoveryStepTicks(),
            serverLoaded ? VoxelCarveServerConfig.MAX_BLOCKS_PER_CHUNK.get() : Snapshot.DEFAULTS.maxDamagedBlocksPerChunk(),
            clientLoaded ? VoxelCarveClientConfig.CLIENT_REBUILD_INTERVAL.get() : Snapshot.DEFAULTS.clientRebuildIntervalTicks(),
            serverLoaded ? VoxelCarveServerConfig.HALF_COLLISION_THRESHOLD.get().floatValue() : Snapshot.DEFAULTS.halfVoxelCollisionThreshold(),
            serverLoaded ? VoxelCarveServerConfig.USE_BLOCK_WHITELIST.get() : Snapshot.DEFAULTS.useBlockWhitelist(),
            clientLoaded ? VoxelCarveClientConfig.HEAT_COOLING_TIME_CONSTANT.get().floatValue() : Snapshot.DEFAULTS.heatCoolingTimeConstantSeconds()
        );
    }

    /**
     * 返回微体素破坏总开关状态。
     *
     * @return 启用时返回 {@code true}
     */
    public static boolean isEnabled() { return current().enabled(); }

    /**
     * 返回方块整块坍塌的剩余实心比例阈值。
     *
     * @return 剩余实心比例阈值
     */
    public static float collapseRemainingRatio() { return current().collapseRemainingRatio(); }

    /**
     * 返回方块因微体素挖空而坍塌时是否掉落物品。
     *
     * @return 若掉落物品则返回 {@code true}
     */
    public static boolean dropItemsOnCollapse() { return current().dropItemsOnCollapse(); }

    /**
     * 返回末次受击后触发自动恢复的延迟刻数。
     *
     * @return 恢复延迟刻数（{@code <= 0} 表示禁用自动恢复）
     */
    public static int recoveryDelayTicks() { return current().recoveryDelayTicks(); }

    /**
     * 返回渐进向心恢复的同步节拍间隔刻数。
     *
     * @return 每步恢复间隔刻数（{@code <= 0} 表示一次性清零）
     */
    public static int recoveryStepTicks() { return current().recoveryStepTicks(); }

    /**
     * 返回单区块允许追踪的最大受损方块数量。
     *
     * @return 单区块受损方块上限
     */
    public static int maxDamagedBlocksPerChunk() { return current().maxDamagedBlocksPerChunk(); }

    /**
     * 返回客户端受损区块网格重烘节流间隔刻数。
     *
     * @return 客户端重烘间隔刻数
     */
    public static int clientRebuildIntervalTicks() { return current().clientRebuildIntervalTicks(); }

    /**
     * 返回 2×2×2 半格碰撞象限的清空比例阈值。
     *
     * @return 象限清空阈值（{@code <= 0} 表示禁用半格碰撞变形）
     */
    public static float halfVoxelCollisionThreshold() { return current().halfVoxelCollisionThreshold(); }

    /**
     * 返回是否启用数据驱动方块白名单模式（{@code #voxel_carve:carvable}）。
     *
     * @return {@code true} 表示仅白名单方块可雕刻；{@code false} 表示黑名单模式
     */
    public static boolean useBlockWhitelist() { return current().useBlockWhitelist(); }

    /**
     * 返回客户端红热余温表面的基准冷却时间常数 {@code τ₀}（单位：秒，{@code <= 0} 表示禁用红热叠画）。
     *
     * @return 基准冷却时间常数（秒）
     */
    public static float heatCoolingTimeConstantSeconds() { return current().heatCoolingTimeConstantSeconds(); }

    /**
     * 返回客户端是否启用屏幕空间延迟红热着色器（默认 {@code true}；纯 JVM 单测环境返回 {@code true}）。
     *
     * @return 启用延迟着色器路径时返回 {@code true}，回退旧贴片渲染器时返回 {@code false}
     */
    public static boolean useDeferredHeatShader() {
        return !VoxelCarveClientConfig.SPEC.isLoaded() || VoxelCarveClientConfig.DEFERRED_HEAT_SHADER.get();
    }
}

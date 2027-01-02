package io.github.sweetzonzi.voxel_carve.config;

import net.neoforged.neoforge.common.ModConfigSpec;

/**
 * 客户端本地渲染配置（{@code ModConfig.Type.CLIENT}，仅保存在客户端本地，不同步至服务端）。
 * <p>
 * <b>线程安全：</b>配置对象在客户端启动阶段由 NeoForge 绑定；主线程与渲染相关读取均安全。
 */
public final class VoxelCarveClientConfig {

    /** 客户端配置规范定义，用于向 {@code ModContainer} 注册。 */
    public static final ModConfigSpec SPEC;

    /**
     * 客户端接收微体素损伤更新后，合并触发区块 Section 网格重烘焙的最小 tick 节流间隔
     * （单位：tick，范围 {@code [1, 20]}，默认 {@code 2}），用于平滑连发射击时的帧率抖动。
     */
    public static final ModConfigSpec.IntValue CLIENT_REBUILD_INTERVAL;

    /**
     * 红热余温表面的基准对流/导热冷却时间常数 {@code τ₀}（单位：秒，范围 {@code [0.0, 60.0]}，默认 {@code 4.0}）。
     * <p>
     * 实际单面冷却时间常数按 {@code τ = τ₀ · f_mat · f_scale · f_geom} 结合材质热惯性、破口尺度与腔体封闭度
     * 动态缩放，并按热辐射 + 牛顿冷却解析解演化；设为 {@code 0.0} 可直接关闭客户端红热叠画。
     */
    public static final ModConfigSpec.DoubleValue HEAT_COOLING_TIME_CONSTANT;

    /**
     * 是否启用屏幕空间深度反投影延迟红热着色器（默认 {@code true}）。
     * <p>
     * 启用时红热以稀疏 GPU 热力表 + 全屏深度反投影渲染，支持最高 {@code 16384} 个并发红热方块与零 CPU 抽面；
     * 设为 {@code false} 时回退至传统 CPU 贴片渲染器 {@code VoxelHeatOverlayRenderer}。
     */
    public static final ModConfigSpec.BooleanValue DEFERRED_HEAT_SHADER;

    /** 客户端每个游戏刻交给 Physics Mod 的战损碎块数上限，零表示关闭残量碎块。 */
    public static final ModConfigSpec.IntValue MAX_PHYSICS_FRAGMENTS_PER_TICK;

    static {
        ModConfigSpec.Builder builder = new ModConfigSpec.Builder();
        builder.comment("Client rendering settings for VoxelCarve")
            .push("rendering");

        CLIENT_REBUILD_INTERVAL = builder
            .comment("Minimum ticks between client chunk section rebuilds when receiving voxel damage updates (default: 2)")
            .defineInRange("clientRebuildIntervalTicks", 2, 1, 20);

        HEAT_COOLING_TIME_CONSTANT = builder
            .comment("Reference heat-transfer cooling time constant tau0 in seconds for red-hot carved surfaces (default: 4.0; 0.0 disables heat glow)")
            .defineInRange("heatCoolingTimeConstantSeconds", 4.0, 0.0, 60.0);

        DEFERRED_HEAT_SHADER = builder
            .comment("Use screen-space depth-unprojection deferred heat shader (default: true; supports up to 16384 active hot blocks with zero CPU quad extraction)")
            .define("deferredHeatShader", true);

        MAX_PHYSICS_FRAGMENTS_PER_TICK = builder
            .comment("Maximum voxel damage fragments spawned by Physics Mod per client tick. Set to 0 to suppress these fragments.")
            .defineInRange("maxPhysicsFragmentsPerTick", 256, 0, 4096);

        builder.pop();
        SPEC = builder.build();
    }

    private VoxelCarveClientConfig() {
    }
}

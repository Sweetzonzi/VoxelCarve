package io.github.sweetzonzi.voxel_carve.config;

import net.minecraftforge.common.ForgeConfigSpec;

/**
 * 客户端本地渲染配置（{@code ModConfig.Type.CLIENT}，仅保存在客户端本地，不同步至服务端）。
 * <p>
 * <b>线程安全：</b>配置对象在客户端启动阶段由 Forge 绑定；主线程与渲染相关读取均安全。
 */
public final class VoxelCarveClientConfig {

    /** 客户端配置规范定义，用于向 {@code ModLoadingContext} 注册。 */
    public static final ForgeConfigSpec SPEC;

    /**
     * 客户端接收微体素损伤更新后，合并触发区块 Section 网格重烘焙的最小 tick 节流间隔
     * （单位：tick，范围 {@code [1, 20]}，默认 {@code 2}），用于平滑连发射击时的帧率抖动。
     */
    public static final ForgeConfigSpec.IntValue CLIENT_REBUILD_INTERVAL;

    /**
     * 红热余温基础冷却时间常数 {@code τ₀}（秒，范围 {@code [0.0, 60.0]}，默认 {@code 4.0}；{@code 0.0} 禁用红热发光）。
     * 每个受热面片的实际冷却时间常数会在此基础上按材质热惯性（金属 > 砖石 > 木材 > 泥土）、
     * 破口特征尺度与腔体遮挡角系数解析缩放，并采用热辐射 + 牛顿冷却 Bernoulli 解析解实时求值。
     */
    public static final ForgeConfigSpec.DoubleValue HEAT_COOLING_TIME_CONSTANT;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        builder.comment("Client rendering settings for VoxelCarve")
            .push("rendering");

        CLIENT_REBUILD_INTERVAL = builder
            .comment("Minimum ticks between client chunk section rebuilds when receiving voxel damage updates (default: 2)")
            .defineInRange("clientRebuildIntervalTicks", 2, 1, 20);

        HEAT_COOLING_TIME_CONSTANT = builder
            .comment("Base cooling time constant tau_0 in seconds for red-hot voxel glow (0.0 disables heat glow; default: 4.0). Scaled locally by material thermal inertia, crater scale, and cavity depth.")
            .defineInRange("heatCoolingTimeConstantSeconds", 4.0, 0.0, 60.0);

        builder.pop();
        SPEC = builder.build();
    }

    private VoxelCarveClientConfig() {
    }
}

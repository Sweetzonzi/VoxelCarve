package io.github.sweetzonzi.voxel_carve.config;

import net.minecraftforge.common.ForgeConfigSpec;

/**
 * 服务端世界规则配置（{@code ModConfig.Type.SERVER}，随存档保存并由 Forge 自动同步至客户端）。
 * <p>
 * <b>线程安全：</b>配置对象在世界加载后由 Forge 绑定；热路径与跨线程读取请优先通过
 * {@link io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage} 或内部配置缓存访问，
 * 避免在未加载存档时直接解包 {@link ForgeConfigSpec.ConfigValue#get()}。
 */
public final class VoxelCarveServerConfig {

    /** 服务端配置规范定义，用于向 {@code ModLoadingContext} 注册。 */
    public static final ForgeConfigSpec SPEC;

    /** 是否启用地形 {@code 16×16×16} 微体素破坏（默认 {@code true}）。 */
    public static final ForgeConfigSpec.BooleanValue ENABLED;

    /** 整块崩塌剩余实心微体素比例阈值（范围 {@code [0.0, 0.9]}，默认 {@code 0.12}；剩余占比 {@code <=} 该值时整块破坏）。 */
    public static final ForgeConfigSpec.DoubleValue COLLAPSE_RATIO;

    /** 方块因微体素削切触发整块崩塌时是否掉落方块物品（默认 {@code false}）。 */
    public static final ForgeConfigSpec.BooleanValue DROP_ON_COLLAPSE;

    /**
     * 受损方块最后一次受击后启动自动恢复前的空闲延迟（单位：tick，范围 {@code [0, 240000]}，默认 {@code 600} = 30 秒）。
     * 设为 {@code 0} 表示损伤永久保留、不自动恢复。
     */
    public static final ForgeConfigSpec.IntValue RECOVERY_TICKS;

    /**
     * 启动自动恢复后，每轮 6-邻域向心生长微体素层的间隔（单位：tick，范围 {@code [0, 12000]}，默认 {@code 20} = 每秒 1 层）。
     * 设为 {@code 0} 表示到期后一次性瞬间完全复原。
     */
    public static final ForgeConfigSpec.IntValue RECOVERY_STEP_TICKS;

    /** 单个区块允许记录的受损方块数量上限（范围 {@code [16, 4096]}，默认 {@code 512}），用于限制内存与存档开销。 */
    public static final ForgeConfigSpec.IntValue MAX_BLOCKS_PER_CHUNK;

    /**
     * {@code 2×2×2} 半格（{@code 0.5m}）碰撞降采样清空阈值（范围 {@code [0.0, 0.9]}，默认 {@code 0.20}）。
     * 当某个 {@code 0.5m³} 象限剩余实心比例 {@code <=} 该阈值时，该象限碰撞箱被移除；设为 {@code 0.0} 禁用半格碰撞变形。
     */
    public static final ForgeConfigSpec.DoubleValue HALF_COLLISION_THRESHOLD;

    /**
     * 是否启用数据驱动方块白名单模式（默认 {@code false}）。
     * <ul>
     *     <li>{@code false}（黑名单模式）：除 {@code #voxel_carve:uncarvable} 与原版不可破坏方块外均可雕刻；</li>
     *     <li>{@code true}（白名单模式）：仅 {@code #voxel_carve:carvable} 中且不在黑名单内的方块允许雕刻。</li>
     * </ul>
     */
    public static final ForgeConfigSpec.BooleanValue USE_BLOCK_WHITELIST;

    static {
        ForgeConfigSpec.Builder builder = new ForgeConfigSpec.Builder();
        builder.comment("Terrain 16x16x16 sub-voxel destruction world rules (saved per world and synced to clients)")
            .push("voxelCarve");

        ENABLED = builder
            .comment("Enable 16x16x16 terrain sub-voxel destruction (default: true)")
            .define("enabled", true);

        COLLAPSE_RATIO = builder
            .comment("Collapse whole block when remaining solid sub-voxels drop to or below this ratio (default: 0.12)")
            .defineInRange("collapseRemainingRatio", 0.12, 0.0, 0.9);

        DROP_ON_COLLAPSE = builder
            .comment("Drop block items when a damaged block collapses (default: false)")
            .define("dropItemsOnCollapse", false);

        RECOVERY_TICKS = builder
            .comment("Idle delay in ticks after last damage before recovery starts (0 = permanent damage, default: 600 = 30s)")
            .defineInRange("recoveryDelayTicks", 600, 0, 240000);

        RECOVERY_STEP_TICKS = builder
            .comment("Interval in ticks between inward sub-voxel growth steps once recovery starts (0 = instant full clear, default: 20 = 1s per layer)")
            .defineInRange("recoveryStepTicks", 20, 0, 12000);

        MAX_BLOCKS_PER_CHUNK = builder
            .comment("Maximum number of sub-voxel damaged blocks stored per chunk (default: 512)")
            .defineInRange("maxDamagedBlocksPerChunk", 512, 16, 4096);

        HALF_COLLISION_THRESHOLD = builder
            .comment("2x2x2 half-voxel collision clearing threshold: an octant becomes passable when remaining solid falls to or below this ratio (0 = disabled, default: 0.20)")
            .defineInRange("halfVoxelCollisionThreshold", 0.20, 0.0, 0.9);

        USE_BLOCK_WHITELIST = builder
            .comment("When false (default), all carvable solid blocks except #voxel_carve:uncarvable may be carved. When true, only blocks in #voxel_carve:carvable (and not in #voxel_carve:uncarvable) may be carved.")
            .define("useBlockWhitelist", false);

        builder.pop();
        SPEC = builder.build();
    }

    private VoxelCarveServerConfig() {
    }
}

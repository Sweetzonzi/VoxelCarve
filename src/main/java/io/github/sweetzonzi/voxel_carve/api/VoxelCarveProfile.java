package io.github.sweetzonzi.voxel_carve.api;

/**
 * 挖掘轮廓的纯几何边缘形态与破坏视觉风格（不包含世界级崩塌阈值或自动恢复时间）。
 * <p>
 * <b>线程安全：</b>不可变值记录（{@code record}），任意线程安全共享；构造时会自动将非有限值归零，
 * 并将 {@code roughness}、{@code scorch}、{@code heat} 钳位到 {@code [0, 1]}。
 *
 * <h2>使用示例</h2>
 * <pre>{@code
 * // 1) 动能穿甲弹：中度毛刺 + 轻微焦痕
 * VoxelCarveProfile apShell = VoxelCarveProfile.rough(0.35f, seed).withScorch(0.25f);
 *
 * // 2) 爆炸破片与冲击波：重度焦黑 + 暗红余温
 * VoxelCarveProfile explosion = VoxelCarveProfile.blast(0.45f, seed);
 *
 * // 3) 激光/热熔切割：平整切口 + 满额炽白冷却发光
 * VoxelCarveProfile laser = VoxelCarveProfile.thermal(0.05f, seed);
 * }</pre>
 *
 * @param roughness 边缘毛刺强度，范围 {@code [0, 1]}：{@code 0} 关闭扰动（块状分组仍保留），
 *                  {@code 0.3~0.5} 表示粗糙崩裂边缘（如弹孔、爆破缺口）
 * @param impactEffects 客户端雕刻声效与碎屑
 * @param surface   几何切面，独立于焦黑和红热
 * @param seed      世界空间噪声种子，确保跨方块与跨 Section 边界的毛刺连续且双端确定性一致
 * @param scorch    静态焦黑烟熏强度，范围 {@code [0, 1]}：{@code 0} 为原材质自然暗壁，{@code 1} 为重度炭黑焦痕
 * @param heat      初始红热发光强度，范围 {@code [0, 1]}：{@code 0} 不发光，{@code 0.4} 暗红余温，{@code 1} 炽白熔融冷却
 */
public record VoxelCarveProfile(float roughness, int seed, float scorch, float heat, VoxelSurfaceStyle surface,
                                ImpactEffects impactEffects) {

    /** 每条指令独立控制命中反馈，切面、焦黑与热场由各自参数决定。 */
    public enum ImpactEffects {
        /** 按客户端距离和频率限制播放命中声并生成碎屑。 */
        DEFAULT,
        /** 跳过本条指令的命中声和碎屑。 */
        NONE
    }

    /** 使用默认命中反馈。 */
    public VoxelCarveProfile(float roughness, int seed, float scorch, float heat, VoxelSurfaceStyle surface) {
        this(roughness, seed, scorch, heat, surface, ImpactEffects.DEFAULT);
    }

    /**
     * @param effects 本次雕刻的命中反馈
     * @return 保留切面、扰动和热场参数的新轮廓
     */
    public VoxelCarveProfile withImpactEffects(ImpactEffects effects) {
        return new VoxelCarveProfile(roughness, seed, scorch, heat, surface, effects);
    }

    /** 平整无毛刺切口单例（{@code roughness = 0, seed = 0, scorch = 0, heat = 0}，适用于冷切割或标准几何测试）。 */
    public static final VoxelCarveProfile CLEAN = new VoxelCarveProfile(0f, 0, 0f, 0f);

    /**
     * 规范构造器：自动将 {@code roughness}、{@code scorch}、{@code heat} 钳位到 {@code [0, 1]}（NaN/Infinity 归零）。
     *
     * @param roughness 边缘毛刺强度，范围 {@code [0, 1]}
     * @param impactEffects 客户端命中反馈
     * @param surface   几何切面
     * @param seed      世界空间噪声种子
     * @param scorch    静态焦黑烟熏强度，范围 {@code [0, 1]}
     * @param heat      初始红热发光强度，范围 {@code [0, 1]}
     */
    public VoxelCarveProfile {
        java.util.Objects.requireNonNull(surface, "surface");
        java.util.Objects.requireNonNull(impactEffects, "impactEffects");
        roughness = clamp01(roughness);
        scorch = clamp01(scorch);
        heat = clamp01(heat);
    }

    /**
     * 使用标准双频扰动。
     * @param roughness 边缘毛刺强度
     * @param seed 世界空间种子
     * @param scorch 静态焦黑强度
     * @param heat 初始余热
     */
    public VoxelCarveProfile(float roughness, int seed, float scorch, float heat) {
        this(roughness, seed, scorch, heat, VoxelSurfaceStyle.STANDARD);
    }

    /**
     * 仅切换几何切面，保留种子、粗糙度、焦黑与红热。
     * @param style 几何切面
     * @return 使用目标切面的轮廓
     */
    public VoxelCarveProfile withSurface(VoxelSurfaceStyle style) {
        return new VoxelCarveProfile(roughness, seed, scorch, heat, style, impactEffects);
    }

    /**
     * 2 参构造（无焦黑、无红热）。
     *
     * @param roughness 边缘毛刺强度，范围 {@code [0, 1]}
     * @param seed      世界空间噪声种子
     */
    public VoxelCarveProfile(float roughness, int seed) {
        this(roughness, seed, 0f, 0f);
    }

    /**
     * 创建一个带粗糙毛刺的普通动能挖掘轮廓（无焦黑、无红热）。
     *
     * @param roughness 边缘毛刺强度，范围 {@code [0, 1]}
     * @param seed      世界空间噪声种子
     * @return 新的 {@link VoxelCarveProfile} 实例
     */
    public static VoxelCarveProfile rough(float roughness, int seed) {
        return new VoxelCarveProfile(roughness, seed, 0f, 0f);
    }

    /**
     * 快捷构造：爆炸焦黑烟熏（{@code scorch = 0.85}）+ 爆心暗红余热（{@code heat = 0.45}）。
     *
     * @param roughness 边缘毛刺强度，范围 {@code [0, 1]}
     * @param seed      世界空间噪声种子
     * @return 适用于爆炸破片的 {@link VoxelCarveProfile} 实例
     */
    public static VoxelCarveProfile blast(float roughness, int seed) {
        return new VoxelCarveProfile(roughness, seed, 0.85f, 0.45f);
    }

    /**
     * 快捷构造：热熔/光束切割（{@code scorch = 0.60} + 满额炽白红热冷却 {@code heat = 1.0}）。
     *
     * @param roughness 边缘毛刺强度，范围 {@code [0, 1]}
     * @param seed      世界空间噪声种子
     * @return 适用于热能/光束切割的 {@link VoxelCarveProfile} 实例
     */
    public static VoxelCarveProfile thermal(float roughness, int seed) {
        return new VoxelCarveProfile(roughness, seed, 0.60f, 1.0f);
    }

    /**
     * 返回使用指定焦黑强度的新轮廓。
     *
     * @param scorch 静态焦黑强度，范围 {@code [0, 1]}
     * @return 新的 {@link VoxelCarveProfile} 实例
     */
    public VoxelCarveProfile withScorch(float scorch) {
        return new VoxelCarveProfile(this.roughness, this.seed, scorch, this.heat, surface, impactEffects);
    }

    /**
     * 返回使用指定初始红热强度的新轮廓。
     *
     * @param heat 初始红热强度，范围 {@code [0, 1]}
     * @return 新的 {@link VoxelCarveProfile} 实例
     */
    public VoxelCarveProfile withHeat(float heat) {
        return new VoxelCarveProfile(this.roughness, this.seed, this.scorch, heat, surface, impactEffects);
    }

    /**
     * 将 {@code scorch} 量化到 4 bit 无符号整数等级。
     *
     * @return 量化焦黑等级，范围 {@code 0..15}
     */
    public int quantizedScorch() {
        return Math.round(scorch * 15f);
    }

    /**
     * 将 {@code heat} 量化到 4 bit 无符号整数等级。
     *
     * @return 量化初始红热等级，范围 {@code 0..15}
     */
    public int quantizedHeat() {
        return Math.round(heat * 15f);
    }

    /**
     * 将 {@code scorch}（高 4 位，{@code bits 4..7}）与 {@code heat}（低 4 位，{@code bits 0..3}）打包为 1 字节。
     *
     * @return 紧凑视觉风格字节，供网络同步原语携带
     */
    public byte packStyleByte() {
        return (byte) (((quantizedScorch() & 0xF) << 4) | (quantizedHeat() & 0xF));
    }

    /**
     * 从 {@link #packStyleByte()} 打包字节解出静态焦黑等级。
     *
     * @param styleByte 打包的视觉风格字节
     * @return 焦黑等级，范围 {@code 0..15}
     */
    public static int unpackScorchLevel(byte styleByte) {
        return (styleByte >>> 4) & 0xF;
    }

    /**
     * 从 {@link #packStyleByte()} 打包字节解出归一化静态焦黑强度。
     *
     * @param styleByte 打包的视觉风格字节
     * @return 焦黑强度，范围 {@code [0, 1]}
     */
    public static float unpackScorch(byte styleByte) {
        return unpackScorchLevel(styleByte) / 15f;
    }

    /**
     * 从 {@link #packStyleByte()} 打包字节解出归一化初始红热强度。
     *
     * @param styleByte 打包的视觉风格字节
     * @return 初始红热强度，范围 {@code [0, 1]}
     */
    public static float unpackHeat(byte styleByte) {
        return (styleByte & 0xF) / 15f;
    }

    private static float clamp01(float v) {
        return Float.isFinite(v) ? Math.max(0f, Math.min(1f, v)) : 0f;
    }
}

package io.github.sweetzonzi.voxel_carve.api;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * 不可变跨方块空腔。仅 targets 可写，几何来自世界格点的共享有符号余量。
 * 角点按 1/64 格量化到 [-127,127]，双端使用同一离散场。构建完成后不再引用采样器。
 */
public final class VoxelFieldCarve {
    private final Map<BlockPos, Long> cells;
    private final Set<BlockPos> empty;
    private final @Nullable Vec3 origin;

    private VoxelFieldCarve(Builder builder) {
        if (builder.targets == null) throw new IllegalStateException("targets are required");
        if (!Collections.disjoint(builder.targets, builder.empty)) {
            throw new IllegalArgumentException("targets and assumeEmpty overlap");
        }
        Map<BlockPos, Byte> corners = new HashMap<>();
        Map<BlockPos, Long> packed = new LinkedHashMap<>();
        for (BlockPos pos : builder.targets) {
            long value = 0;
            for (int i = 0; i < 8; i++) {
                BlockPos node = pos.offset(i & 1, i >> 1 & 1, i >> 2);
                byte q = corners.computeIfAbsent(node, p -> {
                    float v = builder.sampler.sample(p.getX(), p.getY(), p.getZ());
                    if (!Float.isFinite(v)) throw new IllegalArgumentException("Non-finite field at " + p);
                    return (byte) Math.max(-127, Math.min(127, Math.round(v * 64f)));
                });
                value |= (q & 255L) << (8 * i);
            }
            packed.put(pos, value);
        }
        cells = Collections.unmodifiableMap(packed);
        empty = Set.copyOf(builder.empty);
        origin = builder.origin;
    }

    /** 按世界格点采样。 */
    @FunctionalInterface
    public interface Sampler {
        /**
         * 先在整数或双精度世界坐标上做差，再将局部距离转换为 float。
         * @param x 世界格点 X
         * @param y 世界格点 Y
         * @param z 世界格点 Z
         * @return 单位为格，正值表示挖除，负值保留，零为边界
         */
        float sample(int x, int y, int z);
    }

    /**
     * 每个唯一角点在 build 时只采样一次。
     * @param sampler 世界角点的有符号余量
     * @return 尚未指定目标的构造器
     */
    public static Builder fromCorners(Sampler sampler) {
        return new Builder(Objects.requireNonNull(sampler));
    }

    /**
     * 从选区的格心占据率估计有符号余量。平滑半径为 0 至 4 格，0 使用相邻八格的平均值。
     * 正内缩减小空腔。细于采样间距的孤立特征可改用球或通道。
     * @param footprint 已通过调用方筛选的体积，包含核心与外壳
     * @param smoothRadius 以格为单位的高斯标准差，范围 0 到 4
     * @param inset 以内缩为正的偏移量，单位为格
     * @return 尚未指定目标的构造器
     */
    public static Builder fromVolume(Collection<? extends BlockPos> footprint, float smoothRadius, float inset) {
        if (!(smoothRadius >= 0 && smoothRadius <= 4) || !Float.isFinite(inset)) {
            throw new IllegalArgumentException("Invalid smoothing radius or inset");
        }
        LongOpenHashSet volume = new LongOpenHashSet(footprint.size());
        for (BlockPos pos : footprint) volume.add(pos.asLong());
        int r = Math.max(1, (int) Math.ceil(3 * smoothRadius));
        double[] weight = new double[2 * r];
        double sum = 0;
        for (int i = 0; i < weight.length; i++) {
            double d = i - r + 0.5;
            weight[i] = smoothRadius < 0.02f ? 1 : StrictMath.exp(-0.5 * d * d / (smoothRadius * smoothRadius));
            sum += weight[i];
        }
        for (int i = 0; i < weight.length; i++) weight[i] /= sum;
        return fromCorners((x, y, z) -> {
            double density = 0;
            for (int k = 0; k < weight.length; k++) {
                for (int j = 0; j < weight.length; j++) {
                    double row = 0;
                    for (int i = 0; i < weight.length; i++) {
                        if (volume.contains(BlockPos.asLong(x + i - r, y + j - r, z + k - r))) row += weight[i];
                    }
                    density += row * weight[j] * weight[k];
                }
            }
            return (float) ((density - 0.5) * Math.max(1, 2.506628 * smoothRadius) - inset);
        });
    }

    private static Set<BlockPos> copy(Collection<? extends BlockPos> input) {
        Set<BlockPos> result = new TreeSet<>();
        for (BlockPos p : input) result.add(p.immutable());
        return result;
    }

    /** 只读的目标视图。
     * @return 可写集合，按确定顺序遍历
     */
    public Set<BlockPos> targets() { return cells.keySet(); }

    /** 本轮的虚拟空气视图。
     * @return 保证将变空的邻块
     */
    public Set<BlockPos> assumeEmpty() { return empty; }

    /** 读取方向纹理的参考点。
     * @return 量化后的原点，未指定时为 null
     */
    public @Nullable Vec3 origin() { return origin; }

    /**
     * 读取一个目标块的八个角点。
     * @param pos 方块位置
     * @return 低字节到高字节依次对应 dx + 2*dy + 4*dz，非目标返回 null
     */
    public @Nullable Long corners(BlockPos pos) { return cells.get(pos); }

    /** 构造器在调用线程使用，build 后的场可跨线程共享。 */
    public static final class Builder {
        private final Sampler sampler;
        private Set<BlockPos> targets;
        private Set<BlockPos> empty = Set.of();
        private @Nullable Vec3 origin;

        private Builder(Sampler sampler) { this.sampler = sampler; }

        /**
         * 设置可写块。
         * @param positions 唯一允许修改的方块集合
         * @return 当前构造器
         */
        public Builder targets(Collection<? extends BlockPos> positions) {
            targets = copy(positions);
            return this;
        }

        /**
         * 设置虚拟空气。
         * @param positions 已确认将被调用方清空的方块，仅影响邻域支撑
         * @return 当前构造器
         */
        public Builder assumeEmpty(Collection<? extends BlockPos> positions) {
            empty = copy(positions);
            return this;
        }

        /**
         * 设置方向参考点。
         * @param point 方向纹理参考点，精度为 1/32 格
         * @return 当前构造器
         */
        public Builder origin(Vec3 point) {
            origin = new Vec3(quantize(point.x), quantize(point.y), quantize(point.z));
            return this;
        }

        private static double quantize(double value) {
            if (!(Math.abs(value) <= 33554432)) throw new IllegalArgumentException("Invalid field origin");
            return Math.round(value * 32) / 32.0;
        }

        /** 固定所有共享角点。
         * @return 可重复回放的离散几何
         */
        public VoxelFieldCarve build() { return new VoxelFieldCarve(this); }
    }
}

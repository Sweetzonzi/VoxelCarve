package io.github.sweetzonzi.voxel_carve.api;

import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import net.minecraft.world.phys.Vec3;

/**
 * 地表横向压纹。每条连续轨迹独立持有起点相位，零相位对应履带板中心。
 * 数据只描述几何，切面、焦黑和音效由 {@link VoxelCarveProfile} 控制。
 *
 * @param pitch 节距，单位 1/65536 格，范围 8192～65536
 * @param phase 起点沿行进方向的累计距离对节距取模，单位 1/65536 格
 */
public record VoxelTread(int pitch, int phase) {
    /** 校验定点参数，包括网络解码输入。 */
    public VoxelTread {
        if (pitch < 8192 || pitch > 65536 || phase < 0 || phase >= pitch) {
            throw new IllegalArgumentException("Invalid tread pitch or phase");
        }
    }

    /**
     * 以世界长度创建压纹，允许负相位。相位按量化后的节距回绕。
     *
     * @param pitch 节距，单位格，范围 [1/8, 1]
     * @param phase 起点相对板中心的有向距离，单位格，须有限
     * @return 量化后的起点参数
     * @throws IllegalArgumentException 节距越界或相位非有限
     */
    public static VoxelTread of(double pitch, double phase) {
        if (!(pitch >= .125 && pitch <= 1) || !Double.isFinite(phase)) {
            throw new IllegalArgumentException("Invalid tread pitch or phase");
        }
        int period = (int) Math.round(pitch * 65536);
        int offset = (int) Math.round((phase % (period / 65536.0)) * 65536);
        return new VoxelTread(period, Math.floorMod(offset, period));
    }

    /**
     * 按扫掠内核的定点投影推进相位。同高直线按共用端点拆段时，用返回值接续下一段。
     * 要求两端同高，量化后重合的端点不推进相位。
     *
     * @param start 扫掠起点，世界坐标
     * @param end 扫掠终点，世界坐标，水平段长至多 8 格
     * @return 可用于下一段的压纹
     * @throws IllegalArgumentException 水平位移无效或超出单段范围
     */
    public VoxelTread advance(Vec3 start, Vec3 end) {
        if (!(start.distanceToSqr(end) <= 64) || start.y != end.y) {
            throw new IllegalArgumentException("Expected a horizontal stroke of at most 8 blocks");
        }
        int dx = (int) (Math.round(end.x * 256) - Math.round(start.x * 256));
        int dz = (int) (Math.round(end.z * 256) - Math.round(start.z * 256));
        int len2 = dx * dx + dz * dz;
        if (len2 == 0) return this;
        if (len2 > 2048 * 2048) throw new IllegalArgumentException("Quantized stroke too long");
        int distance = dx * VoxelCarveMath.tangent256(dx, len2) + dz * VoxelCarveMath.tangent256(dz, len2);
        return new VoxelTread(pitch, (phase + distance) % pitch);
    }

    /**
     * 在同一落点反转行进方向。例如从终点原路返回用 {@code tread.advance(a, b).reversed()}。
     *
     * @return 板中心在地面上对齐的反向起相位
     */
    public VoxelTread reversed() {
        return new VoxelTread(pitch, phase == 0 ? 0 : pitch - phase);
    }
}

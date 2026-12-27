package io.github.sweetzonzi.voxel_carve.api.async;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile.ImpactEffects;
import net.minecraft.world.phys.Vec3;

/**
 * 确定性雕刻原语元数据，供预计算掩码投递（{@link VoxelCarveCollector#enqueueBlockDelta}）附带，
 * 使主线程可按 Section 聚合发送轻量原语同步包，避免下发完整 {@code 512} 字节位图。
 * <p>
 * <b>线程安全：</b>封闭不可变记录层次（{@code sealed interface} + {@code record}），
 * 可在工作线程与主线程间零拷贝自由共享。
 */
public sealed interface VoxelCarveOpMeta permits VoxelCarveOpMeta.Sphere, VoxelCarveOpMeta.Cone {

    /** @return 服务端入库与客户端回放共用的焦黑和余热编码 */
    byte styleByte();

    /**
     * 确定性球形雕刻原语元数据。
     *
     * @param originX         球心世界 X 坐标（单位：米）
     * @param originY         球心世界 Y 坐标（单位：米）
     * @param originZ         球心世界 Z 坐标（单位：米）
     * @param quantizedRadius 由 {@link io.github.sweetzonzi.voxel_carve.api.VoxelMath#quantizeRadius(float)}
     *                        量化的 16 位无符号球半径（{@code 0.5mm} 精度，范围 {@code 0..32.7675m}）
     * @param roughness       边缘毛刺强度，范围 {@code [0, 1]}
     * @param seed            世界空间噪声种子
     * @param impactEffects 客户端命中反馈
     * @param surface 几何切面
     * @param styleByte       由 {@link io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile#packStyleByte()}
     *                        打包的焦黑（高 4 位）与初始红热（低 4 位）视觉风格字节
     */
    record Sphere(
        double originX,
        double originY,
        double originZ,
        short quantizedRadius,
        float roughness,
        int seed,
        byte styleByte,
        VoxelSurfaceStyle surface,
        ImpactEffects impactEffects
    ) implements VoxelCarveOpMeta {
        /** 使用默认命中反馈。 */
        public Sphere(double originX, double originY, double originZ, short quantizedRadius,
                      float roughness, int seed, byte styleByte, VoxelSurfaceStyle surface) {
            this(originX, originY, originZ, quantizedRadius, roughness, seed, styleByte, surface, ImpactEffects.DEFAULT);
        }

        /**
         * 兼容默认切面。
         * @param originX 球心 X
         * @param originY 球心 Y
         * @param originZ 球心 Z
         * @param quantizedRadius 量化半径
         * @param roughness 边缘扰动强度
         * @param seed 世界空间种子
         * @param styleByte 打包的焦黑与红热
         */
        public Sphere(double originX, double originY, double originZ, short quantizedRadius,
                      float roughness, int seed, byte styleByte) {
            this(originX, originY, originZ, quantizedRadius,
                roughness, seed, styleByte, VoxelSurfaceStyle.STANDARD);
        }

        /**
         * 携带预计算时使用的完整轮廓。
         * @param center 球心
         * @param quantizedRadius 量化半径
         * @param profile 计算增量时使用的轮廓
         */
        public Sphere(Vec3 center, short quantizedRadius, VoxelCarveProfile profile) {
            this(center.x, center.y, center.z, quantizedRadius,
                profile.roughness(), profile.seed(), profile.packStyleByte(), profile.surface(), profile.impactEffects());
        }

        /**
         * 构造无焦黑、无红热（{@code styleByte = 0}）的球形原语元数据。
         *
         * @param originX         球心世界 X 坐标（单位：米）
         * @param originY         球心世界 Y 坐标（单位：米）
         * @param originZ         球心世界 Z 坐标（单位：米）
         * @param quantizedRadius 量化后的 16 位无符号球半径
         * @param roughness       边缘毛刺强度，范围 {@code [0, 1]}
         * @param seed            世界空间噪声种子
         */
        public Sphere(double originX, double originY, double originZ, short quantizedRadius, float roughness, int seed) {
            this(originX, originY, originZ, quantizedRadius, roughness, seed, (byte) 0);
        }
    }

    /**
     * 确定性圆台/圆柱雕刻原语元数据。
     *
     * @param startX      线段起点世界 X 坐标（单位：米）
     * @param startY      线段起点世界 Y 坐标（单位：米）
     * @param startZ      线段起点世界 Z 坐标（单位：米）
     * @param endX        线段终点世界 X 坐标（单位：米）
     * @param endY        线段终点世界 Y 坐标（单位：米）
     * @param endZ        线段终点世界 Z 坐标（单位：米）
     * @param startRadius 起点截面半径（单位：米）
     * @param endRadius   终点截面半径（单位：米）
     * @param roughness   边缘毛刺强度，范围 {@code [0, 1]}
     * @param seed        世界空间噪声种子
     * @param impactEffects 客户端命中反馈
     * @param surface 几何切面
     * @param styleByte   由 {@link io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile#packStyleByte()}
     *                    打包的焦黑（高 4 位）与初始红热（低 4 位）视觉风格字节
     */
    record Cone(
        double startX,
        double startY,
        double startZ,
        double endX,
        double endY,
        double endZ,
        float startRadius,
        float endRadius,
        float roughness,
        int seed,
        byte styleByte,
        VoxelSurfaceStyle surface,
        ImpactEffects impactEffects
    ) implements VoxelCarveOpMeta {
        /** 使用默认命中反馈。 */
        public Cone(double startX, double startY, double startZ, double endX, double endY, double endZ,
                    float startRadius, float endRadius, float roughness, int seed, byte styleByte, VoxelSurfaceStyle surface) {
            this(startX, startY, startZ, endX, endY, endZ, startRadius, endRadius,
                roughness, seed, styleByte, surface, ImpactEffects.DEFAULT);
        }

        /**
         * 兼容默认切面。
         * @param startX 起点 X
         * @param startY 起点 Y
         * @param startZ 起点 Z
         * @param endX 终点 X
         * @param endY 终点 Y
         * @param endZ 终点 Z
         * @param startRadius 起点半径
         * @param endRadius 终点半径
         * @param roughness 边缘扰动强度
         * @param seed 世界空间种子
         * @param styleByte 打包的焦黑与红热
         */
        public Cone(double startX, double startY, double startZ,
                    double endX, double endY, double endZ, float startRadius, float endRadius,
                      float roughness, int seed, byte styleByte) {
            this(startX, startY, startZ, endX, endY, endZ, startRadius, endRadius,
                roughness, seed, styleByte, VoxelSurfaceStyle.STANDARD);
        }

        /**
         * 携带预计算时使用的完整轮廓。
         * @param start 通道起点
         * @param end 通道终点
         * @param startRadius 起点半径
         * @param endRadius 终点半径
         * @param profile 计算增量时使用的轮廓
         */
        public Cone(Vec3 start, Vec3 end, float startRadius, float endRadius, VoxelCarveProfile profile) {
            this(start.x, start.y, start.z, end.x, end.y, end.z, startRadius, endRadius,
                profile.roughness(), profile.seed(), profile.packStyleByte(), profile.surface(), profile.impactEffects());
        }

        /**
         * 构造无焦黑、无红热（{@code styleByte = 0}）的圆台/圆柱原语元数据。
         *
         * @param startX      线段起点世界 X 坐标（单位：米）
         * @param startY      线段起点世界 Y 坐标（单位：米）
         * @param startZ      线段起点世界 Z 坐标（单位：米）
         * @param endX        线段终点世界 X 坐标（单位：米）
         * @param endY        线段终点世界 Y 坐标（单位：米）
         * @param endZ        线段终点世界 Z 坐标（单位：米）
         * @param startRadius 起点截面半径（单位：米）
         * @param endRadius   终点截面半径（单位：米）
         * @param roughness   边缘毛刺强度，范围 {@code [0, 1]}
         * @param seed        世界空间噪声种子
         */
        public Cone(
            double startX, double startY, double startZ,
            double endX, double endY, double endZ,
            float startRadius, float endRadius,
            float roughness, int seed
        ) {
            this(startX, startY, startZ, endX, endY, endZ, startRadius, endRadius, roughness, seed, (byte) 0);
        }
    }
}

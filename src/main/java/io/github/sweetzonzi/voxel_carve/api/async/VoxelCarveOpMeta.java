package io.github.sweetzonzi.voxel_carve.api.async;

/**
 * 确定性雕刻原语元数据，供预计算掩码投递（{@link VoxelCarveCollector#enqueueBlockDelta}）附带，
 * 使主线程可按 Section 聚合发送轻量原语同步包，避免下发完整 {@code 512} 字节位图。
 * <p>
 * <b>线程安全：</b>封闭不可变记录层次（{@code sealed interface} + {@code record}），
 * 可在工作线程与主线程间零拷贝自由共享。
 */
public sealed interface VoxelCarveOpMeta permits VoxelCarveOpMeta.Sphere, VoxelCarveOpMeta.Cone {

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
        byte styleByte
    ) implements VoxelCarveOpMeta {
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
        byte styleByte
    ) implements VoxelCarveOpMeta {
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

package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 16³ 微体素的纯几何雕刻算法（球形、圆柱、圆台）。
 */
public final class VoxelCarveMath {

    private static final int N = VoxelBitMath.GRID_SIZE;
    private static final double VOXEL = VoxelBitMath.VOXEL_SIZE;
    private static final float VOXEL_F = VoxelBitMath.VOXEL_SIZE_F;

    private VoxelCarveMath() {
    }

    public static float maxJitterAmplitude(float radius, float roughness) {
        if (roughness <= 0f) return 0f;
        float base = Math.max(0.75f * VOXEL_F, Math.min(0.35f, 0.40f * Math.max(0f, radius)));
        return roughness * base;
    }

    public static void forEachBlockInSphere(
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile,
        @NotNull VoxelMath.BlockPosIntConsumer consumer
    ) {
        if (!Float.isFinite(radius) || radius <= 0f) return;
        if (!isFinite(center)) return;
        double reach = VoxelSurfaceMath.reach(radius, profile) + VOXEL;
        int minX = (int) Math.floor(center.x - reach);
        int maxX = (int) Math.floor(center.x + reach);
        int minY = (int) Math.floor(center.y - reach);
        int maxY = (int) Math.floor(center.y + reach);
        int minZ = (int) Math.floor(center.z - reach);
        int maxZ = (int) Math.floor(center.z + reach);
        for (int bx = minX; bx <= maxX; bx++) {
            for (int by = minY; by <= maxY; by++) {
                for (int bz = minZ; bz <= maxZ; bz++) {
                    consumer.accept(bx, by, bz);
                }
            }
        }
    }

    public static void forEachBlockInCone(
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile,
        @NotNull VoxelMath.BlockPosIntConsumer consumer
    ) {
        if (!isFinite(start) || !isFinite(end)) return;
        float sr = Float.isFinite(startRadius) ? Math.max(0f, startRadius) : 0f;
        float er = Float.isFinite(endRadius) ? Math.max(0f, endRadius) : 0f;
        float maxR = Math.max(sr, er);
        double reach = VoxelSurfaceMath.reach(maxR, profile) + VOXEL;

        double dx = end.x - start.x;
        double dy = end.y - start.y;
        double dz = end.z - start.z;
        double lenSq = dx * dx + dy * dy + dz * dz;
        if (lenSq < 1e-12) {
            if (maxR > 0f) forEachBlockInSphere(start, maxR, profile, consumer);
            return;
        }

        int minX = (int) Math.floor(Math.min(start.x, end.x) - reach);
        int maxX = (int) Math.floor(Math.max(start.x, end.x) + reach);
        int minY = (int) Math.floor(Math.min(start.y, end.y) - reach);
        int maxY = (int) Math.floor(Math.max(start.y, end.y) + reach);
        int minZ = (int) Math.floor(Math.min(start.z, end.z) - reach);
        int maxZ = (int) Math.floor(Math.max(start.z, end.z) + reach);

        double blockCullDist = reach + 0.867;
        double blockCullDistSq = blockCullDist * blockCullDist;
        double invLenSq = 1.0 / lenSq;

        for (int bx = minX; bx <= maxX; bx++) {
            double cx = bx + 0.5;
            for (int by = minY; by <= maxY; by++) {
                double cy = by + 0.5;
                for (int bz = minZ; bz <= maxZ; bz++) {
                    double cz = bz + 0.5;
                    double t = clamp01(((cx - start.x) * dx + (cy - start.y) * dy + (cz - start.z) * dz) * invLenSq);
                    double px = start.x + dx * t - cx;
                    double py = start.y + dy * t - cy;
                    double pz = start.z + dz * t - cz;
                    if (px * px + py * py + pz * pz <= blockCullDistSq) {
                        consumer.accept(bx, by, bz);
                    }
                }
            }
        }
    }

    public static long @Nullable [] computeSphereDelta(
        @NotNull BlockPos blockPos,
        long @NotNull [] originalSolid,
        long @Nullable [] existingMainHoles,
        long @Nullable [] existingPendingHoles,
        @NotNull Vec3 center,
        float radius,
        @NotNull VoxelCarveProfile profile
    ) {
        if (!Float.isFinite(radius) || radius <= 0f || !isFinite(center)) return null;
        int bx = blockPos.getX();
        int by = blockPos.getY();
        int bz = blockPos.getZ();

        float roughness = profile.roughness();
        int seed = profile.seed();
        float jitterAmp = maxJitterAmplitude(radius, roughness);
        double maxReach = VoxelSurfaceMath.reach(radius, profile);

        int lxMin = clampCell((int) Math.floor((center.x - maxReach - bx) * N));
        int lxMax = clampCell((int) Math.ceil((center.x + maxReach - bx) * N));
        int lyMin = clampCell((int) Math.floor((center.y - maxReach - by) * N));
        int lyMax = clampCell((int) Math.ceil((center.y + maxReach - by) * N));
        int lzMin = clampCell((int) Math.floor((center.z - maxReach - bz) * N));
        int lzMax = clampCell((int) Math.ceil((center.z + maxReach - bz) * N));

        long[] delta = null;
        int baseVx = bx * N;
        int baseVy = by * N;
        int baseVz = bz * N;

        for (int lz = lzMin; lz <= lzMax; lz++) {
            double wz = bz + (lz + 0.5) * VOXEL;
            double dz = wz - center.z;
            double dzSq = dz * dz;
            int zOff = lz << 8;
            for (int ly = lyMin; ly <= lyMax; ly++) {
                double wy = by + (ly + 0.5) * VOXEL;
                double dy = wy - center.y;
                double dyzSq = dzSq + dy * dy;
                int yzOff = zOff + (ly << 4);
                for (int lx = lxMin; lx <= lxMax; lx++) {
                    int idx = yzOff + lx;
                    if (!isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) continue;
                    double wx = bx + (lx + 0.5) * VOXEL;
                    double dx = wx - center.x;
                    double distSq = dyzSq + dx * dx;
                    double effR;
                    if (profile.surface() != VoxelSurfaceStyle.STANDARD) {
                        int x = (baseVx + lx) * 2 + 1, y = (baseVy + ly) * 2 + 1, z = (baseVz + lz) * 2 + 1;
                        int step = VoxelSurfaceMath.step(x, y, z, radius, profile);
                        if (step > 2) {
                            x = VoxelSurfaceMath.center(x, step);
                            y = VoxelSurfaceMath.center(y, step);
                            z = VoxelSurfaceMath.center(z, step);
                            double px = x / 32.0 - center.x, py = y / 32.0 - center.y, pz = z / 32.0 - center.z;
                            distSq = pz * pz + py * py + px * px;
                        }
                        effR = VoxelSurfaceMath.effectiveRadius(distSq, x, y, z, center, radius, profile);
                    } else if (roughness > 0f) {
                        float noise = VoxelBitMath.fractalCarveNoise(baseVx + lx, baseVy + ly, baseVz + lz, seed);
                        effR = Math.max(0f, radius + noise * jitterAmp);
                    } else {
                        effR = radius;
                    }
                    if (distSq <= effR * effR) {
                        if (delta == null) delta = new long[VoxelBitMath.WORD_COUNT];
                        VoxelBitMath.setBit(delta, idx);
                    }
                }
            }
        }

        int clx = (int) Math.floor((center.x - bx) * N);
        int cly = (int) Math.floor((center.y - by) * N);
        int clz = (int) Math.floor((center.z - bz) * N);
        if (clx >= 0 && clx < N && cly >= 0 && cly < N && clz >= 0 && clz < N) {
            int idx = VoxelBitMath.index(clx, cly, clz);
            if (isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) {
                if (delta == null) delta = new long[VoxelBitMath.WORD_COUNT];
                VoxelBitMath.setBit(delta, idx);
            }
        }

        return delta;
    }

    public static long @Nullable [] computeConeDelta(
        @NotNull BlockPos blockPos,
        long @NotNull [] originalSolid,
        long @Nullable [] existingMainHoles,
        long @Nullable [] existingPendingHoles,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float startRadius,
        float endRadius,
        @NotNull VoxelCarveProfile profile
    ) {
        if (!isFinite(start) || !isFinite(end)) return null;
        float sr = Float.isFinite(startRadius) ? Math.max(0f, startRadius) : 0f;
        float er = Float.isFinite(endRadius) ? Math.max(0f, endRadius) : 0f;
        double dx = end.x - start.x;
        double dy = end.y - start.y;
        double dz = end.z - start.z;
        double lenSq = dx * dx + dy * dy + dz * dz;
        if (lenSq < 1e-12) {
            return computeSphereDelta(
                blockPos, originalSolid, existingMainHoles, existingPendingHoles,
                start, Math.max(sr, er), profile
            );
        }

        double len = Math.sqrt(lenSq);
        double invLenSq = 1.0 / lenSq;
        int bx = blockPos.getX();
        int by = blockPos.getY();
        int bz = blockPos.getZ();

        float roughness = profile.roughness();
        int seed = profile.seed();
        float maxR = Math.max(sr, er);
        double maxReach = VoxelSurfaceMath.reach(maxR, profile) + VOXEL;

        int lxMin = clampCell((int) Math.floor((Math.min(start.x, end.x) - maxReach - bx) * N));
        int lxMax = clampCell((int) Math.ceil((Math.max(start.x, end.x) + maxReach - bx) * N));
        int lyMin = clampCell((int) Math.floor((Math.min(start.y, end.y) - maxReach - by) * N));
        int lyMax = clampCell((int) Math.ceil((Math.max(start.y, end.y) + maxReach - by) * N));
        int lzMin = clampCell((int) Math.floor((Math.min(start.z, end.z) - maxReach - bz) * N));
        int lzMax = clampCell((int) Math.ceil((Math.max(start.z, end.z) + maxReach - bz) * N));

        long[] delta = null;
        int baseVx = bx * N;
        int baseVy = by * N;
        int baseVz = bz * N;
        double endMarginT = 0.5 * VOXEL / len;

        if (lxMin <= lxMax && lyMin <= lyMax && lzMin <= lzMax) {
            for (int lz = lzMin; lz <= lzMax; lz++) {
                double wz = bz + (lz + 0.5) * VOXEL;
                int zOff = lz << 8;
                for (int ly = lyMin; ly <= lyMax; ly++) {
                    double wy = by + (ly + 0.5) * VOXEL;
                    int yzOff = zOff + (ly << 4);
                    for (int lx = lxMin; lx <= lxMax; lx++) {
                        int idx = yzOff + lx;
                        if (!isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) continue;
                        double wx = bx + (lx + 0.5) * VOXEL;

                        double rawT = ((wx - start.x) * dx + (wy - start.y) * dy + (wz - start.z) * dz) * invLenSq;
                        if (rawT < -endMarginT || rawT > 1.0 + endMarginT) continue;
                        double t = clamp01(rawT);

                        double px = start.x + dx * t - wx;
                        double py = start.y + dy * t - wy;
                        double pz = start.z + dz * t - wz;
                        double distSq = px * px + py * py + pz * pz;

                        float localR = sr + (er - sr) * (float) t;
                        double effR;
                        if (profile.surface() != VoxelSurfaceStyle.STANDARD) {
                            int x = (baseVx + lx) * 2 + 1, y = (baseVy + ly) * 2 + 1, z = (baseVz + lz) * 2 + 1;
                            int step = VoxelSurfaceMath.step(x, y, z, localR, profile);
                            // Clip end planes at the actual voxel, group only the wall samples.
                            if (step > 2) {
                                x = VoxelSurfaceMath.center(x, step);
                                y = VoxelSurfaceMath.center(y, step);
                                z = VoxelSurfaceMath.center(z, step);
                                double gx = x / 32.0 - start.x, gy = y / 32.0 - start.y, gz = z / 32.0 - start.z;
                                t = clamp01((gx * dx + gy * dy + gz * dz) * invLenSq);
                                localR = sr + (er - sr) * (float) t;
                                px = dx * t - gx;
                                py = dy * t - gy;
                                pz = dz * t - gz;
                                distSq = px * px + py * py + pz * pz;
                            }
                            effR = VoxelSurfaceMath.effectiveRadius(distSq, x, y, z, start, localR, profile);
                        } else if (roughness > 0f) {
                            float noise = VoxelBitMath.fractalCarveNoise(baseVx + lx, baseVy + ly, baseVz + lz, seed);
                            effR = Math.max(0f, localR + noise * maxJitterAmplitude(localR, roughness));
                        } else {
                            effR = localR;
                        }
                        if (distSq <= effR * effR) {
                            if (delta == null) delta = new long[VoxelBitMath.WORD_COUNT];
                            VoxelBitMath.setBit(delta, idx);
                        }
                    }
                }
            }
        }

        delta = carveCenterlineInBlock(
            delta, bx, by, bz, originalSolid, existingMainHoles, existingPendingHoles,
            start, dx, dy, dz, len
        );
        return delta;
    }

    private static long @Nullable [] carveCenterlineInBlock(
        long @Nullable [] existingDelta,
        int bx, int by, int bz,
        long[] originalSolid,
        long @Nullable [] existingMainHoles,
        long @Nullable [] existingPendingHoles,
        Vec3 start,
        double dx, double dy, double dz,
        double len
    ) {
        double tMin = 0.0;
        double tMax = 1.0;

        // X slab
        if (Math.abs(dx) < 1e-12) {
            if (start.x < bx || start.x > bx + 1.0) return existingDelta;
        } else {
            double inv = 1.0 / dx;
            double t1 = (bx - start.x) * inv;
            double t2 = (bx + 1.0 - start.x) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return existingDelta;
        }
        // Y slab
        if (Math.abs(dy) < 1e-12) {
            if (start.y < by || start.y > by + 1.0) return existingDelta;
        } else {
            double inv = 1.0 / dy;
            double t1 = (by - start.y) * inv;
            double t2 = (by + 1.0 - start.y) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return existingDelta;
        }
        // Z slab
        if (Math.abs(dz) < 1e-12) {
            if (start.z < bz || start.z > bz + 1.0) return existingDelta;
        } else {
            double inv = 1.0 / dz;
            double t1 = (bz - start.z) * inv;
            double t2 = (bz + 1.0 - start.z) * inv;
            if (t1 > t2) { double tmp = t1; t1 = t2; t2 = tmp; }
            tMin = Math.max(tMin, t1);
            tMax = Math.min(tMax, t2);
            if (tMin > tMax) return existingDelta;
        }

        long[] delta = existingDelta;
        double segLen = (tMax - tMin) * len;
        int steps = Math.max(1, (int) Math.ceil(segLen * N * 2.0));
        double invSteps = 1.0 / steps;
        for (int i = 0; i <= steps; i++) {
            double t = tMin + (tMax - tMin) * (i * invSteps);
            int lx = clampCell((int) Math.floor((start.x + dx * t - bx) * N));
            int ly = clampCell((int) Math.floor((start.y + dy * t - by) * N));
            int lz = clampCell((int) Math.floor((start.z + dz * t - bz) * N));
            int idx = VoxelBitMath.index(lx, ly, lz);
            if (isCarvableCell(originalSolid, existingMainHoles, existingPendingHoles, idx)) {
                if (delta == null) delta = new long[VoxelBitMath.WORD_COUNT];
                VoxelBitMath.setBit(delta, idx);
            }
        }
        return delta;
    }

    /**
     * Trilinear interpolation of eight signed bytes in x-fastest order.
     * @param pos world block position
     * @param solid original solid
     * @param existing previous holes
     * @param pending worker overlay holes
     * @param field quantized signed field
     * @param profile surface parameters
     * @return newly removed bits or null
     */
    public static long @Nullable [] computeFieldDelta(
        BlockPos pos, long[] solid, long @Nullable [] existing, long @Nullable [] pending,
        VoxelFieldCarve field, VoxelCarveProfile profile
    ) {
        Long packed = field.corners(pos);
        if (packed == null) return null;
        int[] q = new int[8];
        for (int i = 0; i < 8; i++) q[i] = (byte) (packed >>> (i * 8));
        int bx = pos.getX() * 32, by = pos.getY() * 32, bz = pos.getZ() * 32;
        // Fields express signed distances in blocks and have no primitive radius.
        final float fullScale = 2f;
        double extent = profile.surface() == VoxelSurfaceStyle.STANDARD
            ? maxJitterAmplitude(fullScale, profile.roughness()) : 1.5 * profile.roughness();
        long[] delta = null;
        for (int i = 0; i < VoxelBitMath.VOXEL_COUNT; i++) {
            if (!isCarvableCell(solid, existing, pending, i)) continue;
            int x = bx + (i & 15) * 2 + 1;
            int y = by + (i >> 4 & 15) * 2 + 1;
            int z = bz + (i >> 8) * 2 + 1;
            int step = VoxelSurfaceMath.step(x, y, z, fullScale, profile);
            x = VoxelSurfaceMath.center(x, step);
            y = VoxelSurfaceMath.center(y, step);
            z = VoxelSurfaceMath.center(z, step);
            int u = x - bx, v = y - by, w = z - bz;
            int a = q[0] * (32 - u) + q[1] * u;
            int b = q[2] * (32 - u) + q[3] * u;
            int c = q[4] * (32 - u) + q[5] * u;
            int d = q[6] * (32 - u) + q[7] * u;
            int value = (a * (32 - v) + b * v) * (32 - w) + (c * (32 - v) + d * v) * w;
            double margin = value / (64.0 * 32 * 32 * 32);
            if (margin > extent || (margin > -extent
                && margin + VoxelSurfaceMath.offset(x, y, z, field.origin(), fullScale, profile) > 0)) {
                if (delta == null) delta = new long[VoxelBitMath.WORD_COUNT];
                VoxelBitMath.setBit(delta, i);
            }
        }
        return delta;
    }

    /**
     * 按方块中心到爆心/参考点的连续径向距离衰减焦黑等级（双端确定性一致，零额外同步字节）。
     * <p>
     * 距离 {@code <= 1.5} 格的近爆心区保持满额焦黑，向外按平滑幂函数衰减，
     * 避免大范围爆炸坑边缘出现与爆心同等浓度的方块级硬黑边。
     *
     * @param origin          爆心/参考点（为 {@code null} 时原样返回 {@code baseScorchLevel}）
     * @param pos             目标方块坐标
     * @param baseScorchLevel 基础焦黑等级（{@code 0..15}）
     * @return 连续衰减后的焦黑等级（{@code 0..15}）
     */
    public static int radialScorchLevel(@Nullable Vec3 origin, @NotNull BlockPos pos, int baseScorchLevel) {
        if (baseScorchLevel <= 0 || origin == null) return Math.max(0, Math.min(15, baseScorchLevel));
        double d = Math.sqrt(pos.distToCenterSqr(origin.x, origin.y, origin.z));
        double excess = Math.max(0.0, d - 1.5);
        double mult = 1.0 / (1.0 + 0.35 * Math.pow(excess, 1.4));
        return Math.max(1, Math.min(15, (int) Math.round(baseScorchLevel * mult)));
    }

    /**
     * 按世界空间坐标到爆心/参考点的径向距离与 1/4 格确定性空间微扰，计算局部红热强度系数。
     * <p>
     * 近爆心区域保持高热度（最高 {@code 1.15}），随距离向外平滑衰减至外缘的较低余温，并叠加 ±16% 的
     * 确定性空间起伏，避免冷却过程呈现规整几何同心圆，实现由外向内收缩的有机异步冷却。
     *
     * @param origin 爆心/参考点（为 {@code null} 时仅施加局部空间微扰）
     * @param wx     面片中心世界 X 坐标
     * @param wy     面片中心世界 Y 坐标
     * @param wz     面片中心世界 Z 坐标
     * @return 局部热度系数，范围 {@code [0.22, 1.15]}
     */
    public static float radialHeatFactor(@Nullable Vec3 origin, double wx, double wy, double wz) {
        float radial = 1.0f;
        if (origin != null) {
            double dx = wx - origin.x;
            double dy = wy - origin.y;
            double dz = wz - origin.z;
            double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
            if (d > 0.85) {
                double excess = d - 0.85;
                radial = (float) (1.0 / (1.0 + 0.28 * Math.pow(excess, 1.35)));
            }
        }
        int qx = (int) Math.floor(wx * 4.0);
        int qy = (int) Math.floor(wy * 4.0);
        int qz = (int) Math.floor(wz * 4.0);
        int h = qx * 374761393 + qy * 668265263 + qz * 2147483647;
        h = (h ^ (h >>> 13)) * 1274126177;
        h ^= (h >>> 16);
        float noise = ((h & 0xFFFF) / 32767.5f) - 1.0f; // [-1, 1]
        float jitter = 1.0f + 0.16f * noise;
        return Math.max(0.22f, Math.min(1.15f, radial * jitter));
    }

    private static boolean isCarvableCell(
        long[] originalSolid,
        long @Nullable [] mainHoles,
        long @Nullable [] pendingHoles,
        int idx
    ) {
        int w = idx >>> 6;
        long bit = 1L << (idx & 63);
        if ((originalSolid[w] & bit) == 0L) return false;
        if (mainHoles != null && (mainHoles[w] & bit) != 0L) return false;
        if (pendingHoles != null && (pendingHoles[w] & bit) != 0L) return false;
        return true;
    }

    private static int clampCell(int v) {
        return Math.max(0, Math.min(N - 1, v));
    }

    private static double clamp01(double v) {
        return Math.max(0.0, Math.min(1.0, v));
    }

    private static boolean isFinite(Vec3 v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }
}

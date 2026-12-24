package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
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
        double reach = (double) radius + (double) maxJitterAmplitude(radius, profile.roughness()) + VOXEL;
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
        double reach = (double) maxR + (double) maxJitterAmplitude(maxR, profile.roughness()) + VOXEL;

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
        double maxReach = (double) radius + (double) jitterAmp;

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
                    if (roughness > 0f) {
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
        double maxReach = (double) maxR + (double) maxJitterAmplitude(maxR, roughness) + VOXEL;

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
                        if (roughness > 0f) {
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

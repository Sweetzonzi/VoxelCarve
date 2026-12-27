package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.api.VoxelTread;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockState;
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

    /** 受平顶状态和目标表约束的水平切削几何。 */
    public sealed interface Surface permits Stroke, SurfacePatch {
        /**
         * 读取切深的基准平面。
         * @return 未损顶面世界高度，单位 1/16 格
         */
        int top16();

        /**
         * 粗筛顶面所属方块。
         * @param x 方块 X
         * @param y 方块 Y
         * @param z 方块 Z
         * @return 顶高匹配且水平包围盒相交时为真
         */
        boolean overlaps(int x, int y, int z);

        /**
         * 服务端与客户端共享的确定性采样。
         * @param pos 目标方块
         * @param solid 初始实心掩码
         * @param prior 已挖掩码，可为空
         * @param profile 本次雕刻参数
         * @return 新挖掩码，无变化时为 null
         */
        long @Nullable [] delta(BlockPos pos, long[] solid, long @Nullable [] prior, VoxelCarveProfile profile);
    }

    /**
     * Fixed-point stroke shared by the server and replay. XZ, full width and depth use
     * units of 1/256 block. The top is the world Y of the original upper face in sixteenths.
     * @param ax start X
     * @param az start Z
     * @param bx end X
     * @param bz end Z
     * @param top16 original surface height
     * @param width full width, 1 to 512
     * @param depth absolute depth, 1 to 128
     * @param tread periodic transverse imprint or null for a continuous round-ended stroke
     */
    public record Stroke(long ax, long az, long bx, long bz, int top16, int width, int depth,
                         @Nullable VoxelTread tread) implements Surface {
        private static final long LIMIT = 30_000_010L * 256;

        @Override
        public long @Nullable [] delta(BlockPos pos, long[] solid, long @Nullable [] prior, VoxelCarveProfile profile) {
            return computeSurfaceDelta(pos, solid, prior, this, profile);
        }

        /**
         * Continuous stroke with round ends.
         * @param ax start X
         * @param az start Z
         * @param bx end X
         * @param bz end Z
         * @param top16 original surface height
         * @param width full width, 1 to 512
         * @param depth absolute depth, 1 to 128
         */
        public Stroke(long ax, long az, long bx, long bz, int top16, int width, int depth) {
            this(ax, az, bx, bz, top16, width, depth, null);
        }

        /** @return whether the coordinates, dimensions and segment length fit the stroke limits */
        public boolean valid() {
            if (ax < -LIMIT || ax > LIMIT || bx < -LIMIT || bx > LIMIT
                || az < -LIMIT || az > LIMIT || bz < -LIMIT || bz > LIMIT
                || width < 1 || width > 512 || depth < 1 || depth > 128) return false;
            long dx = bx - ax, dz = bz - az;
            return (tread == null || dx != 0 || dz != 0)
                && Math.abs(dx) <= 2048 && Math.abs(dz) <= 2048 && dx * dx + dz * dz <= 2048L * 2048;
        }

        /**
         * Only the block owning the face may be cut, including at exact section boundaries.
         * @param x block X
         * @param y block Y
         * @param z block Z
         * @return whether this block overlaps the stroke bounds at the original surface
         */
        public boolean overlaps(int x, int y, int z) {
            return Math.floorDiv(top16 - 1, 16) == y
                && 512L * x < 2 * Math.max(ax, bx) + width && 512L * (x + 1) > 2 * Math.min(ax, bx) - width
                && 512L * z < 2 * Math.max(az, bz) + width && 512L * (z + 1) > 2 * Math.min(az, bz) - width;
        }
    }

    /**
     * Quantize once, before evaluating any sample.
     * @param a start point on the original surface
     * @param b end point at the same height
     * @param width full width in blocks
     * @param depth depth in blocks measured from the original surface
     * @return the fixed-point stroke, or null for invalid or out-of-range geometry
     */
    public static @Nullable Stroke surfaceStroke(Vec3 a, Vec3 b, float width, float depth) {
        return surfaceStroke(a, b, width, depth, null);
    }

    /**
     * Quantize geometry for both server sampling and replay.
     * @param a start on the original surface
     * @param b end on the same plane
     * @param width full width in blocks
     * @param depth absolute depth in blocks
     * @param tread optional pattern at the start of the stroke
     * @return null for invalid geometry, including a tread without a travel direction
     */
    public static @Nullable Stroke surfaceStroke(Vec3 a, Vec3 b, float width, float depth, @Nullable VoxelTread tread) {
        if (a == null || b == null || !(width > 0 && width <= 2 && depth > 0 && depth <= 0.5f)
            || a.y != b.y || a.y * 16 != (int) (a.y * 16) || !(a.distanceToSqr(b) <= 64)) return null;
        Stroke s = new Stroke(Math.round(a.x * 256), Math.round(a.z * 256),
            Math.round(b.x * 256), Math.round(b.z * 256), (int) (a.y * 16),
            Math.round(width * 256), Math.round(depth * 256), tread);
        return s.valid() ? s : null;
    }

    /**
     * Shared fixed-point projection for column sampling and phase advancement.
     * @param component one XZ component of the displacement
     * @param lengthSquared positive squared XZ length in the same coordinate system
     * @return signed unit tangent component in 1/256 units
     */
    public static int tangent256(int component, int lengthSquared) {
        return (int) Math.rint(component * 256.0 / Math.sqrt(lengthSquared));
    }

    /**
     * Sample a smooth half ellipse with round end caps.
     * @param pos target block
     * @param solid original solid mask
     * @param prior existing holes, if any
     * @param s validated fixed-point stroke
     * @return new holes, or null if unchanged
     */
    public static long @Nullable [] computeSurfaceDelta(BlockPos pos, long[] solid, long @Nullable [] prior, Stroke s) {
        return computeSurfaceDelta(pos, solid, prior, s, VoxelCarveProfile.CLEAN);
    }

    /**
     * Sample one height per column. The rim stays inside the original ellipse.
     * @param pos target block
     * @param solid original solid mask
     * @param prior existing holes, if any
     * @param s validated fixed-point stroke
     * @param profile surface sampling parameters shared with replay
     * @return new holes, or null if unchanged
     */
    public static long @Nullable [] computeSurfaceDelta(BlockPos pos, long[] solid, long @Nullable [] prior,
                                                       Stroke s, VoxelCarveProfile profile) {
        if (!s.overlaps(pos.getX(), pos.getY(), pos.getZ())) return null;
        int top = s.top16 - pos.getY() * 16;
        int ax = (int) (s.ax - pos.getX() * 256L), az = (int) (s.az - pos.getZ() * 256L);
        int bx = (int) (s.bx - pos.getX() * 256L), bz = (int) (s.bz - pos.getZ() * 256L);
        int dx = bx - ax, dz = bz - az, len2 = dx * dx + dz * dz;
        VoxelTread tread = s.tread;
        int tx = tread == null ? 0 : tangent256(dx, len2);
        int tz = tread == null ? 0 : tangent256(dz, len2);
        int pitch = tread == null ? 0 : tread.pitch();
        int plate = pitch - Math.max(4096, pitch / 3);
        boolean reversed = dx < 0 || (dx == 0 && dz < 0);
        int r = (s.width + 1) / 2;
        int x0 = Math.max(0, (Math.min(ax, bx) - r) >> 4), x1 = Math.min(15, (Math.max(ax, bx) + r) >> 4);
        int z0 = Math.max(0, (Math.min(az, bz) - r) >> 4), z1 = Math.min(15, (Math.max(az, bz) + r) >> 4);
        long w2 = (long) s.width * s.width, h2 = (long) s.depth * s.depth;
        float radius = s.width / 512f;
        boolean blocky = profile.surface() == VoxelSurfaceStyle.BLOCKY;
        int wy = s.top16 * 2 - 1;
        // Radius may recede one voxel for STANDARD or two for coarser styles. Preserve
        // at least half the width and never thin a two-voxel scrape further.
        int rim = profile.surface() == VoxelSurfaceStyle.STANDARD ? 32 : 64;
        int shrink = Math.min(rim, Math.min(s.width / 2, Math.max(0, s.width - 32)));
        long[] delta = null;
        for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
            int ridge = 0;
            if (tread != null) {
                // Sample the real column center, including on a BLOCKY rim. Square ends
                // prevent a short segment from stamping extra links beyond its endpoints.
                int cx = x * 16 + 8 - ax, cz = z * 16 + 8 - az;
                int along = cx * dx + cz * dz;
                if (along < 0 || along > len2) continue;
                int phase = tread.phase() + cx * tx + cz * tz;
                // Assign exact half-open plate boundaries to the same side on a return pass.
                int q = Math.floorMod((reversed ? -phase : phase) + plate / 2, pitch);
                if (q >= plate) {
                    if (s.depth < 24) continue;
                    ridge = 16;
                }
            }
            // World lattice in 1/32 blocks, fixed at the original surface even when deepening.
            int wx = pos.getX() * 32 + x * 2 + 1, wz = pos.getZ() * 32 + z * 2 + 1;
            int step = blocky ? VoxelSurfaceMath.step(wx, wy, wz, radius, profile) : 2;
            if (step > 2) {
                wx = VoxelSurfaceMath.center(wx, step);
                wz = VoxelSurfaceMath.center(wz, step);
            }
            int px = (wx & 31) * 8 - ax, pz = (wz & 31) * 8 - az;
            int dot = px * dx + pz * dz;
            // Squared distance as a fraction. Keep the same boundary decision when reversing a segment.
            long num, den;
            if (tread == null && (dot <= 0 || dot >= len2)) {
                if (dot > 0) { px -= dx; pz -= dz; }
                num = px * px + pz * pz;
                den = 1;
            } else {
                long cross = px * dz - pz * dx;
                num = cross * cross;
                den = len2;
            }
            if (4 * num > w2 * den) continue;
            if (step > 2) {
                // Bound the most distant voxel center in a horizontal group. Using the group
                // center alone would let a wide step reach outside the authorized footprint.
                long distance = (long) Math.ceil(Math.sqrt((double) num / den) + (step - 2) * 4 * Math.sqrt(2));
                num = distance * distance;
                den = 1;
            }
            long width2 = w2;
            if (profile.roughness() > 0 && shrink > 0 && 16 * num > w2 * den) {
                // No endpoint-dependent noise. Consecutive, reversed and overlapping segments
                // see the same local width. Keep the central strip intact on narrow scrapes.
                double offset = VoxelSurfaceMath.offset(wx, wy, wz, null, radius, profile);
                long width = s.width + Math.max(-shrink, Math.min(0, Math.round(offset * 512)));
                width2 = width * width;
            }
            long radial = 4 * num * h2;
            for (int y = top - 1, u = 8 + ridge; y >= 0 && u <= s.depth; y--, u += 16) {
                if (radial > width2 * den * (h2 - u * u)) break;
                int i = VoxelBitMath.index(x, y, z);
                if (!VoxelBitMath.isBitSet(solid, i) || VoxelBitMath.isBitSet(prior, i)) continue;
                if (delta == null) delta = new long[VoxelBitMath.WORD_COUNT];
                VoxelBitMath.setBit(delta, i);
            }
        }
        return delta;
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

    /** 无量纲辐射/对流比 {@code γ = β·τ}（控制白热闪光向暗红余烬回落的陡峭程度）。 */
    public static final float RADIATION_CONVECTION_RATIO = 3.5f;

    /** 肉眼可见余烬下限温度；低于该值即视为熄灭并提前停止绘制。 */
    public static final float VISIBLE_TEMP_CUTOFF = 0.018f;

    private static final double CUTOFF_INV_CUBE = 1.0 / ((double) VISIBLE_TEMP_CUTOFF * VISIBLE_TEMP_CUTOFF * VISIBLE_TEMP_CUTOFF);

    /**
     * 按特征破口/弹孔半径估算热冲击受热层深度系数 {@code f_scale}（亚线性平方根标度）。
     * 小口径子弹仅加热极薄表皮而快速冷却，大当量炮弹/爆炸深层蓄热而缓慢冷却。
     *
     * @param featureRadius 特征半径（米；非正或非有限值时回退 {@code 1.0}）
     * @return 尺度时间常数倍率，范围 {@code [0.55, 1.75]}
     */
    public static float scaleThermalFactor(float featureRadius) {
        float r = Float.isFinite(featureRadius) && featureRadius > 0f ? featureRadius : 1.0f;
        return Math.max(0.55f, Math.min(1.75f, 0.55f + 0.45f * (float) Math.sqrt(r)));
    }

    /**
     * 按方块材质（原版标签与音效材质）估算相对热惯性倍率 {@code f_mat}，自动兼容所有第三方模组方块。
     * 金属蓄热最高、砖石为基准、木材与松散土壤冷却更快。
     *
     * @param state 目标方块状态
     * @return 材质时间常数倍率（金属 {@code 1.45}、砖石 {@code 1.00}、木材 {@code 0.75}、泥沙 {@code 0.65}）
     */
    @SuppressWarnings("deprecation")
    public static float materialThermalFactor(@NotNull BlockState state) {
        SoundType sound = state.getSoundType();
        if (state.is(BlockTags.BEACON_BASE_BLOCKS)
            || sound == SoundType.METAL
            || sound == SoundType.COPPER
            || sound == SoundType.NETHERITE_BLOCK
            || sound == SoundType.ANVIL
            || sound == SoundType.CHAIN) {
            return 1.45f;
        }
        if (state.is(BlockTags.PLANKS)
            || state.is(BlockTags.LOGS)
            || state.is(BlockTags.WOODEN_STAIRS)
            || state.is(BlockTags.WOODEN_SLABS)
            || state.is(BlockTags.WOODEN_FENCES)
            || sound == SoundType.WOOD
            || sound == SoundType.BAMBOO_WOOD
            || sound == SoundType.CHERRY_WOOD
            || sound == SoundType.NETHER_WOOD
            || sound == SoundType.WOOL) {
            return 0.75f;
        }
        if (state.is(BlockTags.DIRT)
            || state.is(BlockTags.SAND)
            || sound == SoundType.GRAVEL
            || sound == SoundType.GRASS
            || sound == SoundType.SAND
            || sound == SoundType.MUD
            || sound == SoundType.SOUL_SAND
            || sound == SoundType.SOUL_SOIL) {
            return 0.65f;
        }
        return 1.00f;
    }

    /**
     * 按腔体内壁深度（辐射角系数与空气滞流近似）与径向暴露程度估算局部几何时间常数倍率 {@code f_geom}。
     *
     * @param edgeDist     距离方块外边界的微体素深度（{@code 0} 表示外露唇边，{@code 1..8} 表示内壁深度）
     * @param radialFactor 局部径向热度系数（来自 {@link #radialHeatFactor}）
     * @return 局部几何冷却时间常数倍率，范围 {@code [0.45, 1.30]}
     */
    public static float cavityGeometryFactor(int edgeDist, float radialFactor) {
        float enclosure = edgeDist <= 0
            ? 0.80f
            : (0.90f + 0.24f * (Math.min(8, edgeDist) / 8.0f));
        float radialTerm = 0.58f + 0.42f * Math.max(0.22f, Math.min(1.15f, radialFactor));
        return Math.max(0.45f, Math.min(1.30f, enclosure * radialTerm));
    }

    /**
     * 热辐射 + 牛顿冷却组合集总方程 {@code dT/dt = -T/τ - β·T⁴} 的精确闭式 Bernoulli 解析解。
     * <p>
     * 高温白热段因 {@code T⁴} 辐射急速回落至亮橙/暗红，低温余烬段按 {@code e^(-t/τ)} 缓慢衰减。
     *
     * @param t0         初始归一化温度（{@code [0, 1]}）
     * @param invTau     局部冷却时间常数的倒数 {@code 1/τ}（单位：{@code s⁻¹}）
     * @param elapsedSec 自受热时刻起流逝的秒数
     * @return 当前瞬时归一化温度（{@code [0, 1]}；低于可见阈值时返回 {@code 0f}）
     */
    public static float bernoulliCoolingTemp(float t0, float invTau, float elapsedSec) {
        if (t0 <= VISIBLE_TEMP_CUTOFF || invTau <= 0f) return 0f;
        float t0c = Math.min(1.0f, t0);
        if (elapsedSec <= 0f) return t0c;
        double u = (double) elapsedSec * (double) invTau;
        if (u > 7.5) return 0f;
        double e1 = Math.exp(-u);
        double denom = 1.0 + (double) RADIATION_CONVECTION_RATIO * t0c * t0c * t0c * (1.0 - e1 * e1 * e1);
        float temp = (float) ((t0c * e1) / Math.cbrt(denom));
        return temp <= VISIBLE_TEMP_CUTOFF ? 0f : temp;
    }

    /**
     * 解析计算单面片从 {@code t0} 冷却至可见下限 {@link #VISIBLE_TEMP_CUTOFF} 所需的精确寿命（秒）。
     *
     * @param t0     初始归一化温度（{@code [0, 1]}）
     * @param invTau 局部冷却时间常数倒数 {@code 1/τ}（{@code s⁻¹}）
     * @return 精确可见寿命（秒），无效或已低于阈值时返回 {@code 0f}
     */
    public static float maxVisibleCoolingSeconds(float t0, float invTau) {
        if (t0 <= VISIBLE_TEMP_CUTOFF || invTau <= 0f) return 0f;
        double t0c = Math.min(1.0, t0);
        double ratio = (CUTOFF_INV_CUBE + RADIATION_CONVECTION_RATIO)
            / ((1.0 / (t0c * t0c * t0c)) + RADIATION_CONVECTION_RATIO);
        if (ratio <= 1.0) return 0f;
        return (float) (Math.log(ratio) / (3.0 * invTau));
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

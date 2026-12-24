package io.github.sweetzonzi.voxel_carve.core;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * 原版与第三方模组射线查询（{@code BlockGetter.clip}、{@code ProjectileUtil}、TaCZ、SuperbWarfare 等）的 16³ 微体素穿孔适配器。
 */
public final class VoxelBlockClipper {

    private static final int N = VoxelBitMath.GRID_SIZE;
    private static final double INV_N = VoxelBitMath.VOXEL_SIZE;
    private static final double EPS = 1e-9;

    private static final class ThreadClipState {
        long blockPosLong = Long.MIN_VALUE;
        @Nullable ClipContext.Block mode = null;
    }

    private static final ThreadLocal<ThreadClipState> THREAD_CLIP_STATE =
        ThreadLocal.withInitial(ThreadClipState::new);

    private VoxelBlockClipper() {
    }

    public static void recordThreadClipMode(@NotNull ClipContext.Block mode, @NotNull BlockPos pos) {
        ThreadClipState state = THREAD_CLIP_STATE.get();
        state.mode = mode;
        state.blockPosLong = pos.asLong();
    }

    public static boolean shouldInterceptBlock(@NotNull Level level, @NotNull BlockPos pos, @NotNull VoxelShape shape) {
        ThreadClipState st = THREAD_CLIP_STATE.get();
        long posLong = pos.asLong();
        if (st.blockPosLong != posLong) return false;
        ClipContext.Block mode = st.mode;
        st.blockPosLong = Long.MIN_VALUE;
        if (mode != ClipContext.Block.COLLIDER && mode != ClipContext.Block.VISUAL) return false;
        if (shape.isEmpty()) return false;
        if (!hasAnyDamage(level)) return false;
        return getHoleMask(level, pos) != null;
    }

    public static @Nullable BlockHitResult clipDamagedBlock(
        @NotNull Level level,
        @NotNull Vec3 startVec,
        @NotNull Vec3 endVec,
        @NotNull BlockPos pos,
        @NotNull BlockState state
    ) {
        long[] holes = getHoleMask(level, pos);
        if (holes == null) return null;
        return clipSingleMask(startVec, endVec, pos, VoxelSolidMaskCache.getMask(state), holes);
    }

    public static boolean hasAnyDamage(@NotNull Level level) {
        if (!VoxelDamageSettings.isEnabled()) return false;
        if (level instanceof ServerLevel serverLevel) {
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
            return mgr != null && mgr.hasAnyDamagedBlocks();
        }
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        return bridge != null && bridge.hasAnyDamage(level);
    }

    public static long @Nullable [] getHoleMask(@NotNull Level level, @NotNull BlockPos pos) {
        if (level instanceof ServerLevel serverLevel) {
            if (!serverLevel.getServer().isSameThread()) return null;
            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.getOrNull(serverLevel);
            if (mgr == null) return null;
            BlockVoxelDamage dmg = mgr.getDamage(pos);
            return dmg != null ? dmg.carvedMask : null;
        }
        LevelVoxelDamageManager.ClientVoxelQueryBridge bridge = LevelVoxelDamageManager.getClientQueryBridge();
        return bridge != null ? bridge.getHoleMask(level, pos.getX(), pos.getY(), pos.getZ()) : null;
    }

    public static boolean isPointInRemainingSolid(
        @NotNull Level level,
        @NotNull BlockPos pos,
        @NotNull BlockState state,
        @NotNull Vec3 point
    ) {
        long[] holes = getHoleMask(level, pos);
        if (holes == null) return true;
        int lx = (int) Math.floor((point.x - pos.getX()) * N);
        int ly = (int) Math.floor((point.y - pos.getY()) * N);
        int lz = (int) Math.floor((point.z - pos.getZ()) * N);
        if (lx < 0 || lx >= N || ly < 0 || ly >= N || lz < 0 || lz >= N) return false;
        int idx = VoxelBitMath.index(lx, ly, lz);
        long[] orig = VoxelSolidMaskCache.getMask(state);
        return VoxelBitMath.isBitSet(orig, idx) && !VoxelBitMath.isBitSet(holes, idx);
    }

    public static @Nullable BlockHitResult clipSingleMask(
        @NotNull Vec3 from,
        @NotNull Vec3 to,
        @NotNull BlockPos pos,
        long @NotNull [] originalSolid,
        long @NotNull [] holes
    ) {
        double bx = pos.getX();
        double by = pos.getY();
        double bz = pos.getZ();
        double dx = to.x - from.x;
        double dy = to.y - from.y;
        double dz = to.z - from.z;

        double tMin = 0.0;
        double tMax = 1.0;
        Direction entryFace = null;

        if (Math.abs(dx) < EPS) {
            if (from.x < bx || from.x > bx + 1.0) return null;
        } else {
            double inv = 1.0 / dx;
            double t1 = (bx - from.x) * inv;
            double t2 = (bx + 1.0 - from.x) * inv;
            Direction face = Direction.WEST;
            if (t1 > t2) {
                double tmp = t1; t1 = t2; t2 = tmp;
                face = Direction.EAST;
            }
            if (t1 > tMin) { tMin = t1; entryFace = face; }
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return null;
        }

        if (Math.abs(dy) < EPS) {
            if (from.y < by || from.y > by + 1.0) return null;
        } else {
            double inv = 1.0 / dy;
            double t1 = (by - from.y) * inv;
            double t2 = (by + 1.0 - from.y) * inv;
            Direction face = Direction.DOWN;
            if (t1 > t2) {
                double tmp = t1; t1 = t2; t2 = tmp;
                face = Direction.UP;
            }
            if (t1 > tMin) { tMin = t1; entryFace = face; }
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return null;
        }

        if (Math.abs(dz) < EPS) {
            if (from.z < bz || from.z > bz + 1.0) return null;
        } else {
            double inv = 1.0 / dz;
            double t1 = (bz - from.z) * inv;
            double t2 = (bz + 1.0 - from.z) * inv;
            Direction face = Direction.NORTH;
            if (t1 > t2) {
                double tmp = t1; t1 = t2; t2 = tmp;
                face = Direction.SOUTH;
            }
            if (t1 > tMin) { tMin = t1; entryFace = face; }
            if (t2 < tMax) tMax = t2;
            if (tMin > tMax) return null;
        }

        boolean startedInside = entryFace == null;
        double segStartX = from.x + dx * tMin;
        double segStartY = from.y + dy * tMin;
        double segStartZ = from.z + dz * tMin;

        double nudge = Math.min(1e-6, (tMax - tMin) * 0.25);
        double probeX = from.x + dx * (tMin + nudge);
        double probeY = from.y + dy * (tMin + nudge);
        double probeZ = from.z + dz * (tMin + nudge);

        int vx = clampCell((int) Math.floor((probeX - bx) * N));
        int vy = clampCell((int) Math.floor((probeY - by) * N));
        int vz = clampCell((int) Math.floor((probeZ - bz) * N));

        if (tMax - tMin <= EPS) {
            int idx = VoxelBitMath.index(vx, vy, vz);
            if (isRemainingSolid(originalSolid, holes, idx)) {
                Direction face = entryFace != null ? entryFace : Direction.getNearest(-dx, -dy, -dz);
                return new BlockHitResult(new Vec3(segStartX, segStartY, segStartZ), face, pos.immutable(), startedInside);
            }
            return null;
        }

        int stepX = dx > EPS ? 1 : (dx < -EPS ? -1 : 0);
        int stepY = dy > EPS ? 1 : (dy < -EPS ? -1 : 0);
        int stepZ = dz > EPS ? 1 : (dz < -EPS ? -1 : 0);

        double tDeltaX = stepX != 0 ? Math.abs(INV_N / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = stepY != 0 ? Math.abs(INV_N / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = stepZ != 0 ? Math.abs(INV_N / dz) : Double.POSITIVE_INFINITY;

        double tNextX = stepX > 0 ? ((bx + (vx + 1) * INV_N) - from.x) / dx
            : (stepX < 0 ? ((bx + vx * INV_N) - from.x) / dx : Double.POSITIVE_INFINITY);
        double tNextY = stepY > 0 ? ((by + (vy + 1) * INV_N) - from.y) / dy
            : (stepY < 0 ? ((by + vy * INV_N) - from.y) / dy : Double.POSITIVE_INFINITY);
        double tNextZ = stepZ > 0 ? ((bz + (vz + 1) * INV_N) - from.z) / dz
            : (stepZ < 0 ? ((bz + vz * INV_N) - from.z) / dz : Double.POSITIVE_INFINITY);

        double curT = tMin;
        Direction curFace = entryFace != null ? entryFace : Direction.getNearest(-dx, -dy, -dz);
        boolean firstCell = true;

        for (int step = 0; step < 64; step++) {
            int idx = VoxelBitMath.index(vx, vy, vz);
            if (isRemainingSolid(originalSolid, holes, idx)) {
                double hitT = Math.max(tMin, Math.min(tMax, curT));
                double hx = Math.max(bx, Math.min(bx + 1.0, from.x + dx * hitT));
                double hy = Math.max(by, Math.min(by + 1.0, from.y + dy * hitT));
                double hz = Math.max(bz, Math.min(bz + 1.0, from.z + dz * hitT));
                return new BlockHitResult(new Vec3(hx, hy, hz), curFace, pos.immutable(), firstCell && startedInside);
            }
            firstCell = false;

            if (tNextX <= tNextY && tNextX <= tNextZ) {
                curT = tNextX;
                if (curT > tMax + EPS) break;
                tNextX += tDeltaX;
                vx += stepX;
                curFace = stepX > 0 ? Direction.WEST : Direction.EAST;
                if (vx < 0 || vx >= N) break;
            } else if (tNextY <= tNextZ) {
                curT = tNextY;
                if (curT > tMax + EPS) break;
                tNextY += tDeltaY;
                vy += stepY;
                curFace = stepY > 0 ? Direction.DOWN : Direction.UP;
                if (vy < 0 || vy >= N) break;
            } else {
                curT = tNextZ;
                if (curT > tMax + EPS) break;
                tNextZ += tDeltaZ;
                vz += stepZ;
                curFace = stepZ > 0 ? Direction.NORTH : Direction.SOUTH;
                if (vz < 0 || vz >= N) break;
            }
        }
        return null;
    }

    private static boolean isRemainingSolid(long[] orig, long[] holes, int idx) {
        int w = idx >>> 6;
        long bit = 1L << (idx & 63);
        return (orig[w] & bit) != 0L && (holes[w] & bit) == 0L;
    }

    private static int clampCell(int v) {
        return Math.max(0, Math.min(N - 1, v));
    }
}

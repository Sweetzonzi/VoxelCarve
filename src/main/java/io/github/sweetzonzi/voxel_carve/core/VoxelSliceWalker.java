package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.VoxelBlockProvider;
import io.github.sweetzonzi.voxel_carve.api.VoxelRaySlice;
import io.github.sweetzonzi.voxel_carve.api.VoxelSliceVisitor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Arrays;

/**
 * 零 GC 主轴切片微体素遍历器。
 */
public final class VoxelSliceWalker {

    private static final int N = VoxelBitMath.GRID_SIZE;
    private static final double VOXEL = VoxelBitMath.VOXEL_SIZE;
    private static final int MAX_DISK_RADIUS = 16;

    private static final int[][] DISK_OFFSETS = new int[MAX_DISK_RADIUS + 1][];
    private static final ThreadLocal<MutableVoxelRaySlice> THREAD_LOCAL_SLICE =
        ThreadLocal.withInitial(MutableVoxelRaySlice::new);

    static {
        for (int r = 0; r <= MAX_DISK_RADIUS; r++) {
            ArrayList<Integer> list = new ArrayList<>((2 * r + 1) * (2 * r + 1) * 2);
            int rSq = r * r;
            for (int dv = -r; dv <= r; dv++) {
                for (int du = -r; du <= r; du++) {
                    if (du * du + dv * dv <= rSq) {
                        list.add(du);
                        list.add(dv);
                    }
                }
            }
            int[] arr = new int[list.size()];
            for (int i = 0; i < arr.length; i++) arr[i] = list.get(i);
            DISK_OFFSETS[r] = arr;
        }
    }

    private VoxelSliceWalker() {
    }

    public static int footprintCountForRadius(float probeRadius) {
        int rCells = diskRadiusCells(probeRadius);
        return DISK_OFFSETS[rCells].length >>> 1;
    }

    public static int diskRadiusCells(float probeRadius) {
        if (!Float.isFinite(probeRadius) || probeRadius <= 0f) return 0;
        int cells = (int) Math.floor(probeRadius * N);
        return Math.max(0, Math.min(MAX_DISK_RADIUS, cells));
    }

    public static void walk(
        @NotNull VoxelBlockProvider provider,
        @NotNull Vec3 start,
        @NotNull Vec3 end,
        float probeRadius,
        @NotNull VoxelSliceVisitor visitor
    ) {
        if (!isFinite(start) || !isFinite(end)) return;
        double dx = end.x - start.x;
        double dy = end.y - start.y;
        double dz = end.z - start.z;
        double lenSq = dx * dx + dy * dy + dz * dz;
        if (lenSq < 1e-18) return;
        double length = Math.sqrt(lenSq);
        double invLen = 1.0 / length;
        double ux = dx * invLen;
        double uy = dy * invLen;
        double uz = dz * invLen;

        double absX = Math.abs(ux);
        double absY = Math.abs(uy);
        double absZ = Math.abs(uz);

        int mainAxis;
        double startM, uM, startU, uU, startV, uV;
        Direction entryFace;

        if (absX >= absY && absX >= absZ) {
            mainAxis = 0;
            startM = start.x; uM = ux;
            startU = start.y; uU = uy;
            startV = start.z; uV = uz;
            entryFace = ux > 0.0 ? Direction.WEST : Direction.EAST;
        } else if (absY >= absZ) {
            mainAxis = 1;
            startM = start.y; uM = uy;
            startU = start.x; uU = ux;
            startV = start.z; uV = uz;
            entryFace = uy > 0.0 ? Direction.DOWN : Direction.UP;
        } else {
            mainAxis = 2;
            startM = start.z; uM = uz;
            startU = start.x; uU = ux;
            startV = start.y; uV = uy;
            entryFace = uz > 0.0 ? Direction.NORTH : Direction.SOUTH;
        }

        int mainSign = uM > 0.0 ? 1 : -1;
        double invUM = 1.0 / uM;
        int rCells = diskRadiusCells(probeRadius);
        int[] offsets = DISK_OFFSETS[rCells];
        int footprintCount = offsets.length >>> 1;
        MutableVoxelRaySlice slice = THREAD_LOCAL_SLICE.get();

        double t = 0.0;
        final double eps = 1e-9;

        while (t < length - eps) {
            double sampleT = Math.min(length, t + eps);
            int vMain = (int) Math.floor((startM + uM * sampleT) * N);
            double nextPlane = (mainSign > 0 ? (vMain + 1) : vMain) * VOXEL;
            double tNext = (nextPlane - startM) * invUM;
            if (tNext <= t + 1e-12) {
                vMain += mainSign;
                nextPlane = (mainSign > 0 ? (vMain + 1) : vMain) * VOXEL;
                tNext = (nextPlane - startM) * invUM;
            }
            if (tNext > length) tNext = length;
            if (tNext <= t + 1e-12) break;

            double tMid = 0.5 * (t + tNext);
            int vU = (int) Math.floor((startU + uU * tMid) * N);
            int vV = (int) Math.floor((startV + uV * tMid) * N);

            int minU = vU - rCells;
            int maxU = vU + rCells;
            int minV = vV - rCells;
            int maxV = vV + rCells;
            if ((minU >> 4) == (maxU >> 4) && (minV >> 4) == (maxV >> 4)) {
                int bm = vMain >> 4;
                int bu = vU >> 4;
                int bv = vV >> 4;
                int bx, by, bz;
                if (mainAxis == 0) { bx = bm; by = bu; bz = bv; }
                else if (mainAxis == 1) { bx = bu; by = bm; bz = bv; }
                else { bx = bu; by = bv; bz = bm; }

                BlockState state = provider.getSolidBlockState(bx, by, bz);
                if (state == null) {
                    t = computeSafeBlockJump(
                        tNext, length, bm, bu, bv, mainSign,
                        startM, invUM, startU, uU, startV, uV, rCells
                    );
                    continue;
                }
                if (provider.isFullSolidCube(state) && !provider.hasHoleDamage(bx, by, bz)) {
                    double tJump = computeSafeBlockJump(
                        tNext, length, bm, bu, bv, mainSign,
                        startM, invUM, startU, uU, startV, uV, rCells
                    );
                    slice.reset(
                        t, tJump, footprintCount, entryFace,
                        start.x + ux * t, start.y + uy * t, start.z + uz * t
                    );
                    slice.addSolidVoxels(bx, by, bz, state, footprintCount);
                    if (!visitor.onSolidSlice(slice)) return;
                    t = tJump;
                    continue;
                }
            }

            slice.reset(
                t, tNext, footprintCount, entryFace,
                start.x + ux * t, start.y + uy * t, start.z + uz * t
            );

            int cachedBx = Integer.MIN_VALUE;
            int cachedBy = Integer.MIN_VALUE;
            int cachedBz = Integer.MIN_VALUE;
            BlockState cachedState = null;
            long[] cachedSolidMask = null;
            boolean cachedHasDamage = false;

            for (int k = 0; k < offsets.length; k += 2) {
                int cu = vU + offsets[k];
                int cv = vV + offsets[k + 1];

                int vx, vy, vz;
                if (mainAxis == 0) { vx = vMain; vy = cu; vz = cv; }
                else if (mainAxis == 1) { vx = cu; vy = vMain; vz = cv; }
                else { vx = cu; vy = cv; vz = vMain; }

                int bx = vx >> 4;
                int by = vy >> 4;
                int bz = vz >> 4;
                if (bx != cachedBx || by != cachedBy || bz != cachedBz) {
                    cachedBx = bx; cachedBy = by; cachedBz = bz;
                    cachedState = provider.getSolidBlockState(bx, by, bz);
                    if (cachedState != null) {
                        cachedSolidMask = provider.getOriginalSolidMask(cachedState);
                        cachedHasDamage = provider.hasHoleDamage(bx, by, bz);
                    } else {
                        cachedSolidMask = null;
                        cachedHasDamage = false;
                    }
                }

                if (cachedState == null || cachedSolidMask == null) continue;
                int localIdx = VoxelBitMath.index(vx & 15, vy & 15, vz & 15);
                if (!VoxelBitMath.isBitSet(cachedSolidMask, localIdx)) continue;
                if (cachedHasDamage && provider.isHoleBitSet(bx, by, bz, localIdx)) continue;

                slice.addSolidVoxels(bx, by, bz, cachedState, 1);
            }

            if (slice.solidVoxelCount() > 0) {
                if (!visitor.onSolidSlice(slice)) return;
            }

            t = tNext;
        }
    }

    private static double computeSafeBlockJump(
        double minT,
        double maxT,
        int bm, int bu, int bv,
        int mainSign,
        double startM, double invUM,
        double startU, double uU,
        double startV, double uV,
        int rCells
    ) {
        double mainExitPlane = mainSign > 0 ? (bm + 1.0) : (double) bm;
        double tLimit = (mainExitPlane - startM) * invUM;

        double margin = (rCells + 1) * VOXEL;
        if (Math.abs(uU) > 1e-12) {
            double uExit = uU > 0.0 ? (bu + 1.0 - margin) : (bu + margin);
            double tU = (uExit - startU) / uU;
            if (tU < tLimit) tLimit = tU;
        }
        if (Math.abs(uV) > 1e-12) {
            double vExit = uV > 0.0 ? (bv + 1.0 - margin) : (bv + margin);
            double tV = (vExit - startV) / uV;
            if (tV < tLimit) tLimit = tV;
        }

        double clamped = Math.min(maxT, tLimit);
        return Math.max(minT, clamped);
    }

    private static boolean isFinite(Vec3 v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }

    static final class MutableVoxelRaySlice implements VoxelRaySlice {

        private double startDist;
        private double endDist;
        private int footprint;
        private int solidTotal;
        private int count;
        private Direction face = Direction.UP;
        private double entryX, entryY, entryZ;

        private BlockPos.MutableBlockPos[] positions = new BlockPos.MutableBlockPos[8];
        private BlockState[] states = new BlockState[8];
        private int[] voxelCounts = new int[8];

        MutableVoxelRaySlice() {
            for (int i = 0; i < positions.length; i++) {
                positions[i] = new BlockPos.MutableBlockPos();
            }
        }

        void reset(
            double startDistance,
            double endDistance,
            int footprintCount,
            Direction entryFace,
            double ex, double ey, double ez
        ) {
            this.startDist = startDistance;
            this.endDist = endDistance;
            this.footprint = footprintCount;
            this.solidTotal = 0;
            this.count = 0;
            this.face = entryFace;
            this.entryX = ex;
            this.entryY = ey;
            this.entryZ = ez;
        }

        void addSolidVoxels(int bx, int by, int bz, BlockState state, int amount) {
            solidTotal += amount;
            for (int i = 0; i < count; i++) {
                BlockPos.MutableBlockPos pos = positions[i];
                if (pos.getX() == bx && pos.getY() == by && pos.getZ() == bz) {
                    voxelCounts[i] += amount;
                    return;
                }
            }
            if (count == positions.length) {
                grow();
            }
            positions[count].set(bx, by, bz);
            states[count] = state;
            voxelCounts[count] = amount;
            count++;
        }

        private void grow() {
            int oldCap = positions.length;
            int newCap = oldCap * 2;
            BlockPos.MutableBlockPos[] newPos = Arrays.copyOf(positions, newCap);
            for (int i = oldCap; i < newCap; i++) {
                newPos[i] = new BlockPos.MutableBlockPos();
            }
            positions = newPos;
            states = Arrays.copyOf(states, newCap);
            voxelCounts = Arrays.copyOf(voxelCounts, newCap);
        }

        @Override public double startDistance() { return startDist; }
        @Override public double endDistance() { return endDist; }
        @Override public int footprintVoxelCount() { return footprint; }
        @Override public int solidVoxelCount() { return solidTotal; }
        @Override public int entryCount() { return count; }
        @Override public BlockPos blockPos(int index) { return positions[index]; }
        @Override public BlockState blockState(int index) { return states[index]; }
        @Override public int solidVoxelCount(int index) { return voxelCounts[index]; }
        @Override public Vec3 entryPoint() { return new Vec3(entryX, entryY, entryZ); }
        @Override public Direction entryFace() { return face; }
    }
}

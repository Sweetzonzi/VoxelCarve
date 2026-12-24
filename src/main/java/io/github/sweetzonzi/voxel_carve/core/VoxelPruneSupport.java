package io.github.sweetzonzi.voxel_carve.core;

import org.jetbrains.annotations.Nullable;

import java.util.Arrays;

/**
 * Frozen input for one local prune. No world lookups on replay, even at tracking boundaries.
 * A null support means the server established that pruning changes no bits.
 * @param present six bits for neighbors with remaining material
 * @param partial subset with explicit face data
 * @param faces four words for each partial face in ascending direction order
 */
public record VoxelPruneSupport(int present, int partial, long[] faces) {
    /** Every direction has solid contact. */
    public static final VoxelPruneSupport FULL = new VoxelPruneSupport(63, 0, new long[0]);
    /** No neighboring blocks. This is different from six solid blocks with empty faces. */
    public static final VoxelPruneSupport ISOLATED = new VoxelPruneSupport(0, 0, new long[0]);

    /** Validate the face data against the two masks. */
    public VoxelPruneSupport {
        if ((present & ~63) != 0 || (partial & ~present) != 0 || faces.length != Integer.bitCount(partial) * 4) {
            throw new IllegalArgumentException("Invalid neighbor faces");
        }
    }

    /**
     * Try equivalent full-face inputs before packing the actual touching faces.
     * @param solid original solid
     * @param holes holes after the raw carve
     * @param neighbors frozen remaining material in the six neighbors
     * @param pruned nonempty prune delta
     * @return support sufficient for reproducing this prune
     */
    public static VoxelPruneSupport capture(long[] solid, long[] holes, long[][] neighbors, long[] pruned) {
        int present = 0, partial = 0;
        for (int i = 0; i < 6; i++) {
            if (neighbors[i] == null) continue;
            present |= 1 << i;
            if (neighbors[i] != VoxelBitMath.FULL_BLOCK_MASK) partial |= 1 << i;
        }
        if (present == 0) return ISOLATED;
        if ((present == 63 && partial == 0) || Arrays.equals(pruned, FULL.prune(solid, holes))) return FULL;
        VoxelPruneSupport whole = new VoxelPruneSupport(present, 0, new long[0]);
        if (partial == 0 || Arrays.equals(pruned, whole.prune(solid, holes))) return whole;

        long[] faces = new long[Integer.bitCount(partial) * 4];
        int offset = 0;
        for (int dir = 0; dir < 6; dir++) {
            if ((partial & (1 << dir)) == 0) continue;
            for (int i = 0; i < 256; i++) {
                if (VoxelBitMath.isBitSet(neighbors[dir], neighborIndex(dir, i))) {
                    faces[offset + (i >>> 6)] |= 1L << (i & 63);
                }
            }
            offset += 4;
        }
        return new VoxelPruneSupport(present, partial, faces);
    }

    private static int neighborIndex(int dir, int i) {
        int side = (dir & 1) == 0 ? 15 : 0;
        return switch (dir >> 1) {
            case 0 -> (i << 4) | side;
            case 1 -> ((i & 240) << 4) | (side << 4) | (i & 15);
            default -> (side << 8) | i;
        };
    }

    private long @Nullable [] neighbor(int dir) {
        int bit = 1 << dir;
        if ((present & bit) == 0) return null;
        if ((partial & bit) == 0) return VoxelBitMath.FULL_BLOCK_MASK;
        int offset = Integer.bitCount(partial & (bit - 1)) * 4;
        long[] rem = new long[VoxelBitMath.WORD_COUNT];
        for (int i = 0; i < 256; i++) {
            if ((faces[offset + (i >>> 6)] & (1L << (i & 63))) != 0) {
                VoxelBitMath.setBit(rem, neighborIndex(dir, i));
            }
        }
        return rem;
    }

    /**
     * Repeat the frozen round.
     * @param solid original solid
     * @param holes holes after the raw carve
     * @return extra holes, or null
     */
    public long @Nullable [] prune(long[] solid, long[] holes) {
        return VoxelFloatingPruner.computePruneDelta(solid, holes, this::neighbor);
    }

    /**
     * Combine a raw delta with its prune delta.
     * @param solid original solid
     * @param prior read-only prior holes
     * @param delta newly carved bits, updated in place
     */
    public void mergePrune(long[] solid, long @Nullable [] prior, long[] delta) {
        long[] holes = delta;
        if (prior != null) {
            holes = delta.clone();
            for (int i = 0; i < holes.length; i++) holes[i] |= prior[i];
        }
        long[] extra = prune(solid, holes);
        if (extra != null) {
            for (int i = 0; i < delta.length; i++) delta[i] |= extra[i];
        }
    }
}

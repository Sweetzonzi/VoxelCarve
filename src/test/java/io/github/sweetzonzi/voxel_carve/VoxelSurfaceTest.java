package io.github.sweetzonzi.voxel_carve;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveOpMeta;
import io.github.sweetzonzi.voxel_carve.core.VoxelPruneSupport;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload.Op;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveReplay;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VoxelSurfaceTest {
    static final long[] FULL = VoxelMath.FULL_BLOCK_MASK;

    @BeforeAll
    static void setup() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void snapshotOnceAndRestrictWrites() {
        var p = new BlockPos.MutableBlockPos(-1, -1, 0);
        var q = new BlockPos(0, -1, 0);
        var calls = new AtomicInteger();
        var targets = new ArrayList<>(List.of(p, q, q));
        var builder = VoxelFieldCarve.fromCorners((x, y, z) -> {
            calls.incrementAndGet();
            return z - .5f;
        }).targets(targets).assumeEmpty(List.of(q.east()));
        targets.clear();
        p.set(100, 100, 100);
        var field = builder.build();
        assertEquals(12, calls.get());
        assertEquals(2, field.targets().size());
        assertThrows(UnsupportedOperationException.class, () -> field.targets().clear());
        assertNull(VoxelMath.computeFieldDelta(q.east(), FULL, null, null, field, VoxelCarveProfile.CLEAN));
        long[] solid = FULL.clone(), prior = new long[64], pending = new long[64];
        solid[32] = 0;
        prior[33] = -1L;
        pending[34] = -1L;
        for (var pos : field.targets()) {
            long[] raw = VoxelMath.computeFieldDelta(pos, solid, prior, pending, field, VoxelCarveProfile.CLEAN);
            assertEquals(2048 - 192, VoxelMath.countBits(raw));
            long[] merged = raw.clone();
            merged[34] = -1L;
            assertNull(VoxelMath.computeFieldDelta(pos, solid, prior, merged, field, VoxelCarveProfile.CLEAN));
            assertEquals(0, raw[32] | raw[33] | raw[34]);
        }
        assertEquals(12, calls.get());
        assertThrows(IllegalArgumentException.class, () -> builder.assumeEmpty(List.of(q)).build());
        assertThrows(IllegalArgumentException.class, () ->
            VoxelFieldCarve.fromCorners((x,y,z) -> Float.NaN).targets(List.of(q)).build());
    }

    @Test
    void volumeInsetAndNegativeCoordinates() {
        var volume = new ArrayList<BlockPos>();
        for (int z = -4; z < 4; z++) for (int y = -4; y < 4; y++) for (int x = -5; x < 0; x++) {
            volume.add(new BlockPos(x, y, z));
        }
        BlockPos p = new BlockPos(-1, -1, -1);
        int previous = 4097;
        for (float inset : new float[]{0f, .2f, .45f}) {
            var field = VoxelFieldCarve.fromVolume(volume, 1f, inset).targets(List.of(p)).build();
            int count = VoxelMath.countBits(VoxelMath.computeFieldDelta(p, FULL, null, null, field, VoxelCarveProfile.CLEAN));
            assertTrue(count < previous && count > 0);
            previous = count;
        }
        var zero = VoxelFieldCarve.fromCorners((x,y,z) -> 0).targets(List.of(p)).build();
        assertNull(VoxelMath.computeFieldDelta(p, FULL, null, null, zero, VoxelCarveProfile.CLEAN));
    }

    @Test
    void primitiveRoundTripsAndSmallBores() {
        var center = new Vec3(.1, .2, .3);
        var end = new Vec3(.9, .55, .7);
        var q = VoxelMath.quantizeRadius(.65f);
        assertEquals(VoxelSurfaceStyle.STANDARD, new VoxelCarveProfile(.1f, 9, .5f, .6f).surface());
        var spheres = new HashSet<Integer>();
        var cones = new HashSet<Integer>();
        for (var style : VoxelSurfaceStyle.values()) {
            var p = VoxelCarveProfile.blast(.55f, 42).withSurface(style).withHeat(.6f).withScorch(.4f);
            assertEquals(style, p.surface());
            assertEquals((byte) 0x69, p.packStyleByte());
            var sphere = new VoxelCarveOpMeta.Sphere(center, q, p);
            var cone = new VoxelCarveOpMeta.Cone(center, end, .12f, .5f, p);
            assertEquals(style, sphere.surface());
            assertEquals(style, cone.surface());
            var ops = List.<Op>of(
                new Op.PerBlockSphere(center.x, center.y, center.z, p.roughness(), p.seed(), new short[]{0},
                    new short[]{q}, p.packStyleByte(), style, new VoxelPruneSupport[1]),
                new Op.ConeCarve(center.x, center.y, center.z, end.x, end.y, end.z, .12f, .5f,
                    p.roughness(), p.seed(), new short[]{0}, p.packStyleByte(), style, new VoxelPruneSupport[1]));
            var decoded = roundTrip(new SectionVoxelOpsPayload(SectionPos.of(BlockPos.ZERO), ops), 150);
            long[] ball = VoxelMath.computeSphereDelta(BlockPos.ZERO, FULL, null, null, center, VoxelMath.dequantizeRadius(q), p);
            long[] tube = VoxelMath.computeConeDelta(BlockPos.ZERO, FULL, null, null, center, end, .12f, .5f, p);
            spheres.add(Arrays.hashCode(ball));
            cones.add(Arrays.hashCode(tube));
            assertArrayEquals(ball, new VoxelCarveReplay((Op.Carve) decoded.ops().getFirst()).delta(0, BlockPos.ZERO, FULL, null));
            assertArrayEquals(tube, new VoxelCarveReplay((Op.Carve) decoded.ops().getLast()).delta(0, BlockPos.ZERO, FULL, null));
            assertArrayEquals(ball, VoxelMath.computeConeDelta(BlockPos.ZERO, FULL, null, null,
                center, center, 0f, VoxelMath.dequantizeRadius(q), p));
            for (double at : new double[]{.25, .5}) {
                var start = new Vec3(0, at, at);
                var finish = new Vec3(1, at, at);
                long[] tiny = VoxelMath.computeConeDelta(BlockPos.ZERO, FULL, null, null, start, finish,
                    .04f, .04f, VoxelCarveProfile.CLEAN.withSurface(style));
                assertEquals(16, VoxelMath.countBits(tiny));
                for (int x = 0; x < 16; x++) {
                    assertTrue(VoxelMath.isBitSet(tiny, VoxelMath.voxelIndex(x, (int) (16*at), (int) (16*at))));
                }
            }
        }
        assertEquals(3, spheres.size());
        assertEquals(3, cones.size());
    }

    private static SectionVoxelOpsPayload roundTrip(SectionVoxelOpsPayload packet, int limit) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            SectionVoxelOpsPayload.STREAM_CODEC.encode(buf, packet);
            assertTrue(buf.readableBytes() <= limit, "Wire size " + buf.readableBytes());
            var decoded = SectionVoxelOpsPayload.STREAM_CODEC.decode(buf);
            assertFalse(buf.isReadable());
            return decoded;
        } finally {
            buf.release();
        }
    }

    @Test
    void sharedNodesAndFrozenPruningAcrossEightSections() {
        var rng = new Random(42);
        List<BlockPos> targets = new ArrayList<>();
        Map<SectionPos, List<BlockPos>> groups = new HashMap<>();
        for (int z = -2; z < 2; z++) for (int y = -2; y < 2; y++) for (int x = -2; x < 2; x++) {
            var pos = new BlockPos(x, y, z);
            targets.add(pos);
            groups.computeIfAbsent(SectionPos.of(pos), k -> new ArrayList<>()).add(pos);
        }
        var field = VoxelFieldCarve.fromCorners((x,y,z) -> 1.63f - (float) Math.sqrt(x*x + y*y + z*z))
            .targets(targets).origin(new Vec3(-.123, .217, 0)).build();
        assertEquals(8, groups.size());
        int checked = 0, extra = 0;
        for (int seed : new int[]{42, -847, 3}) for (var surface : VoxelSurfaceStyle.values()) {
            var profile = VoxelCarveProfile.blast(.55f, seed).withSurface(surface);
            Map<BlockPos, long[]> prior = new HashMap<>(), remaining = new HashMap<>(), holes = new HashMap<>();
            for (BlockPos pos : targets) {
                long[] before = new long[64];
                before[12] = 0x80808080L;
                prior.put(pos, before);
                long[] raw = VoxelMath.computeFieldDelta(pos, FULL, before, null, field, profile);
                long[] merged = before.clone(), rem = new long[64];
                for (int i = 0; i < 64; i++) {
                    if (raw != null) merged[i] |= raw[i];
                    rem[i] = ~merged[i];
                }
                if (raw != null) holes.put(pos, merged);
                if (VoxelMath.countBits(rem) > 0) remaining.put(pos, rem);
            }
            List<SectionVoxelOpsPayload> packets = new ArrayList<>();
            for (var e : groups.entrySet()) {
                List<BlockPos> positions = e.getValue().stream().filter(holes::containsKey).toList();
                int n = positions.size();
                short[] ids = new short[n];
                VoxelPruneSupport[] supports = new VoxelPruneSupport[n];
                for (int i = 0; i < n; i++) {
                    var pos = positions.get(i);
                    ids[i] = (short) VoxelMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
                    var adj = List.of(pos.west(), pos.east(), pos.below(), pos.above(), pos.north(), pos.south());
                    long[][] neighbors = new long[6][];
                    for (int d = 0; d < 6; d++) {
                        var p = adj.get(d);
                        neighbors[d] = prior.containsKey(p) ? remaining.get(p) : FULL;
                    }
                    long[] merged = holes.get(pos);
                    long[] delta = VoxelMath.computeFloatingPruneDelta(FULL, merged, dir -> neighbors[dir]);
                    if (delta != null) {
                        extra++;
                        supports[i] = VoxelPruneSupport.capture(FULL, merged, neighbors, delta);
                        for (int j = 0; j < 64; j++) merged[j] |= delta[j];
                    }
                }
                var op = new Op.FieldCarve(field, profile.roughness(), seed, ids,
                    profile.packStyleByte(), surface, supports);
                packets.add(roundTrip(new SectionVoxelOpsPayload(e.getKey(), List.of(op)), 2100));
            }
            Collections.shuffle(packets, rng);
            for (var packet : packets) {
                var op = (Op.FieldCarve) packet.ops().getFirst();
                var replay = new VoxelCarveReplay(op);
                assertEquals(field.origin(), op.field().origin());
                for (int i = op.localIndices().length - 1; i >= 0; i--) {
                    int id = op.localIndices()[i];
                    var pos = packet.sectionPos().origin().offset(id & 15, id >> 4 & 15, id >> 8);
                    assertEquals(field.corners(pos), op.field().corners(pos));
                    long[] before = prior.get(pos), delta = replay.delta(i, pos, FULL, before);
                    for (int j = 0; j < 64; j++) delta[j] |= before[j];
                    assertArrayEquals(holes.get(pos), delta, "Replay at " + pos + " " + surface);
                    checked++;
                }
            }
        }
        assertTrue(checked > 250 && extra > 10);
    }

    @Test
    void onlyPartialContactSupportsTheSecondIslandOnEachFace() {
        for (int dir = 0; dir < 6; dir++) {
            long[][] neighbors = new long[6][];
            neighbors[dir] = new long[64];
            long[] holes = FULL.clone();
            for (int d = 0; d < 3; d++) for (int a = 0; a < 4; a++) for (int b = 0; b < 4; b++) {
                int depth = dir % 2 == 0 ? d : 15 - d;
                int outer = dir % 2 == 0 ? 15 : 0;
                int first = faceBit(dir, depth, a + 2, b + 2);
                int second = faceBit(dir, depth, a + 10, b + 10);
                int contact = faceBit(dir, outer, a + 10, b + 10);
                holes[first >> 6] &= ~(1L << first);
                holes[second >> 6] &= ~(1L << second);
                neighbors[dir][contact >> 6] |= 1L << contact;
            }
            var extra = VoxelMath.computeFloatingPruneDelta(FULL, holes, i -> neighbors[i]);
            assertEquals(48, VoxelMath.countBits(extra));
            var support = VoxelPruneSupport.capture(FULL, holes, neighbors, extra);
            assertEquals(1 << dir, support.partial());
            var op = new Op.PerBlockSphere(0, 0, 0, 0, 0, new short[]{1}, new short[]{128}, (byte) 0,
                VoxelSurfaceStyle.BLOCKY, new VoxelPruneSupport[]{support});
            var decoded = roundTrip(new SectionVoxelOpsPayload(SectionPos.of(BlockPos.ZERO), List.of(op)), 78);
            var replay = ((Op.Carve) decoded.ops().getFirst()).supports()[0];
            assertArrayEquals(extra, replay.prune(FULL, holes));
        }
    }

    private static int faceBit(int dir, int depth, int a, int b) {
        return switch (dir / 2) {
            case 0 -> VoxelMath.voxelIndex(depth, a, b);
            case 1 -> VoxelMath.voxelIndex(a, depth, b);
            default -> VoxelMath.voxelIndex(a, b, depth);
        };
    }

    @Test
    void fullSectionsWithComplexSupportSplitBetweenOperations() {
        var section = SectionPos.of(BlockPos.ZERO);
        var supports = new VoxelPruneSupport[4096];
        Arrays.fill(supports, new VoxelPruneSupport(63, 63, new long[24]));
        short[] ids = new short[4096];
        for (short i = 0; i < 4096; i++) ids[i] = i;
        var sphere = new Op.PerBlockSphere(0, 0, 0, .5f, 42, ids, new short[4096],
            (byte) 0xD7, VoxelSurfaceStyle.CHIPPED, supports);
        var clear = new Op.ClearBlocks(new short[]{0});
        var split = SectionVoxelOpsPayload.split(section, List.of(sphere, clear, sphere));
        assertEquals(2, split.size());
        assertEquals(List.of(sphere, clear), split.getFirst().ops());
        for (var packet : split) roundTrip(packet, 900_000);
        assertEquals(2, SectionVoxelOpsPayload.split(section, Collections.nCopies(4097, clear)).size());
    }

    @Test
    void fieldWireCostUsesSharedCorners() {
        var positions = new ArrayList<BlockPos>();
        short[] indices = new short[64];
        for (int i = 0; i < 64; i++) {
            var p = new BlockPos(i & 3, (i >> 2) & 3, i >> 4);
            positions.add(p);
            indices[i] = (short) VoxelMath.sectionLocalIndex(p.getX(), p.getY(), p.getZ());
        }
        var field = VoxelFieldCarve.fromCorners((x,y,z) -> x - y + z).targets(positions).build();
        var op = new Op.FieldCarve(field, .5f, 42, indices, (byte) 0x34, VoxelSurfaceStyle.CHIPPED,
            new VoxelPruneSupport[64]);
        // 4 header, 12 op, 128 indices, 125 unique corner samples.
        roundTrip(new SectionVoxelOpsPayload(SectionPos.of(BlockPos.ZERO), List.of(op)), 269);
    }
}

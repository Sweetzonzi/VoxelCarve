package io.github.sweetzonzi.voxel_carve;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile.ImpactEffects;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.api.VoxelTread;
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveOpMeta;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.SurfacePatch;
import io.github.sweetzonzi.voxel_carve.core.VoxelPruneSupport;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelDamagePayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload.Op;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveReplay;
import io.netty.buffer.Unpooled;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath.surfaceStroke;

class VoxelStrokeTest {
    private static final long[] FULL = VoxelMath.FULL_BLOCK_MASK;
    private static final Vec3 A = new Vec3(0, 1, .5), B = new Vec3(1, 1, .5);
    private static final VoxelCarveProfile RUT = VoxelCarveProfile.rough(.75f, 0)
        .withScorch(4f / 15).withImpactEffects(ImpactEffects.NONE);

    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static byte[] encode(SectionPos section, Op... ops) {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            SectionVoxelOpsPayload.STREAM_CODEC.encode(buf, new SectionVoxelOpsPayload(section, List.of(ops)));
            byte[] bytes = new byte[buf.readableBytes()];
            buf.readBytes(bytes);
            return bytes;
        } finally { buf.release(); }
    }

    private static List<Op> decode(byte[] bytes) {
        var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(bytes));
        try {
            var packet = SectionVoxelOpsPayload.STREAM_CODEC.decode(buf);
            assertFalse(buf.isReadable());
            return packet.ops();
        } finally { buf.release(); }
    }

    @Test
    void convexPatchQuantizesOnceAndRejectsUnsafeOutlines() {
        Vec3 c = B.add(0, 0, .5), d = A.add(0, 0, .5);
        var box = List.of(A, B, c, d);
        assertNull(SurfacePatch.of(List.of(A, B), .125f));
        assertNull(SurfacePatch.of(List.of(A, c, B, d), .125f));
        assertNull(SurfacePatch.of(List.of(A, B, new Vec3(.5, 1, .6), c, d), .125f));
        assertNull(SurfacePatch.of(List.of(A, B, c, d, A), .125f));
        assertNull(SurfacePatch.of(List.of(A, B, B.add(.001, 0, 0), d), .125f));
        assertNull(SurfacePatch.of(List.of(A, B, c.add(0, .0625, 0)), .125f));
        assertNull(SurfacePatch.of(List.of(A, B, new Vec3(Double.NaN, 1, 1)), .125f));
        assertNull(SurfacePatch.of(List.of(A, B.add(8, 0, 0), c), .125f));
        assertNull(SurfacePatch.of(box, Float.NaN));
        assertNull(SurfacePatch.of(box, .51f));
        var s = SurfacePatch.of(box, .125f);
        var mask = s.delta(BlockPos.ZERO, FULL, null, VoxelCarveProfile.CLEAN);
        for (int z = 0; z < 16; z++) for (int y = 0; y < 16; y++) for (int x = 0; x < 16; x++) {
            assertEquals(z >= 8 && y >= 14, VoxelMath.isBitSet(mask, VoxelMath.voxelIndex(x, y, z)));
        }
        assertNull(s.delta(BlockPos.ZERO, FULL, mask, VoxelCarveProfile.CLEAN));
        assertNull(s.delta(BlockPos.ZERO.above(), FULL, null, VoxelCarveProfile.CLEAN));
    }

    @Test
    void patchProfilesStayInsideOutlineAndReplayAcrossSections() {
        var p = new BlockPos(-29_999_984, -17, 29_999_984);
        var a = Vec3.atLowerCornerOf(p.above()).add(-.78, 0, -.84);
        var vertices = List.of(a, a.add(1.6, 0, .16), a.add(1.4, 0, 1.55), a.add(.12, 0, 1.7));
        var patch = SurfacePatch.of(vertices, .125f);
        var reverse = SurfacePatch.of(vertices.reversed(), .125f);
        var masks = new java.util.HashSet<List<Long>>();
        for (VoxelSurfaceStyle style : VoxelSurfaceStyle.values()) {
            var profile = new VoxelCarveProfile(.93f, 1527, .6f, .8f, style, ImpactEffects.NONE);
            var mask = new ArrayList<Long>();
            for (BlockPos pos : List.of(p, p.west(), p.north(), p.west().north())) {
                var section = SectionPos.of(pos);
                short id = (short) ((pos.getX() & 15) | (pos.getY() & 15) << 4 | (pos.getZ() & 15) << 8);
                var op = new Op.PatchCarve(patch, new short[]{id}, profile, new VoxelPruneSupport[1]);
                var bytes = encode(section, op);
                var copy = assertInstanceOf(Op.PatchCarve.class, decode(bytes).getFirst());
                assertEquals(profile, copy.profile());
                assertEquals(patch.points(), copy.patch().points());
                assertArrayEquals(bytes, encode(section, copy));
                var replay = new VoxelCarveReplay(copy);
                var actual = patch.delta(pos, FULL, null, profile);
                assertNotNull(actual);
                assertArrayEquals(actual, reverse.delta(pos, FULL, null, profile));
                assertArrayEquals(actual, replay.delta(0, pos, FULL, null));
                assertNull(replay.delta(0, pos, FULL, actual));
                assertEquals(9, replay.scorchLevelFor(pos));
                var clean = patch.delta(pos, FULL, null, VoxelCarveProfile.CLEAN);
                for (int i = 0; i < actual.length; i++) {
                    assertEquals(0, actual[i] & ~clean[i]);
                    mask.add(actual[i]);
                }
            }
            assertTrue(masks.add(mask), "Styles should have distinct edges");
        }
    }

    @Test
    void treadLeavesTransverseRidgesAtTheSpecifiedDepthAndStopsAtItsEnds() {
        var tread = VoxelTread.of(3.0 / 16, 0);
        var one = surfaceStroke(A, B, .625f, 1f / 16, tread);
        var two = surfaceStroke(A, B, .625f, 2f / 16, tread);
        for (var p : List.of(VoxelCarveProfile.CLEAN, RUT)) {
            long[] shallow = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, one, p);
            long[] deep = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, two, p);
            assertNotNull(shallow);
            assertNotNull(deep);
            for (int x = 0; x < 16; x++) for (int z = 6; z <= 9; z++) {
                boolean plate = x % 3 != 1;
                assertEquals(plate, VoxelMath.isBitSet(shallow, VoxelMath.voxelIndex(x, 15, z)));
                assertTrue(VoxelMath.isBitSet(deep, VoxelMath.voxelIndex(x, 15, z)));
                assertEquals(plate, VoxelMath.isBitSet(deep, VoxelMath.voxelIndex(x, 14, z)));
                assertFalse(VoxelMath.isBitSet(deep, VoxelMath.voxelIndex(x, 13, z)));
            }
            assertNull(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO.west(), FULL, null, two, p));
            assertNull(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO.east(), FULL, null, two, p));
            assertNull(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, deep, two, p));
            var smear = surfaceStroke(A, B, .625f, .125f);
            long[] filled = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, deep, smear, p);
            long[] continuous = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, smear, p);
            assertNotNull(filled);
            for (int i = 0; i < deep.length; i++) assertEquals(continuous[i], deep[i] | filled[i]);
        }
    }

    @Test
    void treadSpacingSurvivesSplitReverseAndCrossSectionReplay() {
        for (var style : VoxelSurfaceStyle.values()) {
            var profile = RUT.withSurface(style);
            for (double pitch : new double[]{.125, .158150943, .203375246, 1}) {
                var start = VoxelTread.of(pitch, -.03125);
                for (int edge : new int[]{-29_999_984, 0, 29_999_984}) {
                    var a = new Vec3(edge - 1.25, 0, -.25);
                    var b = new Vec3(edge + 1.25, 0, .25);
                    var mid = a.lerp(b, .375);
                    var next = start.advance(a, mid);
                    var end = start.advance(a, b);
                    assertEquals(end, next.advance(mid, b));
                    assertEquals(start, end.reversed().advance(b, a).reversed());
                    var whole = surfaceStroke(a, b, .6875f, .125f, start);
                    var back = surfaceStroke(b, a, .6875f, .125f, end.reversed());
                    var left = surfaceStroke(a, mid, .6875f, .125f, start);
                    var right = surfaceStroke(mid, b, .6875f, .125f, next);
                    int affected = 0;
                    for (int x = edge - 2; x < edge + 2; x++) for (int z = -1; z < 1; z++) {
                        var pos = new BlockPos(x, -1, z);
                        var full = VoxelCarveMath.computeSurfaceDelta(pos, FULL, null, whole, profile);
                        assertArrayEquals(full, VoxelCarveMath.computeSurfaceDelta(pos, FULL, null, back, profile));
                        long[] joined = new long[64];
                        for (var part : List.of(left, right)) {
                            var d = VoxelCarveMath.computeSurfaceDelta(pos, FULL, joined, part, profile);
                            if (d != null) for (int i = 0; i < joined.length; i++) joined[i] |= d[i];
                        }
                        assertArrayEquals(full == null ? new long[64] : full, joined);
                        if (full == null) continue;
                        affected++;
                        short id = (short) VoxelMath.sectionLocalIndex(x & 15, 15, z & 15);
                        var op = new Op.SurfaceStroke(whole, new short[]{id}, profile, new VoxelPruneSupport[1]);
                        var decoded = (Op.SurfaceStroke) decode(encode(SectionPos.of(pos), op)).getFirst();
                        assertEquals(whole, decoded.stroke());
                        assertArrayEquals(full, new VoxelCarveReplay(decoded).delta(0, pos, FULL, null));
                    }
                    assertTrue(affected >= 4);
                }
            }
        }
    }

    @Test
    void treadCostsFourBytesPerStrokeAndPreservesProfilesAndOrder() {
        var section = SectionPos.of(BlockPos.ZERO);
        var ids = new short[]{0};
        var supports = new VoxelPruneSupport[1];
        var smooth = new Op.SurfaceStroke(surfaceStroke(A, B, .625f, .125f), ids, RUT, supports);
        for (var style : VoxelSurfaceStyle.values()) {
            for (var profile : List.of(RUT.withSurface(style),
                VoxelCarveProfile.rough(.6f, -81).withHeat(.8f).withScorch(.4f).withSurface(style))) {
                for (var pattern : List.of(VoxelTread.of(.125, 0), VoxelTread.of(1, -1.0 / 65536))) {
                    var stroke = surfaceStroke(A, B, .625f, .125f, pattern);
                    var op = new Op.SurfaceStroke(stroke, ids, profile, supports);
                    var bytes = encode(section, op, smooth);
                    assertEquals(4 + 18 + 2 + (profile.seed() == 0 ? 0 : 9) + 16, bytes.length);
                    assertEquals(7, bytes[4] & 15);
                    var decoded = decode(bytes);
                    var read = (Op.SurfaceStroke) decoded.getFirst();
                    assertEquals(profile, read.profile());
                    assertEquals(stroke, read.stroke());
                    assertEquals(smooth.stroke(), ((Op.SurfaceStroke) decoded.getLast()).stroke());
                    var delta = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke, profile);
                    assertArrayEquals(delta, new VoxelCarveReplay(read).delta(0, BlockPos.ZERO, FULL, null));
                }
            }
        }
    }

    @Test
    void invalidTreadsCannotCreatePointPitsOrSilentlyDecodeAsContinuousStrokes() {
        for (double value : new double[]{0, .12499, 1.00001, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> VoxelTread.of(value, 0));
        }
        assertThrows(IllegalArgumentException.class, () -> VoxelTread.of(.2, Double.NaN));
        var tread = VoxelTread.of(.25, -.0625);
        assertEquals(VoxelTread.of(.25, .1875), tread);
        assertEquals(tread, tread.advance(A, A));
        assertThrows(IllegalArgumentException.class, () -> tread.advance(A, A.add(0, 0, 9)));
        assertNull(surfaceStroke(A, A.add(.001, 0, 0), .625f, .125f, tread));
        var op = new Op.SurfaceStroke(surfaceStroke(A, B, .625f, .125f, tread),
            new short[]{0}, RUT, new VoxelPruneSupport[1]);
        for (int[] edit : new int[][]{{18, 8190}, {20, 16384}, {9, 0}}) {
            var bytes = encode(SectionPos.of(BlockPos.ZERO), op);
            java.nio.ByteBuffer.wrap(bytes).putShort(edit[0], (short) edit[1]);
            assertThrows(IllegalArgumentException.class, () -> decode(bytes));
        }
    }

    @Test
    void feedbackBitSurvivesAllProfilesAndMixedOperations() {
        assertEquals(ImpactEffects.DEFAULT, VoxelCarveProfile.CLEAN.impactEffects());
        var field = VoxelFieldCarve.fromCorners((x, y, z) -> .1f).targets(List.of(BlockPos.ZERO)).build();
        for (var style : VoxelSurfaceStyle.values()) {
            var normal = VoxelCarveProfile.thermal(.2f, 8).withSurface(style);
            var quiet = normal.withImpactEffects(ImpactEffects.NONE).withSurface(style).withHeat(.6f).withScorch(.4f);
            assertEquals(ImpactEffects.NONE, quiet.impactEffects());
            assertNotEquals(new VoxelCarveOpMeta.Sphere(A, (short) 60, normal),
                new VoxelCarveOpMeta.Sphere(A, (short) 60, normal.withImpactEffects(ImpactEffects.NONE)));
            assertEquals(ImpactEffects.NONE, new VoxelCarveOpMeta.Cone(A, B, 1, 1, quiet).impactEffects());
            short[] ids = {0};
            var support = new VoxelPruneSupport[1];
            for (var effects : ImpactEffects.values()) {
                var ops = new Op.Carve[]{
                    new Op.PerBlockSphere(.5, .5, .5, .2f, 8, ids, new short[]{60}, (byte) 0x69, style, effects, support),
                    new Op.ConeCarve(0, .5, .5, 1, .5, .5, .1f, .1f, .2f, 8, ids, (byte) 0x69, style, effects, support),
                    new Op.FieldCarve(field, .2f, 8, ids, (byte) 0x69, style, effects, support),
                    new Op.SurfaceStroke(surfaceStroke(A, B, .625f, .125f), ids, quiet.withImpactEffects(effects), support)
                };
                for (var op : ops) {
                    byte[] bytes = encode(SectionPos.of(BlockPos.ZERO), op);
                    var decoded = (Op.Carve) decode(bytes).getFirst();
                    assertEquals(quiet.withImpactEffects(effects), decoded.profile());
                    bytes[4] ^= (byte) 128;
                    var flipped = (Op.Carve) decode(bytes).getFirst();
                    assertNotEquals(effects, flipped.impactEffects());
                    assertArrayEquals(new VoxelCarveReplay(decoded).delta(0, BlockPos.ZERO, FULL, null),
                        new VoxelCarveReplay(flipped).delta(0, BlockPos.ZERO, FULL, null));
                }
            }
        }
        var s = surfaceStroke(A, B, .35f, 1f / 16);
        var quiet = new Op.SurfaceStroke(s, new short[]{0}, ImpactEffects.NONE, new VoxelPruneSupport[1]);
        var normal = new Op.SurfaceStroke(s, new short[]{0}, ImpactEffects.DEFAULT, new VoxelPruneSupport[1]);
        var bytes = encode(SectionPos.of(BlockPos.ZERO), quiet, normal);
        assertEquals(36, bytes.length);
        assertEquals(0x86, bytes[4] & 255);
        assertEquals(6, bytes[20]);
        var ops = decode(bytes);
        assertEquals(ImpactEffects.NONE, ((Op.Carve) ops.getFirst()).impactEffects());
        assertEquals(ImpactEffects.DEFAULT, ((Op.Carve) ops.getLast()).impactEffects());
    }

    @Test
    void strokeProfilesRoundTripWithoutRoundingGeometryOrGrowingColdRuts() {
        var section = SectionPos.of(BlockPos.ZERO);
        var stroke = surfaceStroke(A, B, 2f, .5f);
        var clean = new Op.SurfaceStroke(stroke, new short[]{0}, ImpactEffects.NONE, new VoxelPruneSupport[1]);
        for (var style : VoxelSurfaceStyle.values()) {
            for (var p : List.of(RUT, RUT.withScorch(1), RUT.withHeat(1), VoxelCarveProfile.rough(.375f, 0),
                    VoxelCarveProfile.rough(.75f, -737), VoxelCarveProfile.rough(1, 0),
                    VoxelCarveProfile.rough(.25f, 0), VoxelCarveProfile.rough(.5f, 0))) {
                var profile = p.withSurface(style);
                var op = new Op.SurfaceStroke(stroke, new short[]{0}, profile, new VoxelPruneSupport[1]);
                var bytes = encode(section, op, clean);
                if (p == RUT) assertEquals(36, bytes.length);
                var decoded = decode(bytes);
                var read = (Op.SurfaceStroke) decoded.getFirst();
                assertEquals(stroke, read.stroke());
                assertEquals(profile, read.profile());
                assertEquals(clean.profile(), ((Op.SurfaceStroke) decoded.getLast()).profile());
                var replay = new VoxelCarveReplay(read);
                assertEquals(p.quantizedScorch(), replay.scorchLevelFor(BlockPos.ZERO));
                assertEquals(1.5f, replay.heatRadialExtent(0));
                var delta = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke, profile);
                assertArrayEquals(delta, replay.delta(0, BlockPos.ZERO, FULL, null));
                assertNull(replay.delta(0, BlockPos.ZERO, FULL, delta));
            }
        }
    }

    @Test
    void strokeStylesChangeTheRimButRespectTheEnvelopeAndDepth() {
        var stroke = surfaceStroke(A, B, .8125f, .25f);
        var plain = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke);
        assertArrayEquals(plain, VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke,
            VoxelCarveProfile.rough(0, -23).withHeat(1).withScorch(1)));
        var distinct = new java.util.HashSet<Integer>();
        for (var style : VoxelSurfaceStyle.values()) {
            var profile = RUT.withSurface(style);
            long[] holes = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke, profile);
            assertNotNull(holes);
            assertFalse(Arrays.equals(plain, holes), style.toString());
            distinct.add(Arrays.hashCode(holes));
            for (int i = 0; i < holes.length; i++) assertEquals(0L, holes[i] & ~plain[i]);
            for (int x = 0; x < 16; x++) {
                assertTrue(VoxelMath.isBitSet(holes, VoxelMath.voxelIndex(x, 15, 8)));
            }
            var shallow = surfaceStroke(A, B, .8125f, .0625f);
            long[] first = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, shallow, profile);
            long[] second = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, first, stroke, profile);
            for (int i = 0; i < holes.length; i++) assertEquals(holes[i], first[i] | second[i]);
        }
        assertEquals(3, distinct.size());
        assertFalse(Arrays.equals(plain, VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke,
            VoxelCarveProfile.CLEAN.withSurface(VoxelSurfaceStyle.BLOCKY))));
        assertFalse(Arrays.equals(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke, RUT),
            VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, stroke, VoxelCarveProfile.rough(.75f, 451))));
    }

    @Test
    void cutsAreIdempotentAndLayered() {
        var s = surfaceStroke(A, B, .35f, 1f / 16);
        var delta = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, s);
        assertEquals(64, VoxelMath.countBits(delta));
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
            assertEquals(z >= 6 && z <= 9, VoxelMath.isBitSet(delta, VoxelMath.voxelIndex(x, 15, z)));
        assertNull(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, delta, s));
        assertNull(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO.below(), FULL, null, s));
        var deep = surfaceStroke(A, B, .35f, 2f / 16);
        assertEquals(96, VoxelMath.countBits(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, delta, deep)));
        var center = A.add(.5, 0, 0);
        var pit = surfaceStroke(center, center, .35f, .25f);
        assertTrue(VoxelMath.countBits(VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, FULL, null, pit)) > 0);
        assertEquals(16, VoxelMath.flatTop16(Blocks.DIRT.defaultBlockState()));
        assertEquals(14, VoxelMath.flatTop16(Blocks.MUD.defaultBlockState()));
        assertEquals(0, VoxelMath.flatTop16(Blocks.STONE_STAIRS.defaultBlockState()));
        assertEquals(0, VoxelMath.flatTop16(Blocks.OAK_FENCE.defaultBlockState()));
    }

    @Test
    void crossSectionEndpointsAndCapsRoundTrip() {
        for (var profile : List.of(VoxelCarveProfile.CLEAN, RUT, VoxelCarveProfile.rough(.64f, -55)
                .withSurface(VoxelSurfaceStyle.CHIPPED), RUT.withSurface(VoxelSurfaceStyle.BLOCKY))) {
            checkCrossSection(profile);
        }
    }

    private void checkCrossSection(VoxelCarveProfile profile) {
        for (int edge : new int[]{-29_999_984, -16, 0, 16, 29_999_984}) {
            Vec3 a = new Vec3(edge - 1.25, 0, -.25), b = new Vec3(edge + 1.25, 0, .25);
            var whole = surfaceStroke(a, b, .5f, .125f);
            var reverse = surfaceStroke(b, a, .5f, .125f);
            var left = surfaceStroke(a, a.lerp(b, .5), .5f, .125f);
            var right = surfaceStroke(a.lerp(b, .5), b, .5f, .125f);
            for (int z = -1; z < 1; z++) for (int x = edge - 2; x <= edge + 1; x++) {
                var pos = new BlockPos(x, -1, z);
                var delta = VoxelCarveMath.computeSurfaceDelta(pos, FULL, null, whole, profile);
                assertArrayEquals(delta, VoxelCarveMath.computeSurfaceDelta(pos, FULL, null, reverse, profile));
                var parts = new long[64];
                for (var part : List.of(left, right)) {
                    var d = VoxelCarveMath.computeSurfaceDelta(pos, FULL, null, part, profile);
                    if (d != null) for (int i = 0; i < 64; i++) parts[i] |= d[i];
                }
                assertArrayEquals(delta == null ? new long[64] : delta, parts);
                if (delta == null) continue;
                short id = (short) VoxelMath.sectionLocalIndex(x & 15, 15, z & 15);
                var op = new Op.SurfaceStroke(whole, new short[]{id}, profile, new VoxelPruneSupport[1]);
                var read = (Op.SurfaceStroke) decode(encode(SectionPos.of(pos), op)).getFirst();
                assertEquals(whole, read.stroke());
                assertArrayEquals(delta, new VoxelCarveReplay(read).delta(0, pos, FULL, null));
            }
        }
    }

    @Test
    void continuousRutsReplayAgainstCumulativeSnapshots() {
        checkContinuousRuts(VoxelCarveProfile.CLEAN.withImpactEffects(ImpactEffects.NONE), 1f / 16);
        checkContinuousRuts(RUT, 2f / 16);
    }

    private void checkContinuousRuts(VoxelCarveProfile profile, float depth) {
        for (boolean alongZ : new boolean[]{false, true}) for (int ticks : new int[]{1, 4}) {
            var server = new HashMap<Short, long[]>();
            var client = new HashMap<Short, long[]>();
            SectionPos section = SectionPos.of(0, 0, 0);
            int totalOps = 0, totalSnapshots = 0;
            for (int t = 0; t < 80; t += ticks) {
                List<Op> ops = new ArrayList<>();
                List<SectionVoxelDamagePayload.BlockEntry> entries = new ArrayList<>();
                double a = 2.5 + .15 * t, b = 2.5 + .15 * (t + ticks);
                for (int lane : new int[]{2, 6, 9, 13}) {
                    Vec3 start = alongZ ? new Vec3(lane + .5, 1, a) : new Vec3(a, 1, lane + .5);
                    Vec3 end = alongZ ? new Vec3(lane + .5, 1, b) : new Vec3(b, 1, lane + .5);
                    var stroke = surfaceStroke(start, end, .35f, depth);
                    short[] targets = new short[16];
                    int n = 0;
                    for (int i = 0; i < 16; i++) {
                        var pos = alongZ ? new BlockPos(lane, 0, i) : new BlockPos(i, 0, lane);
                        short id = (short) VoxelMath.sectionLocalIndex(pos.getX(), 0, pos.getZ());
                        long[] delta = VoxelCarveMath.computeSurfaceDelta(pos, FULL, server.get(id), stroke, profile);
                        if (delta == null) continue;
                        targets[n++] = id;
                        long[] mask = server.computeIfAbsent(id, k -> new long[64]);
                        for (int j = 0; j < 64; j++) mask[j] |= delta[j];
                        entries.add(new SectionVoxelDamagePayload.BlockEntry(id, mask, profile.quantizedScorch()));
                    }
                    if (n > 0) ops.add(new Op.SurfaceStroke(stroke, Arrays.copyOf(targets, n),
                        profile, new VoxelPruneSupport[n]));
                }
                byte[] bytes = encode(section, ops.toArray(Op[]::new));
                totalOps += bytes.length;
                var buf = new FriendlyByteBuf(Unpooled.buffer());
                try {
                    SectionVoxelDamagePayload.STREAM_CODEC.encode(buf, new SectionVoxelDamagePayload(section, entries));
                    totalSnapshots += buf.readableBytes();
                    for (var entry : SectionVoxelDamagePayload.STREAM_CODEC.decode(buf).entries()) {
                        assertEquals(profile.quantizedScorch(), entry.scorchLevel());
                        assertArrayEquals(server.get(entry.localIndex()), Arrays.copyOf(entry.trimmedMask(), 64));
                    }
                } finally { buf.release(); }
                for (var decoded : decode(bytes)) {
                    var op = (Op.SurfaceStroke) decoded;
                    var replay = new VoxelCarveReplay(op);
                    assertEquals(profile, op.profile());
                    for (int i = 0; i < op.localIndices().length; i++) {
                        short id = op.localIndices()[i];
                        var pos = new BlockPos(id & 15, 0, id >> 8);
                        long[] mask = client.computeIfAbsent(id, k -> new long[64]);
                        long[] delta = replay.delta(i, pos, FULL, mask);
                        assertNotNull(delta);
                        for (int j = 0; j < 64; j++) mask[j] |= delta[j];
                        assertArrayEquals(server.get(id), mask);
                    }
                }
                assertEquals(server.size(), client.size());
            }
            if (depth == 1f / 16) assertEquals(3136, server.values().stream().mapToInt(VoxelMath::countBits).sum());
            assertTrue(totalOps < totalSnapshots);
            System.out.printf("Stroke axis=%s depth=%.4f ticks=%d ops=%d snapshots=%d%n",
                alongZ ? "Z" : "X", depth, ticks, totalOps, totalSnapshots);
        }
    }

    @Test
    void rejectsInvalidGeometryAndWireData() {
        assertNull(surfaceStroke(A, B, Float.NaN, 1));
        assertNull(surfaceStroke(A, A.add(8.01, 0, 0), .5f, .5f));
        assertNull(surfaceStroke(A, B.add(0, .1, 0), 1, .5f));
        assertNull(surfaceStroke(A, B, 0, .2f));
        assertNull(surfaceStroke(A, B, 1, .51f));
        assertNull(surfaceStroke(A, B, .001f, .1f));
        assertNull(surfaceStroke(A, B.add(Double.NaN, 0, 0), 1, .1f));
        var op = new Op.SurfaceStroke(surfaceStroke(A, B, .35f, 1f / 16), new short[]{0},
            ImpactEffects.NONE, new VoxelPruneSupport[1]);
        byte[] bytes = encode(SectionPos.of(BlockPos.ZERO), op);
        assertEquals(20, bytes.length);
        for (int[] edit : new int[][]{{4, 128}, {4, 0x36}, {4, 0x76}, {14, 3}, {16, 0}, {17, 65}, {18, 0x50}, {19, 10}}) {
            byte[] bad = Arrays.copyOf(bytes, bytes.length);
            bad[edit[0]] = (byte) edit[1];
            assertThrows(IllegalArgumentException.class, () -> decode(bad));
        }
        var hot = new Op.SurfaceStroke(op.stroke(), op.localIndices(), RUT.withHeat(1), op.supports());
        var bad = encode(SectionPos.of(BlockPos.ZERO), hot);
        bad[14] |= 0x40;
        assertThrows(IllegalArgumentException.class, () -> decode(bad));
        bad[14] = 0;
        java.nio.ByteBuffer.wrap(bad).putFloat(18, Float.NaN);
        assertThrows(IllegalArgumentException.class, () -> decode(bad));
    }
}

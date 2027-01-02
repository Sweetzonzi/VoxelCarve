package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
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
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload.COLLAPSE;
import static org.junit.jupiter.api.Assertions.*;

class CollapseReplayTest {
    /** 测试主线程加载方块状态。 */
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** 测试主线程释放待处理的碎片。 */
    @AfterEach
    void reset() {
        PhysicsDebris.unload(null);
    }

    /** 测试主线程检查终态位与剪枝位、共享角点及普通清除共存。 */
    @Test
    void mixedTargetsShareCornersAndPreserveSupport() {
        var section = SectionPos.of(-1, 1, -2);
        var start = section.origin();
        var targets = List.of(start, start.east(), start.offset(15, 15, 15));
        var field = VoxelFieldCarve.fromCorners((x, y, z) -> (x + z + y) / 64f).targets(targets).build();
        short[] ids = {(short) COLLAPSE, 1, (short) (COLLAPSE | 4095)};
        var partial = new VoxelPruneSupport(5, 1, new long[]{1, 2, 4, 8});
        var supports = new VoxelPruneSupport[]{VoxelPruneSupport.ISOLATED, VoxelPruneSupport.FULL, partial};
        var clear = new Op.ClearBlocks(new short[]{5, (short) (6 | COLLAPSE)});
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var codec = SectionVoxelOpsPayload.STREAM_CODEC;
            var op = new Op.FieldCarve(field, 0, 0, ids, (byte) 0, VoxelSurfaceStyle.STANDARD, supports);
            codec.encode(buf, new SectionVoxelOpsPayload(section, List.of(op, clear)));
            int bytes = buf.readableBytes();
            var result = codec.decode(buf);
            assertFalse(buf.isReadable());
            var decoded = assertInstanceOf(Op.FieldCarve.class, result.ops().getFirst());
            assertArrayEquals(ids, decoded.localIndices());
            for (int i = 0; i < targets.size(); i++) {
                var pos = targets.get(i);
                assertEquals(field.corners(pos), decoded.field().corners(pos));
                assertEquals(supports[i].present(), decoded.supports()[i].present());
                assertEquals(supports[i].partial(), decoded.supports()[i].partial());
                assertArrayEquals(supports[i].faces(), decoded.supports()[i].faces());
            }
            assertArrayEquals(clear.localIndices(), ((Op.ClearBlocks) result.ops().getLast()).localIndices());
            var plain = new Op.FieldCarve(field, 0, 0, new short[]{0, 1, 4095}, (byte) 0,
                    VoxelSurfaceStyle.STANDARD, supports);
            codec.encode(buf, new SectionVoxelOpsPayload(section, List.of(plain, new Op.ClearBlocks(new short[]{5, 6}))));
            assertEquals(bytes, buf.readableBytes());
        } finally {
            buf.release();
        }
    }

    /** 测试主线程重放空气更新之后连续到达的两次命中，并检查缓存没有改动既有战损。 */
    @Test
    void lateRemovalReplaysOnlyTheRemainingMaterial() {
        var pos = BlockPos.ZERO;
        var first = new Op.PerBlockSphere(.5, .5, 9, 0, 0, new short[]{0},
                new short[]{VoxelBitMath.quantizeRadius(8.875f)});
        var last = new Op.PerBlockSphere(.5, .5, .125, 0, 0, new short[]{(short) COLLAPSE},
                new short[]{VoxelBitMath.quantizeRadius(.17f)});
        var hit = new VoxelCarveReplay(last);
        var state = Blocks.STONE.defaultBlockState();
        long[] prior = new long[64];
        Arrays.fill(prior, 8, 64, -1L);
        PhysicsDebris.capture(pos, prior, hit, 0, true);
        long[] holes = PhysicsDebris.takeHoles(pos, state);
        assertEquals(512, 4096 - VoxelBitMath.countBits(prior));
        assertEquals(472, 4096 - VoxelBitMath.countBits(holes));
        assertFalse(PhysicsDebris.ready(pos));
        PhysicsDebris.capture(pos, null, new VoxelCarveReplay(first), 0, false);
        assertFalse(PhysicsDebris.ready(pos));
        PhysicsDebris.capture(pos, null, hit, 0, true);
        assertTrue(PhysicsDebris.ready(pos));
        assertArrayEquals(holes, PhysicsDebris.takeHoles(pos, state));
        PhysicsDebris.capture(pos, prior, hit, 0, false);
        PhysicsDebris.clear(pos, prior, false);
        assertArrayEquals(holes, PhysicsDebris.takeHoles(pos, state));
        PhysicsDebris.capture(pos, prior, hit, 0, false);
        PhysicsDebris.clear(pos, prior, true);
        assertArrayEquals(VoxelBitMath.FULL_BLOCK_MASK, PhysicsDebris.takeHoles(pos, state));
    }

    /** 测试主线程用两批薄片验证同刻共享配额、跨刻恢复和物理世界的剩余容量。 */
    @Test
    void fragmentsShareTickBudgetAcrossBatches() {
        var random = RandomSource.create(37);
        var state = Blocks.STONE.defaultBlockState();
        long[] holes = new long[VoxelBitMath.WORD_COUNT];
        // 四片彼此隔开的 16 × 8 × 1 材料固定产生四个连通片，避免随机切面影响配额检验。
        Arrays.fill(holes, -1L);
        for (int z = 0; z < 8; z += 2) Arrays.fill(holes, z * 4, z * 4 + 2, 0L);
        PhysicsDebris.nextTick();
        for (int batch = 0; batch < 2; batch++) {
            for (int pending = 32; pending > 0; pending--) {
                var pieces = PhysicsDebris.fragments(random, state, holes, pending, 10000);
                assertEquals(4, pieces.size());
                assertEquals(512, pieces.stream().mapToInt(piece -> piece.length).sum());
            }
        }
        assertTrue(PhysicsDebris.fragments(random, state, holes, 1, 10000).isEmpty());
        PhysicsDebris.nextTick();
        assertTrue(PhysicsDebris.fragments(random, state, holes, 1, 0).isEmpty());
        assertEquals(2, PhysicsDebris.fragments(random, state, holes, 1, 2).size());
        assertEquals(4, PhysicsDebris.fragments(random, state, holes, 1, 10000).size());
    }

    /** 测试主线程校验耗尽、手动挖掘、区块卸载及超时的边界。 */
    @Test
    void removalRecordsExpireAndNeverResurrectExhaustedBlocks() {
        var pos = new BlockPos(-2, 10, -17);
        var state = Blocks.STONE.defaultBlockState();
        var prior = new long[64];
        prior[0] = 1;
        PhysicsDebris.clear(pos, prior, true);
        assertEquals(4096, VoxelBitMath.countBits(PhysicsDebris.takeHoles(pos, state)));
        PhysicsDebris.clear(pos, prior, false);
        assertArrayEquals(prior, PhysicsDebris.takeHoles(pos, state));
        PhysicsDebris.clear(pos, null, true);
        PhysicsDebris.clear(BlockPos.ZERO, null, true);
        PhysicsDebris.unload(new ChunkPos(pos));
        assertFalse(PhysicsDebris.ready(pos));
        assertTrue(PhysicsDebris.ready(BlockPos.ZERO));
        for (int i = 0; i < 4; i++) PhysicsDebris.nextTick();
        assertFalse(PhysicsDebris.ready(BlockPos.ZERO));
    }
}

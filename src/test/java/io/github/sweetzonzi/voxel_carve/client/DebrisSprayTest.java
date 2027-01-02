package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.network.SectionVoxelOpsPayload.Op;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveReplay;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static io.github.sweetzonzi.voxel_carve.core.VoxelBitMath.FULL_BLOCK_MASK;
import static org.junit.jupiter.api.Assertions.*;

class DebrisSprayTest {
    private final RandomSource random = RandomSource.create(512);
    private final ArrayList<Vec3> points = new ArrayList<>();
    private final ArrayList<Vec3> velocities = new ArrayList<>();

    /** 测试主线程初始化游戏注册表。 */
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /**
     * 测试主线程记录每粒碎屑的出生位置与速度。
     * @param point 世界坐标，单位为格
     * @param velocity 世界速度，单位为格每秒
     */
    private void collect(Vec3 point, Vec3 velocity) {
        points.add(point);
        velocities.add(velocity);
    }

    /**
     * 测试主线程创建从南侧射入的直线弹道。
     * @param endZ 弹道终点的 Z 坐标，单位为格
     * @return 无粗糙度的圆柱雕刻
     */
    private static Op.ConeCarve straight(double endZ) {
        return new Op.ConeCarve(.5, .5, 1.03, .5, .5, endZ, .173f, .173f, 0, 0, new short[]{0});
    }

    /**
     * 测试主线程按客户端重放生成首次命中的掩码。
     * @param op 本次雕刻
     * @param solid 材料位图
     * @return 周围无遮挡的单格喷射环境
     */
    private static DebrisSpray replay(Op.ConeCarve op, long[] solid) {
        long[] cut = new VoxelCarveReplay(op).delta(0, BlockPos.ZERO, solid, null);
        assertNotNull(cut);
        return new DebrisSpray(BlockPos.ZERO, solid, cut, cut, box -> true);
    }

    /** 测试主线程验证盲孔的全部粒子出现在入射侧。 */
    @Test
    void blindHoleOnlyEjectsAtEntry() {
        var op = straight(.48);
        assertEquals(3, replay(op, FULL_BLOCK_MASK).projectile(op, 3, 28, random, this::collect));
        assertEquals(3, points.size());
        for (Vec3 p : points) assertEquals(1.16, p.z, 1e-6);
        for (Vec3 v : velocities) assertTrue(v.z > 0 && v.length() >= 2 && v.length() <= 4);
    }

    /** 测试主线程验证终点在边界内侧的贯穿孔，两个孔口的分配和速度均符合弹道。 */
    @Test
    void nearBoundaryThroughShotFavorsExit() {
        var op = straight(.004);
        var spray = replay(op, FULL_BLOCK_MASK);
        assertEquals(3, spray.projectile(op, 3, 28, random, this::collect));
        assertEquals(1, points.stream().filter(p -> p.z > 1).count());
        assertEquals(2, points.stream().filter(p -> p.z < 0).count());
        for (int i = 0; i < points.size(); i++) {
            Vec3 v = velocities.get(i);
            if (points.get(i).z > 1) assertTrue(v.z > 0 && v.length() >= 2 && v.length() <= 4);
            else assertTrue(v.z < 0 && v.length() >= 3 && v.length() <= 6);
        }
    }

    /** 测试主线程验证小孔在粒数充足时两端均有反馈，预算不足时严格限流。 */
    @Test
    void throughShotHonorsBudget() {
        var op = straight(.004);
        var spray = replay(op, FULL_BLOCK_MASK);
        assertEquals(2, spray.projectile(op, 1, 2, random, this::collect));
        assertEquals(1, points.stream().filter(p -> p.z < 0).count());
        assertEquals(1, points.stream().filter(p -> p.z > 1).count());
        assertEquals(1, spray.projectile(op, 4, 1, random, this::collect));
        assertEquals(0, spray.projectile(op, 4, 0, random, this::collect));
        assertEquals(3, points.size());
    }

    /** 测试主线程验证两格材料接缝不产出粒子，封闭的格子不消耗配额。 */
    @Test
    void neighboringWallBlocksTheInnerOpening() {
        var op = straight(.004);
        long[] cut = replay(op, FULL_BLOCK_MASK).delta();
        var spray = new DebrisSpray(BlockPos.ZERO, FULL_BLOCK_MASK, cut, cut, box -> box.minZ > 1);
        assertEquals(3, spray.projectile(op, 3, 28, random, this::collect));
        assertTrue(points.stream().allMatch(p -> p.z > 1));
        var blocked = new DebrisSpray(BlockPos.ZERO, FULL_BLOCK_MASK, cut, cut, box -> false);
        assertEquals(0, blocked.projectile(op, 3, 28, random, this::collect));
        assertEquals(3, points.size());
    }

    /** 测试主线程验证再次命中已开孔的薄板，出生位置贴近两侧材料表面。 */
    @Test
    void existingBoreReachesBothFacesOfAnInsetPlate() {
        long[] solid = new long[VoxelBitMath.WORD_COUNT];
        Arrays.fill(solid, 4 * 3, 4 * 12, -1L);
        long[] prior = replay(straight(.48), solid).holes();
        var op = straight(.004);
        long[] cut = new VoxelCarveReplay(op).delta(0, BlockPos.ZERO, solid, prior);
        assertNotNull(cut);
        long[] holes = prior.clone();
        for (int i = 0; i < holes.length; i++) holes[i] |= cut[i];
        var spray = new DebrisSpray(BlockPos.ZERO, solid, cut, holes, box -> true);
        assertEquals(2, spray.projectile(op, 2, 28, random, this::collect));
        assertEquals(.75 + .16, points.get(0).z, 1e-6);
        assertEquals(.1875 - .16, points.get(points.size() - 1).z, 1e-6);
    }

    /** 测试主线程验证斜射盲孔的入口反喷保留切向速度。 */
    @Test
    void obliqueImpactKeepsTangentialVelocity() {
        var op = new Op.ConeCarve(.2, .5, 1.03, .77, .5, .60, .175f, .185f, 0, 0, new short[]{0});
        assertEquals(4, replay(op, FULL_BLOCK_MASK).projectile(op, 4, 28, random, this::collect));
        for (Vec3 p : points) assertEquals(1.16, p.z, 1e-6);
        for (Vec3 v : velocities) assertTrue(v.x > 0 && v.z > 0);
    }

    /** 测试主线程验证爆坑上沿朝远离爆心的方向抛射，封闭体积没有出口。 */
    @Test
    void blastEjectsFromExposedRimOnly() {
        long[] cut = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(cut, 8, 15, 8);
        var spray = new DebrisSpray(BlockPos.ZERO, FULL_BLOCK_MASK, cut, cut, box -> true);
        Vec3 origin = new Vec3(-2, .5, .5);
        assertEquals(4, spray.blast(origin, 4, random, this::collect));
        for (Vec3 p : points) assertEquals(1.16, p.y, 1e-6);
        for (Vec3 v : velocities) assertTrue(v.x > 0 && v.y > 0 && v.length() >= 3 && v.length() <= 8);
        long[] interior = new long[VoxelBitMath.WORD_COUNT];
        VoxelBitMath.setBit(interior, 8, 8, 8);
        var enclosed = new DebrisSpray(BlockPos.ZERO, FULL_BLOCK_MASK, interior, interior, box -> true);
        assertEquals(0, enclosed.blast(origin, 4, random, this::collect));
        assertEquals(4, points.size());
    }

    /** 测试主线程验证大量有序目标同刻到达时，较晚的区段也能分配到粒子。 */
    @Test
    void blastBudgetSamplesBeyondTheFirstSection() {
        var batch = new DebrisSpray.BlastBatch(28);
        var emitted = new ArrayList<Integer>();
        for (int i = 0; i < 256; i++) {
            int index = i;
            batch.add(random, limit -> {
                assertEquals(1, limit);
                emitted.add(index);
                return 1;
            });
        }
        batch.flush(23);
        assertEquals(23, emitted.size());
        assertEquals(23, emitted.stream().distinct().count());
        assertTrue(emitted.stream().anyMatch(index -> index >= 128));
        assertTrue(emitted.stream().anyMatch(index -> index < 128));
        batch.flush(28);
        assertEquals(23, emitted.size());
    }

    /** 测试主线程验证封闭的候选口不扣费，清理世界时丢弃待发射的粒子。 */
    @Test
    void hiddenSurfacesAndUnloadedWorldDoNotEmit() {
        var batch = new DebrisSpray.BlastBatch(4);
        int[] fired = {0};
        for (int i = 0; i < 8; i++) {
            batch.add(random, limit -> ++fired[0] <= 3 ? 0 : 1);
        }
        batch.flush(4);
        assertEquals(7, fired[0]);
        batch.add(random, limit -> fail("unloaded world"));
        batch.clear();
        batch.flush(4);
        batch.add(random, limit -> fail("over budget"));
        batch.flush(0);
        batch.flush(4);
    }
}

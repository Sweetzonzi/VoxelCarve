package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import io.github.sweetzonzi.voxel_carve.client.FragmentHeatField;
import io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DebrisHeatTest {
    /** 测试主线程加载材料和方块注册表。 */
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** 测试主线程检查相同初温下的冷却先后次序和不可见温度截断。 */
    @Test
    void sizeAndMaterialControlCooling() {
        var brick = Blocks.BRICKS.defaultBlockState();
        var dust = DebrisHeat.create(brick, 0.9f, 0, 1000);
        var chip = DebrisHeat.create(brick, 0.9f, 0.2f, 1000);
        var large = DebrisHeat.create(brick, 0.9f, 0.7f, 1000);
        var iron = DebrisHeat.create(Blocks.IRON_BLOCK.defaultBlockState(), 0.9f, 0.7f, 1000);
        assertNotNull(dust);
        assertNotNull(chip);
        assertNotNull(large);
        assertNotNull(iron);
        assertEquals(0.9f, dust.temperature(1000));
        assertTrue(dust.temperature(1500) < chip.temperature(1500));
        assertTrue(chip.temperature(1500) < large.temperature(1500));
        assertTrue(large.temperature(1500) < iron.temperature(1500));
        assertEquals(0, dust.temperature(3000));
        assertTrue(large.temperature(3000) > 0);
        assertEquals(0, iron.temperature(40000));
    }

    /** 测试主线程检查禁用红热、零温和冷材料不会分配碎屑热量。 */
    @Test
    void coldAndDisabledHeatProduceNoGlow() {
        var state = Blocks.STONE.defaultBlockState();
        assertNull(DebrisHeat.create(state, 0, 0.4f, 0));
        // 纯 JVM 启动只注册方块。用最小冰标签夹具模拟服务端同步的材料分类。
        var registry = BuiltInRegistries.BLOCK;
        var tags = new HashMap<TagKey<Block>, List<Holder<Block>>>();
        registry.getTags().forEach(p -> tags.put(p.getFirst(), p.getSecond().stream().toList()));
        var prior = tags.getOrDefault(BlockTags.ICE, List.of());
        tags.put(BlockTags.ICE, List.of(Blocks.ICE.builtInRegistryHolder()));
        try {
            registry.bindTags(tags);
            assertNull(DebrisHeat.create(Blocks.ICE.defaultBlockState(), 1, 0.4f, 0));
        } finally {
            tags.put(BlockTags.ICE, prior);
            registry.bindTags(tags);
        }
        var s = VoxelDamageSettings.Snapshot.DEFAULTS;
        VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(s.enabled(), s.collapseRemainingRatio(),
                s.dropItemsOnCollapse(), s.recoveryDelayTicks(), s.recoveryStepTicks(), s.maxDamagedBlocksPerChunk(),
                s.clientRebuildIntervalTicks(), s.halfVoxelCollisionThreshold(), s.useBlockWhitelist(), 0));
        try {
            assertNull(DebrisHeat.create(state, 1, 0.4f, 0));
            assertNull(DebrisHeat.create(state, 1, 0, 0));
        } finally {
            VoxelDamageSettings.setTestOverride(null);
        }
    }

    /** 测试主线程核对质心采样可复现、碎块间存在差异，小粒保持零相位。 */
    @Test
    void onlyLargePiecesVaryWithBirthPosition() {
        var brick = Blocks.BRICKS.defaultBlockState();
        int seed = DebrisHeat.seed(-4.1, 70.25, 3.3);
        var first = DebrisHeat.fragmentHeat(brick, 0.4f, 0, 0.7f, null, seed, true);
        var repeat = DebrisHeat.fragmentHeat(brick, 0.4f, 0, 0.7f, null, DebrisHeat.seed(-4.1, 70.25, 3.3), true);
        var other = DebrisHeat.fragmentHeat(brick, 0.4f, 0, 0.7f, null, DebrisHeat.seed(-4.9, 70.25, 3.3), true);
        assertNotNull(first);
        assertNotNull(repeat);
        assertNotNull(other);
        assertEquals(first.initial(), repeat.initial());
        assertEquals(first.invTau(), repeat.invTau());
        assertEquals(first.seed(), repeat.seed());
        assertTrue(first.seed() > 0);
        assertNotEquals(first.initial(), other.initial());
        assertNotEquals(first.invTau(), other.invTau());
        assertNotEquals(first.seed(), other.seed());
        assertNull(DebrisHeat.fragmentHeat(brick, 0.4f, 0, 0, null, seed, true));
        var dust = DebrisHeat.create(brick, 0.7f, 0, 1000);
        assertNotNull(dust);
        assertFalse(dust.directBlast());
        assertEquals(0, dust.seed());
        assertEquals(0.7f, dust.initial());
    }

    /** 测试主线程检查爆炸热量占满时，坍塌碎片和整格碎块按各自的来源着色。 */
    @Test
    void blastDominanceDoesNotSelectFragmentShading() {
        var brick = Blocks.BRICKS.defaultBlockState();
        int seed = DebrisHeat.seed(12.5, 11.5, 24.5);
        var nativePiece = DebrisHeat.fragmentHeat(brick, 0.4f, 0, 0.7f, null, seed, true);
        var collapse = DebrisHeat.fragmentHeat(brick, 0.4f, 0.3f, 0.7f,
                new FragmentHeatField(), seed, false);
        assertNotNull(nativePiece);
        assertNotNull(collapse);
        assertTrue(nativePiece.directBlast());
        assertFalse(collapse.directBlast());
        assertEquals(nativePiece.initial(), collapse.initial());
        assertEquals(nativePiece.invTau(), collapse.invTau());
        assertEquals(nativePiece.seed(), collapse.seed());
    }

    /** 测试主线程检查世界边缘的亚格位置仍可区分。 */
    @Test
    void distantCentroidsKeepSubBlockPrecision() {
        assertNotEquals(DebrisHeat.seed(29_000_000.1, 70, 0), DebrisHeat.seed(29_000_000.9, 70, 0));
        assertNotEquals(DebrisHeat.seed(0, 70, -29_000_000.1), DebrisHeat.seed(0, 70, -29_000_000.9));
    }
}

package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.api.VoxelTread;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VoxelTreadModelTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @Test
    void mudOpensAtTheModelSurfaceWithoutMovingTheCollisionOrReplayMask() {
        var mud = Blocks.MUD.defaultBlockState();
        var solid = VoxelSolidMaskCache.get(mud);
        assertEquals(14, solid.flatTop16);
        for (int depth = 1; depth <= 4; depth++) {
            var stroke = VoxelCarveMath.surfaceStroke(new Vec3(0, .875, .5), new Vec3(1, .875, .5),
                .625f, depth / 16f, VoxelTread.of(.1875, 0));
            var holes = VoxelCarveMath.computeSurfaceDelta(BlockPos.ZERO, solid.mask, null, stroke);
            assertNotNull(holes);
            var original = holes.clone();
            var damage = new ClientVoxelDamage.ClientBlockDamage(holes, 1, -1, 4);
            var visual = damage.modelHoles(mud);
            assertNull(VoxelDamageMeshBuilder.extractBoundaryHoleRows(holes, Direction.UP));
            assertNotNull(VoxelDamageMeshBuilder.extractBoundaryHoleRows(visual, Direction.UP));
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) {
                assertEquals(VoxelBitMath.isBitSet(original, x, y - 2, z), VoxelBitMath.isBitSet(visual, x, y, z));
            }
            assertArrayEquals(original, damage.holes);
            assertArrayEquals(original, damage.modelHoles(Blocks.DIRT.defaultBlockState()));
            assertArrayEquals(original, damage.modelHoles(Blocks.OAK_SLAB.defaultBlockState()));
        }
    }
}

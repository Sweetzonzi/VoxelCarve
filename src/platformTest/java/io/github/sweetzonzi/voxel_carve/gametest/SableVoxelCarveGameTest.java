package io.github.sweetzonzi.voxel_carve.gametest;

import dev.ryanhcode.sable.api.SubLevelAssemblyHelper;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveResult;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings;
import io.github.sweetzonzi.voxel_carve.core.VoxelSpaceRegistry;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.ArrayList;
import java.util.List;

/**
 * Sable（1.21.1）可选内置兼容真服务端 GameTest（仅在 {@code -PplatformTest=sable} 车道运行，不进入发布产物）。
 */
@GameTestHolder(VoxelCarve.MOD_ID)
@PrefixGameTestTemplate(false)
public final class SableVoxelCarveGameTest {

    private static final String TEMPLATE = "empty_platform";

    @GameTest(template = TEMPLATE, batch = "voxelCarveSableCarve", timeoutTicks = 120)
    public static void sableSubLevelSupportsCarvingWorldBorderCollisionRaycastAndRecovery(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos anchor = helper.absolutePos(new BlockPos(2, 2, 2));
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 2, anchor);
        level.getChunkAt(anchor);

        // 装配一个 3×1×3 铁块平台作为真实 Sable ServerSubLevel
        List<BlockPos> worldBlocks = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                BlockPos p = anchor.offset(dx, 0, dz);
                level.setBlockAndUpdate(p, Blocks.IRON_BLOCK.defaultBlockState());
                worldBlocks.add(p);
            }
        }
        ServerSubLevel ship = SubLevelAssemblyHelper.assembleBlocks(
            level, anchor, worldBlocks,
            new BoundingBox3i(anchor.offset(-1, 0, -1), anchor.offset(1, 0, 1))
        );
        BlockPos storageCenter = BlockPos.containing(ship.logicalPose().transformPositionInverse(Vec3.atCenterOf(anchor)));
        BlockPos storageEast = storageCenter.east();

        WorldBorder border = level.getWorldBorder();
        double oldCenterX = border.getCenterX();
        double oldCenterZ = border.getCenterZ();
        double oldSize = border.getSize();

        try {
            // 1) 内置 SableSpaceProvider 应自动命中船厂存储区块并映射到世界坐标
            VoxelSpaceProvider.ChunkTransform transform = VoxelSpaceRegistry.resolveChunk(
                level, storageCenter.getX() >> 4, storageCenter.getZ() >> 4
            );
            helper.assertTrue(transform != null && transform != VoxelSpaceProvider.ChunkTransform.IDENTITY,
                "内置 SableSpaceProvider 必须解析活跃子世界变换句柄");
            helper.assertTrue(ship.getUniqueId().equals(VoxelSpaceRegistry.getSpaceKeySafe(transform)),
                "spaceKey 必须为 Sable 子世界 UUID");

            Vec3 mappedWorld = VoxelSpaceRegistry.toWorldSafe(transform, Vec3.atCenterOf(storageCenter));
            helper.assertTrue(mappedWorld.distanceTo(Vec3.atCenterOf(anchor)) < 1.5,
                "存储坐标应映射回世界锚点附近，实际=" + mappedWorld + " 预期≈" + Vec3.atCenterOf(anchor));

            // 2) 验证存储坐标远离世界锚点，且缩小世界边界居中/偏离船体世界位置时 isBlockCarvable 均正确判定
            helper.assertTrue(
                Math.abs(storageCenter.getX() - mappedWorld.x) > 1000.0
                    || Math.abs(storageCenter.getZ() - mappedWorld.z) > 1000.0,
                "测试前置条件：Sable 存储坐标应位于远端地块区，storage=" + storageCenter + " world=" + mappedWorld
            );
            border.setCenter(mappedWorld.x + 500.0, mappedWorld.z);
            border.setSize(64.0);
            helper.assertTrue(!TerrainVoxelDamage.isBlockCarvable(level, storageCenter),
                "船体世界位置位于缩小世界边界之外时应禁止雕刻");

            border.setCenter(mappedWorld.x, mappedWorld.z);
            border.setSize(64.0);
            helper.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, storageCenter),
                "映射后落入世界边界内的 Sable 子世界方块必须允许雕刻");

            // 3) 开启快速恢复配置，雕刻上半层触发 2×2×2 半格碰撞，并在存储坐标系内验证射线穿孔
            VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(
                true, 0.12f, false, 2, 1, 512, 2, 0.20f, false
            ));
            VoxelCarveResult carved = TerrainVoxelDamage.carveSphereInBlock(
                level,
                storageCenter,
                new Vec3(storageCenter.getX() + 0.5, storageCenter.getY() + 1.05, storageCenter.getZ() + 0.5),
                0.85f,
                VoxelCarveProfile.blast(0.2f, 42)
            );
            helper.assertTrue(carved.newlyCarvedVoxels() > 0 && TerrainVoxelDamage.hasDamage(level, storageCenter),
                "Sable 子世界方块应成功记录微体素损伤");

            double maxY = level.getBlockState(storageCenter)
                .getCollisionShape(level, storageCenter, CollisionContext.empty())
                .max(Direction.Axis.Y);
            helper.assertTrue(maxY <= 0.5001, "Sable 子世界受损方块半格碰撞 maxY 应降至 <=0.5，实际=" + maxY);

            // 从存储空间上半层水平射穿被挖空的区域，应不命中 storageCenter
            Vec3 rayStart = new Vec3(storageCenter.getX() - 0.5, storageCenter.getY() + 0.85, storageCenter.getZ() + 0.5);
            Vec3 rayEnd = new Vec3(storageCenter.getX() + 1.5, storageCenter.getY() + 0.85, storageCenter.getZ() + 0.5);
            BlockHitResult hit = level.clip(new ClipContext(rayStart, rayEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, net.minecraft.world.phys.shapes.CollisionContext.empty()));
            helper.assertTrue(hit.getType() == HitResult.Type.MISS || !hit.getBlockPos().equals(storageCenter),
                "存储空间上半层射线应穿透微体素空洞，实际命中=" + hit.getBlockPos());

            // 4) 验证存储区渐进恢复防卡实体检测映射到世界空间
            TerrainVoxelDamage.carveTunnel(
                level,
                new Vec3(storageEast.getX() + 0.5, storageEast.getY() + 0.5, storageEast.getZ() - 0.1),
                new Vec3(storageEast.getX() + 0.5, storageEast.getY() + 0.5, storageEast.getZ() + 1.1),
                0.15f,
                VoxelCarveProfile.CLEAN
            );

            Pig pig = new Pig(EntityType.PIG, level);
            pig.setNoAi(true);
            pig.setNoGravity(true);
            pig.setPos(mappedWorld.x, mappedWorld.y - 0.2, mappedWorld.z);
            level.addFreshEntity(pig);

            boolean[] releasedPig = {false};
            helper.succeedWhen(() -> {
                if (!releasedPig[0]) {
                    Vec3 liveWorld = VoxelSpaceRegistry.toWorldSafe(transform, Vec3.atCenterOf(storageCenter));
                    pig.setPos(liveWorld.x, liveWorld.y - 0.2, liveWorld.z);
                    double curMaxY = level.getBlockState(storageCenter)
                        .getCollisionShape(level, storageCenter, CollisionContext.empty())
                        .max(Direction.Axis.Y);
                    helper.assertTrue(curMaxY <= 0.5001,
                        "世界空间占位实体位于 Sable 船体受损格上时不得升级半格碰撞，实际 maxY=" + curMaxY);
                    if (!TerrainVoxelDamage.hasDamage(level, storageEast)) {
                        pig.discard();
                        releasedPig[0] = true;
                    }
                    helper.assertTrue(false, "等待对照块愈合并移走世界空间占位实体");
                }
                helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, storageCenter),
                    "移除占位实体后 Sable 子世界受损块应完全愈合");
                VoxelDamageSettings.setTestOverride(null);
                border.setCenter(oldCenterX, oldCenterZ);
                border.setSize(oldSize);
            });
        } catch (Throwable t) {
            VoxelDamageSettings.setTestOverride(null);
            border.setCenter(oldCenterX, oldCenterZ);
            border.setSize(oldSize);
            throw t;
        }
    }
}

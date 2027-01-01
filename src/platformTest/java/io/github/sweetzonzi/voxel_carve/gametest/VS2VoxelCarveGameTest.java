package io.github.sweetzonzi.voxel_carve.gametest;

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
import net.minecraft.world.entity.Entity;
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
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.mod.api.ValkyrienSkies;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;

import java.util.Set;

/**
 * 真实 Valkyrien Skies 2 平台联动 GameTest（仅在 {@code -PplatformTest=vs} 车道编译并运行，不打入发布产物）。
 * <p>
 * 验证 VoxelCarve 内置可选 VS2 兼容闭环：
 * <ol>
 *     <li>通过 {@code ShipAssembler.assembleToShip} 组装真实 VS2 船体；</li>
 *     <li>验证 {@code VS2SpaceProvider} 自动注册且正确解析船厂存储区块的 {@code ChunkTransform}、{@code spaceKey} 与 {@code RenderPose}；</li>
 *     <li>验证世界边界校验使用映射后的世界坐标（缩小世界边界至船体世界位置外禁止雕刻、移回后允许雕刻）；</li>
 *     <li>验证船厂区块内微体素雕刻、2×2×2 半格碰撞降采样与局部射线穿孔；</li>
 *     <li>验证渐进恢复的防卡实体检测映射至世界空间（世界空间实体占位延缓半格碰撞升级，移除后愈合）。</li>
 * </ol>
 */
@GameTestHolder(VoxelCarve.MOD_ID)
@PrefixGameTestTemplate(false)
public final class VS2VoxelCarveGameTest {

    private static final String TEMPLATE = "empty_platform";
    private static final String BATCH = "voxelCarveVS2";

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 240)
    public static void vs2ShipSupportsCarvingBorderCollisionRaycastAndMappedRecovery(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos anchor = helper.absolutePos(new BlockPos(2, 6, 2));
        BlockPos eastAnchor = anchor.east();
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 2, anchor);
        level.getChunkAt(anchor);
        level.setBlockAndUpdate(anchor, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(eastAnchor, Blocks.STONE.defaultBlockState());

        ServerShip ship = ShipAssembler.assembleToShip(level, Set.of(anchor, eastAnchor), 1.0);
        helper.assertTrue(ship != null, "未能组装真实 VS2 船体");
        ship.setStatic(true);
        ship.getActiveChunksSet().forEach((cx, cz) -> {
            level.setChunkForced(cx, cz, true);
            level.getChunk(cx, cz);
        });

        Vec3 anchorCenter = Vec3.atCenterOf(anchor);
        Vector3d yardVec = ship.getWorldToShip().transformPosition(
            new Vector3d(anchorCenter.x, anchorCenter.y, anchorCenter.z)
        );
        BlockPos storageCenter = BlockPos.containing(yardVec.x, yardVec.y, yardVec.z);
        Vec3 eastCenter = Vec3.atCenterOf(eastAnchor);
        Vector3d eastYardVec = ship.getWorldToShip().transformPosition(
            new Vector3d(eastCenter.x, eastCenter.y, eastCenter.z)
        );
        BlockPos storageEast = BlockPos.containing(eastYardVec.x, eastYardVec.y, eastYardVec.z);

        ChunkPos storageChunk = new ChunkPos(storageCenter);
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, storageChunk, 2, storageCenter);
        level.getChunk(storageChunk.x, storageChunk.z);
        helper.assertTrue(level.getBlockState(storageCenter).is(Blocks.STONE),
            "VS2 船厂存储坐标处应为组装的石头，实际=" + level.getBlockState(storageCenter));
        helper.assertTrue(ValkyrienSkies.isChunkInShipyard(level, storageChunk.x, storageChunk.z),
            "组装后的船体存储区块应位于 VS2 船厂内");

        WorldBorder border = level.getWorldBorder();
        double oldCenterX = border.getCenterX();
        double oldCenterZ = border.getCenterZ();
        double oldSize = border.getSize();

        try {
            // 1) 验证内置 VS2SpaceProvider 已自动注册并可解析该存储区块
            VoxelSpaceRegistry.ResolvedSpace resolved =
                VoxelSpaceRegistry.resolveChunkWithProvider(level, storageChunk.x, storageChunk.z);
            helper.assertTrue(resolved != null, "内置 VS2SpaceProvider 应自动解析船厂存储区块");
            VoxelSpaceProvider.ChunkTransform transform = resolved.transform();
            Object spaceKey = VoxelSpaceRegistry.getSpaceKeySafe(transform);
            helper.assertTrue(spaceKey != null, "VS2 ChunkTransform 必须提供非空 spaceKey");

            VoxelSpaceProvider.RenderPose pose = new VoxelSpaceProvider.RenderPose();
            helper.assertTrue(
                VoxelSpaceRegistry.fillRenderPoseSafe(resolved.provider(), transform, level, 1.0f, pose),
                "VS2 ChunkTransform 必须可填充有效的 RenderPose"
            );

            Vec3 mappedWorld = VoxelSpaceRegistry.toWorldSafe(transform, Vec3.atCenterOf(storageCenter));
            helper.assertTrue(mappedWorld.distanceTo(anchorCenter) < 2.0,
                "VS2 空间映射应将存储格映射回船体世界位置附近，mapped=" + mappedWorld + " expected=" + anchorCenter);
            helper.assertTrue(
                Math.hypot(storageCenter.getX() - mappedWorld.x, storageCenter.getZ() - mappedWorld.z) > 1000.0,
                "测试前置条件：VS2 船厂存储坐标应位于远端船厂区，storage=" + storageCenter + " world=" + mappedWorld
            );

            // 2) 验证世界边界映射：边界移离船体世界位置时禁止雕刻，移回船体世界位置时允许雕刻
            border.setCenter(mappedWorld.x + 500.0, mappedWorld.z);
            border.setSize(64.0);
            helper.assertTrue(!TerrainVoxelDamage.isBlockCarvable(level, storageCenter),
                "船体世界位置位于缩小世界边界之外时应禁止雕刻");

            border.setCenter(mappedWorld.x, mappedWorld.z);
            border.setSize(64.0);
            helper.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, storageCenter),
                "映射后落入世界边界内的 VS2 船体方块必须允许雕刻");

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
                "VS2 船体方块应成功记录微体素损伤");

            double maxY = level.getBlockState(storageCenter)
                .getCollisionShape(level, storageCenter, CollisionContext.empty())
                .max(Direction.Axis.Y);
            helper.assertTrue(maxY <= 0.5001, "VS2 船体受损方块半格碰撞 maxY 应降至 <=0.5，实际=" + maxY);

            Vec3 rayStart = new Vec3(storageCenter.getX() - 0.5, storageCenter.getY() + 0.85, storageCenter.getZ() + 0.5);
            Vec3 rayEnd = new Vec3(storageCenter.getX() + 1.5, storageCenter.getY() + 0.85, storageCenter.getZ() + 0.5);
            BlockHitResult hit = level.clip(new ClipContext(
                rayStart, rayEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, (Entity) null
            ));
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
                        "世界空间占位实体位于 VS2 船体受损格上时不得升级半格碰撞，实际 maxY=" + curMaxY);
                    if (!TerrainVoxelDamage.hasDamage(level, storageEast)) {
                        pig.discard();
                        releasedPig[0] = true;
                    }
                    helper.assertTrue(false, "等待对照块愈合并移走世界空间占位实体");
                }
                helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, storageCenter),
                    "移除占位实体后 VS2 船体受损块应完全愈合");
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

package io.github.sweetzonzi.voxel_carve.gametest;

import dev.ryanhcode.sable.api.SubLevelAssemblyHelper;
import dev.ryanhcode.sable.api.sublevel.ServerSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.BoundingBox3i;
import dev.ryanhcode.sable.companion.math.BoundingBox3ic;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveResult;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpace;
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

    @GameTest(template = TEMPLATE, batch = "voxelCarveSableSplit", timeoutTicks = 160)
    public static void sableAssemblyAndSplitTransferVoxelDamageAndClearOldSlots(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos anchor = helper.absolutePos(new BlockPos(2, 2, 2));
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 2, anchor);
        level.getChunkAt(anchor);

        // 1) 在主世界先搭一座 5×1×1 铁块桥，并在两端提前雕刻上半层（触发 2×2×2 半格碰撞）
        List<BlockPos> worldBlocks = new ArrayList<>();
        for (int dx = -2; dx <= 2; dx++) {
            BlockPos p = anchor.offset(dx, 0, 0);
            level.setBlockAndUpdate(p, Blocks.IRON_BLOCK.defaultBlockState());
            worldBlocks.add(p);
        }
        BlockPos worldWest = anchor.offset(-2, 0, 0);
        BlockPos worldEast = anchor.offset(2, 0, 0);
        VoxelCarveProfile profile = VoxelCarveProfile.blast(0.0f, 17);
        VoxelCarveResult westRes = TerrainVoxelDamage.carveSphereInBlock(
            level, worldWest, new Vec3(worldWest.getX() + 0.5, worldWest.getY() + 1.05, worldWest.getZ() + 0.5),
            0.85f, profile
        );
        VoxelCarveResult eastRes = TerrainVoxelDamage.carveSphereInBlock(
            level, worldEast, new Vec3(worldEast.getX() + 0.5, worldEast.getY() + 1.05, worldEast.getZ() + 0.5),
            0.85f, profile
        );
        helper.assertTrue(westRes.newlyCarvedVoxels() > 1500 && eastRes.newlyCarvedVoxels() > 1500,
            "装配前两端方块应成功雕刻上半层");
        float expectedRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, worldWest);

        // 2) 装配为 Sable ServerSubLevel：验证主世界幽灵损伤被清理，且两端微体素损伤与半格碰撞迁移至船体存储坐标
        ServerSubLevel ship = SubLevelAssemblyHelper.assembleBlocks(
            level, anchor, worldBlocks,
            new BoundingBox3i(anchor.offset(-2, 0, 0), anchor.offset(2, 0, 0))
        );
        helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, worldWest) && !TerrainVoxelDamage.hasDamage(level, worldEast),
            "装配搬迁后主世界旧坐标不应残留幽灵微体素损伤");

        BlockPos storageCenter = BlockPos.containing(ship.logicalPose().transformPositionInverse(Vec3.atCenterOf(anchor)));
        BlockPos storageWest = storageCenter.west(2);
        BlockPos storageEast = storageCenter.east(2);
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, storageWest) && TerrainVoxelDamage.hasDamage(level, storageEast),
            "装配后的 Sable 船体两端应保留微体素损伤");
        helper.assertTrue(Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, storageWest) - expectedRatio) < 1e-4f,
            "装配迁移后剩余实心占比应与原块一致");
        double assembledMaxY = level.getBlockState(storageEast)
            .getCollisionShape(level, storageEast, CollisionContext.empty())
            .max(Direction.Axis.Y);
        helper.assertTrue(assembledMaxY <= 0.5001,
            "装配迁移后受损块半格碰撞应保持 <=0.5，实际=" + assembledMaxY);

        // 3) 等 2 tick 让 Sable 初始连通热力图建完后，再拆除中段连接块触发自动断裂分裂为两个独立 SubLevel
        java.util.Set<java.util.UUID> existingIds = new java.util.HashSet<>();
        for (ServerSubLevel sub : SubLevelContainer.getContainer(level).getAllSubLevels()) {
            existingIds.add(sub.getUniqueId());
        }
        helper.runAfterDelay(2, () -> level.removeBlock(storageCenter, false));

        helper.succeedWhen(() -> {
            ServerSubLevelContainer container = SubLevelContainer.getContainer(level);
            ServerSubLevel splitChild = null;
            for (ServerSubLevel sub : container.getAllSubLevels()) {
                if (!existingIds.contains(sub.getUniqueId())) {
                    splitChild = sub;
                    break;
                }
            }
            helper.assertTrue(splitChild != null, "等待 Sable 连通热力图完成断裂分裂并生成子 SubLevel");

            // 确认旧船体保留了一端、搬空了另一端，且被搬空的旧槽位无幽灵微体素损伤
            boolean westKept = !level.getBlockState(storageWest).isAir();
            boolean eastKept = !level.getBlockState(storageEast).isAir();
            helper.assertTrue(westKept ^ eastKept,
                "断裂后原船体应仅保留一端，westKept=" + westKept + " eastKept=" + eastKept);
            BlockPos retainedOldPos = westKept ? storageWest : storageEast;
            BlockPos vacatedOldPos = westKept ? storageEast : storageWest;
            helper.assertTrue(TerrainVoxelDamage.hasDamage(level, retainedOldPos),
                "原船体保留端应继续持有微体素损伤");
            helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, vacatedOldPos),
                "被分裂搬走的旧坐标不应残留幽灵微体素损伤");

            // 在新分裂出的 SubLevel 存储包围盒内找到搬迁过去的受损端点，验证损伤与半格碰撞完整迁移
            BoundingBox3ic childBounds = splitChild.getPlot().getBoundingBox();
            int damagedOnChild = 0;
            for (int x = childBounds.minX(); x <= childBounds.maxX(); x++) {
                for (int y = childBounds.minY(); y <= childBounds.maxY(); y++) {
                    for (int z = childBounds.minZ(); z <= childBounds.maxZ(); z++) {
                        BlockPos bp = new BlockPos(x, y, z);
                        if (TerrainVoxelDamage.hasDamage(level, bp)) {
                            damagedOnChild++;
                            float childRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, bp);
                            helper.assertTrue(Math.abs(childRatio - expectedRatio) < 1e-4f,
                                "新分裂 SubLevel 上迁移的微体素占比应与原块一致，实际=" + childRatio + " 预期=" + expectedRatio);
                            double childMaxY = level.getBlockState(bp)
                                .getCollisionShape(level, bp, CollisionContext.empty())
                                .max(Direction.Axis.Y);
                            helper.assertTrue(childMaxY <= 0.5001,
                                "新分裂 SubLevel 上受损块半格碰撞应保持 <=0.5，实际=" + childMaxY);
                        }
                    }
                }
            }
            helper.assertTrue(damagedOnChild == 1,
                "新分裂出的 SubLevel 应精确迁移 1 个受损端点，实际=" + damagedOnChild);
        });
    }

    /**
     * 验证结构内细孔和相邻实心材料的世界射线命中（服务端主线程）。
     * @param helper 游戏测试上下文
     */
    @GameTest(template = TEMPLATE, batch = "voxelCarveSpaceRay", timeoutTicks = 100)
    public static void sableWorldRayThroughTunnelHitsRearBlock(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos anchor = helper.absolutePos(new BlockPos(2, 4, 2));
        BlockPos rear = anchor.south();
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 2, anchor);
        level.setBlockAndUpdate(anchor, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(rear, Blocks.STONE.defaultBlockState());
        ServerSubLevel ship = SubLevelAssemblyHelper.assembleBlocks(level, anchor, List.of(anchor, rear),
            new BoundingBox3i(anchor, rear));
        BlockPos storage = BlockPos.containing(ship.logicalPose().transformPositionInverse(Vec3.atCenterOf(anchor)));
        helper.succeedWhen(() -> {
            VoxelSpace space = VoxelSpace.at(level, storage);
            helper.assertTrue(space != null && space.owns(level, storage), "活动空间必须能解析存储方块");
            Vec3 tunnel = Vec3.atCenterOf(storage);
            Vec3 start = space.toWorld(tunnel.add(0, 0, -1.0));
            Vec3 end = space.toWorld(tunnel.add(0, 0, 2.0));
            BlockHitResult limit = BlockHitResult.miss(end, Direction.NORTH, BlockPos.containing(end));
            if (!TerrainVoxelDamage.hasDamage(level, storage)) {
                BlockHitResult first = VoxelSpace.clipBefore(level, start, limit, state -> false);
                helper.assertTrue(first.getType() == HitResult.Type.BLOCK && first.getBlockPos().equals(storage),
                    "首次世界射线必须命中前板");
                BlockHitResult closer = new BlockHitResult(start.lerp(end, 0.05), Direction.NORTH, anchor, false);
                helper.assertTrue(VoxelSpace.clipBefore(level, start, closer, state -> false) == closer,
                    "更近的地形碰撞必须优先于结构");
                TerrainVoxelDamage.carveTunnel(level, tunnel.add(0, 0, -0.6), tunnel.add(0, 0, 0.6),
                    0.15f, VoxelCarveProfile.CLEAN);
            }
            BlockHitResult second = VoxelSpace.clipBefore(level, start, limit, state -> false);
            helper.assertTrue(second.getType() == HitResult.Type.BLOCK && second.getBlockPos().equals(storage.south()),
                "世界射线必须穿过细孔并命中后板");
            Vec3 offset = space.toWorldVector(new Vec3(0.36, 0, 0));
            Vec3 sideEnd = end.add(offset);
            BlockHitResult sideLimit = BlockHitResult.miss(sideEnd, Direction.NORTH, BlockPos.containing(sideEnd));
            BlockHitResult side = VoxelSpace.clipBefore(level, start.add(offset), sideLimit, state -> false);
            helper.assertTrue(side.getType() == HitResult.Type.BLOCK && side.getBlockPos().equals(storage),
                "同一方块的孔旁实体材料必须拦截世界射线");
            helper.assertTrue(VoxelSpace.clipBefore(level, start.add(offset), sideLimit, state -> true) == sideLimit,
                "射线必须保留调用方指定的方块过滤规则");
        });
    }
}

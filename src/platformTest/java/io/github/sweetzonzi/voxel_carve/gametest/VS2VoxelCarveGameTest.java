package io.github.sweetzonzi.voxel_carve.gametest;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveResult;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpace;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.core.BlockVoxelDamage;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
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
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import org.joml.Vector3d;
import org.valkyrienskies.core.api.ships.ServerShip;
import org.valkyrienskies.mod.api.ValkyrienSkies;
import org.valkyrienskies.mod.common.VSGameUtilsKt;
import org.valkyrienskies.mod.common.ValkyrienSkiesMod;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;
import org.valkyrienskies.mod.common.config.VSGameConfig;
import org.valkyrienskies.mod.util.RelocationUtilKt;

import java.util.HashSet;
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

            // 边界校验完成后立即还原世界边界，避免影响后续或其他测试
            border.setCenter(oldCenterX, oldCenterZ);
            border.setSize(oldSize);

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

    /**
     * 验证 VS2 批量组装（{@code ShipAssembler.assembleToShip}）与船体自动断裂拆分（{@code SplitHandler}）
     * 均可将微体素损伤与 2×2×2 半格碰撞完整迁移至目标船体并彻底清理源侧残留。
     */
    @GameTest(template = TEMPLATE, batch = "voxelCarveVS2Transfer", timeoutTicks = 240)
    public static void vs2AssemblyAndSplitTransferVoxelDamageAndClearOldSlots(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        int oldGraceTimer = VSGameConfig.SERVER.getDefaultSplitGraceTimer();
        VSGameConfig.SERVER.setDefaultSplitGraceTimer(1);
        VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(
            true, 0.12f, false, 0, 20, 512, 2, 0.20f, false
        ));

        try {
            // 西侧 2 格（westCarved=BRICKS + westSupport=STONE），中间桥 1 格（mid=STONE），
            // 东侧 3 格（eastAnchor=STONE + eastSupport=STONE + eastCarved=COBBLESTONE）：
            // 两侧均 >= 2 格（非孤立单块），拆桥后较小连通分量（西侧 2 格）稳定分裂为新 ServerShip，东侧 3 格留在原船。
            BlockPos west = helper.absolutePos(new BlockPos(1, 7, 2));
            BlockPos westSupport = west.above();
            BlockPos mid = west.east();
            BlockPos eastAnchor = mid.east();
            BlockPos eastSupport = eastAnchor.above();
            BlockPos eastCarved = eastAnchor.east();

            level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(west), 2, west);
            level.getChunkAt(west);
            level.setBlockAndUpdate(west, Blocks.BRICKS.defaultBlockState());
            level.setBlockAndUpdate(westSupport, Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(mid, Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(eastAnchor, Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(eastSupport, Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(eastCarved, Blocks.COBBLESTONE.defaultBlockState());

            // 1) 组装前在主世界先雕刻 west（触发上半层 2×2×2 半格碰撞）与 eastCarved
            VoxelCarveResult westCarve = TerrainVoxelDamage.carveSphereInBlock(
                level,
                west,
                new Vec3(west.getX() + 0.5, west.getY() + 1.05, west.getZ() + 0.5),
                0.85f,
                VoxelCarveProfile.blast(0.15f, 101)
            );
            VoxelCarveResult eastCarve = TerrainVoxelDamage.carveSphereInBlock(
                level,
                eastCarved,
                new Vec3(eastCarved.getX() + 0.2, eastCarved.getY() + 0.5, eastCarved.getZ() + 0.2),
                0.35f,
                VoxelCarveProfile.CLEAN
            );
            helper.assertTrue(westCarve.newlyCarvedVoxels() > 0 && eastCarve.newlyCarvedVoxels() > 0,
                "组装前主世界目标块应成功记录微体素损伤");
            float expectedWestRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, west);
            float expectedEastRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, eastCarved);
            double preAssembleWestMaxY = level.getBlockState(west)
                .getCollisionShape(level, west, CollisionContext.empty())
                .max(Direction.Axis.Y);
            helper.assertTrue(preAssembleWestMaxY <= 0.5001,
                "组装前 west 半格碰撞 maxY 应 <= 0.5，实际=" + preAssembleWestMaxY);

            Set<Long> preExistingShipIds = new HashSet<>();
            for (ServerShip s : VSGameUtilsKt.getShipObjectWorld(level).getAllShips()) {
                preExistingShipIds.add(s.getId());
            }

            // 2) 组装为真实 VS2 船体（6 格：西 2 + 桥 1 + 东 3）
            ServerShip ship = ShipAssembler.assembleToShip(
                level, Set.of(west, westSupport, mid, eastAnchor, eastSupport, eastCarved), 1.0
            );
            helper.assertTrue(ship != null, "未能组装用于拆分验证的 VS2 船体");
            ship.setStatic(true);
            ship.getActiveChunksSet().forEach((cx, cz) -> {
                level.setChunkForced(cx, cz, true);
                level.getChunk(cx, cz);
            });
            preExistingShipIds.add(ship.getId());

            BlockPos shipWest = toShipBlockPos(ship, west);
            BlockPos shipMid = toShipBlockPos(ship, mid);
            BlockPos shipEastCarved = toShipBlockPos(ship, eastCarved);

            // 状态机：0=等组装粘贴完成 → 1=拆桥并等分裂新船 → 2=等分裂船粘贴完成并校验
            int[] phase = {0};
            int[] ticksSinceBreak = {0};
            ServerShip[] splitShipRef = {null};
            BlockPos[] splitWestRef = {null};

            helper.succeedWhen(() -> {
                if (phase[0] == 0) {
                    if (!TerrainVoxelDamage.hasDamage(level, shipWest)
                        || !TerrainVoxelDamage.hasDamage(level, shipEastCarved)) {
                        helper.assertTrue(false, "等待 VSAssemblyEvents.onPasteAfterBlocksAreLoaded 迁移组装损伤");
                    }
                    helper.assertTrue(level.getBlockState(west).isAir() && !TerrainVoxelDamage.hasDamage(level, west),
                        "主世界原 west 位置应为空且无幽灵损伤");
                    helper.assertTrue(level.getBlockState(eastCarved).isAir() && !TerrainVoxelDamage.hasDamage(level, eastCarved),
                        "主世界原 eastCarved 位置应为空且无幽灵损伤");
                    float shipWestRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, shipWest);
                    float shipEastRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, shipEastCarved);
                    helper.assertTrue(Math.abs(shipWestRatio - expectedWestRatio) < 0.002f,
                        "组装后船体 shipWest 剩余实心比应一致，expected=" + expectedWestRatio + " actual=" + shipWestRatio);
                    helper.assertTrue(Math.abs(shipEastRatio - expectedEastRatio) < 0.002f,
                        "组装后船体 shipEastCarved 剩余实心比应一致，expected=" + expectedEastRatio + " actual=" + shipEastRatio);
                    double shipWestMaxY = level.getBlockState(shipWest)
                        .getCollisionShape(level, shipWest, CollisionContext.empty())
                        .max(Direction.Axis.Y);
                    helper.assertTrue(shipWestMaxY <= 0.5001,
                        "组装后船体 shipWest 2×2×2 半格碰撞应保持 <= 0.5，实际=" + shipWestMaxY);

                    // 拆除中间桥接块：左侧 2 格为较小连通分量，右侧 3 格保留在原船体
                    level.removeBlock(shipMid, false);
                    phase[0] = 1;
                    helper.assertTrue(false, "已拆除中间桥接块，等待 VS2 SplitHandler 拆分船体");
                }

                if (phase[0] == 1) {
                    ticksSinceBreak[0]++;
                    if ((ticksSinceBreak[0] == 5 || ticksSinceBreak[0] == 20) && ValkyrienSkiesMod.splitHandler != null) {
                        ValkyrienSkiesMod.splitHandler.split(level, ship.getId(), newShip -> {
                            if (newShip != null) {
                                splitShipRef[0] = newShip;
                            }
                        });
                    }
                    if (splitShipRef[0] == null) {
                        for (ServerShip candidate : VSGameUtilsKt.getShipObjectWorld(level).getAllShips()) {
                            if (!preExistingShipIds.contains(candidate.getId())) {
                                splitShipRef[0] = candidate;
                                break;
                            }
                        }
                    }
                    if (splitShipRef[0] == null) {
                        String dimId = VSGameUtilsKt.getDimensionId(level);
                        var comps = VSGameUtilsKt.getShipObjectWorld(level)
                            .getAllSolidComponentsFromClaim(dimId, ship.getChunkClaim());
                        helper.assertTrue(false, "等待 VS2 船体断裂产生新 ServerShip (ticks=" + ticksSinceBreak[0]
                            + ", components=" + comps + ")");
                    }
                    ServerShip splitShip = splitShipRef[0];
                    splitShip.setStatic(true);
                    splitShip.getActiveChunksSet().forEach((cx, cz) -> {
                        level.setChunkForced(cx, cz, true);
                        level.getChunk(cx, cz);
                    });

                    BlockPos foundBricks = findBlockInShip(level, splitShip, Blocks.BRICKS);
                    if (foundBricks == null) {
                        helper.assertTrue(false, "等待断裂产生的新船体加载迁移后的砖块");
                    }
                    splitWestRef[0] = foundBricks;
                    phase[0] = 2;
                }

                BlockPos splitWest = splitWestRef[0];
                if (!TerrainVoxelDamage.hasDamage(level, splitWest)) {
                    helper.assertTrue(false, "等待断裂产生的新船体收到迁移后的微体素损伤");
                }

                // 3) 校验分裂结果：原船体腾空槽位零幽灵损伤、原船体东侧保留损伤、新船体西侧完整保留损伤与半格碰撞
                helper.assertTrue(level.getBlockState(shipWest).isAir() && !TerrainVoxelDamage.hasDamage(level, shipWest),
                    "断裂腾空的原船体 shipWest 槽位应为空气且无幽灵损伤");
                float remainedEastRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, shipEastCarved);
                helper.assertTrue(Math.abs(remainedEastRatio - expectedEastRatio) < 0.002f,
                    "保留在原船体上的 shipEastCarved 损伤不应丢失，expected=" + expectedEastRatio + " actual=" + remainedEastRatio);

                float splitWestRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, splitWest);
                helper.assertTrue(Math.abs(splitWestRatio - expectedWestRatio) < 0.002f,
                    "断裂至新船体的 splitWest 剩余实心比应一致，expected=" + expectedWestRatio + " actual=" + splitWestRatio);
                double splitWestMaxY = level.getBlockState(splitWest)
                    .getCollisionShape(level, splitWest, CollisionContext.empty())
                    .max(Direction.Axis.Y);
                helper.assertTrue(splitWestMaxY <= 0.5001,
                    "断裂至新船体的 splitWest 2×2×2 半格碰撞应保持 <= 0.5，实际=" + splitWestMaxY);

                VoxelDamageSettings.setTestOverride(null);
                VSGameConfig.SERVER.setDefaultSplitGraceTimer(oldGraceTimer);
            });
        } catch (Throwable t) {
            VoxelDamageSettings.setTestOverride(null);
            VSGameConfig.SERVER.setDefaultSplitGraceTimer(oldGraceTimer);
            throw t;
        }
    }

    /**
     * 验证 {@code RelocationUtilKt.relocateBlock}（直接操作 {@code LevelChunk#setBlockState} 的单格搬运/拆解路径）
     * 通过可选 Mixin 清理源格幽灵损伤，并按 {@link Rotation#CLOCKWISE_90} 精确旋转 16×16×16 微体素空洞至目标格。
     */
    @GameTest(template = TEMPLATE, batch = "voxelCarveVS2Relocate", timeoutTicks = 80)
    public static void vs2RelocateBlockTransfersRotatedDamageAndClearsSource(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(
            true, 0.12f, false, 0, 20, 512, 2, 0.20f, false
        ));

        try {
            BlockPos src = helper.absolutePos(new BlockPos(1, 6, 1));
            BlockPos dst = helper.absolutePos(new BlockPos(3, 6, 3));
            level.setBlockAndUpdate(src, Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(dst, Blocks.AIR.defaultBlockState());

            // 仅雕刻西北角局部 (lx≈2, ly≈8, lz≈2)
            VoxelCarveResult carve = TerrainVoxelDamage.carveSphereInBlock(
                level,
                src,
                new Vec3(src.getX() + 2.5 / 16.0, src.getY() + 8.5 / 16.0, src.getZ() + 2.5 / 16.0),
                0.20f,
                VoxelCarveProfile.CLEAN
            );
            helper.assertTrue(carve.newlyCarvedVoxels() > 0, "源方块应成功雕刻出西北角空洞");

            LevelVoxelDamageManager mgr = LevelVoxelDamageManager.get(level);
            BlockVoxelDamage srcDamage = mgr.getDamage(src);
            helper.assertTrue(srcDamage != null
                    && VoxelBitMath.isBitSet(srcDamage.carvedMask, 2, 8, 2)
                    && !VoxelBitMath.isBitSet(srcDamage.carvedMask, 13, 8, 2),
                "迁移前源格应满足 (2,8,2) 已挖空且 (13,8,2) 仍为实心");
            float expectedRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, src);

            LevelChunk srcChunk = level.getChunkAt(src);
            LevelChunk dstChunk = level.getChunkAt(dst);
            RelocationUtilKt.relocateBlock(srcChunk, src, dstChunk, dst, true, null, Rotation.CLOCKWISE_90);

            helper.assertTrue(level.getBlockState(src).isAir() && !TerrainVoxelDamage.hasDamage(level, src),
                "relocateBlock 后源坐标应为空且不得残留幽灵损伤");
            helper.assertTrue(level.getBlockState(dst).is(Blocks.STONE) && TerrainVoxelDamage.hasDamage(level, dst),
                "relocateBlock 后目标坐标应为石头且继承微体素损伤");

            float dstRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, dst);
            helper.assertTrue(Math.abs(dstRatio - expectedRatio) < 0.002f,
                "relocateBlock 后目标格剩余实心比应一致，expected=" + expectedRatio + " actual=" + dstRatio);

            // CLOCKWISE_90: (lx=2, lz=2) -> (rx=15-2=13, rz=2)
            BlockVoxelDamage dstDamage = mgr.getDamage(dst);
            helper.assertTrue(dstDamage != null
                    && VoxelBitMath.isBitSet(dstDamage.carvedMask, 13, 8, 2)
                    && !VoxelBitMath.isBitSet(dstDamage.carvedMask, 2, 8, 2),
                "CLOCKWISE_90 旋转后空洞应落于东北角 (13,8,2) 且西北角 (2,8,2) 恢复实心");

            helper.succeed();
        } finally {
            VoxelDamageSettings.setTestOverride(null);
        }
    }

    private static BlockPos toShipBlockPos(ServerShip ship, BlockPos worldPos) {
        Vec3 center = Vec3.atCenterOf(worldPos);
        Vector3d yard = ship.getWorldToShip().transformPosition(new Vector3d(center.x, center.y, center.z));
        return BlockPos.containing(yard.x, yard.y, yard.z);
    }

    private static BlockPos findBlockInShip(ServerLevel level, ServerShip ship, net.minecraft.world.level.block.Block target) {
        var box = ship.getShipAABB();
        if (box == null) return null;
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        for (int y = box.minY() - 1; y <= box.maxY() + 1; y++) {
            for (int z = box.minZ() - 1; z <= box.maxZ() + 1; z++) {
                for (int x = box.minX() - 1; x <= box.maxX() + 1; x++) {
                    cursor.set(x, y, z);
                    if (level.getBlockState(cursor).is(target)) {
                        return cursor.immutable();
                    }
                }
            }
        }
        return null;
    }

    /**
     * 验证结构内细孔和相邻实心材料的世界射线命中（服务端主线程）。
     * @param helper 游戏测试上下文
     */
    @GameTest(template = TEMPLATE, batch = "voxelCarveSpaceRay", timeoutTicks = 100)
    public static void vs2WorldRayThroughTunnelHitsRearBlock(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos anchor = helper.absolutePos(new BlockPos(2, 4, 2));
        BlockPos rear = anchor.south();
        level.getChunkSource().addRegionTicket(TicketType.PORTAL, new ChunkPos(anchor), 2, anchor);
        level.setBlockAndUpdate(anchor, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(rear, Blocks.STONE.defaultBlockState());
        ServerShip ship = ShipAssembler.assembleToShip(level, Set.of(anchor, rear), 1.0);
        helper.assertTrue(ship != null, "必须成功组装双层靶板");
        ship.setStatic(true);
        ship.getActiveChunksSet().forEach((cx, cz) -> {
            level.setChunkForced(cx, cz, true);
            level.getChunk(cx, cz);
        });
        BlockPos storage = toShipBlockPos(ship, anchor);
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

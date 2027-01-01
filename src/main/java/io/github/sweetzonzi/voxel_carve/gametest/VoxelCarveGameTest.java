package io.github.sweetzonzi.voxel_carve.gametest;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveResult;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelMath;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.api.VoxelTread;
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveCollector;
import io.github.sweetzonzi.voxel_carve.api.async.VoxelCarveOpMeta;
import io.github.sweetzonzi.voxel_carve.api.async.VoxelDamageListener;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.PistonDamageCarrier;
import io.github.sweetzonzi.voxel_carve.core.SurfacePatch;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.animal.Pig;
import net.minecraft.world.entity.projectile.Arrow;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GrassBlock;
import net.minecraft.world.level.block.piston.PistonBaseBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * VoxelCarve 1.20.1 Forge 真服务端 GameTest：
 * 1. 2×2×2 半格降采样碰撞、防窒息、防第一人称黑屏与光照传播；
 * 2. 原版射线、直调 clipWithInteractionOverride 与慢速箭矢穿孔；
 * 3. 跨线程 VoxelCarveCollector（粗粒度原语 + 预计算掩码）与 VoxelDamageListener 脏区订阅闭环。
 */
@GameTestHolder(VoxelCarve.MOD_ID)
@PrefixGameTestTemplate(false)
public final class VoxelCarveGameTest {

    private static final String TEMPLATE = "empty_platform";
    private static final String BATCH = "voxelCarve";

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void treadStampsOnlyAuthorizedMudAndSlidingFillsTheGaps(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);
        var pos = helper.absolutePos(new BlockPos(1, 2, 2));
        var mud = Blocks.MUD.defaultBlockState();
        for (int i = 0; i < 4; i++) {
            level.setBlockAndUpdate(pos.east(i).below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(pos.east(i), mud);
        }
        var targets = java.util.Map.of(pos, mud, pos.east(2), Blocks.DIRT.defaultBlockState(), pos.east(3), mud);
        Vec3 a = pos.getCenter().add(-.5, .375, 0), b = a.add(4, 0, 0);
        var tread = VoxelTread.of(.1875, 0);
        var profile = VoxelCarveProfile.rough(.75f, 0).withScorch(4f / 15)
            .withImpactEffects(VoxelCarveProfile.ImpactEffects.NONE);
        var manager = LevelVoxelDamageManager.get(level);
        var hits = new int[2];
        VoxelDamageListener listener = new VoxelDamageListener() {
            @Override public void onServerSectionDamageChanged(ServerLevel l, SectionPos sec) { hits[0]++; }
            @Override public void onServerSectionCollisionChanged(ServerLevel l, SectionPos sec) { hits[1]++; }
        };
        VoxelCarveCollector.registerListener(listener);
        try {
            helper.assertTrue(!TerrainVoxelDamage.carveTreadStroke(level, a, a, .625f, .0625f, targets, profile, tread)
                .hasCarved(), "A stopped tread must not create a point pit");
            var result = TerrainVoxelDamage.carveTreadStroke(level, a, b, .625f, .0625f, targets, profile, tread);
            helper.assertTrue(result.affectedBlocks() == 2 && hits[0] == 2 && hits[1] == 0,
                "Treads should dirty only the two authorized blocks and keep half collisions");
            helper.assertTrue(!manager.hasDamage(pos.east()) && !manager.hasDamage(pos.east(2)),
                "Unexpected damage on unlisted or stale targets");
            var damage = manager.getDamage(pos);
            helper.assertTrue(damage != null && damage.scorchLevel == 4, "Missing compressed soil tint");
            for (int x = 0; x < 16; x++) {
                helper.assertTrue(VoxelMath.isBitSet(damage.carvedMask, VoxelMath.voxelIndex(x, 13, 8)) == (x % 3 != 1),
                    "Wrong plate or ridge on the mud surface at x=" + x);
            }
            helper.assertTrue(!TerrainVoxelDamage.carveTreadStroke(level, b, a, .625f, .0625f, targets,
                profile.withScorch(1), tread.advance(a, b).reversed()).hasCarved() && hits[0] == 2 && damage.scorchLevel == 4,
                "Retracing a print must not refresh or darken it");
            var slide = TerrainVoxelDamage.carveSurfaceStroke(level, a, b, .625f, .125f, targets, profile);
            helper.assertTrue(slide.affectedBlocks() == 2 && hits[1] == 0, "Sliding should deepen only the same mud blocks");
            for (int x = 0; x < 16; x++) {
                helper.assertTrue(VoxelMath.isBitSet(manager.getDamage(pos).carvedMask, VoxelMath.voxelIndex(x, 12, 8)),
                    "Sliding did not erase the ridge at x=" + x);
            }
        } finally {
            VoxelCarveCollector.unregisterListener(listener);
        }
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void patchRespectsSurfaceProfileAndAuthorizedTargets(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        var dirt = Blocks.DIRT.defaultBlockState();
        var manager = LevelVoxelDamageManager.get(level);
        for (var style : VoxelSurfaceStyle.values()) {
            clearArea(helper);
            BlockPos pos = helper.absolutePos(new BlockPos(1, 2, 1 + style.id()));
            for (int i = 0; i < 3; i++) {
                level.setBlockAndUpdate(pos.east(i).below(), Blocks.STONE.defaultBlockState());
                level.setBlockAndUpdate(pos.east(i), dirt);
            }
            var profile = VoxelCarveProfile.rough(.8f, 37).withScorch(.6f).withHeat(.4f)
                .withSurface(style).withImpactEffects(VoxelCarveProfile.ImpactEffects.NONE);
            var a = Vec3.atLowerCornerOf(pos.above());
            var points = List.of(a, a.add(3, 0, .125), a.add(3, 0, .875), a.add(.125, 0, 1));
            var targets = java.util.Map.of(pos, dirt, pos.east(2), Blocks.GRASS_BLOCK.defaultBlockState());
            var result = TerrainVoxelDamage.carveSurfacePatch(level, points, .125f, targets, profile);
            var expected = SurfacePatch.of(points, .125f).delta(pos, VoxelMath.FULL_BLOCK_MASK, null, profile);
            // 世界噪声可在外沿留下只受下方支撑的孤立顶格。按本台面东侧和底部的完整邻块计算修剪。
            var prune = VoxelMath.computeFloatingPruneDelta(VoxelMath.FULL_BLOCK_MASK, expected,
                dir -> dir == 1 || dir == 2 ? VoxelMath.FULL_BLOCK_MASK : null);
            if (prune != null) for (int i = 0; i < expected.length; i++) expected[i] |= prune[i];
            var damage = manager.getDamage(pos);
            helper.assertTrue(result.affectedBlocks() == 1 && damage != null,
                "Missing patch at " + pos + " for " + style + ": " + result);
            helper.assertTrue(damage.scorchLevel == 9, "Patch scorch " + damage.scorchLevel + " for " + style);
            helper.assertTrue(java.util.Arrays.equals(expected, damage.carvedMask)
                && java.util.Arrays.stream(expected).map(Long::bitCount).sum() == result.newlyCarvedVoxels(),
                "Patch mask or carved count mismatch at " + pos + " for " + style);
            helper.assertTrue(!manager.hasDamage(pos.east()) && !manager.hasDamage(pos.east(2)), "Unauthorized patch");
            var reversed = new java.util.ArrayList<>(points);
            java.util.Collections.reverse(reversed);
            helper.assertTrue(!TerrainVoxelDamage.carveSurfacePatch(level, reversed, .125f, targets, profile)
                .hasCarved(), "Retracing a patch must not deepen it");
        }
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void profiledStrokesPreserveTargetsAndStrongerScorch(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        var manager = LevelVoxelDamageManager.get(level);
        for (var style : VoxelSurfaceStyle.values()) {
            BlockPos pos = helper.absolutePos(new BlockPos(1, 2, 1 + style.id()));
            level.setBlockAndUpdate(pos, dirt);
            level.setBlockAndUpdate(pos.east(), Blocks.STONE.defaultBlockState());
            var profile = VoxelCarveProfile.rough(.75f, 0).withScorch(4f / 15)
                .withSurface(style).withImpactEffects(VoxelCarveProfile.ImpactEffects.NONE);
            var targets = java.util.Map.of(pos, dirt);
            Vec3 start = pos.getCenter().add(-.5, .5, 0), end = start.add(2, 0, 0);
            var stroke = VoxelCarveMath.surfaceStroke(start, end, .75f, .125f);
            long[] expected = VoxelCarveMath.computeSurfaceDelta(pos, VoxelMath.FULL_BLOCK_MASK, null, stroke, profile);
            var result = TerrainVoxelDamage.carveSurfaceStroke(level, start, end, .75f, .125f, targets, profile);
            var damage = manager.getDamage(pos);
            helper.assertTrue(result.affectedBlocks() == 1 && damage != null && damage.scorchLevel == 4
                && java.util.Arrays.equals(expected, damage.carvedMask), "Stroke profile lost " + style);
            helper.assertTrue(!manager.hasDamage(pos.east()), "Stroke escaped target map");
            helper.assertTrue(!TerrainVoxelDamage.carveSurfaceStroke(level, end, start, .75f, .125f, targets, profile)
                .hasCarved(), "Reversing a stroke changed its geometry");
            TerrainVoxelDamage.carveSphereInBlock(level, pos, pos.getCenter(), .1f, VoxelCarveProfile.CLEAN.withScorch(.8f));
            helper.assertTrue(TerrainVoxelDamage.carveSurfaceStroke(level, start, end, .75f, .25f, targets, profile)
                .hasCarved() && manager.getDamage(pos).scorchLevel == 12, "Stroke weakened a ballistic mark");
        }
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void precomputedScorchMatchesMetadataAndSkipsDuplicateEdits(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);
        BlockPos pos = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockState stone = Blocks.STONE.defaultBlockState();
        level.setBlockAndUpdate(pos, stone);
        var profile = VoxelCarveProfile.rough(.5f, 128).withScorch(.4f).withSurface(VoxelSurfaceStyle.CHIPPED);
        var radius = VoxelMath.quantizeRadius(.2f);
        var mask = VoxelMath.computeSphereDelta(pos, VoxelMath.FULL_BLOCK_MASK, null, null, pos.getCenter(),
            VoxelMath.dequantizeRadius(radius), profile);
        VoxelCarveCollector.enqueueBlockDelta(level, pos, stone, mask, 0,
            new VoxelCarveOpMeta.Sphere(pos.getCenter(), radius, profile));
        VoxelCarveCollector.drainPending(level);
        var damage = LevelVoxelDamageManager.get(level).getDamage(pos);
        helper.assertTrue(damage != null && damage.scorchLevel == 6, "Stored and replayed scorch differ");
        VoxelCarveCollector.enqueueBlockDelta(level, pos, stone, mask.clone(), 15,
            new VoxelCarveOpMeta.Sphere(pos.getCenter(), radius, profile.withScorch(1)));
        VoxelCarveCollector.drainPending(level);
        helper.assertTrue(damage.scorchLevel == 6, "Duplicate edit changed scorch without a replay op");
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void surfaceStrokeHonorsStateAndPermission(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);
        BlockPos p = helper.absolutePos(new BlockPos(1, 2, 2));
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        for (int i = 0; i < 4; i++) {
            level.setBlockAndUpdate(p.east(i).below(), Blocks.STONE.defaultBlockState());
            level.setBlockAndUpdate(p.east(i), i == 1 ? Blocks.STONE.defaultBlockState() : dirt);
        }
        var targets = java.util.Map.of(p, dirt, p.east(2), Blocks.GRASS_BLOCK.defaultBlockState(), p.east(3), dirt);
        Vec3 start = p.getCenter().add(-.5, .5, 0), end = start.add(4, 0, 0);
        var quiet = VoxelCarveProfile.ImpactEffects.NONE;
        var hits = new int[2];
        VoxelDamageListener listener = new VoxelDamageListener() {
            @Override public void onServerSectionDamageChanged(ServerLevel l, SectionPos sec) { hits[0]++; }
            @Override public void onServerSectionCollisionChanged(ServerLevel l, SectionPos sec) { hits[1]++; }
        };
        VoxelCarveCollector.registerListener(listener);
        try {
            var result = TerrainVoxelDamage.carveSurfaceStroke(level, start, end, .35f, .0625f, targets, quiet);
            helper.assertTrue(result.equals(new VoxelCarveResult(2, 128, 0)), "Unexpected stroke " + result);
            helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, p.east())
                && !TerrainVoxelDamage.hasDamage(level, p.east(2)), "Unauthorized or stale target changed");
            helper.assertTrue(hits[0] == 2 && hits[1] == 0, "Shallow stroke must only dirty damage");
            helper.assertTrue(!TerrainVoxelDamage.carveSurfaceStroke(level, end, start, .35f, .0625f, targets, quiet)
                .hasCarved() && hits[0] == 2, "Duplicate stroke dirtied a section");
            var deep = TerrainVoxelDamage.carveSurfaceStroke(level, start, end, .35f, .125f, targets, quiet);
            helper.assertTrue(deep.newlyCarvedVoxels() == 192, "Expected only the deeper difference");
            var mud = Blocks.MUD.defaultBlockState();
            level.setBlockAndUpdate(p.east(2), mud);
            var one = java.util.Map.of(p.east(2), mud);
            Vec3 at = p.east(2).getCenter().add(0, .5, 0);
            helper.assertTrue(!TerrainVoxelDamage.carveSurfaceStroke(level, at, at, .35f, .125f, one, quiet)
                .hasCarved(), "Mismatched top height accepted");
            at = at.add(0, -.125, 0);
            helper.assertTrue(TerrainVoxelDamage.carveSurfaceStroke(level, at, at, .35f, .125f, one, quiet)
                .hasCarved(), "Expected a stationary pit in mud");
        } finally {
            VoxelCarveCollector.unregisterListener(listener);
        }
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void fieldHonorsTargetsAndAssumedAir(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);
        BlockPos wall = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos support = wall.east();
        BlockPos kept = wall.south(2);
        BlockPos forbidden = wall.north(2);
        level.setBlockAndUpdate(wall, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(support, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(wall.west(), Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(kept, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(forbidden, Blocks.BEDROCK.defaultBlockState());
        var slab = VoxelFieldCarve.fromCorners((x, y, z) -> z >= kept.getZ() ? -1 : (wall.getX() - x) + .75f)
            .targets(List.of(wall, kept, forbidden, wall.above())).build();
        var first = TerrainVoxelDamage.carveField(level, slab, VoxelCarveProfile.CLEAN);
        helper.assertTrue(first.handled(wall) && first.handled(kept), "Expected wall and retained target");
        helper.assertTrue(!first.handled(forbidden) && !first.handled(wall.above()), "Bedrock and air must be rejected");
        helper.assertTrue(first.stats().newlyCarvedVoxels() == 3072 && first.stats().collapsedBlocks() == 0,
            "Supported slice must survive " + first.stats());
        helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, support), "Non-target changed");
        var deeper = VoxelFieldCarve.fromCorners((x, y, z) -> (wall.getX() - x) + .8125f)
            .targets(List.of(wall)).assumeEmpty(List.of(support)).build();
        var second = TerrainVoxelDamage.carveField(level, deeper, VoxelCarveProfile.CLEAN);
        helper.assertTrue(second.handled(wall) && second.stats().collapsedBlocks() == 1 && level.getBlockState(wall).isAir(),
            "Unsupported slice should collapse " + second.stats());
        helper.assertTrue(level.getBlockState(support).is(Blocks.STONE), "Assumed air is read-only");
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void asyncFieldRechecksWorldAndKeepsSurface(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);
        BlockPos pos = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos stale = pos.east(2);
        level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(stale, Blocks.STONE.defaultBlockState());
        var field = VoxelFieldCarve.fromCorners((x, y, z) -> x >= stale.getX() ? 1 : (pos.getX() - x) + .375f)
            .targets(List.of(pos, stale)).build();
        var profile = VoxelCarveProfile.CLEAN.withSurface(VoxelSurfaceStyle.BLOCKY);
        CompletableFuture.runAsync(() -> VoxelCarveCollector.enqueueField(level, field, profile)).join();
        level.setBlockAndUpdate(stale, Blocks.BEDROCK.defaultBlockState());
        VoxelCarveCollector.drainPending(level);
        long[] raw = VoxelMath.computeFieldDelta(pos, VoxelMath.FULL_BLOCK_MASK, null, null, field, profile);
        long[] prune = VoxelMath.computeFloatingPruneDelta(VoxelMath.FULL_BLOCK_MASK, raw, dir -> null);
        if (prune != null) for (int i = 0; i < raw.length; i++) raw[i] |= prune[i];
        var section = VoxelCarveCollector.copySectionHoleMasks(level, SectionPos.of(pos));
        int index = VoxelMath.sectionLocalIndex(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
        helper.assertTrue(section != null && java.util.Arrays.equals(section.get(index), raw), "Field surface mismatch");
        helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, stale), "Stale target must be rechecked");
        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void carvedHalfBlockUpdatesCollisionSuffocationAndLight(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        BlockPos targetPos = helper.absolutePos(new BlockPos(2, 1, 2));
        helper.setBlock(2, 0, 2, Blocks.STONE_BRICKS);
        helper.setBlock(2, 1, 2, Blocks.STONE);

        Vec3 topCenter = new Vec3(targetPos.getX() + 0.5, targetPos.getY() + 1.05, targetPos.getZ() + 0.5);
        VoxelCarveResult res = TerrainVoxelDamage.carveSphereInBlock(
            level, targetPos, topCenter, 0.85f, VoxelCarveProfile.CLEAN
        );
        helper.assertTrue(res.newlyCarvedVoxels() > 1500 && res.collapsedBlocks() == 0,
            "应削掉上半层且不触发整块崩塌: " + res);

        BlockState state = level.getBlockState(targetPos);
        VoxelShape dynamicCol = state.getCollisionShape(level, targetPos, CollisionContext.empty());
        helper.assertTrue(!dynamicCol.isEmpty() && Math.abs(dynamicCol.max(Direction.Axis.Y) - 0.5) < 1e-4,
            "削掉上半层后 getCollisionShape 应降采样为 0.5 高，实际 maxY=" + dynamicCol.max(Direction.Axis.Y));

        VoxelShape staticCol = state.getCollisionShape(EmptyBlockGetter.INSTANCE, targetPos, CollisionContext.empty());
        helper.assertTrue(Math.abs(staticCol.max(Direction.Axis.Y) - 1.0) < 1e-4, "EmptyBlockGetter 不得被污染");

        VoxelShape outline = state.getShape(level, targetPos, CollisionContext.empty());
        helper.assertTrue(Math.abs(outline.max(Direction.Axis.Y) - 1.0) < 1e-4, "OUTLINE 选框应维持 1.0 高");

        helper.assertTrue(!state.isSuffocating(level, targetPos), "削掉上半层后不得窒息");
        helper.assertTrue(!state.isViewBlocking(level, targetPos), "削掉上半层后不得触发暗色视野遮罩");
        helper.assertTrue(state.getLightBlock(level, targetPos) == 0, "削掉上半层后 getLightBlock 应为 0");
        helper.assertTrue(state.isSuffocating(EmptyBlockGetter.INSTANCE, targetPos), "静态 isSuffocating 不得被污染");
        helper.assertTrue(state.getLightBlock(EmptyBlockGetter.INSTANCE, targetPos) == 15, "静态 getLightBlock 不得被污染");

        helper.succeedWhen(() -> {
            int skyLight = level.getBrightness(LightLayer.SKY, targetPos);
            helper.assertTrue(skyLight >= 12, "目标格内天光应重算并透入，实际 skyLight=" + skyLight);
        });
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void carvedHoleAllowsVanillaDirectClipAndArrowPassthrough(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        BlockPos frontPos = helper.absolutePos(new BlockPos(2, 2, 2));
        BlockPos backPos = helper.absolutePos(new BlockPos(2, 2, 4));
        helper.setBlock(2, 2, 2, Blocks.STONE);
        helper.setBlock(2, 2, 4, Blocks.STONE);

        Vec3 holeStart = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() - 0.1);
        Vec3 holeEnd = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() + 1.1);
        VoxelCarveResult carved = TerrainVoxelDamage.carveTunnel(
            level, holeStart, holeEnd, 0.22f, VoxelCarveProfile.CLEAN
        );
        helper.assertTrue(carved.newlyCarvedVoxels() > 0 && carved.collapsedBlocks() == 0,
            "前墙应打出未崩塌通孔: " + carved);

        Vec3 rayStart = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() - 1.0);
        Vec3 rayEnd = new Vec3(frontPos.getX() + 0.5, frontPos.getY() + 0.5, backPos.getZ() + 0.8);

        BlockHitResult colliderHit = level.clip(new ClipContext(
            rayStart, rayEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, (Entity) null
        ));
        helper.assertTrue(colliderHit.getType() == HitResult.Type.BLOCK && colliderHit.getBlockPos().equals(backPos),
            "COLLIDER 射线应穿过通孔命中后墙");

        BlockState frontState = level.getBlockState(frontPos);
        ClipContext directCtx = new ClipContext(rayStart, rayEnd, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, (Entity) null);
        VoxelShape directShape = directCtx.getBlockShape(frontState, level, frontPos);
        BlockHitResult directHoleHit = level.clipWithInteractionOverride(rayStart, rayEnd, frontPos, directShape, frontState);
        helper.assertTrue(directHoleHit == null, "直调 clipWithInteractionOverride 穿孔应返回 null");

        Arrow arrow = new Arrow(EntityType.ARROW, level);
        arrow.setNoGravity(true);
        arrow.setPos(frontPos.getX() + 0.5, frontPos.getY() + 0.5, frontPos.getZ() - 0.8);
        arrow.setDeltaMovement(0.0, 0.0, 0.45);
        level.addFreshEntity(arrow);

        helper.succeedWhen(() -> helper.assertTrue(arrow.getZ() > frontPos.getZ() + 1.05,
            "慢速箭矢应穿过前墙通孔，当前 z=" + arrow.getZ()));
    }

    @GameTest(template = TEMPLATE, batch = BATCH, timeoutTicks = 120)
    public static void asyncCollectorDrainsCrossThreadCarvesAndNotifiesListener(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        BlockPos p1 = helper.absolutePos(new BlockPos(1, 2, 2));
        BlockPos p2 = helper.absolutePos(new BlockPos(3, 2, 2));
        helper.setBlock(1, 2, 2, Blocks.STONE);
        helper.setBlock(3, 2, 2, Blocks.STONE);
        BlockState stone = Blocks.STONE.defaultBlockState();

        SectionPos targetSec = SectionPos.of(p1);
        AtomicBoolean damageNotified = new AtomicBoolean(false);
        VoxelDamageListener listener = new VoxelDamageListener() {
            @Override
            public void onServerSectionDamageChanged(ServerLevel lvl, SectionPos sectionPos) {
                if (lvl == level && sectionPos.equals(targetSec)) {
                    damageNotified.set(true);
                }
            }
        };
        VoxelCarveCollector.registerListener(listener);

        // 从独立工作线程同时投递：1) 粗粒度原语请求；2) 预计算 deltaMask 请求
        CompletableFuture<Void> worker = CompletableFuture.runAsync(() -> {
            VoxelCarveProfile blast = VoxelCarveProfile.blast(0.35f, 77);
            VoxelCarveCollector.enqueueSphere(
                level,
                new Vec3(p1.getX() + 0.5, p1.getY() + 0.5, p1.getZ() + 0.5),
                0.28f,
                blast
            );
            long[] delta = VoxelMath.computeSphereDelta(
                p2,
                VoxelMath.getOriginalSolidMask(stone),
                null, null,
                new Vec3(p2.getX() + 0.5, p2.getY() + 0.5, p2.getZ() + 0.5),
                0.28f,
                VoxelCarveProfile.CLEAN
            );
            if (delta != null) {
                VoxelCarveCollector.enqueueBlockDelta(
                    level, p2, stone, delta, 6,
                    new VoxelCarveOpMeta.Sphere(
                        p2.getX() + 0.5, p2.getY() + 0.5, p2.getZ() + 0.5,
                        VoxelMath.quantizeRadius(0.28f), 0f, 0,
                        VoxelCarveProfile.CLEAN.withScorch(0.4f).packStyleByte()
                    )
                );
            }
        });

        helper.succeedWhen(() -> {
            helper.assertTrue(worker.isDone(), "等待工作线程投递完成");
            worker.join();
            boolean d1 = TerrainVoxelDamage.hasDamage(level, p1);
            boolean d2 = TerrainVoxelDamage.hasDamage(level, p2);
            helper.assertTrue(d1 && d2, "主线程应自动排空两种跨线程雕刻请求: d1=" + d1 + ", d2=" + d2);
            helper.assertTrue(damageNotified.get(), "VoxelDamageListener 应收到脏 Section 通知");
            var sectionMasks = VoxelCarveCollector.copySectionHoleMasks(level, targetSec);
            helper.assertTrue(sectionMasks != null && !sectionMasks.isEmpty(), "应能拷贝该 Section 权威空洞掩码");
            VoxelCarveCollector.unregisterListener(listener);
        });
    }

    @GameTest(template = TEMPLATE, batch = "voxelCarveRecovery", timeoutTicks = 120)
    public static void progressiveRecoveryGrowsOnWorldClockAndDefersWhenEntityBlocksCollision(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        BlockPos freePos = helper.absolutePos(new BlockPos(1, 1, 2));
        BlockPos blockedPos = helper.absolutePos(new BlockPos(3, 1, 2));
        BlockPos rut = helper.absolutePos(new BlockPos(2, 1, 3));
        helper.setBlock(2, 0, 3, Blocks.STONE);
        helper.setBlock(2, 1, 3, Blocks.DIRT);
        helper.setBlock(1, 0, 2, Blocks.STONE_BRICKS);
        helper.setBlock(3, 0, 2, Blocks.STONE_BRICKS);
        helper.setBlock(1, 1, 2, Blocks.STONE);
        helper.setBlock(3, 1, 2, Blocks.STONE);

        // 加速恢复节拍（静置 2 tick，每 2 tick 沿世界时钟生长 1 层）
        VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(
            true, 0.12f, false, 2, 2, 512, 2, 0.20f
        ));

        try {
            Vec3 top = rut.getCenter().add(0, .5, 0);
            helper.assertTrue(TerrainVoxelDamage.carveSurfaceStroke(level, top, top, .5f, .125f,
                java.util.Map.of(rut, Blocks.DIRT.defaultBlockState()), VoxelCarveProfile.ImpactEffects.NONE)
                .hasCarved(), "Expected a rut to recover");

            // freePos 挖一个细孔（应几步内平滑渐进闭合）
            TerrainVoxelDamage.carveTunnel(
                level,
                new Vec3(freePos.getX() + 0.5, freePos.getY() + 0.5, freePos.getZ() - 0.1),
                new Vec3(freePos.getX() + 0.5, freePos.getY() + 0.5, freePos.getZ() + 1.1),
                0.15f,
                VoxelCarveProfile.blast(0.2f, 9)
            );
            float initialFreeRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, freePos);
            helper.assertTrue(initialFreeRatio < 0.98f, "freePos 应先存在微体素弹孔");

            // blockedPos 削掉上半层触发半格碰撞，并在格内放一只静止猪占用碰撞体积
            TerrainVoxelDamage.carveSphereInBlock(
                level,
                blockedPos,
                new Vec3(blockedPos.getX() + 0.5, blockedPos.getY() + 1.05, blockedPos.getZ() + 0.5),
                0.85f,
                VoxelCarveProfile.CLEAN
            );
            Pig pig = new Pig(EntityType.PIG, level);
            pig.setNoAi(true);
            pig.setPos(blockedPos.getX() + 0.5, blockedPos.getY() + 0.55, blockedPos.getZ() + 0.5);
            level.addFreshEntity(pig);

            boolean[] sawPartialGrowth = {false};
            boolean[] releasedPig = {false};

            helper.succeedWhen(() -> {
                float freeRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, freePos);
                if (freeRatio > initialFreeRatio + 0.01f && freeRatio < 1.0f) {
                    sawPartialGrowth[0] = true;
                }

                // 在猪被移除前，blockedPos 的碰撞不得升级回满块（防卡死护栏生效）
                if (!TerrainVoxelDamage.hasDamage(level, freePos)) {
                    helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, rut), "Expected shallow rut to recover");
                }
                if (!releasedPig[0]) {
                    BlockState bs = level.getBlockState(blockedPos);
                    double maxY = bs.getCollisionShape(level, blockedPos, CollisionContext.empty()).max(Direction.Axis.Y);
                    helper.assertTrue(maxY <= 0.5001, "实体占位期间不得将半格碰撞升级回满块，实际 maxY=" + maxY);
                    if (!TerrainVoxelDamage.hasDamage(level, freePos)) {
                        pig.discard();
                        releasedPig[0] = true;
                    }
                    helper.assertTrue(false, "等待 freePos 愈合并移除占位实体");
                }

                // 猪移走后，blockedPos 也应继续渐进生长直至完全愈合
                helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, freePos), "freePos 应已完全愈合");
                helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, blockedPos), "实体离开后 blockedPos 应完全愈合");
                helper.assertTrue(sawPartialGrowth[0], "freePos 应经历中间渐进生长态而非瞬间清零");
                VoxelDamageSettings.setTestOverride(null);
            });
        } catch (Throwable t) {
            VoxelDamageSettings.setTestOverride(null);
            throw t;
        }
    }

    @GameTest(template = TEMPLATE, batch = "voxelCarveWhitelist", timeoutTicks = 40)
    public static void blockWhitelistModeBlocksNonWhitelistedBlocks(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        BlockPos targetPos = helper.absolutePos(new BlockPos(2, 1, 2));
        helper.setBlock(2, 1, 2, Blocks.STONE);
        Vec3 center = new Vec3(targetPos.getX() + 0.5, targetPos.getY() + 0.5, targetPos.getZ() + 0.5);

        VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(
            true, 0.12f, false, 600, 20, 512, 2, 0.20f, true
        ));
        try {
            helper.assertTrue(!TerrainVoxelDamage.isBlockCarvable(level, targetPos),
                "白名单模式下未加入 #voxel_carve:carvable 的石头应判定不可雕刻");
            VoxelCarveResult blocked = TerrainVoxelDamage.carveSphereInBlock(
                level, targetPos, center, 0.30f, VoxelCarveProfile.CLEAN
            );
            helper.assertTrue(blocked.newlyCarvedVoxels() == 0 && !TerrainVoxelDamage.hasDamage(level, targetPos),
                "白名单模式下未加白名单的石头不得产生任何微体素损伤");

            VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(
                true, 0.12f, false, 600, 20, 512, 2, 0.20f, false
            ));
            helper.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, targetPos),
                "切回黑名单模式后石头应可雕刻");
            VoxelCarveResult allowed = TerrainVoxelDamage.carveSphereInBlock(
                level, targetPos, center, 0.30f, VoxelCarveProfile.CLEAN
            );
            helper.assertTrue(allowed.newlyCarvedVoxels() > 0 && TerrainVoxelDamage.hasDamage(level, targetPos),
                "黑名单模式下石头应正常产生微体素损伤");
            helper.succeed();
        } finally {
            VoxelDamageSettings.setTestOverride(null);
        }
    }

    @GameTest(template = TEMPLATE, batch = "voxelCarveTransitions", timeoutTicks = 40)
    public static void naturalStateTransitionsPreserveCarvedDamageWhileReplacementClears(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        // 1. 泥土 -> 草方块（含半格碰撞与焦黑）-> 积雪草 -> 泥土 -> 菌丝
        BlockPos dirtPos = helper.absolutePos(new BlockPos(1, 1, 2));
        level.setBlockAndUpdate(dirtPos, Blocks.DIRT.defaultBlockState());
        TerrainVoxelDamage.carveSphereInBlock(
            level,
            dirtPos,
            new Vec3(dirtPos.getX() + 0.5, dirtPos.getY() + 1.05, dirtPos.getZ() + 0.5),
            0.85f,
            VoxelCarveProfile.CLEAN.withScorch(0.6f)
        );
        float initialRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, dirtPos);
        helper.assertTrue(initialRatio > 0.12f && initialRatio < 0.7f, "泥土应被削掉上半层且未坍塌: " + initialRatio);

        level.setBlockAndUpdate(dirtPos, Blocks.GRASS_BLOCK.defaultBlockState());
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, dirtPos), "泥土长草后必须保留微体素损伤");
        helper.assertTrue(Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, dirtPos) - initialRatio) < 1e-4f,
            "泥土长草后剩余实心比例不得变化");
        double grassColMaxY = level.getBlockState(dirtPos).getCollisionShape(level, dirtPos, CollisionContext.empty())
            .max(Direction.Axis.Y);
        helper.assertTrue(Math.abs(grassColMaxY - 0.5) < 1e-4, "长草后半格碰撞应保持 maxY=0.5，实际=" + grassColMaxY);

        level.setBlockAndUpdate(dirtPos, Blocks.GRASS_BLOCK.defaultBlockState().setValue(GrassBlock.SNOWY, true));
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, dirtPos), "草方块积雪属性变更应保留损伤");

        level.setBlockAndUpdate(dirtPos, Blocks.DIRT.defaultBlockState());
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, dirtPos), "草方块退化回泥土应保留损伤");

        level.setBlockAndUpdate(dirtPos, Blocks.MYCELIUM.defaultBlockState());
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, dirtPos), "泥土蔓延为菌丝应保留损伤");

        // 2. 泥土变成几何不同的草径 -> 清除损伤
        level.setBlockAndUpdate(dirtPos, Blocks.DIRT_PATH.defaultBlockState());
        helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, dirtPos), "变为草径（几何变化）应清除损伤");

        // 3. 铜氧化保留损伤
        BlockPos copperPos = helper.absolutePos(new BlockPos(2, 1, 2));
        level.setBlockAndUpdate(copperPos, Blocks.COPPER_BLOCK.defaultBlockState());
        TerrainVoxelDamage.carveSphereInBlock(
            level, copperPos, new Vec3(copperPos.getX() + 0.5, copperPos.getY() + 0.5, copperPos.getZ() + 0.5),
            0.28f, VoxelCarveProfile.CLEAN
        );
        float copperRatio = TerrainVoxelDamage.getRemainingSolidRatio(level, copperPos);
        level.setBlockAndUpdate(copperPos, Blocks.EXPOSED_COPPER.defaultBlockState());
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, copperPos)
            && Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, copperPos) - copperRatio) < 1e-4f,
            "铜方块氧化应保留损伤与剩余比例");

        // 4. 异质替换与不可雕刻方块 -> 清除损伤
        BlockPos stonePos = helper.absolutePos(new BlockPos(3, 1, 2));
        level.setBlockAndUpdate(stonePos, Blocks.STONE.defaultBlockState());
        TerrainVoxelDamage.carveSphereInBlock(
            level, stonePos, new Vec3(stonePos.getX() + 0.5, stonePos.getY() + 0.5, stonePos.getZ() + 0.5),
            0.28f, VoxelCarveProfile.CLEAN
        );
        level.setBlockAndUpdate(stonePos, Blocks.OAK_PLANKS.defaultBlockState());
        helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, stonePos), "石头替换为木板必须清除损伤");

        level.setBlockAndUpdate(copperPos, Blocks.BEDROCK.defaultBlockState());
        helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, copperPos), "替换为基岩必须清除损伤");

        helper.succeed();
    }

    @GameTest(template = TEMPLATE, batch = "voxelCarvePiston", timeoutTicks = 120)
    public static void pistonPushAndPullCarriesCarvedDamageAcrossPositions(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        // 行 z=2：测试正常 tick() 结算下的粘性活塞多格推动 + 拉回
        BlockPos pistonPos = helper.absolutePos(new BlockPos(0, 1, 2));
        BlockPos powerPos = helper.absolutePos(new BlockPos(0, 2, 2));
        BlockPos pos1 = helper.absolutePos(new BlockPos(1, 1, 2));
        BlockPos pos2 = helper.absolutePos(new BlockPos(2, 1, 2));
        BlockPos pos3 = helper.absolutePos(new BlockPos(3, 1, 2));

        level.setBlockAndUpdate(pistonPos, Blocks.STICKY_PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.EAST));
        level.setBlockAndUpdate(pos1, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(pos2, Blocks.DIRT.defaultBlockState());

        // 轻雕活塞本体，伸出后（16px -> 12px 几何变更）应自动清除活塞本体损伤
        TerrainVoxelDamage.carveSphereInBlock(
            level, pistonPos, new Vec3(pistonPos.getX() + 0.5, pistonPos.getY() + 0.5, pistonPos.getZ() + 0.5),
            0.20f, VoxelCarveProfile.CLEAN
        );
        // 方块 A（石头）：削掉上半层，触发半格碰撞
        TerrainVoxelDamage.carveSphereInBlock(
            level, pos1, new Vec3(pos1.getX() + 0.5, pos1.getY() + 1.05, pos1.getZ() + 0.5),
            0.85f, VoxelCarveProfile.CLEAN.withScorch(0.5f)
        );
        // 方块 B（泥土）：小孔，剩余比例显著高于方块 A
        TerrainVoxelDamage.carveSphereInBlock(
            level, pos2, new Vec3(pos2.getX() + 0.5, pos2.getY() + 0.5, pos2.getZ() + 0.5),
            0.24f, VoxelCarveProfile.CLEAN
        );

        float ratioA = TerrainVoxelDamage.getRemainingSolidRatio(level, pos1);
        float ratioB = TerrainVoxelDamage.getRemainingSolidRatio(level, pos2);
        helper.assertTrue(TerrainVoxelDamage.hasDamage(level, pistonPos), "活塞本体应先有损伤");
        helper.assertTrue(ratioA < 0.7f && ratioB > 0.85f, "准备两种不同损伤比例: A=" + ratioA + ", B=" + ratioB);

        // 行 z=4：测试 finalTick() 提前结算路径与搬运态承载接口
        BlockPos fPistonPos = helper.absolutePos(new BlockPos(0, 1, 4));
        BlockPos fPowerPos = helper.absolutePos(new BlockPos(0, 2, 4));
        BlockPos fPos1 = helper.absolutePos(new BlockPos(1, 1, 4));
        BlockPos fPos2 = helper.absolutePos(new BlockPos(2, 1, 4));
        level.setBlockAndUpdate(fPistonPos, Blocks.STICKY_PISTON.defaultBlockState().setValue(PistonBaseBlock.FACING, Direction.EAST));
        level.setBlockAndUpdate(fPos1, Blocks.STONE.defaultBlockState());
        TerrainVoxelDamage.carveSphereInBlock(
            level, fPos1, new Vec3(fPos1.getX() + 0.5, fPos1.getY() + 0.5, fPos1.getZ() + 0.5),
            0.28f, VoxelCarveProfile.CLEAN
        );
        float ratioF = TerrainVoxelDamage.getRemainingSolidRatio(level, fPos1);

        // 同时通电推动两行
        level.setBlockAndUpdate(powerPos, Blocks.REDSTONE_BLOCK.defaultBlockState());
        level.setBlockAndUpdate(fPowerPos, Blocks.REDSTONE_BLOCK.defaultBlockState());

        boolean[] retracted = {false};
        boolean[] finalTickVerified = {false};

        helper.succeedWhen(() -> {
            if (!finalTickVerified[0]) {
                if (level.getBlockEntity(fPos2) instanceof PistonMovingBlockEntity pmbe) {
                    helper.assertTrue(pmbe instanceof PistonDamageCarrier carrier && carrier.voxelCarve$peekCarriedDamage() != null,
                        "推动过渡期内 PistonMovingBlockEntity 必须携带受损快照");
                    pmbe.finalTick();
                    helper.assertTrue(level.getBlockState(fPos2).is(Blocks.STONE), "finalTick 后石头应立即落位");
                    helper.assertTrue(TerrainVoxelDamage.hasDamage(level, fPos2)
                        && Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, fPos2) - ratioF) < 1e-4f,
                        "finalTick 结算后必须保留微体素损伤");
                    finalTickVerified[0] = true;
                } else if (level.getBlockState(fPos2).is(Blocks.STONE)) {
                    helper.assertTrue(TerrainVoxelDamage.hasDamage(level, fPos2)
                        && Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, fPos2) - ratioF) < 1e-4f,
                        "石头落位后必须保留微体素损伤");
                    finalTickVerified[0] = true;
                }
            }

            if (!retracted[0]) {
                helper.assertTrue(level.getBlockState(pos2).is(Blocks.STONE) && level.getBlockState(pos3).is(Blocks.DIRT),
                    "等待粘性活塞推动落位");
                helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, pistonPos), "活塞伸出后本体损伤应被清除");
                helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, pos1), "活塞头位置不应残留损伤");
                helper.assertTrue(TerrainVoxelDamage.hasDamage(level, pos2)
                    && Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, pos2) - ratioA) < 1e-4f,
                    "推动后 pos2 应携带石头 A 的损伤比例");
                double pushedMaxY = level.getBlockState(pos2).getCollisionShape(level, pos2, CollisionContext.empty())
                    .max(Direction.Axis.Y);
                helper.assertTrue(Math.abs(pushedMaxY - 0.5) < 1e-4, "推动后半格碰撞应保持 maxY=0.5，实际=" + pushedMaxY);
                helper.assertTrue(TerrainVoxelDamage.hasDamage(level, pos3)
                    && Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, pos3) - ratioB) < 1e-4f,
                    "推动后 pos3 应携带泥土 B 的损伤比例");

                // 断电触发粘性活塞拉回方块 A
                level.setBlockAndUpdate(powerPos, Blocks.AIR.defaultBlockState());
                retracted[0] = true;
                helper.assertTrue(false, "已触发拉回，等待结算");
            }

            helper.assertTrue(finalTickVerified[0], "等待 finalTick 行完成验证");
            helper.assertTrue(level.getBlockState(pos1).is(Blocks.STONE) && level.getBlockState(pos2).is(Blocks.AIR),
                "等待粘性活塞拉回落位");
            helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, pos2), "拉回后旧位置 pos2 不应残留损伤");
            helper.assertTrue(TerrainVoxelDamage.hasDamage(level, pos1)
                && Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, pos1) - ratioA) < 1e-4f,
                "拉回后 pos1 应重新持有石头 A 的损伤比例");
            double pulledMaxY = level.getBlockState(pos1).getCollisionShape(level, pos1, CollisionContext.empty())
                .max(Direction.Axis.Y);
            helper.assertTrue(Math.abs(pulledMaxY - 0.5) < 1e-4, "拉回后半格碰撞应保持 maxY=0.5，实际=" + pulledMaxY);
            helper.assertTrue(TerrainVoxelDamage.hasDamage(level, pos3)
                && Math.abs(TerrainVoxelDamage.getRemainingSolidRatio(level, pos3) - ratioB) < 1e-4f,
                "拉回后未移动的 pos3 仍应保持泥土 B 的损伤比例");
        });
    }

    @GameTest(template = TEMPLATE, batch = "voxelCarveSpaceBorder", timeoutTicks = 40)
    public static void spaceProviderMapsWorldBorderForCarvability(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        BlockPos pos = helper.absolutePos(new BlockPos(2, 1, 2));
        level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());

        WorldBorder border = level.getWorldBorder();
        double oldCenterX = border.getCenterX();
        double oldCenterZ = border.getCenterZ();
        double oldSize = border.getSize();

        VoxelSpaceProvider mapIntoBorder = (lvl, cx, cz) ->
            (lvl == level && cx == (pos.getX() >> 4) && cz == (pos.getZ() >> 4))
                ? p -> p.add(1000.0, 0.0, 0.0)
                : null;
        VoxelSpaceProvider mapOutOfBorder = (lvl, cx, cz) ->
            (lvl == level && cx == (pos.getX() >> 4) && cz == (pos.getZ() >> 4))
                ? p -> p.add(1000.0, 0.0, 0.0)
                : null;

        try {
            // 1) 将世界边界缩小并移至 pos 东侧 1000 格处：无提供者时 pos 在边界外不可雕，注册映射后回到边界内可雕
            border.setCenter(pos.getX() + 1000.5, pos.getZ() + 0.5);
            border.setSize(16.0);
            helper.assertTrue(!TerrainVoxelDamage.isBlockCarvable(level, pos),
                "无空间映射时位于世界边界外的方块应不可雕刻");

            TerrainVoxelDamage.registerSpaceProvider(mapIntoBorder);
            helper.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos),
                "空间映射将方块落入世界边界内后应允许雕刻");
            VoxelCarveResult carved = TerrainVoxelDamage.carveSphereInBlock(
                level, pos, Vec3.atCenterOf(pos), 0.25f, VoxelCarveProfile.CLEAN
            );
            helper.assertTrue(carved.newlyCarvedVoxels() > 0 && TerrainVoxelDamage.hasDamage(level, pos),
                "边界内映射方块应成功产生微体素损伤");
            TerrainVoxelDamage.unregisterSpaceProvider(mapIntoBorder);

            // 2) 将世界边界移回 pos 处：注册映射将其映出边界后应判定不可雕刻
            border.setCenter(pos.getX() + 0.5, pos.getZ() + 0.5);
            border.setSize(16.0);
            helper.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos),
                "边界居中于 pos 且无映射时应可雕刻");

            TerrainVoxelDamage.registerSpaceProvider(mapOutOfBorder);
            helper.assertTrue(!TerrainVoxelDamage.isBlockCarvable(level, pos),
                "空间映射将方块映出世界边界外后应禁止雕刻");

            helper.succeed();
        } finally {
            TerrainVoxelDamage.unregisterSpaceProvider(mapIntoBorder);
            TerrainVoxelDamage.unregisterSpaceProvider(mapOutOfBorder);
            border.setCenter(oldCenterX, oldCenterZ);
            border.setSize(oldSize);
        }
    }

    @GameTest(template = TEMPLATE, batch = "voxelCarveSpaceRecovery", timeoutTicks = 120)
    public static void spaceProviderDefersRecoveryForRotatedBlockingEntity(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        clearArea(helper);

        BlockPos blockedPos = helper.absolutePos(new BlockPos(0, 1, 2));
        BlockPos freePos = helper.absolutePos(new BlockPos(4, 1, 0));
        BlockPos mappedCenterBlock = helper.absolutePos(new BlockPos(2, 1, 4));
        level.setBlockAndUpdate(blockedPos, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(freePos, Blocks.STONE.defaultBlockState());

        // 绕 blockedPos 中心旋转 45° 并平移到 mappedCenterBlock：
        // 未旋转盒 X 范围 [cx-0.5, cx+0.5]，45° 旋转后 8 角点外包盒 X 范围 [cx-0.707, cx+0.707]
        Vec3 pivot = Vec3.atCenterOf(blockedPos);
        Vec3 targetCenter = Vec3.atCenterOf(mappedCenterBlock);
        double cos45 = Math.cos(Math.PI / 4.0);
        double sin45 = Math.sin(Math.PI / 4.0);
        VoxelSpaceProvider.ChunkTransform rotatedTransform = p -> {
            double dx = p.x - pivot.x;
            double dy = p.y - pivot.y;
            double dz = p.z - pivot.z;
            return new Vec3(
                targetCenter.x + dx * cos45 - dz * sin45,
                targetCenter.y + dy,
                targetCenter.z + dx * sin45 + dz * cos45
            );
        };
        int targetChunkX = blockedPos.getX() >> 4;
        int targetChunkZ = blockedPos.getZ() >> 4;
        VoxelSpaceProvider provider = (lvl, cx, cz) ->
            (lvl == level && cx == targetChunkX && cz == targetChunkZ) ? rotatedTransform : null;

        VoxelDamageSettings.setTestOverride(new VoxelDamageSettings.Snapshot(
            true, 0.12f, false, 2, 1, 512, 2, 0.20f, false
        ));
        TerrainVoxelDamage.registerSpaceProvider(provider);

        try {
            // freePos 挖细孔作为进度参照；blockedPos 削掉上半层触发半格碰撞
            TerrainVoxelDamage.carveTunnel(
                level,
                new Vec3(freePos.getX() + 0.5, freePos.getY() + 0.5, freePos.getZ() - 0.1),
                new Vec3(freePos.getX() + 0.5, freePos.getY() + 0.5, freePos.getZ() + 1.1),
                0.15f,
                VoxelCarveProfile.CLEAN
            );
            TerrainVoxelDamage.carveSphereInBlock(
                level,
                blockedPos,
                new Vec3(blockedPos.getX() + 0.5, blockedPos.getY() + 1.05, blockedPos.getZ() + 0.5),
                0.85f,
                VoxelCarveProfile.CLEAN
            );

            // 将静止猪放在 targetCenter.x + 1.05（猪宽 0.9，minX = targetCenter.x + 0.60）：
            // 位于未旋转盒之外（0.50 < 0.60），但落入 45° 旋转 8 角点外包盒之内（0.60 < 0.707）
            Pig pig = new Pig(EntityType.PIG, level);
            pig.setNoAi(true);
            pig.setPos(targetCenter.x + 1.05, mappedCenterBlock.getY() + 0.1, targetCenter.z);
            level.addFreshEntity(pig);

            boolean[] releasedPig = {false};

            helper.succeedWhen(() -> {
                if (!releasedPig[0]) {
                    double maxY = level.getBlockState(blockedPos)
                        .getCollisionShape(level, blockedPos, CollisionContext.empty())
                        .max(Direction.Axis.Y);
                    helper.assertTrue(maxY <= 0.5001,
                        "旋转外包盒内有占位实体期间不得将半格碰撞升级回满块，实际 maxY=" + maxY);
                    if (!TerrainVoxelDamage.hasDamage(level, freePos)) {
                        pig.discard();
                        releasedPig[0] = true;
                    }
                    helper.assertTrue(false, "等待 freePos 愈合并移除世界空间占位实体");
                }

                helper.assertTrue(!TerrainVoxelDamage.hasDamage(level, blockedPos),
                    "移除世界空间占位实体后 blockedPos 应继续愈合完毕");
                TerrainVoxelDamage.unregisterSpaceProvider(provider);
                VoxelDamageSettings.setTestOverride(null);
            });
        } catch (Throwable t) {
            TerrainVoxelDamage.unregisterSpaceProvider(provider);
            VoxelDamageSettings.setTestOverride(null);
            throw t;
        }
    }

    private static void clearArea(GameTestHelper helper) {
        for (int dx = 0; dx <= 4; dx++) {
            for (int dy = 1; dy <= 3; dy++) {
                for (int dz = 0; dz <= 4; dz++) {
                    helper.setBlock(dx, dy, dz, Blocks.AIR);
                }
            }
        }
    }
}

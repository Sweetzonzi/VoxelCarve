package io.github.sweetzonzi.voxel_carve.gametest;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaCompat;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaPartBlock;
import io.github.sweetzonzi.voxel_carve.api.TerrainVoxelDamage;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveTags;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

/** 使用真实 Yuushya 注册表的专用服测试，随 -PwithYuushya=true 启用。 */
@GameTestHolder(VoxelCarve.MOD_ID)
@PrefixGameTestTemplate(false)
public final class YuushyaGameTest {
    /**
     * 服务端主线程逐状态检查桌面、中央柱、拼接外侧支腿和中间无腿部分。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaTables")
    public static void tableVariants(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        int states = 0;
        for (String wood : new String[]{"acacia", "oak", "birch", "jungle", "dark_oak"}) {
            Block table = block(wood + "_table");
            for (var state : table.getStateDefinition().getPossibleStates()) {
                var shape = state.getCollisionShape(level, pos);
                h.assertTrue(!Shapes.joinIsNotEmpty(shape, state.getShape(level, pos), BooleanOp.NOT_SAME),
                    "选取和碰撞不符 " + state);
                h.assertTrue(!state.isCollisionShapeFullBlock(level, pos)
                    && TerrainVoxelDamage.isBlockCarvable(level, pos, state), "桌子碰撞或资格异常 " + state);
                String xPos = axis(state, "xpos");
                String zPos = axis(state, "zpos");
                boolean single = xPos.equals("none") && zPos.equals("none");
                for (int x : new int[]{3, 8, 12}) {
                    for (int z : new int[]{3, 8, 12}) {
                        boolean support = single ? x == 8 && z == 8 : x != 8 && z != 8
                            && (xPos.equals("none") || xPos.equals(x == 3 ? "west" : "east"))
                            && (zPos.equals("none") || zPos.equals(z == 3 ? "north" : "south"));
                        Vec3 start = Vec3.atLowerCornerOf(pos).add((x + 0.5) / 16, 0, (z + 0.5) / 16);
                        var hit = shape.clip(start.add(0, -0.1, 0), start.add(0, 1.1, 0), pos);
                        double expected = support ? 0 : 13.5 / 16;
                        h.assertTrue(hit != null && Math.abs(hit.getLocation().y - pos.getY() - expected) < 1e-6,
                            "从下向上射线首次交点异常 " + state + " x=" + x + " z=" + z);
                    }
                }
                states++;
            }
        }
        VoxelCarve.LOGGER.info("Checked {} Yuushya table states including waterlogging", states);
        h.succeed();
    }

    /**
     * 服务端主线程先射穿桌下空处，再检测实心支柱并对其雕刻。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaShots")
    public static void tableAirAndPost(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        h.setBlock(2, 2, 2, block("oak_table"));
        h.setBlock(2, 2, 4, Blocks.STONE_BRICKS);
        Vec3 north = Vec3.atLowerCornerOf(pos).add(0.25, 0.375, -0.5);
        var empty = level.clip(new ClipContext(north, north.add(0, 0, 3), ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE, CollisionContext.empty()));
        h.assertTrue(empty.getBlockPos().equals(pos.south(2)), "桌下射线应在后墙停止");
        Vec3 middle = north.add(0.25, 0, 0);
        var leg = level.clip(new ClipContext(middle, middle.add(0, 0, 3), ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE, CollisionContext.empty()));
        h.assertTrue(leg.getBlockPos().equals(pos) && Math.abs(leg.getLocation().z - pos.getZ() - 6.5 / 16) < 1e-6,
            "支柱应在实际表面命中");
        var air = TerrainVoxelDamage.carveSphereInBlock(level, pos, north.add(0, 0, 1), 0.08f, VoxelCarveProfile.CLEAN);
        h.assertTrue(air.newlyCarvedVoxels() == 0 && !TerrainVoxelDamage.hasDamage(level, pos), "空处不能生成孔壁");
        var post = TerrainVoxelDamage.carveSphereInBlock(level, pos, leg.getLocation(), 0.08f, VoxelCarveProfile.CLEAN);
        h.assertTrue(post.newlyCarvedVoxels() > 0 && TerrainVoxelDamage.hasDamage(level, pos), "支柱应允许局部战损");
        h.succeed();
    }

    /**
     * 服务端主线程从上方打穿复杂网格，验证首发挡弹、贯穿通路与剩余材料。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaComplex")
    public static void complexGridPenetration(GameTestHelper h) {
        var level = h.getLevel();
        int x = 1;
        for (String id : new String[]{"average_table_raw_oak_wood", "office_chair_red_concrete", "steel_structure", "crate"}) {
            var pos = h.absolutePos(new BlockPos(x, 2, 2));
            h.setBlock(x, 1, 2, Blocks.STONE_BRICKS);
            h.setBlock(x, 2, 2, block(id));
            var state = level.getBlockState(pos);
            h.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos, state) && !YuushyaCompat.suppressDecal(level, pos),
                "复杂网格应允许局部战损和命中贴花 " + state);
            Vec3 from = Vec3.atLowerCornerOf(pos).add(8.5 / 16, 1.25, 8.5 / 16);
            Vec3 to = from.add(0, -1.5, 0);
            var ray = new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
            h.assertTrue(level.clip(ray).getBlockPos().equals(pos), "完整材料应挡弹 " + state);
            TerrainVoxelDamage.carveTunnel(level, from, to.add(0, 0.25, 0), 0.09f, VoxelCarveProfile.CLEAN);
            h.assertTrue(level.getBlockState(pos).is(state.getBlock()) && TerrainVoxelDamage.hasDamage(level, pos)
                && level.clip(ray).getBlockPos().equals(pos.below()), "射线应穿过缺口命中下方砖块，保留受损方块 " + state);
            x++;
        }
        h.succeed();
    }

    /**
     * 服务端主线程检查雨棚垂帘、排气扇百叶、随机招牌和煤气罐的首个命中与打穿后的通路。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaDetails")
    public static void thinSurfacesAndRandomModels(GameTestHelper h) {
        var level = h.getLevel();
        var sample = h.absolutePos(new BlockPos(2, 2, 2));
        for (String id : new String[]{"sign_11", "sign_12", "sign_14", "sign_26", "sign_27", "sign_28", "goods_shelf_mug",
                "wastepaper_basket", "shopping_cart", "fish_tank_a_top", "fish_tank_a_bottom", "average_oak_leaves"}) {
            for (var state : block(id).getStateDefinition().getPossibleStates()) {
                var shape = state.getCollisionShape(level, sample);
                h.assertTrue(!shape.isEmpty() && TerrainVoxelDamage.isBlockCarvable(level, sample, state)
                    && !Shapes.joinIsNotEmpty(shape, state.getShape(level, sample), BooleanOp.NOT_SAME),
                    "薄面和随机模型的全部状态应支持战损，碰撞与选取应一致 " + state);
            }
        }
        int x = 1;
        for (String id : new String[]{"rain_shed_0", "ventilator", "sign_11", "gas_tank"}) {
            var pos = h.absolutePos(new BlockPos(x, 2, 2));
            h.setBlock(x, 1, 2, Blocks.STONE_BRICKS);
            h.setBlock(x, 2, 1, Blocks.STONE_BRICKS);
            h.setBlock(x, 2, 2, block(id));
            var state = level.getBlockState(pos);
            boolean awning = id.equals("rain_shed_0");
            Vec3 from = Vec3.atLowerCornerOf(pos).add(8.5 / 16, (awning ? 6.5 : 9.5) / 16, 1.25);
            var ray = new ClipContext(from, from.add(0, 0, -1.5), ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, CollisionContext.empty());
            var hit = level.clip(ray);
            h.assertTrue(hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos), "应先命中 " + state);
            if (awning) {
                h.assertTrue(Math.abs(hit.getLocation().z - pos.getZ() - 15./16) < 1e-6, "射线应命中垂帘外侧");
                var under = new ClipContext(from.add(0, -0.25, 0), from.add(0, -0.25, -1.5), ClipContext.Block.COLLIDER,
                    ClipContext.Fluid.NONE, CollisionContext.empty());
                h.assertTrue(level.clip(under).getBlockPos().equals(pos.north()), "垂帘下方空隙应畅通");
            }
            TerrainVoxelDamage.carveTunnel(level, from, from.add(0, 0, -1.25), 0.1f, VoxelCarveProfile.CLEAN);
            var through = level.clip(ray);
            h.assertTrue(TerrainVoxelDamage.hasDamage(level, pos) && level.getBlockState(pos).is(state.getBlock())
                && through.getType() == HitResult.Type.BLOCK && through.getBlockPos().equals(pos.north()),
                "射线应穿过局部破口命中后墙 " + state);
            x++;
        }
        h.succeed();
    }

    /**
     * 服务端主线程贯穿纯薄面、贴面拼接件与分离装饰件，检查首发碰撞及破口残留。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaSheets")
    public static void independentSheets(GameTestHelper h) {
        var level = h.getLevel();
        int x = 1;
        for (String id : new String[]{"spiral_razor_wire", "basketball_net", "fire_hydrant", "wastepaper_basket"}) {
            var pos = h.absolutePos(new BlockPos(x, 2, 2));
            if (id.equals("basketball_net")) h.setBlock(x, 2, 1, Blocks.STONE_BRICKS);
            else h.setBlock(x, 1, 2, Blocks.STONE_BRICKS);
            h.setBlock(x, 2, 2, block(id));
            double u = id.equals("fire_hydrant") ? 3.5 : 7.5;
            Vec3 start = Vec3.atLowerCornerOf(pos).add(u / 16, 7.5 / 16, 1.125);
            Vec3 end = start.add(0, 0, -1.12);
            var ray = new ClipContext(start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
            var hit = level.clip(ray);
            h.assertTrue(hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(pos), "薄面应挡弹 " + id);
            TerrainVoxelDamage.carveTunnel(level, start, end, 0.09f, VoxelCarveProfile.CLEAN);
            h.assertTrue(level.getBlockState(pos).is(block(id)) && TerrainVoxelDamage.hasDamage(level, pos)
                && level.clip(ray).getType() == HitResult.Type.MISS, "破口应贯通且留有材料 " + id);
            x++;
        }
        h.succeed();
    }

    /**
     * 服务端主线程检查细灯杆通过常规微体素流程坍塌，同时抽查家电与商店的适配。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaSmall")
    public static void smallDecorations(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        for (String id : new String[]{"pc_case", "microwaver", "empty_goods_shelf_hook_base", "medieval_street_light_pole"}) {
            h.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos, block(id).defaultBlockState()),
                "简单装饰物应允许雕刻 " + id);
        }
        h.setBlock(2, 2, 2, block("medieval_street_light_pole"));
        var result = TerrainVoxelDamage.carveSphereInBlock(level, pos, Vec3.atCenterOf(pos), 0.56f, VoxelCarveProfile.CLEAN);
        h.assertTrue(result.newlyCarvedVoxels() > 0 && result.collapsedBlocks() == 1 && level.getBlockState(pos).isAir(),
            "小物件应通过现有的材料耗尽机制坍塌");
        h.succeed();
    }

    /**
     * 服务端主线程从音箱外圈射入，检查贴面命中、浅孔内壁和贯穿后的通路。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaSurface")
    public static void speakerSurfaceAndBody(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        h.setBlock(2, 1, 2, Blocks.STONE_BRICKS);
        h.setBlock(2, 2, 2, block("audio_large_brown_concrete"));
        var speaker = level.getBlockState(pos);
        h.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos, speaker), "音箱贴面需要参与雕刻");
        Vec3 start = Vec3.atLowerCornerOf(pos).add(1.5 / 16, 7.5 / 16, 0.95);
        Vec3 end = start.add(0, 0, -0.94);
        var ray = new ClipContext(start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
        var hit = level.clip(ray);
        h.assertTrue(hit.getType() == HitResult.Type.BLOCK
            && Math.abs((hit.getLocation().z - pos.getZ()) * 16 - 12.1) < 1e-5, "应先击中音箱外圈");
        TerrainVoxelDamage.carveTunnel(level, start, hit.getLocation().add(0, 0, -0.12), 0.04f, VoxelCarveProfile.CLEAN);
        var inside = level.clip(ray);
        h.assertTrue(inside.getType() == HitResult.Type.BLOCK
            && inside.getLocation().z < pos.getZ() + 11. / 16, "浅孔应穿过贴面并在箱体内部停止");
        TerrainVoxelDamage.carveTunnel(level, start, end, 0.09f, VoxelCarveProfile.CLEAN);
        h.assertTrue(level.getBlockState(pos).is(speaker.getBlock())
            && level.clip(ray).getType() == HitResult.Type.MISS, "贯穿孔应畅通且保留音箱");
        h.succeed();
    }

    /**
     * 服务端主线程从上方射过环灯，验证中央空隙、边圈命中和打穿后的射线通路。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaInclined")
    public static void inclinedRing(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        h.setBlock(2, 1, 2, Blocks.STONE_BRICKS);
        h.setBlock(2, 2, 2, block("ring_light_orange_concrete"));
        var ring = level.getBlockState(pos);
        h.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos, ring), "环灯应支持局部战损");
        Vec3 start = Vec3.atLowerCornerOf(pos).add(8.5 / 16, 0.9, 8.5 / 16);
        var through = new ClipContext(start, start.add(0, -1.1, 0), ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE, CollisionContext.empty());
        h.assertTrue(level.clip(through).getBlockPos().equals(pos.below()), "环心应露出下方砖块");
        Vec3 edge = start.add(0, 0, 4. / 16);
        var rim = new ClipContext(edge, edge.add(0, -1.1, 0), ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE, CollisionContext.empty());
        var hit = level.clip(rim);
        h.assertTrue(hit.getBlockPos().equals(pos), "灯圈应挡住射线");
        TerrainVoxelDamage.carveSphereInBlock(level, pos, hit.getLocation(), 0.09f, VoxelCarveProfile.CLEAN);
        h.assertTrue(level.getBlockState(pos).is(ring.getBlock()) && TerrainVoxelDamage.hasDamage(level, pos)
            && level.clip(rim).getBlockPos().equals(pos.below()), "灯圈应保留，射线应穿过局部缺口");
        h.succeed();
    }

    /**
     * 服务端主线程逐朝向检查手机轮廓、贴底零件和贯穿后的射线通路。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaEdge")
    public static void phoneAtBlockBoundary(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        var phone = block("phone_yellow_concrete");
        var cell = Shapes.block().bounds();
        for (var state : phone.getStateDefinition().getPossibleStates()) {
            var shape = state.getCollisionShape(level, pos);
            h.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos, state)
                && shape.bounds().intersect(cell).equals(shape.bounds()), "手机碰撞应限制在本格 " + state);
        }
        h.setBlock(2, 1, 2, Blocks.STONE_BRICKS);
        h.setBlock(2, 2, 2, phone);
        Vec3 start = Vec3.atLowerCornerOf(pos).add(6.5 / 16, 0.8, 5.5 / 16);
        var ray = new ClipContext(start, start.add(0, -1, 0), ClipContext.Block.COLLIDER,
            ClipContext.Fluid.NONE, CollisionContext.empty());
        var hit = level.clip(ray);
        h.assertTrue(hit.getBlockPos().equals(pos) && Math.abs(hit.getLocation().y - pos.getY() - 1. / 16) < 1e-6,
            "手机应在底层体素的上表面命中");
        TerrainVoxelDamage.carveSphereInBlock(level, pos, hit.getLocation(), 0.08f, VoxelCarveProfile.CLEAN);
        h.assertTrue(level.getBlockState(pos).is(phone) && TerrainVoxelDamage.hasDamage(level, pos)
            && level.clip(ray).getBlockPos().equals(pos.below()), "局部打穿手机后射线应命中支撑块");
        h.succeed();
    }

    /**
     * 服务端主线程核对两侧扶手的碰撞边界，并检查三座拼接时接缝两边的战损。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaCouch")
    public static void couchArmsAndSeam(GameTestHelper h) {
        var level = h.getLevel();
        var couch = block("couch_decorative_red_wool");
        var left = h.absolutePos(new BlockPos(1, 2, 2));
        for (int x = 1; x <= 3; x++) h.setBlock(x, 1, 2, Blocks.STONE_BRICKS);
        h.setBlock(1, 2, 2, couch);
        for (var state : couch.getStateDefinition().getPossibleStates()) {
            h.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, left, state), "沙发拼接状态应允许雕刻 " + state);
        }
        for (int x : new int[]{-1, 1, 8, 15, 17}) {
            Vec3 start = Vec3.atLowerCornerOf(left).add(x / 16., 10. / 16, 1.25);
            var hit = level.clip(new ClipContext(start, start.add(0, 0, -0.75), ClipContext.Block.COLLIDER,
                ClipContext.Fluid.NONE, CollisionContext.empty()));
            boolean onArm = x == 1 || x == 15;
            h.assertTrue(onArm ? hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(left)
                : hit.getType() == HitResult.Type.MISS, "扶手仅在本格的边缘挡弹，横坐标 " + x);
        }
        h.setBlock(2, 2, 2, couch);
        h.setBlock(3, 2, 2, couch);
        h.assertTrue(axis(level.getBlockState(left), "pos").equals("left")
            && axis(level.getBlockState(left.east()), "pos").equals("middle")
            && axis(level.getBlockState(left.east(2)), "pos").equals("right"), "三座沙发应连续拼接");
        Vec3 start = Vec3.atLowerCornerOf(left).add(1, 1.3, 0.66);
        Vec3 end = start.add(0, -1.275, 0);
        var ray = new ClipContext(start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
        h.assertTrue(level.clip(ray).getType() == HitResult.Type.BLOCK, "拼接坐垫的接缝应挡弹");
        TerrainVoxelDamage.carveTunnel(level, start, end, 0.15f, VoxelCarveProfile.CLEAN);
        h.assertTrue(TerrainVoxelDamage.hasDamage(level, left) && TerrainVoxelDamage.hasDamage(level, left.east())
            && !TerrainVoxelDamage.hasDamage(level, left.east(2)) && level.clip(ray).getType() == HitResult.Type.MISS,
            "接缝应贯通且只损伤相邻两座");
        h.succeed();
    }

    /**
     * 服务端主线程逐状态检查跨格家具的碰撞和选取边界，在高柜上验证本格射线、贯穿与整体坍塌。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaLocal")
    public static void localDamageOnOversizedFurniture(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        var cube = Shapes.block().bounds();
        for (var block : BuiltInRegistries.BLOCK) {
            var id = BuiltInRegistries.BLOCK.getKey(block);
            if (YuushyaCompat.clippedVariants(id).isEmpty()) continue;
            for (var state : block.getStateDefinition().getPossibleStates()) {
                var shape = state.getCollisionShape(level, pos);
                if ((id.getPath().equals("fish_tank_a_middle") || id.getPath().equals("fish_tank_b_middle"))
                    && axis(state, "xpos").equals("middle") && axis(state, "zpos").equals("middle")) {
                    h.assertTrue(shape.isEmpty() && state.getShape(level, pos).isEmpty()
                        && !TerrainVoxelDamage.isBlockCarvable(level, pos, state), "鱼缸内部应无材料 " + state);
                    continue;
                }
                h.assertTrue(!shape.isEmpty() && shape.bounds().intersect(cube).equals(shape.bounds())
                    && TerrainVoxelDamage.isBlockCarvable(level, pos, state),
                    "跨格模型必须在本格内具备有效材料 " + state);
                h.assertTrue(!Shapes.joinIsNotEmpty(shape, state.getShape(level, pos), BooleanOp.NOT_SAME),
                    "跨格模型选取和碰撞应一致 " + state);
            }
        }
        h.assertTrue(TerrainVoxelDamage.isBlockCarvable(level, pos, block("classroom_chair").defaultBlockState()),
            "跨格椅背应允许局部战损");
        h.setBlock(2, 1, 2, Blocks.STONE_BRICKS);
        h.setBlock(2, 2, 2, block("tall_safe"));
        h.setBlock(2, 3, 3, Blocks.STONE_BRICKS);
        var base = Vec3.atLowerCornerOf(pos);
        Vec3 from = base.add(0.5, 0.5, -0.3);
        Vec3 to = base.add(0.5, 0.5, 1.2);
        var ray = new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
        var upper = new ClipContext(from.add(0, 0.75, 0), to.add(0, 0.75, 0),
            ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
        h.assertTrue(level.clip(ray).getBlockPos().equals(pos)
            && level.clip(upper).getBlockPos().equals(pos.above().south()), "柜体挡弹，外伸部分不得劫持邻格射线");
        var outside = TerrainVoxelDamage.carveSphereInBlock(level, pos, base.add(0.5, 1.25, 0.5),
            0.1f, VoxelCarveProfile.CLEAN);
        h.assertTrue(outside.newlyCarvedVoxels() == 0 && !TerrainVoxelDamage.hasDamage(level, pos),
            "格外切削不得投射到柜顶");
        TerrainVoxelDamage.carveTunnel(level, from, to, 0.14f, VoxelCarveProfile.CLEAN);
        h.assertTrue(TerrainVoxelDamage.hasDamage(level, pos) && level.clip(ray).getType() == HitResult.Type.MISS
            && !TerrainVoxelDamage.hasDamage(level, pos.above().south()), "柜体应贯通，邻接高处墙面保持完好");
        TerrainVoxelDamage.carveSphereInBlock(level, pos, Vec3.atCenterOf(pos), 1.1f, VoxelCarveProfile.CLEAN);
        h.assertTrue(level.getBlockState(pos).isAir() && level.getBlockState(pos.above()).isAir(),
            "本格材料耗尽时整件家具消失");
        h.succeed();
    }

    /**
     * 服务端主线程逐状态检查竖向切片的选取、碰撞与战损资格，用冰箱验证两条接缝。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaColumns")
    public static void verticalSections(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        var cell = Shapes.block().bounds();
        for (var id : YuushyaCompat.columns()) {
            for (var state : BuiltInRegistries.BLOCK.get(id).getStateDefinition().getPossibleStates()) {
                var shape = state.getCollisionShape(level, pos);
                boolean empty = axis(state, "pos").equals("none")
                    || axis(state, "pos").equals("top") && id.getPath().startsWith("car_") && id.getPath().endsWith("_part_a");
                h.assertTrue(shape.isEmpty() == empty && (empty || shape.bounds().intersect(cell).equals(shape.bounds()))
                    && !Shapes.joinIsNotEmpty(shape, state.getShape(level, pos), BooleanOp.NOT_SAME)
                    && TerrainVoxelDamage.isBlockCarvable(level, pos, state) == !empty, "竖向切片的材料与战损资格不符 " + state);
            }
        }
        var fridge = block("refrigerator");
        h.setBlock(2, 1, 2, Blocks.STONE_BRICKS);
        // 测试结构高三格，顶层围栏需要为冰箱和贯穿射线同时留出空间。
        for (int y = 2; y <= 4; y++) for (int z = 1; z <= 3; z++) h.setBlock(2, y, z, Blocks.AIR);
        var player = h.makeMockPlayer(GameType.CREATIVE);
        player.setPos(Vec3.atBottomCenterOf(pos.south(3)));
        player.setYRot(180);
        var item = new ItemStack(fridge);
        player.setItemInHand(InteractionHand.MAIN_HAND, item);
        item.useOn(new UseOnContext(player, InteractionHand.MAIN_HAND,
            new BlockHitResult(Vec3.atBottomCenterOf(pos), Direction.UP, pos.below(), false)));
        for (int y = 0; y < 3; y++) {
            var part = level.getBlockState(pos.above(y));
            h.assertTrue(part.is(fridge) && axis(part, "pos").equals(List.of("bottom", "middle", "top").get(y)),
                "冰箱应通过正常放置生成三段，段号 " + y + " 实际 " + part);
        }
        for (int seam = 1; seam <= 2; seam++) {
            var from = Vec3.atLowerCornerOf(pos).add(0.5, seam, 1.2);
            var to = from.add(0, 0, -1.4);
            var ray = new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
            var first = level.clip(ray);
            h.assertTrue(first.getType() == HitResult.Type.BLOCK && first.getBlockPos().equals(pos.above(seam)),
                "完整接缝应在冰箱表面挡弹 " + first.getBlockPos());
            TerrainVoxelDamage.carveTunnel(level, from, to, 0.14f, VoxelCarveProfile.CLEAN);
            for (int y = 0; y < 3; y++) {
                var part = pos.above(y);
                h.assertTrue(level.getBlockState(part).is(fridge) && TerrainVoxelDamage.hasDamage(level, part) == (y <= seam),
                    "跨缝损伤应限于已命中的段 " + y);
            }
            var through = level.clip(ray);
            h.assertTrue(through.getType() == HitResult.Type.MISS, "接缝打穿后应能通过射线 " + seam + " " + through.getLocation());
        }
        TerrainVoxelDamage.carveSphereInBlock(level, pos.above(), Vec3.atCenterOf(pos.above()), 1, VoxelCarveProfile.CLEAN);
        for (int y = 0; y < 3; y++) {
            h.assertTrue(level.getBlockState(pos.above(y)).isAir() && !TerrainVoxelDamage.hasDamage(level, pos.above(y)),
                "中段耗尽后整列及战损应清除");
        }
        h.succeed();
    }

    /**
     * 服务端主线程检查两种鱼缸从内部到边壁的连接变化和破口清理。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaTanks")
    public static void connectedTankWalls(GameTestHelper h) {
        var level = h.getLevel();
        var pos = h.absolutePos(new BlockPos(2, 2, 2));
        for (String name : List.of("fish_tank_a_middle", "fish_tank_b_middle")) {
            var tank = block(name);
            for (int x = 1; x <= 3; x++) for (int z = 1; z <= 3; z++) {
                h.setBlock(x, 1, z, Blocks.STONE_BRICKS);
                h.setBlock(x, 2, z, tank);
            }
            var center = level.getBlockState(pos);
            h.assertTrue(center.is(tank) && !center.is(VoxelCarveTags.UNCARVABLE)
                && center.getCollisionShape(level, pos).isEmpty() && !TerrainVoxelDamage.isBlockCarvable(level, pos),
                "四面连接的鱼缸中部应为空 " + center);
            level.removeBlock(pos.west(), false);
            var wall = level.getBlockState(pos);
            var shape = wall.getCollisionShape(level, pos);
            h.assertTrue(!shape.isEmpty() && TerrainVoxelDamage.isBlockCarvable(level, pos)
                && !YuushyaCompat.suppressDecal(level, pos), "暴露的玻璃侧壁应允许战损");
            var hit = shape.toAabbs().getFirst().getCenter().add(Vec3.atLowerCornerOf(pos));
            TerrainVoxelDamage.carveSphereInBlock(level, pos, hit, 0.07f, VoxelCarveProfile.CLEAN);
            h.assertTrue(TerrainVoxelDamage.hasDamage(level, pos), "玻璃侧壁应保留破口");
            h.setBlock(1, 2, 2, tank);
            h.assertTrue(level.getBlockState(pos) == center && !TerrainVoxelDamage.hasDamage(level, pos),
                "拼回玻璃后内部空格应清除破口");
            for (int x = 1; x <= 3; x++) for (int z = 1; z <= 3; z++) h.setBlock(x, 2, z, Blocks.AIR);
        }
        h.succeed();
    }

    /**
     * 服务端主线程逐朝向验证真实放置、切片资格与三段任意位置拆除后的回收。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaSides", timeoutTicks = 500)
    public static void sidePlacement(GameTestHelper h) {
        var level = h.getLevel();
        var center = sideSpace(h);
        var player = h.makeMockPlayer(GameType.CREATIVE);
        var bounds = Shapes.block().bounds();
        int total = 0;
        for (var source : YuushyaPartBlock.Source.values()) {
            for (var facing : Direction.Plane.HORIZONTAL) {
                var pieces = source.sides(facing);
                h.assertTrue(!pieces.isEmpty(), "完整模型应提供侧格 " + source.id + facing);
                placeColumn(h, player, center, source, facing);
                var root = level.getBlockState(center);
                h.assertTrue(root.getValue(YuushyaPartBlock.EXPANDED) == 1, "放置应进入按格切分模式 " + root);
                for (var entry : pieces.entrySet()) {
                    var pos = center.offset(entry.getKey());
                    var state = level.getBlockState(pos);
                    var shape = state.getCollisionShape(level, pos);
                    h.assertTrue(state.getDestroySpeed(level, pos) == root.getDestroySpeed(level, center)
                        && state.getBlock().getExplosionResistance() == root.getBlock().getExplosionResistance()
                        && state.getBlock().getCloneItemStack(level, pos, state).is(root.getBlock().asItem()),
                        "侧格的材料强度与选取物品应当匹配主列 " + state);
                    h.assertTrue(state == YuushyaPartBlock.state(source, facing, entry.getKey())
                        && TerrainVoxelDamage.isBlockCarvable(level, pos) && !shape.isEmpty()
                        && shape.bounds().intersect(bounds).equals(shape.bounds())
                        && !Shapes.joinIsNotEmpty(shape, entry.getValue(), BooleanOp.NOT_SAME)
                        && !Shapes.joinIsNotEmpty(shape, state.getShape(level, pos), BooleanOp.NOT_SAME),
                        "侧格所有权或材料异常 " + state + " " + entry.getKey());
                    h.assertTrue(java.util.Arrays.equals(VoxelSolidMaskCache.getMask(state),
                        VoxelBitMath.rasterizeAabbs(shape.toAabbs())), "体素与实际碰撞形状不符 " + state);
                    total++;
                }
                level.removeBlock(center.above(facing.get2DDataValue() % 3 - 1), false);
                for (var pos : BlockPos.betweenClosed(center.offset(-1,-1,-1), center.offset(1,1,1))) {
                    h.assertTrue(level.getBlockState(pos).isAir(), "拆除后发现残留 " + level.getBlockState(pos));
                }
            }
        }
        VoxelCarve.LOGGER.info("Checked {} placed Yuushya side pieces", total);
        h.succeed();
    }

    /**
     * 服务端主线程验证占位冲突整组回退、正面接缝贯穿和侧格打空后建筑的归属。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaFront")
    public static void frontAndConflict(GameTestHelper h) {
        var level = h.getLevel();
        var center = sideSpace(h);
        var player = h.makeMockPlayer(GameType.CREATIVE);
        var source = YuushyaPartBlock.Source.VENDING_MACHINE_RED_V;
        var occupied = center.south().east();
        level.setBlockAndUpdate(occupied, Blocks.GOLD_BLOCK.defaultBlockState());
        placeColumn(h, player, center, source, Direction.NORTH);
        h.assertTrue(level.getBlockState(center).getValue(YuushyaPartBlock.EXPANDED) == 0
            && level.getBlockState(occupied).is(Blocks.GOLD_BLOCK), "冲突时完整保留三段和邻居");
        for (var delta : source.sides(Direction.NORTH).keySet()) {
            var p = center.offset(delta);
            h.assertTrue(p.equals(occupied) || level.getBlockState(p).isAir(), "冲突时不得部分补格 " + p);
        }
        level.removeBlock(occupied, false);
        level.removeBlock(center, false);
        placeColumn(h, player, center, source, Direction.NORTH);
        var from = Vec3.atLowerCornerOf(center).add(0.346875, 1, 1.6);
        var to = from.add(0, 0, -1.67);
        var ray = new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, CollisionContext.empty());
        var first = level.clip(ray);
        h.assertTrue(first.getBlockPos().equals(center.south().above()) && first.getLocation().z > center.getZ() + 1,
            "应先命中外伸货架");
        TerrainVoxelDamage.carveTunnel(level, from, to, 0.225f, VoxelCarveProfile.CLEAN);
        for (var pos : List.of(center, center.above(), center.south(), center.above().south())) {
            h.assertTrue(TerrainVoxelDamage.hasDamage(level, pos), "贯穿应跨越上下和前后接缝 " + pos);
        }
        h.assertTrue(level.clip(ray).getType() == HitResult.Type.MISS, "接缝应当贯通");
        TerrainVoxelDamage.carveSphereInBlock(level, occupied, Vec3.atCenterOf(occupied), 1, VoxelCarveProfile.CLEAN);
        h.assertTrue(level.getBlockState(occupied).isAir() && level.getBlockState(center).getValue(YuushyaPartBlock.EXPANDED) == 1,
            "侧格单独耗尽时其余格保持分段");
        level.setBlockAndUpdate(occupied, Blocks.GOLD_BLOCK.defaultBlockState());
        level.removeBlock(center.below(), false);
        h.assertTrue(level.getBlockState(occupied).is(Blocks.GOLD_BLOCK)
            && level.getBlockState(center.south()).isAir() && !TerrainVoxelDamage.hasDamage(level, center.south()),
            "回收不得误伤后填方块，破口数据应清除");
        h.succeed();
    }

    /**
     * 服务端主线程验证仅靠相邻车顶切片支撑时的局部战损。
     * @param h 独立批次的测试世界
     */
    @GameTest(template = "empty_platform", batch = "yuushyaRoofs")
    public static void supportedRoofs(GameTestHelper h) {
        var level = h.getLevel();
        var center = sideSpace(h);
        var player = h.makeMockPlayer(GameType.CREATIVE);
        for (var source : List.of(YuushyaPartBlock.Source.TRUCK_HEAD_BLUE, YuushyaPartBlock.Source.CAR_WHITE_PART_B)) {
            placeColumn(h, player, center, source, Direction.NORTH);
            var truck = source == YuushyaPartBlock.Source.TRUCK_HEAD_BLUE;
            var start = Vec3.atLowerCornerOf(center).add(0.48, 2.6, 0.54);
            var end = start.add(0, truck ? -0.95 : -1.597, 0);
            TerrainVoxelDamage.carveTunnel(level, start, end, truck ? 0.241f : 0.147f, VoxelCarveProfile.CLEAN);
            h.assertTrue(TerrainVoxelDamage.hasDamage(level, center.above()) && !level.getBlockState(center).isAir()
                && level.clip(new ClipContext(start, end, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE,
                CollisionContext.empty())).getType() == HitResult.Type.MISS, "侧向支撑应保住穿孔车顶 " + source);
            level.removeBlock(center, false);
        }
        h.succeed();
    }

    /**
     * 服务端主线程为三段结构准备足够的净空。
     * @param h 独立测试世界
     * @return 放置后的中段绝对坐标
     */
    private static BlockPos sideSpace(GameTestHelper h) {
        var center = h.absolutePos(new BlockPos(2, 3, 2));
        for (var pos : BlockPos.betweenClosed(center.offset(-2,-2,-2), center.offset(2,3,2))) {
            h.getLevel().setBlock(pos, pos.getY() == center.getY() - 2
                ? Blocks.STONE_BRICKS.defaultBlockState() : Blocks.AIR.defaultBlockState(), 18);
        }
        return center;
    }

    /**
     * 服务端主线程通过 Yuushya 方块物品放置整列。
     * @param h 独立测试世界
     * @param player 模拟放置者
     * @param center 预期的中段坐标，单位为格
     * @param source 来源模型
     * @param facing 放置时的水平朝向
     */
    private static void placeColumn(GameTestHelper h, Player player, BlockPos center, YuushyaPartBlock.Source source, Direction facing) {
        var p = center.below();
        player.setPos(Vec3.atBottomCenterOf(p.relative(facing.getOpposite(), 4)));
        player.setYRot(facing.toYRot());
        var block = BuiltInRegistries.BLOCK.get(source.id);
        var item = new ItemStack(block);
        player.setItemInHand(InteractionHand.MAIN_HAND, item);
        item.useOn(new UseOnContext(player, InteractionHand.MAIN_HAND,
            new BlockHitResult(Vec3.atBottomCenterOf(p), Direction.UP, p.below(), false)));
        var state = h.getLevel().getBlockState(center);
        h.assertTrue(state.is(block) && state.getValue(BlockStateProperties.HORIZONTAL_FACING) == facing,
            "应按放置方向生成三段 " + state);
    }

    /**
     * 服务端主线程读取拼接属性的序列化值。
     * @param state 装饰方块状态
     * @param key 拼接属性名
     * @return 属性的资源名称，缺失时终止测试
     */
    private static String axis(BlockState state, String key) {
        var property = state.getBlock().getStateDefinition().getProperty(key);
        return ((StringRepresentable) state.getValues().get(property)).getSerializedName();
    }

    /**
     * 服务端主线程取得真实方块。
     * @param name Yuushya 路径
     * @return 已注册的样本，缺失时终止测试
     */
    private static Block block(String name) {
        return BuiltInRegistries.BLOCK.getOptional(ResourceLocation.fromNamespaceAndPath("yuushya", name)).orElseThrow();
    }
}

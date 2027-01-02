package io.github.sweetzonzi.voxel_carve.compat.yuushya;

import com.yuushya.block.blockstate.PositionVerticalState;
import com.yuushya.block.blockstate.YuushyaBlockStates;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.StringRepresentable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.material.PushReaction;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.registries.DeferredRegister;
import net.minecraftforge.registries.ForgeRegistries;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 无独立物品和方块实体的外伸切片。完整形状只取决于方块状态，可在空世界中预计算。 */
public final class YuushyaPartBlock extends Block {
    /** 主列的持久标记。0 为三段渲染，1 为按格渲染，侧格损毁不改变此值。 */
    public static final IntegerProperty EXPANDED = IntegerProperty.create("vb_parts", 0, 1);
    /** 按来源方块路径确定切片贴图、材质与所属主列。 */
    public static final EnumProperty<Source> SOURCE = EnumProperty.create("source", Source.class);
    private static final IntegerProperty PIECE = IntegerProperty.create("piece", 0, 23);
    // 按 Z、Y、X 从负到正排列，X 最快，跳过中心列的三格。序号写入区块存档。
    private static final List<BlockPos> OFFSETS = BlockPos.betweenClosedStream(-1, -1, -1, 1, 1, 1)
        .filter(p -> p.getX() != 0 || p.getZ() != 0).map(BlockPos::immutable).toList();
    /** 侧格方块在区块存档及资源包中使用的固定命名空间。 */
    public static final String PART_NAMESPACE = "voxel_breach";
    private static final DeferredRegister<Block> REGISTRY = DeferredRegister.create(ForgeRegistries.BLOCKS, PART_NAMESPACE);
    private static final java.util.function.Supplier<YuushyaPartBlock> PART = REGISTRY.register("yuushya_part", YuushyaPartBlock::new);

    /** 具备固定外形的三段装饰物。枚举序列化为来源路径，颜色与车型独立持久化。 */
    public enum Source implements StringRepresentable {
        /** 蓝色自动售货机 B。 */
        VENDING_MACHINE_BLUE_H,
        /** 蓝色自动售货机 A。 */
        VENDING_MACHINE_BLUE_V,
        /** 银色自动售货机 B。 */
        VENDING_MACHINE_GRAY_H,
        /** 银色自动售货机 A。 */
        VENDING_MACHINE_GRAY_V,
        /** 红色自动售货机 B。 */
        VENDING_MACHINE_RED_H,
        /** 红色自动售货机 A。 */
        VENDING_MACHINE_RED_V,
        /** 饮料柜 A。 */
        BEVERAGE_DRAWER,
        /** 饮料柜 B。 */
        BEVERAGE_DRAWER_SYM,
        /** 蓝色车头。 */
        CAR_BLUE_PART_A,
        /** 黑色车头。 */
        CAR_DARK_PART_A,
        /** 红色车头。 */
        CAR_RED_PART_A,
        /** 白色车头。 */
        CAR_WHITE_PART_A,
        /** 黄色车头。 */
        CAR_YELLOW_PART_A,
        /** 蓝色车尾。 */
        CAR_BLUE_PART_B,
        /** 黑色车尾。 */
        CAR_DARK_PART_B,
        /** 红色车尾。 */
        CAR_RED_PART_B,
        /** 白色车尾。 */
        CAR_WHITE_PART_B,
        /** 黄色车尾。 */
        CAR_YELLOW_PART_B,
        /** 蓝色卡车头。 */
        TRUCK_HEAD_BLUE,
        /** 黑色卡车头。 */
        TRUCK_HEAD_DARK,
        /** 红色卡车头。 */
        TRUCK_HEAD_RED,
        /** 白色卡车头。 */
        TRUCK_HEAD_WHITE,
        /** 黄色卡车头。 */
        TRUCK_HEAD_YELLOW,
        /** 电瓶车。 */
        ELECTRIC_MOTORCYCLE;

        /** 主列方块的完整注册名。 */
        public final ResourceLocation id = new ResourceLocation("yuushya", name().toLowerCase(Locale.ROOT));
        private static final Map<ResourceLocation, Source> BY_ID = new HashMap<>();
        static {
            for (var source : values()) BY_ID.put(source.id, source);
        }
        private volatile Map<Direction, Map<BlockPos, VoxelShape>> sides = Map.of();

        /**
         * 加载线程和主线程查找可补格的固定外形。
         * @param id 主方块注册名
         * @return 对应来源，其他装饰物返回空值
         */
        public static @Nullable Source find(ResourceLocation id) {
            return BY_ID.get(id);
        }

        /**
         * 加载线程绑定全部朝向的预生成切片。
         * @param models 本轮模型解析器
         */
        void load(YuushyaModelShapes models) {
            try {
                sides = models.resolveSides(id.getPath());
            } catch (IOException | RuntimeException e) {
                VoxelCarve.LOGGER.warn("Using three vertical parts for {} because its horizontal slices failed to load", id, e);
            }
        }

        /**
         * 主线程、模型烘焙线程读取相对中段的世界方向偏移。
         * @param facing 主列的水平朝向
         * @return 有实际材料的外伸切片，未适配时为空表
         */
        public Map<BlockPos, VoxelShape> sides(Direction facing) {
            return sides.getOrDefault(facing, Map.of());
        }

        /**
         * 加载线程与存档线程读取稳定的来源名称。
         * @return Yuushya 注册名的路径部分
         */
        @Override
        public String getSerializedName() {
            return id.getPath();
        }
    }

    /** 加载线程创建独立受损、无掉落且不能被活塞单独推动的切片。 */
    private YuushyaPartBlock() {
        super(BlockBehaviour.Properties.of().strength(0.7f, 1.0f).noOcclusion().noLootTable().pushReaction(PushReaction.BLOCK));
    }

    /**
     * 模组加载线程仅在安装 Yuushya 时注册侧格。
     * @param bus 模组事件总线
     */
    public static void register(IEventBus bus) {
        REGISTRY.register(bus);
    }

    /**
     * 加载线程定义唯一确定网格与归属的状态。
     * @param builder 本方块的状态构建器
     */
    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(SOURCE, BlockStateProperties.HORIZONTAL_FACING, PIECE);
    }

    /**
     * 主线程和模型烘焙线程按世界偏移取得同一个切片状态。
     * @param source 主列来源
     * @param facing 主列水平朝向
     * @param delta 相对中段的非中心偏移，每轴 -1 到 1 格
     * @return 唯一的侧格状态
     */
    public static BlockState state(Source source, Direction facing, BlockPos delta) {
        return PART.get().defaultBlockState().setValue(SOURCE, source)
            .setValue(BlockStateProperties.HORIZONTAL_FACING, facing).setValue(PIECE, OFFSETS.indexOf(delta));
    }

    /**
     * 主线程和渲染线程取得来源的同朝向中段，供材质、渲染层与选取物品使用。
     * @param state 侧格状态
     * @return 对应来源的中段方块状态
     */
    public static BlockState owner(BlockState state) {
        return BuiltInRegistries.BLOCK.get(state.getValue(SOURCE).id).defaultBlockState()
            .setValue(BlockStateProperties.HORIZONTAL_FACING, state.getValue(BlockStateProperties.HORIZONTAL_FACING))
            .setValue(YuushyaBlockStates.POS_VERTICAL, PositionVerticalState.MIDDLE);
    }

    /**
     * 主线程将侧格的选取物品指向完整装饰物。
     * @param level 当前世界
     * @param pos 选中位置，单位为格
     * @param state 选中的侧格
     * @return 来源方块的一件物品
     */
    @Override
    public ItemStack getCloneItemStack(BlockGetter level, BlockPos pos, BlockState state) {
        return new ItemStack(owner(state).getBlock());
    }

    /**
     * 加载线程、主线程与渲染线程查询选取和碰撞共用的局部网格。
     * @param state 侧格状态
     * @param level 方块视图，可以是空世界
     * @param pos 查询位置，单位为格
     * @param context 碰撞上下文，切片几何与实体无关
     * @return 预计算形状，未使用的状态返回空形状
     */
    @Override
    public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        return state.getValue(SOURCE).sides(state.getValue(BlockStateProperties.HORIZONTAL_FACING))
            .getOrDefault(OFFSETS.get(state.getValue(PIECE)), Shapes.empty());
    }

    /**
     * 服务端主线程在 Yuushya 放置三段后检查完整占位范围。冲突时保留整列渲染和世界中所有邻块。
     * @param level 当前世界
     * @param bottom 下段坐标，单位为格
     * @param base Yuushya 放置的下段状态
     * @param placer 放置者，非玩家放置时可以为空
     * @param stack 触发放置的物品栈
     */
    public static void expand(Level level, BlockPos bottom, BlockState base, @Nullable LivingEntity placer, ItemStack stack) {
        if (!(level instanceof ServerLevel server) || !base.hasProperty(EXPANDED)) return;
        var source = Source.find(BuiltInRegistries.BLOCK.getKey(base.getBlock()));
        if (source == null) return;
        var facing = base.getValue(BlockStateProperties.HORIZONTAL_FACING);
        var pieces = source.sides(facing);
        if (pieces.isEmpty()) return;
        var center = bottom.above();
        var column = List.of(base, base.setValue(YuushyaBlockStates.POS_VERTICAL, PositionVerticalState.MIDDLE),
            base.setValue(YuushyaBlockStates.POS_VERTICAL, PositionVerticalState.TOP));
        for (int i = 0; i < column.size(); i++) {
            if (level.getBlockState(bottom.above(i)) != column.get(i)) return;
        }
        for (var delta : pieces.keySet()) {
            var pos = center.offset(delta);
            if (!level.hasChunkAt(pos) || !level.getWorldBorder().isWithinBounds(pos) || !level.getBlockState(pos).isAir()
                || placer instanceof Player player && (!server.mayInteract(player, pos) || !player.mayUseItemAt(pos, Direction.UP, stack))
                || !level.isUnobstructed(state(source, facing, delta), pos, CollisionContext.empty())) return;
        }
        // 相邻方块回调可能抢占空位。部分写入时仅撤回本次放置且仍归属本列的切片。
        var placed = new ArrayList<BlockPos>(pieces.size());
        for (var delta : pieces.keySet()) {
            var pos = center.offset(delta);
            if (!level.getBlockState(pos).isAir() || !level.setBlock(pos, state(source, facing, delta), Block.UPDATE_ALL)) {
                clearSides(level, center, source, facing, placed);
                return;
            }
            placed.add(delta);
        }
        int flags = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
        boolean complete = placed.stream().allMatch(delta -> level.getBlockState(center.offset(delta)) == state(source, facing, delta));
        for (int i = 0; i < column.size(); i++) {
            var pos = bottom.above(i);
            var expected = column.get(i);
            if (complete && level.getBlockState(pos) == expected && level.setBlock(pos, expected.setValue(EXPANDED, 1), flags)) continue;
            for (int j = 0; j < i; j++) {
                var previous = bottom.above(j);
                if (level.getBlockState(previous) == column.get(j).setValue(EXPANDED, 1)) level.setBlock(previous, column.get(j), flags);
            }
            clearSides(level, center, source, facing, placed);
            return;
        }
    }

    /**
     * 服务端主线程在中段消失时清理同来源、同朝向、同相对坐标的切片。
     * @param level 当前世界
     * @param pos 发生变化的主列坐标，单位为格
     * @param old 被替换的主列状态
     * @param next 即将生效的状态
     */
    public static void onColumnRemoved(Level level, BlockPos pos, BlockState old, BlockState next) {
        if (!(level instanceof ServerLevel) || !old.hasProperty(EXPANDED) || old.getValue(EXPANDED) == 0
            || old.getValue(YuushyaBlockStates.POS_VERTICAL) != PositionVerticalState.MIDDLE) return;
        var facing = old.getValue(BlockStateProperties.HORIZONTAL_FACING);
        if (next.is(old.getBlock()) && next.getValue(EXPANDED) == 1 && next.getValue(BlockStateProperties.HORIZONTAL_FACING) == facing
            && next.getValue(YuushyaBlockStates.POS_VERTICAL) == PositionVerticalState.MIDDLE) return;
        var source = Source.find(BuiltInRegistries.BLOCK.getKey(old.getBlock()));
        if (source != null) clearSides(level, pos, source, facing, source.sides(facing).keySet());
    }

    /**
     * 服务端主线程仅回收仍属于本列的方块。打空的外侧格可以由其他建筑占用。
     * @param level 当前世界
     * @param center 主列中段坐标，单位为格
     * @param source 放置的来源
     * @param facing 放置的水平朝向
     * @param offsets 需要回收的侧格相对偏移，单位为格
     */
    private static void clearSides(Level level, BlockPos center, Source source, Direction facing, Iterable<BlockPos> offsets) {
        for (var delta : offsets) {
            var pos = center.offset(delta);
            if (level.getBlockState(pos) == state(source, facing, delta)) level.removeBlock(pos, false);
        }
    }
}

package io.github.sweetzonzi.voxel_carve.mixin.compat.yuushya;

import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaPartBlock;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** Yuushya 装饰方块的拆除入口，覆盖玩家、爆炸和战损坍塌。 */
@Pseudo
@Mixin(targets = "com.yuushya.block.YuushyaBlockFactory$BlockWithClassTypeNormal", remap = false)
abstract class YuushyaRemovalMixin extends Block {
    /** 加载线程匹配方块基类构造签名。 @param properties 方块属性 */
    private YuushyaRemovalMixin(Properties properties) {
        super(properties);
    }

    /**
     * 主线程在主列中段消失时回收关联侧格。
     * @param state 变化前方块状态
     * @param level 当前世界
     * @param pos 方块位置，单位为格
     * @param next 变化后方块状态
     * @param moving 是否由活塞移动触发
     */
    @Override
    protected void onRemove(BlockState state, Level level, BlockPos pos, BlockState next, boolean moving) {
        super.onRemove(state, level, pos, next, moving);
        YuushyaPartBlock.onColumnRemoved(level, pos, state, next);
    }
}

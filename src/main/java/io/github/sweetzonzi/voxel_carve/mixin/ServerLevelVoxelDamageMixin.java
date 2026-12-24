package io.github.sweetzonzi.voxel_carve.mixin;

import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 服务端方块状态变更同步清理 Mixin（注入 {@link ServerLevel#onBlockStateChange}）。
 * <p>
 * 当世界中任意方块被替换、破坏、活塞推动或自然生长导致 {@link BlockState} 变化时，
 * 立即通知 {@link LevelVoxelDamageManager#onBlockStateChanged} 清除旧坐标上残留的微体素损伤、
 * 半格碰撞状态并同步客户端，彻底杜绝“换块串孔”。
 * <p>
 * <b>零开销快路径保证：</b>仅当方块实际变更时才触发，且在 {@code LevelVoxelDamageManager} 内部以
 * {@code oldState == newState}、维度管理器为空或该坐标无损伤记录三级 {@code O(1)} 判空立即返回。
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelVoxelDamageMixin {

    /**
     * 在服务端方块状态发生变更时清理该坐标可能残留的微体素空洞记录。
     */
    @Inject(method = "onBlockStateChange", at = @At("HEAD"))
    private void voxelCarve$onBlockStateChange(BlockPos pos, BlockState oldState, BlockState newState, CallbackInfo ci) {
        LevelVoxelDamageManager.onBlockStateChanged((ServerLevel) (Object) this, pos, oldState, newState);
    }
}

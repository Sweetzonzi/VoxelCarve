package io.github.sweetzonzi.voxel_carve.mixin.compat.physicsmod;

import io.github.sweetzonzi.voxel_carve.client.physicsmod.PhysicsDebris;
import io.github.sweetzonzi.voxel_carve.client.physicsmod.PhysicsFragmentModel;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.diebuddies.config.ConfigBlocks;
import net.diebuddies.config.ConfigClient;
import net.diebuddies.physics.BlockUpdate;
import net.diebuddies.physics.PhysicsMod;
import net.diebuddies.physics.PhysicsWorld;
import net.diebuddies.physics.settings.blocks.BlockPhysicsType;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.LinkedHashMap;

/** 在 Physics Mod 完成方块更新去重和装配过滤后，仅接管受损方块的视觉破裂。 */
@Pseudo
@Mixin(targets = "net.diebuddies.render.PhysicsUpdater", remap = false)
abstract class PhysicsUpdaterMixin {
    /**
     * 客户端主线程沿用 Physics Mod 的距离计算，含子世界坐标转换。
     * @param level 来源世界
     * @param camera 相机坐标，单位为格
     * @param pos 目标方块坐标，单位为格
     * @return 相机至目标的距离平方，单位为平方格
     */
    @Shadow
    private double distanceToSqr(Level level, Vec3 camera, BlockPos pos) {
        throw new AssertionError();
    }

    /**
     * 客户端主线程过滤本帧的破裂集合，保留物理地形、烟雾和爆炸的独立更新队列。
     * @param mod 当前世界的物理模组实例
     * @param level 当前客户端世界
     * @param camera 相机坐标，单位为格
     * @param physics 物理世界
     * @param ci 物理更新回调
     */
    @Inject(method = "updatePhysics", at = @At(value = "INVOKE", target = "Ljava/util/Set;iterator()Ljava/util/Iterator;"), require = 0)
    private void voxelCarve$filterFractures(PhysicsMod mod, ClientLevel level, Vec3 camera, PhysicsWorld physics, CallbackInfo ci) {
        if (!ConfigClient.blockPhysics || mod.removeUpdates.isEmpty()) return;
        double range = ConfigClient.blockPhysicsRange;
        var damaged = new LinkedHashMap<BlockUpdate, long[]>();
        var it = mod.removeUpdates.iterator();
        while (it.hasNext()) {
            var update = it.next();
            var state = update.state;
            if (update.level != level || state.isAir() || update.blockEntity != null) continue;
            if (state.is(Blocks.TNT) || state.is(Blocks.PISTON_HEAD)) continue;
            var next = level.getBlockState(update.pos);
            if (!next.isAir() && !next.is(Blocks.WATER)) continue;
            if (range <= 319.999 && distanceToSqr(level, camera, update.pos) >= range * range) continue;
            var type = ConfigBlocks.getBlockSetting(state.getBlock()).getType();
            if (type != BlockPhysicsType.FRACTURED && type != BlockPhysicsType.FRACTURED_VOXEL
                    && type != BlockPhysicsType.BLOCKY) continue;
            // 方块更新可能先到。给同一批网络操作一个游戏刻，并沿用物理模组的去重队列。
            if (update.processAfterGameTime == 0 && !PhysicsDebris.ready(update.pos)) {
                update.processAfterGameTime = level.getGameTime() + 1;
                it.remove();
                mod.updateQueue.add(update);
                continue;
            }
            long[] holes = PhysicsDebris.takeHoles(update.pos, state);
            // 耗尽标记共用全空洞位图，直接抑制破裂，配额仅分给有残量的格子。
            if (holes == VoxelBitMath.FULL_BLOCK_MASK) it.remove();
            else if (holes != null) damaged.put(update, holes);
        }
        if (damaged.isEmpty()) return;
        int pending = damaged.size();
        int available = Math.max(0, ConfigClient.maxPhysicsObjects - physics.getBodies().size());
        for (var entry : damaged.entrySet()) {
            var update = entry.getKey();
            var pieces = PhysicsDebris.fragments(level.getRandom(), update.state, entry.getValue(), pending--, available);
            if (pieces == null) continue;
            available -= pieces.size();
            mod.removeUpdates.remove(update);
            for (int[] piece : pieces) {
                var fragment = PhysicsFragmentModel.create(level, update.pos, update.state, piece);
                physics.addBlockParticle(fragment).applyRandomSpawnForces(6.5f);
            }
        }
    }
}

package io.github.sweetzonzi.voxel_carve.mixin.compat.physicsmod;

import io.github.sweetzonzi.voxel_carve.client.physicsmod.DebrisHeat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 利用原版爆炸包中直接受损的位置，为物理碎块记录热源。 */
@Mixin(ClientPacketListener.class)
abstract class ClientExplosionHeatMixin {
    /**
     * 客户端主线程在爆炸摧毁方块前读取目标，跳过网络线程上的分发过程。
     * @param packet 原版爆炸包
     * @param ci 客户端处理回调
     */
    @Inject(method = "handleExplosion", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Explosion;finalizeExplosion(Z)V"), require = 0)
    private void voxelCarve$rememberExplosion(ClientboundExplodePacket packet, CallbackInfo ci) {
        var level = Minecraft.getInstance().level;
        if (level != null) DebrisHeat.explosion(level, packet);
    }
}

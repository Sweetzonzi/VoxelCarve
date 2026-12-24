package io.github.sweetzonzi.voxel_carve.network;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;

/**
 * VoxelCarve 1.20.1 Forge {@link SimpleChannel} 网络通道（服务端 → 客户端同步微体素快照与确定性原语）。
 */
public final class VoxelCarveNetwork {

    private static final String PROTOCOL_VERSION = "2";

    @SuppressWarnings("removal")
    private static final SimpleChannel CHANNEL = NetworkRegistry.newSimpleChannel(
        new ResourceLocation(VoxelCarve.MOD_ID, "main"),
        () -> PROTOCOL_VERSION,
        PROTOCOL_VERSION::equals,
        PROTOCOL_VERSION::equals
    );

    private static boolean registered = false;

    private VoxelCarveNetwork() {
    }

    /**
     * 注册 VoxelCarve 服务端到客户端网络消息（幂等，仅在模组初始化阶段调用一次）。
     */
    public static void register() {
        if (registered) return;
        registered = true;

        CHANNEL.registerMessage(
            0,
            SectionVoxelDamagePayload.class,
            SectionVoxelDamagePayload::encode,
            SectionVoxelDamagePayload::decode,
            SectionVoxelDamagePayload::handleInClient,
            Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
        CHANNEL.registerMessage(
            1,
            SectionVoxelOpsPayload.class,
            SectionVoxelOpsPayload::encode,
            SectionVoxelOpsPayload::decode,
            SectionVoxelOpsPayload::handleInClient,
            Optional.of(NetworkDirection.PLAY_TO_CLIENT)
        );
    }

    /**
     * 向指定玩家发送服务端到客户端微体素同步消息。
     *
     * @param player  目标服务端玩家
     * @param message 待发送的网络包实例
     */
    public static void sendToPlayer(@NotNull ServerPlayer player, @NotNull Object message) {
        CHANNEL.send(PacketDistributor.PLAYER.with(() -> player), message);
    }

    /**
     * 向所有正在追踪指定区块的玩家广播微体素同步消息。
     *
     * @param chunk   目标区块
     * @param message 待广播的网络包实例
     */
    public static void sendToTrackingChunk(@NotNull LevelChunk chunk, @NotNull Object message) {
        CHANNEL.send(PacketDistributor.TRACKING_CHUNK.with(() -> chunk), message);
    }
}

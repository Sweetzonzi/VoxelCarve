package io.github.sweetzonzi.voxel_carve.network;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * 按 Section 批量同步微体素损伤位图快照的网络包（服务端 → 客户端，用于区块首次加载与无原语回退自愈）。
 * <p>
 * 线缆编码中每个条目复用 2 字节 {@code localIndex} 的闲置高 4 bit 打包 {@code scorchLevel}（范围 {@code 0..15}），
 * 低 12 bit 存放 Section 内方块局部索引 {@code lx + (ly << 4) + (lz << 8)}（范围 {@code 0..4095}），零额外字节开销；
 * 位图数据使用游程压缩（零游程 + 重复字游程 + 字面量）编码。
 * <p>
 * <b>线程安全：</b>不可变网络载荷；编解码在 Netty IO 线程执行，{@link #handleInClient} 自动切回客户端主线程分发。
 *
 * @param sectionPos 目标 Section 世界坐标（不可为 {@code null}）
 * @param entries    该 Section 内需要同步或清除的方块损伤条目列表（不可为 {@code null}）
 */
public record SectionVoxelDamagePayload(
    @NotNull SectionPos sectionPos,
    @NotNull List<BlockEntry> entries
) implements CustomPacketPayload {

    /**
     * 单个方块的位图快照条目。
     *
     * @param localIndex  Section 内方块局部索引 {@code lx + (ly << 4) + (lz << 8)}（低 12 位有效，范围 {@code 0..4095}）
     * @param trimmedMask 截断尾部全 0 字的微体素空洞掩码（长度 {@code 0} 表示清除该方块的损伤记录；否则长度 {@code 1..64}）
     * @param scorchLevel 静态焦黑等级，范围 {@code 0..15}
     */
    public record BlockEntry(short localIndex, long[] trimmedMask, int scorchLevel) {
        /**
         * 构造无焦黑（{@code scorchLevel = 0}）的方块损伤快照条目。
         *
         * @param localIndex  Section 内方块局部索引（范围 {@code 0..4095}）
         * @param trimmedMask 截断尾部全 0 字的微体素空洞掩码（空数组表示清除损伤）
         */
        public BlockEntry(short localIndex, long[] trimmedMask) {
            this(localIndex, trimmedMask, 0);
        }
    }

    private static volatile @Nullable Consumer<SectionVoxelDamagePayload> clientHandler = null;

    /**
     * 注册客户端接收回调（通常在客户端初始化阶段调用，避免公共网络类直接静态依赖仅客户端类）。
     * <p>
     * <b>线程安全：</b>基于 {@code volatile} 字段发布，任意线程安全。
     *
     * @param handler 客户端主线程处理器；传入 {@code null} 可解绑
     */
    public static void setClientHandler(@Nullable Consumer<SectionVoxelDamagePayload> handler) {
        clientHandler = handler;
    }

    /**
     * NeoForge 网络载荷接收入口：将处理工作派发到客户端主线程执行。
     * <p>
     * <b>调用线程：</b>Netty 网络线程（内部通过 {@link IPayloadContext#enqueueWork(Runnable)} 切回客户端主线程）。
     *
     * @param payload 解码后的载荷实例
     * @param context NeoForge 载荷上下文
     */
    public static void handleInClient(SectionVoxelDamagePayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            Consumer<SectionVoxelDamagePayload> handler = clientHandler;
            if (handler != null) {
                handler.accept(payload);
            }
        });
    }

    /** {@code SectionVoxelDamagePayload} 的二进制流编解码器（Netty 线程安全、无状态）。 */
    public static final StreamCodec<FriendlyByteBuf, SectionVoxelDamagePayload> STREAM_CODEC = StreamCodec.of(
        (buf, payload) -> {
            buf.writeVarInt(payload.sectionPos.x());
            buf.writeVarInt(payload.sectionPos.y());
            buf.writeVarInt(payload.sectionPos.z());
            buf.writeVarInt(payload.entries.size());
            for (BlockEntry entry : payload.entries) {
                int packed = (entry.localIndex & 0xFFF) | ((entry.scorchLevel & 0xF) << 12);
                buf.writeShort(packed);
                VoxelBitMath.writeCompactMask(buf, entry.trimmedMask);
            }
        },
        buf -> {
            int sx = buf.readVarInt();
            int sy = buf.readVarInt();
            int sz = buf.readVarInt();
            int count = Math.max(0, Math.min(VoxelBitMath.VOXEL_COUNT, buf.readVarInt()));
            List<BlockEntry> entries = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int packed = buf.readUnsignedShort();
                short localIdx = (short) (packed & 0xFFF);
                int scorch = (packed >>> 12) & 0xF;
                long[] mask = VoxelBitMath.readCompactMask(buf);
                entries.add(new BlockEntry(localIdx, mask, scorch));
            }
            return new SectionVoxelDamagePayload(SectionPos.of(sx, sy, sz), entries);
        }
    );

    /** 网络载荷唯一类型标识（{@code voxel_carve:section_voxel_damage}）。 */
    public static final CustomPacketPayload.Type<SectionVoxelDamagePayload> TYPE =
        new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VoxelCarve.MOD_ID, "section_voxel_damage"));

    @Override
    public @NotNull CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}

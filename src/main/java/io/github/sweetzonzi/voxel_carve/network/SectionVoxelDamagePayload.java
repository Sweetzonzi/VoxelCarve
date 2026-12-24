package io.github.sweetzonzi.voxel_carve.network;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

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
) {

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
     * 将本载荷编码写入二进制网络缓冲（Netty 线程安全、无状态）。
     *
     * @param buf 目标网络字节缓冲
     */
    public void encode(@NotNull FriendlyByteBuf buf) {
        buf.writeVarInt(sectionPos.x());
        buf.writeVarInt(sectionPos.y());
        buf.writeVarInt(sectionPos.z());
        buf.writeVarInt(entries.size());
        for (BlockEntry entry : entries) {
            int packed = (entry.localIndex & 0xFFF) | ((entry.scorchLevel & 0xF) << 12);
            buf.writeShort(packed);
            VoxelBitMath.writeCompactMask(buf, entry.trimmedMask);
        }
    }

    /**
     * 从二进制网络缓冲解码 {@link SectionVoxelDamagePayload}（Netty 线程安全、无状态）。
     *
     * @param buf 源网络字节缓冲
     * @return 解码后的快照载荷实例
     */
    public static @NotNull SectionVoxelDamagePayload decode(@NotNull FriendlyByteBuf buf) {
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

    /**
     * Forge 网络载荷接收入口：将处理工作派发到客户端主线程执行。
     * <p>
     * <b>调用线程：</b>Netty 网络线程（内部通过 {@link NetworkEvent.Context#enqueueWork(Runnable)} 切回客户端主线程）。
     *
     * @param payload         解码后的载荷实例
     * @param contextSupplier Forge 网络事件上下文提供器
     */
    public static void handleInClient(SectionVoxelDamagePayload payload, Supplier<NetworkEvent.Context> contextSupplier) {
        NetworkEvent.Context context = contextSupplier.get();
        context.enqueueWork(() -> {
            Consumer<SectionVoxelDamagePayload> handler = clientHandler;
            if (handler != null) {
                handler.accept(payload);
            }
        });
        context.setPacketHandled(true);
    }
}

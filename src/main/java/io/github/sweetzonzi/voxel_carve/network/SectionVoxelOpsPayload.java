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
 * 按 Section 批量下发的确定性微体素雕刻/恢复原语包（服务端 → 客户端实时同步）。
 * <p>
 * 相比整块 {@code 512} 字节位图，本载荷仅传输紧凑几何参数与 Section 内方块局部索引
 * {@code lx + (ly << 4) + (lz << 8)}（范围 {@code 0..4095}），客户端使用同一确定性算法重放，
 * 保证双端微体素掩码逐位一致并同步触发本地碎屑粒子、音效与红热余温叠画。
 * <p>
 * <b>线程安全：</b>不可变载荷；编解码在 Netty IO 线程执行，{@link #handleInClient} 自动切回客户端主线程。
 *
 * @param sectionPos 目标 Section 世界坐标（不可为 {@code null}）
 * @param ops        按执行顺序排列的确定性操作原语列表（不可为 {@code null}）
 */
public record SectionVoxelOpsPayload(
    @NotNull SectionPos sectionPos,
    @NotNull List<Op> ops
) implements CustomPacketPayload {

    /**
     * 单个 Section 级确定性微体素同步操作原语。
     */
    public sealed interface Op permits Op.ClearBlocks, Op.PerBlockSphere, Op.ConeCarve, Op.RecoverGrow {

        /**
         * 批量清除指定方块的微体素损伤记录（每块仅 2 字节）。
         *
         * @param localIndices 待清除方块在 Section 内的局部索引数组（范围 {@code 0..4095}）
         */
        record ClearBlocks(short[] localIndices) implements Op {}

        /**
         * 确定性 6-邻域向心渐进恢复原语（每块仅 2 字节）。
         * <p>
         * 客户端按与服务端完全一致的顺序执行 {@code steps} 轮位并行向心膨胀与焦黑衰减，完全愈合时自动清理。
         *
         * @param localIndices 参与恢复的方块在 Section 内的局部索引数组（范围 {@code 0..4095}）
         * @param steps        本次执行的向心生长步数（无符号字节解释，{@code >= 1}）
         */
        record RecoverGrow(short[] localIndices, byte steps) implements Op {}

        /**
         * 同心变半径逐块球形雕刻原语（每块 4 字节：2 字节局部索引 + 2 字节量化半径）。
         *
         * @param originX        公共球心/爆心世界 X 坐标（单位：米）
         * @param originY        公共球心/爆心世界 Y 坐标（单位：米）
         * @param originZ        公共球心/爆心世界 Z 坐标（单位：米）
         * @param roughness      边缘毛刺强度，范围 {@code [0, 1]}
         * @param seed           世界空间噪声种子
         * @param localIndices   受影响方块在 Section 内的局部索引数组（范围 {@code 0..4095}）
         * @param quantizedRadii 与 {@code localIndices} 等长的 16 位量化半径数组（{@code 0.5mm} 精度）
         * @param styleByte      打包的焦黑（高 4 位）与初始红热（低 4 位）视觉风格字节
         */
        record PerBlockSphere(
            double originX,
            double originY,
            double originZ,
            float roughness,
            int seed,
            short[] localIndices,
            short[] quantizedRadii,
            byte styleByte
        ) implements Op {
            /**
             * 构造无焦黑、无红热（{@code styleByte = 0}）的逐块球形雕刻原语。
             *
             * @param originX        公共球心世界 X 坐标（单位：米）
             * @param originY        公共球心世界 Y 坐标（单位：米）
             * @param originZ        公共球心世界 Z 坐标（单位：米）
             * @param roughness      边缘毛刺强度，范围 {@code [0, 1]}
             * @param seed           世界空间噪声种子
             * @param localIndices   受影响方块局部索引数组
             * @param quantizedRadii 对应的 16 位量化半径数组
             */
            public PerBlockSphere(
                double originX, double originY, double originZ,
                float roughness, int seed, short[] localIndices, short[] quantizedRadii
            ) {
                this(originX, originY, originZ, roughness, seed, localIndices, quantizedRadii, (byte) 0);
            }
        }

        /**
         * 变径圆台/圆柱通道雕刻原语（每块 2 字节局部索引）。
         *
         * @param startX       线段起点世界 X 坐标（单位：米）
         * @param startY       线段起点世界 Y 坐标（单位：米）
         * @param startZ       线段起点世界 Z 坐标（单位：米）
         * @param endX         线段终点世界 X 坐标（单位：米）
         * @param endY         线段终点世界 Y 坐标（单位：米）
         * @param endZ         线段终点世界 Z 坐标（单位：米）
         * @param startRadius  起点截面半径（单位：米）
         * @param endRadius    终点截面半径（单位：米）
         * @param roughness    边缘毛刺强度，范围 {@code [0, 1]}
         * @param seed         世界空间噪声种子
         * @param localIndices 受影响方块在 Section 内的局部索引数组（范围 {@code 0..4095}）
         * @param styleByte    打包的焦黑（高 4 位）与初始红热（低 4 位）视觉风格字节
         */
        record ConeCarve(
            double startX,
            double startY,
            double startZ,
            double endX,
            double endY,
            double endZ,
            float startRadius,
            float endRadius,
            float roughness,
            int seed,
            short[] localIndices,
            byte styleByte
        ) implements Op {
            /**
             * 构造无焦黑、无红热（{@code styleByte = 0}）的圆台/圆柱雕刻原语。
             *
             * @param startX       线段起点世界 X 坐标（单位：米）
             * @param startY       线段起点世界 Y 坐标（单位：米）
             * @param startZ       线段起点世界 Z 坐标（单位：米）
             * @param endX         线段终点世界 X 坐标（单位：米）
             * @param endY         线段终点世界 Y 坐标（单位：米）
             * @param endZ         线段终点世界 Z 坐标（单位：米）
             * @param startRadius  起点截面半径（单位：米）
             * @param endRadius    终点截面半径（单位：米）
             * @param roughness    边缘毛刺强度，范围 {@code [0, 1]}
             * @param seed         世界空间噪声种子
             * @param localIndices 受影响方块局部索引数组
             */
            public ConeCarve(
                double startX, double startY, double startZ,
                double endX, double endY, double endZ,
                float startRadius, float endRadius,
                float roughness, int seed, short[] localIndices
            ) {
                this(startX, startY, startZ, endX, endY, endZ, startRadius, endRadius, roughness, seed, localIndices, (byte) 0);
            }
        }
    }

    private static final int KIND_CLEAR = 0;
    private static final int KIND_PER_BLOCK_SPHERE = 1;
    private static final int KIND_CONE = 2;
    private static final int KIND_RECOVER_GROW = 3;

    private static volatile @Nullable Consumer<SectionVoxelOpsPayload> clientHandler = null;

    /**
     * 注册客户端接收回调（在客户端初始化阶段调用）。
     * <p>
     * <b>线程安全：</b>基于 {@code volatile} 字段发布，任意线程安全。
     *
     * @param handler 客户端主线程处理器；传入 {@code null} 可解绑
     */
    public static void setClientHandler(@Nullable Consumer<SectionVoxelOpsPayload> handler) {
        clientHandler = handler;
    }

    /**
     * NeoForge 网络载荷接收入口：将确定性原语重放派发到客户端主线程执行。
     * <p>
     * <b>调用线程：</b>Netty 网络线程（内部通过 {@link IPayloadContext#enqueueWork(Runnable)} 切回客户端主线程）。
     *
     * @param payload 解码后的载荷实例
     * @param context NeoForge 载荷上下文
     */
    public static void handleInClient(SectionVoxelOpsPayload payload, IPayloadContext context) {
        context.enqueueWork(() -> {
            Consumer<SectionVoxelOpsPayload> handler = clientHandler;
            if (handler != null) {
                handler.accept(payload);
            }
        });
    }

    /** {@code SectionVoxelOpsPayload} 的二进制流编解码器（Netty 线程安全、无状态）。 */
    public static final StreamCodec<FriendlyByteBuf, SectionVoxelOpsPayload> STREAM_CODEC = StreamCodec.of(
        (buf, payload) -> {
            buf.writeVarInt(payload.sectionPos.x());
            buf.writeVarInt(payload.sectionPos.y());
            buf.writeVarInt(payload.sectionPos.z());
            buf.writeVarInt(payload.ops.size());
            for (Op op : payload.ops) {
                if (op instanceof Op.ClearBlocks cb) {
                    buf.writeByte(KIND_CLEAR);
                    buf.writeVarInt(cb.localIndices.length);
                    for (short idx : cb.localIndices) buf.writeShort(idx);
                } else if (op instanceof Op.PerBlockSphere s) {
                    buf.writeByte(KIND_PER_BLOCK_SPHERE);
                    buf.writeDouble(s.originX);
                    buf.writeDouble(s.originY);
                    buf.writeDouble(s.originZ);
                    buf.writeFloat(s.roughness);
                    buf.writeInt(s.seed);
                    buf.writeByte(s.styleByte);
                    int n = Math.min(s.localIndices.length, s.quantizedRadii.length);
                    buf.writeVarInt(n);
                    for (int i = 0; i < n; i++) {
                        buf.writeShort(s.localIndices[i]);
                        buf.writeShort(s.quantizedRadii[i]);
                    }
                } else if (op instanceof Op.ConeCarve c) {
                    buf.writeByte(KIND_CONE);
                    buf.writeDouble(c.startX);
                    buf.writeDouble(c.startY);
                    buf.writeDouble(c.startZ);
                    buf.writeDouble(c.endX);
                    buf.writeDouble(c.endY);
                    buf.writeDouble(c.endZ);
                    buf.writeFloat(c.startRadius);
                    buf.writeFloat(c.endRadius);
                    buf.writeFloat(c.roughness);
                    buf.writeInt(c.seed);
                    buf.writeByte(c.styleByte);
                    buf.writeVarInt(c.localIndices.length);
                    for (short idx : c.localIndices) buf.writeShort(idx);
                } else if (op instanceof Op.RecoverGrow rg) {
                    buf.writeByte(KIND_RECOVER_GROW);
                    buf.writeByte(rg.steps);
                    buf.writeVarInt(rg.localIndices.length);
                    for (short idx : rg.localIndices) buf.writeShort(idx);
                }
            }
        },
        buf -> {
            int sx = buf.readVarInt();
            int sy = buf.readVarInt();
            int sz = buf.readVarInt();
            int opCount = Math.max(0, Math.min(4096, buf.readVarInt()));
            List<Op> ops = new ArrayList<>(opCount);
            for (int k = 0; k < opCount; k++) {
                int kind = buf.readUnsignedByte();
                switch (kind) {
                    case KIND_CLEAR -> {
                        int n = Math.max(0, Math.min(VoxelBitMath.VOXEL_COUNT, buf.readVarInt()));
                        short[] indices = new short[n];
                        for (int i = 0; i < n; i++) indices[i] = buf.readShort();
                        ops.add(new Op.ClearBlocks(indices));
                    }
                    case KIND_PER_BLOCK_SPHERE -> {
                        double ox = buf.readDouble();
                        double oy = buf.readDouble();
                        double oz = buf.readDouble();
                        float roughness = buf.readFloat();
                        int seed = buf.readInt();
                        byte styleByte = buf.readByte();
                        int n = Math.max(0, Math.min(VoxelBitMath.VOXEL_COUNT, buf.readVarInt()));
                        short[] indices = new short[n];
                        short[] radii = new short[n];
                        for (int i = 0; i < n; i++) {
                            indices[i] = buf.readShort();
                            radii[i] = buf.readShort();
                        }
                        ops.add(new Op.PerBlockSphere(ox, oy, oz, roughness, seed, indices, radii, styleByte));
                    }
                    case KIND_CONE -> {
                        double sxp = buf.readDouble();
                        double syp = buf.readDouble();
                        double szp = buf.readDouble();
                        double exp = buf.readDouble();
                        double eyp = buf.readDouble();
                        double ezp = buf.readDouble();
                        float sr = buf.readFloat();
                        float er = buf.readFloat();
                        float roughness = buf.readFloat();
                        int seed = buf.readInt();
                        byte styleByte = buf.readByte();
                        int n = Math.max(0, Math.min(VoxelBitMath.VOXEL_COUNT, buf.readVarInt()));
                        short[] indices = new short[n];
                        for (int i = 0; i < n; i++) indices[i] = buf.readShort();
                        ops.add(new Op.ConeCarve(sxp, syp, szp, exp, eyp, ezp, sr, er, roughness, seed, indices, styleByte));
                    }
                    case KIND_RECOVER_GROW -> {
                        byte steps = buf.readByte();
                        int n = Math.max(0, Math.min(VoxelBitMath.VOXEL_COUNT, buf.readVarInt()));
                        short[] indices = new short[n];
                        for (int i = 0; i < n; i++) indices[i] = buf.readShort();
                        ops.add(new Op.RecoverGrow(indices, steps));
                    }
                    default -> {
                    }
                }
            }
            return new SectionVoxelOpsPayload(SectionPos.of(sx, sy, sz), ops);
        }
    );

    /** 网络载荷唯一类型标识（{@code voxel_carve:section_voxel_ops}）。 */
    public static final CustomPacketPayload.Type<SectionVoxelOpsPayload> TYPE =
        new CustomPacketPayload.Type<>(ResourceLocation.fromNamespaceAndPath(VoxelCarve.MOD_ID, "section_voxel_ops"));

    @Override
    public @NotNull CustomPacketPayload.Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}

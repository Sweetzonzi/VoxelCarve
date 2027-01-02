package io.github.sweetzonzi.voxel_carve.network;

import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile.ImpactEffects;
import io.github.sweetzonzi.voxel_carve.api.VoxelFieldCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import io.github.sweetzonzi.voxel_carve.api.VoxelTread;
import io.github.sweetzonzi.voxel_carve.core.SurfacePatch;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath.Stroke;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath.Surface;
import io.github.sweetzonzi.voxel_carve.core.VoxelPruneSupport;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.function.Consumer;

/**
 * 按 Section 批量下发的确定性微体素雕刻/恢复原语包（服务端 → 客户端实时同步）。
 * <p>
 * 相比整块 {@code 512} 字节位图，本载荷传输紧凑几何参数、必要的支撑上下文与 Section 内方块局部索引
 * {@code lx + (ly << 4) + (lz << 8)}（范围 {@code 0..4095}），客户端使用同一确定性算法重放，
 * 在相同目标块基线上还原微体素掩码，按指令控制本地碎屑、音效与红热余温叠画。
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
    public sealed interface Op permits Op.ClearBlocks, Op.Carve, Op.RecoverGrow, Op.SurfaceMark {

        /** 共用的离散几何与修剪输入。 */
        sealed interface Carve extends Op permits PerBlockSphere, ConeCarve, FieldCarve, SurfaceStroke, PatchCarve {
            /** 区段局部索引，低 12 位为位置，{@link SectionVoxelOpsPayload#COLLAPSE} 表示重放后坍塌。
             * @return 区段局部索引
             */
            short[] localIndices();
            /** 扰动强度。
             * @return 扰动强度
             */
            float roughness();
            /** 世界空间种子。
             * @return 世界空间种子
             */
            int seed();
            /** 打包的焦黑和红热。
             * @return 打包的焦黑和红热
             */
            byte styleByte();
            /** 几何切面。
             * @return 几何切面
             */
            VoxelSurfaceStyle surface();
            /** @return 本条指令的命中声与碎屑设置 */
            ImpactEffects impactEffects();
            /** 与局部索引一一对应的支撑信息，无修剪的项为 null。
             * @return 与局部索引一一对应的支撑信息，无修剪的项为 null
             */
            VoxelPruneSupport[] supports();

            /** 回放参数。
             * @return 回放参数
             */
            default VoxelCarveProfile profile() {
                return new VoxelCarveProfile(roughness(), seed(), VoxelCarveProfile.unpackScorch(styleByte()),
                    VoxelCarveProfile.unpackHeat(styleByte()), surface(), impactEffects());
            }
        }

        /**
         * 按区段编码存活格及残量坍塌格共用的角点。
         * @param field 离散几何
         * @param roughness 扰动强度
         * @param seed 世界空间种子
         * @param localIndices 区段局部索引
         * @param styleByte 焦黑与红热
         * @param surface 几何切面
         * @param impactEffects 命中声与碎屑设置
         * @param supports 每块的修剪支撑输入
         */
        record FieldCarve(VoxelFieldCarve field, float roughness, int seed, short[] localIndices,
                          byte styleByte, VoxelSurfaceStyle surface, ImpactEffects impactEffects,
                          VoxelPruneSupport[] supports) implements Carve {
            /** 使用默认命中反馈。 */
            public FieldCarve(VoxelFieldCarve field, float roughness, int seed, short[] localIndices,
                              byte styleByte, VoxelSurfaceStyle surface, VoxelPruneSupport[] supports) {
                this(field, roughness, seed, localIndices, styleByte, surface, ImpactEffects.DEFAULT, supports);
            }
        }

        /**
         * 区段内目标格共用一份凸多边形刮面。
         * @param patch 定点外轮廓与深度
         * @param roughness 边缘扰动强度
         * @param seed 世界空间种子
         * @param localIndices 有序区段局部索引
         * @param styleByte 打包的焦黑与余热
         * @param surface 几何切面
         * @param impactEffects 命中反馈
         * @param supports 与目标一一对应的修剪信息
         */
        record PatchCarve(SurfacePatch patch, float roughness, int seed, short[] localIndices, byte styleByte,
                          VoxelSurfaceStyle surface, ImpactEffects impactEffects, VoxelPruneSupport[] supports) implements Carve {
            /**
             * 从服务端采样参数生成同步指令。
             * @param patch 已验证轮廓
             * @param localIndices 有序区段局部索引
             * @param profile 采样与表现参数
             * @param supports 修剪支撑输入
             */
            public PatchCarve(SurfacePatch patch, short[] localIndices, VoxelCarveProfile profile, VoxelPruneSupport[] supports) {
                this(patch, profile.roughness(), profile.seed(), localIndices, profile.packStyleByte(),
                    profile.surface(), profile.impactEffects(), supports);
            }
        }

        /**
         * A profiled horizontal stroke restricted to the listed surviving blocks.
         * @param stroke fixed-point geometry
         * @param roughness rim noise strength
         * @param seed world-space noise seed
         * @param localIndices sorted section-local block indices
         * @param styleByte packed scorch and heat
         * @param surface sampling style
         * @param impactEffects sound and debris settings
         * @param supports pruning inputs in target order
         */
        record SurfaceStroke(Stroke stroke, float roughness, int seed, short[] localIndices, byte styleByte,
                             VoxelSurfaceStyle surface, ImpactEffects impactEffects, VoxelPruneSupport[] supports) implements Carve {
            /**
             * @param stroke fixed-point geometry
             * @param localIndices sorted section-local block indices
             * @param profile server sampling and appearance parameters
             * @param supports pruning inputs in target order
             */
            public SurfaceStroke(Stroke stroke, short[] localIndices, VoxelCarveProfile profile, VoxelPruneSupport[] supports) {
                this(stroke, profile.roughness(), profile.seed(), localIndices, profile.packStyleByte(),
                    profile.surface(), profile.impactEffects(), supports);
            }

            /**
             * Construct a smooth stroke without scorch or heat.
             * @param stroke fixed-point geometry
             * @param localIndices sorted section-local block indices
             * @param effects sound and debris settings
             * @param supports pruning inputs in target order
             */
            public SurfaceStroke(Stroke stroke, short[] localIndices, ImpactEffects effects, VoxelPruneSupport[] supports) {
                this(stroke, localIndices, VoxelCarveProfile.CLEAN.withImpactEffects(effects), supports);
            }
        }

        /**
         * 批量清除指定方块的微体素损伤记录（每块仅 2 字节）。
         *
         * @param localIndices 低 12 位为待清除的位置，材料耗尽时附带 {@link SectionVoxelOpsPayload#COLLAPSE}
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
         * 邻块崩毁或爆炸核心清空后，对新裸露实心邻块施加纯表面红热与焦黑的轻量原语（每块仅 3 字节）。
         *
         * @param originX      爆心/热源参考点 X（用于径向温度与焦黑衰减）
         * @param originY      爆心/热源参考点 Y
         * @param originZ      爆心/热源参考点 Z
         * @param localIndices 目标方块在 Section 内的局部索引数组（范围 {@code 0..4095}）
         * @param faceMasks    与 {@code localIndices} 等长的 6-bit 暴露面掩码数组（bit {@code dir.get3DDataValue()}）
         * @param styleByte    打包的焦黑（高 4 位）与初始红热（低 4 位）视觉风格字节
         */
        record SurfaceMark(
            double originX,
            double originY,
            double originZ,
            short[] localIndices,
            byte[] faceMasks,
            byte styleByte
        ) implements Op {}

        /**
         * 同心变半径逐块球形雕刻原语（每块 4 字节：2 字节局部索引 + 2 字节量化半径）。
         *
         * @param originX        公共球心/爆心世界 X 坐标（单位：米）
         * @param originY        公共球心/爆心世界 Y 坐标（单位：米）
         * @param originZ        公共球心/爆心世界 Z 坐标（单位：米）
         * @param roughness      边缘毛刺强度，范围 {@code [0, 1]}
         * @param seed           世界空间噪声种子
         * @param localIndices   目标数组，低 12 位为区段内位置，最高位为坍塌标记
         * @param quantizedRadii 与 {@code localIndices} 等长的 16 位量化半径数组（{@code 0.5mm} 精度）
         * @param surface 几何切面
         * @param impactEffects 命中声与碎屑设置
         * @param supports 每块的修剪支撑输入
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
            byte styleByte,
            VoxelSurfaceStyle surface,
            ImpactEffects impactEffects,
            VoxelPruneSupport[] supports
        ) implements Carve {
            /** 使用默认命中反馈。 */
            public PerBlockSphere(double originX, double originY, double originZ, float roughness, int seed,
                                  short[] localIndices, short[] quantizedRadii, byte styleByte,
                                  VoxelSurfaceStyle surface, VoxelPruneSupport[] supports) {
                this(originX, originY, originZ, roughness, seed, localIndices, quantizedRadii, styleByte,
                    surface, ImpactEffects.DEFAULT, supports);
            }

            /**
             * 兼容默认切面。
             * @param originX 球心 X
             * @param originY 球心 Y
             * @param originZ 球心 Z
             * @param roughness 边缘扰动强度
             * @param seed 世界空间种子
             * @param localIndices 局部索引
             * @param quantizedRadii 逐块量化半径
             * @param styleByte 打包的焦黑与红热
             */
            public PerBlockSphere(double originX, double originY, double originZ,
                                  float roughness, int seed, short[] localIndices, short[] quantizedRadii, byte styleByte) {
                this(originX, originY, originZ, roughness, seed, localIndices, quantizedRadii,
                    styleByte, VoxelSurfaceStyle.STANDARD, new VoxelPruneSupport[localIndices.length]);
            }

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
         * @param localIndices 目标数组，低 12 位为区段内位置，最高位为坍塌标记
         * @param surface 几何切面
         * @param impactEffects 命中声与碎屑设置
         * @param supports 每块的修剪支撑输入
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
            byte styleByte,
            VoxelSurfaceStyle surface,
            ImpactEffects impactEffects,
            VoxelPruneSupport[] supports
        ) implements Carve {
            /** 使用默认命中反馈。 */
            public ConeCarve(double startX, double startY, double startZ, double endX, double endY, double endZ,
                             float startRadius, float endRadius, float roughness, int seed, short[] localIndices,
                             byte styleByte, VoxelSurfaceStyle surface, VoxelPruneSupport[] supports) {
                this(startX, startY, startZ, endX, endY, endZ, startRadius, endRadius, roughness, seed,
                    localIndices, styleByte, surface, ImpactEffects.DEFAULT, supports);
            }

            /**
             * 兼容默认切面。
             * @param startX 起点 X
             * @param startY 起点 Y
             * @param startZ 起点 Z
             * @param endX 终点 X
             * @param endY 终点 Y
             * @param endZ 终点 Z
             * @param startRadius 起点半径
             * @param endRadius 终点半径
             * @param roughness 边缘扰动强度
             * @param seed 世界空间种子
             * @param localIndices 局部索引
             * @param styleByte 打包的焦黑与红热
             */
            public ConeCarve(double startX, double startY, double startZ, double endX, double endY, double endZ,
                             float startRadius, float endRadius, float roughness, int seed, short[] localIndices, byte styleByte) {
                this(startX, startY, startZ, endX, endY, endZ, startRadius, endRadius, roughness, seed, localIndices,
                    styleByte, VoxelSurfaceStyle.STANDARD, new VoxelPruneSupport[localIndices.length]);
            }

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

    /**
     * Preserve operation order with room for headers below the clientbound custom payload limit.
     * One section operation always fits, including six partial faces on all 4096 targets.
     * @param section destination section
     * @param ops operations in commit order
     * @return individually decodable packets
     */
    public static List<SectionVoxelOpsPayload> split(SectionPos section, List<Op> ops) {
        List<SectionVoxelOpsPayload> batches = new ArrayList<>();
        int first = 0, size = 0;
        for (int i = 0; i < ops.size(); i++) {
            Op op = ops.get(i);
            int bytes = switch (op) {
                case Op.ClearBlocks c -> 8 + 2 * c.localIndices.length;
                case Op.RecoverGrow r -> 8 + 2 * r.localIndices.length;
                case Op.SurfaceMark m -> 36 + 3 * m.localIndices.length;
                case Op.Carve c -> {
                    int estimate = 80 + 4 * c.localIndices().length;
                    if (c instanceof Op.FieldCarve) estimate += Math.min(4913, 8 * c.localIndices().length);
                    if (c instanceof Op.PatchCarve p) estimate += 4 * p.patch.points().size();
                    for (VoxelPruneSupport support : c.supports()) {
                        if (support != null) estimate += 2 + support.faces().length * 8;
                    }
                    yield estimate;
                }
            };
            if (i - first == 4096 || size + bytes > 900_000) {
                batches.add(new SectionVoxelOpsPayload(section, List.copyOf(ops.subList(first, i))));
                first = i;
                size = 0;
            }
            size += bytes;
        }
        if (first < ops.size()) batches.add(new SectionVoxelOpsPayload(section, List.copyOf(ops.subList(first, ops.size()))));
        return batches;
    }

    /** 低 12 位编码格子，位 12、13 编码剪枝。位 15 在雕刻中表示残量坍塌，在清除中表示材料耗尽。 */
    public static final int COLLAPSE = 0x8000;

    private static final int KIND_CLEAR = 0;
    private static final int KIND_PER_BLOCK_SPHERE = 1;
    private static final int KIND_CONE = 2;
    private static final int KIND_RECOVER_GROW = 3;
    private static final int KIND_FIELD = 4;
    private static final int KIND_SURFACE_MARK = 5;
    private static final int KIND_STROKE = 6;
    private static final int KIND_TREAD = 7;
    private static final int KIND_PATCH = 8;
    private static final int QUIET = 0x80;
    // Strokes have at most 64 targets. The high bit of their single count byte selects
    // a full profile when the compact width word cannot represent it exactly.
    private static final int STROKE_EXTENDED = 0x80;
    private static final int STROKE_WIDTH_MASK = 0x3ff;

    private static int header(int kind, Op.Carve op) {
        return kind | (op.surface().id() << 4) | (op.impactEffects() == ImpactEffects.NONE ? QUIET : 0);
    }

    private static void writeStroke(FriendlyByteBuf buf, SectionPos section, Op.SurfaceStroke op) {
        Stroke s = op.stroke();
        long x = section.minBlockX() * 256L, z = section.minBlockZ() * 256L;
        // The entire segment fits in signed shorts: at most 8 blocks plus a 1-block cap past this section.
        buf.writeShort((int) (s.ax() - x));
        buf.writeShort((int) (s.az() - z));
        buf.writeShort((int) (s.bx() - x));
        buf.writeShort((int) (s.bz() - z));
        buf.writeByte(s.top16() - 16 * section.minBlockY() - 1);
        // Cold, seed-zero strokes can store scorch (4 bits) and roughness in quarters
        // (2 bits) above the 10-bit width. Never round an arbitrary noise parameter.
        int quarters = (int) (op.roughness * 4);
        boolean compact = op.seed == 0 && (op.styleByte & 15) == 0
            && quarters >= 0 && quarters < 4 && op.roughness == quarters * .25f;
        int packed = compact ? (op.styleByte & 0xf0) << 8 | quarters << 10 : 0;
        buf.writeShort(s.width() | packed);
        buf.writeByte(s.depth());
        buf.writeByte(op.localIndices.length | (compact ? 0 : STROKE_EXTENDED));
        if (s.tread() != null) {
            buf.writeShort(s.tread().pitch() - 1);
            buf.writeShort(s.tread().phase());
        }
        if (!compact) {
            buf.writeFloat(op.roughness);
            buf.writeInt(op.seed);
            buf.writeByte(op.styleByte);
        }
        for (int i = 0; i < op.localIndices.length; i++) writeTarget(buf, op, i);
    }

    private static Op.SurfaceStroke readStroke(FriendlyByteBuf buf, SectionPos section,
                                               VoxelSurfaceStyle surface, ImpactEffects effects, boolean patterned) {
        long x = section.minBlockX() * 256L, z = section.minBlockZ() * 256L;
        long ax = x + buf.readShort(), az = z + buf.readShort(), bx = x + buf.readShort(), bz = z + buf.readShort();
        int top = section.minBlockY() * 16 + buf.readUnsignedByte() + 1;
        int packed = buf.readUnsignedShort();
        int depth = buf.readUnsignedByte();
        int count = buf.readUnsignedByte();
        VoxelTread tread = patterned ? new VoxelTread(buf.readUnsignedShort() + 1, buf.readUnsignedShort()) : null;
        Stroke s = new Stroke(ax, az, bx, bz, top, packed & STROKE_WIDTH_MASK, depth, tread);
        int n = count & ~STROKE_EXTENDED;
        if (!s.valid() || n < 1 || n > 64) throw new IllegalArgumentException("Invalid surface stroke");
        float roughness = ((packed >>> 10) & 3) * .25f;
        int seed = 0;
        byte styleByte = (byte) ((packed >>> 8) & 0xf0);
        if ((count & STROKE_EXTENDED) != 0) {
            if (packed != s.width()) throw new IllegalArgumentException("Conflicting stroke profiles");
            roughness = buf.readFloat();
            if (!(roughness >= 0 && roughness <= 1)) throw new IllegalArgumentException("Invalid stroke roughness");
            seed = buf.readInt();
            styleByte = buf.readByte();
        }
        VoxelPruneSupport[] supports = new VoxelPruneSupport[n];
        short[] ids = readSurfaceTargets(buf, section, s, supports);
        return new Op.SurfaceStroke(s, roughness, seed, ids, styleByte, surface, effects, supports);
    }

    private static void writePatch(FriendlyByteBuf buf, SectionPos section, Op.PatchCarve op) {
        SurfacePatch patch = op.patch;
        buf.writeByte(patch.points().size());
        for (var point : patch.points()) {
            buf.writeShort((int) (point.x() - section.minBlockX() * 256L));
            buf.writeShort((int) (point.z() - section.minBlockZ() * 256L));
        }
        buf.writeByte(patch.top16() - section.minBlockY() * 16 - 1);
        buf.writeByte(patch.depth());
        buf.writeFloat(op.roughness);
        buf.writeInt(op.seed);
        buf.writeByte(op.styleByte);
        buf.writeByte(op.localIndices.length);
        for (int i = 0; i < op.localIndices.length; i++) writeTarget(buf, op, i);
    }

    private static Op.PatchCarve readPatch(FriendlyByteBuf buf, SectionPos section,
                                            VoxelSurfaceStyle surface, ImpactEffects effects) {
        int size = buf.readUnsignedByte();
        if (size < 3 || size > SurfacePatch.MAX_VERTICES) throw new IllegalArgumentException("Invalid patch vertex count");
        var points = new ArrayList<SurfacePatch.Point>(size);
        for (int i = 0; i < size; i++) {
            points.add(new SurfacePatch.Point(section.minBlockX() * 256L + buf.readShort(),
                section.minBlockZ() * 256L + buf.readShort()));
        }
        int top = section.minBlockY() * 16 + buf.readUnsignedByte() + 1;
        var patch = SurfacePatch.fromFixed(points, top, buf.readUnsignedByte());
        float roughness = buf.readFloat();
        int seed = buf.readInt();
        byte style = buf.readByte();
        int n = buf.readUnsignedByte();
        if (patch == null || !(roughness >= 0 && roughness <= 1) || n < 1 || n > 64) {
            throw new IllegalArgumentException("Invalid surface patch");
        }
        VoxelPruneSupport[] supports = new VoxelPruneSupport[n];
        short[] ids = readSurfaceTargets(buf, section, patch, supports);
        return new Op.PatchCarve(patch, roughness, seed, ids, style, surface, effects, supports);
    }

    private static short[] readSurfaceTargets(FriendlyByteBuf buf, SectionPos section,
                                               Surface s,
                                               VoxelPruneSupport[] supports) {
        short[] ids = new short[supports.length];
        for (int i = 0; i < ids.length; i++) {
            ids[i] = readTarget(buf, supports, i);
            int id = ids[i] & 4095;
            if ((i > 0 && id <= (ids[i - 1] & 4095)) || !s.overlaps(section.minBlockX() + (id & 15),
                section.minBlockY() + ((id >> 4) & 15), section.minBlockZ() + (id >> 8))) {
                throw new IllegalArgumentException("Invalid surface target");
            }
        }
        return ids;
    }

    /**
     * 网络线程在位置高位合并终态与剪枝信息，复杂支撑紧跟在索引后。
     * @param buf 输出缓冲区
     * @param op 当前雕刻指令
     * @param i 目标在指令中的序号
     */
    private static void writeTarget(FriendlyByteBuf buf, Op.Carve op, int i) {
        VoxelPruneSupport support = op.supports()[i];
        int tag = support == null ? 0 : support.present() == 0 ? 1
            : support.present() == 63 && support.partial() == 0 ? 2 : 3;
        buf.writeShort((op.localIndices()[i] & (4095 | COLLAPSE)) | tag << 12);
        if (tag == 3) {
            buf.writeByte(support.present());
            buf.writeByte(support.partial());
            for (long word : support.faces()) buf.writeLong(word);
        }
    }

    /**
     * 网络线程解码目标和支撑，保留终态标志并拒绝未定义的剪枝模式。
     * @param buf 输入缓冲区
     * @param supports 本条指令的剪枝支撑输出
     * @param i 当前目标序号
     * @return 低 12 位为位置，最高位为坍塌标记
     */
    private static short readTarget(FriendlyByteBuf buf, VoxelPruneSupport[] supports, int i) {
        int raw = buf.readUnsignedShort();
        supports[i] = switch ((raw & ~COLLAPSE) >>> 12) {
            case 0 -> null;
            case 1 -> VoxelPruneSupport.ISOLATED;
            case 2 -> VoxelPruneSupport.FULL;
            case 3 -> {
                int present = buf.readUnsignedByte(), partial = buf.readUnsignedByte();
                if (present > 63 || (partial & ~present) != 0) throw new IllegalArgumentException("Invalid faces");
                long[] faces = new long[Integer.bitCount(partial) * 4];
                for (int j = 0; j < faces.length; j++) faces[j] = buf.readLong();
                yield new VoxelPruneSupport(present, partial, faces);
            }
            default -> throw new IllegalArgumentException("Unsupported prune mode");
        };
        return (short) (raw & (4095 | COLLAPSE));
    }

    private static int count(FriendlyByteBuf buf) {
        int n = buf.readVarInt();
        if (n < 0 || n > VoxelBitMath.VOXEL_COUNT) throw new IllegalArgumentException("Invalid count " + n);
        return n;
    }

    private static int corner(int id, int j) {
        return corner((id & 15) + (j & 1), (id >> 4 & 15) + (j >> 1 & 1), (id >> 8) + (j >> 2));
    }

    private static int corner(int x, int y, int z) {
        return x + 17 * (y + 17 * z);
    }

    private static BlockPos target(SectionPos section, int id) {
        return new BlockPos(section.minBlockX() + (id & 15), section.minBlockY() + (id >> 4 & 15),
            section.minBlockZ() + (id >> 8 & 15));
    }

    private static void writeField(FriendlyByteBuf buf, SectionPos section, Op.FieldCarve op) {
        buf.writeFloat(op.roughness);
        buf.writeInt(op.seed);
        buf.writeByte(op.styleByte);
        Vec3 origin = op.field.origin();
        buf.writeBoolean(origin != null);
        if (origin != null) {
            buf.writeInt((int) (origin.x * 32));
            buf.writeInt((int) (origin.y * 32));
            buf.writeInt((int) (origin.z * 32));
        }
        buf.writeVarInt(op.localIndices.length);
        BitSet seen = new BitSet(4913);
        for (int i = 0; i < op.localIndices.length; i++) {
            writeTarget(buf, op, i);
            int id = op.localIndices[i] & 4095;
            long packed = op.field.corners(target(section, id));
            for (int j = 0; j < 8; j++) {
                int node = corner(id, j);
                if (!seen.get(node)) {
                    buf.writeByte((byte) (packed >>> (8 * j)));
                    seen.set(node);
                }
            }
        }
    }

    private static Op.FieldCarve readField(FriendlyByteBuf buf, SectionPos section, VoxelSurfaceStyle surface, ImpactEffects effects) {
        float roughness = buf.readFloat();
        int seed = buf.readInt();
        byte style = buf.readByte();
        Vec3 origin = buf.readBoolean() ? new Vec3(buf.readInt() / 32.0, buf.readInt() / 32.0, buf.readInt() / 32.0) : null;
        int n = count(buf);
        short[] ids = new short[n];
        VoxelPruneSupport[] supports = new VoxelPruneSupport[n];
        List<BlockPos> targets = new ArrayList<>(n);
        BitSet seen = new BitSet(4913);
        byte[] samples = new byte[4913];
        for (int i = 0; i < n; i++) {
            ids[i] = readTarget(buf, supports, i);
            int id = ids[i] & 4095;
            targets.add(target(section, id));
            for (int j = 0; j < 8; j++) {
                int node = corner(id, j);
                if (!seen.get(node)) {
                    samples[node] = buf.readByte();
                    seen.set(node);
                }
            }
        }
        var builder = VoxelFieldCarve.fromCorners((x, y, z) ->
            samples[corner(x - section.minBlockX(), y - section.minBlockY(), z - section.minBlockZ())] / 64f
        ).targets(targets);
        if (origin != null) builder.origin(origin);
        return new Op.FieldCarve(builder.build(), roughness, seed, ids, style, surface, effects, supports);
    }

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
                    buf.writeByte(header(KIND_PER_BLOCK_SPHERE, s));
                    buf.writeDouble(s.originX);
                    buf.writeDouble(s.originY);
                    buf.writeDouble(s.originZ);
                    buf.writeFloat(s.roughness);
                    buf.writeInt(s.seed);
                    buf.writeByte(s.styleByte);
                    int n = Math.min(s.localIndices.length, s.quantizedRadii.length);
                    buf.writeVarInt(n);
                    for (int i = 0; i < n; i++) {
                        writeTarget(buf, s, i);
                        buf.writeShort(s.quantizedRadii[i]);
                    }
                } else if (op instanceof Op.ConeCarve c) {
                    buf.writeByte(header(KIND_CONE, c));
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
                    for (int i = 0; i < c.localIndices.length; i++) writeTarget(buf, c, i);
                } else if (op instanceof Op.SurfaceStroke stroke) {
                    buf.writeByte(header(stroke.stroke.tread() == null ? KIND_STROKE : KIND_TREAD, stroke));
                    writeStroke(buf, payload.sectionPos, stroke);
                } else if (op instanceof Op.PatchCarve patch) {
                    buf.writeByte(header(KIND_PATCH, patch));
                    writePatch(buf, payload.sectionPos, patch);
                } else if (op instanceof Op.FieldCarve f) {
                    buf.writeByte(header(KIND_FIELD, f));
                    writeField(buf, payload.sectionPos, f);
                } else if (op instanceof Op.RecoverGrow rg) {
                    buf.writeByte(KIND_RECOVER_GROW);
                    buf.writeByte(rg.steps);
                    buf.writeVarInt(rg.localIndices.length);
                    for (short idx : rg.localIndices) buf.writeShort(idx);
                } else if (op instanceof Op.SurfaceMark sm) {
                    buf.writeByte(KIND_SURFACE_MARK);
                    buf.writeDouble(sm.originX);
                    buf.writeDouble(sm.originY);
                    buf.writeDouble(sm.originZ);
                    buf.writeByte(sm.styleByte);
                    int n = Math.min(sm.localIndices.length, sm.faceMasks.length);
                    buf.writeVarInt(n);
                    for (int i = 0; i < n; i++) {
                        buf.writeShort(sm.localIndices[i]);
                        buf.writeByte(sm.faceMasks[i]);
                    }
                }
            }
        },
        buf -> {
            int sx = buf.readVarInt();
            int sy = buf.readVarInt();
            int sz = buf.readVarInt();
            int opCount = count(buf);
            List<Op> ops = new ArrayList<>(opCount);
            for (int k = 0; k < opCount; k++) {
                int raw = buf.readUnsignedByte();
                int kind = raw & 15;
                VoxelSurfaceStyle surface = VoxelSurfaceStyle.fromId((raw >>> 4) & 7);
                ImpactEffects effects = (raw & QUIET) == 0 ? ImpactEffects.DEFAULT : ImpactEffects.NONE;
                if ((kind == KIND_CLEAR || kind == KIND_RECOVER_GROW || kind == KIND_SURFACE_MARK) && raw != kind) {
                    throw new IllegalArgumentException("Unexpected flags on voxel op " + kind);
                }
                switch (kind) {
                    case KIND_STROKE, KIND_TREAD -> ops.add(readStroke(buf, SectionPos.of(sx, sy, sz),
                        surface, effects, kind == KIND_TREAD));
                    case KIND_PATCH -> ops.add(readPatch(buf, SectionPos.of(sx, sy, sz), surface, effects));
                    case KIND_FIELD -> ops.add(readField(buf, SectionPos.of(sx, sy, sz), surface, effects));
                    case KIND_CLEAR -> {
                        int n = count(buf);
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
                        int n = count(buf);
                        short[] indices = new short[n];
                        short[] radii = new short[n];
                        VoxelPruneSupport[] supports = new VoxelPruneSupport[n];
                        for (int i = 0; i < n; i++) {
                            indices[i] = readTarget(buf, supports, i);
                            radii[i] = buf.readShort();
                        }
                        ops.add(new Op.PerBlockSphere(ox, oy, oz, roughness, seed, indices, radii, styleByte, surface, effects, supports));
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
                        int n = count(buf);
                        short[] indices = new short[n];
                        VoxelPruneSupport[] supports = new VoxelPruneSupport[n];
                        for (int i = 0; i < n; i++) indices[i] = readTarget(buf, supports, i);
                        ops.add(new Op.ConeCarve(sxp, syp, szp, exp, eyp, ezp, sr, er, roughness, seed, indices, styleByte, surface, effects, supports));
                    }
                    case KIND_RECOVER_GROW -> {
                        byte steps = buf.readByte();
                        int n = count(buf);
                        short[] indices = new short[n];
                        for (int i = 0; i < n; i++) indices[i] = buf.readShort();
                        ops.add(new Op.RecoverGrow(indices, steps));
                    }
                    case KIND_SURFACE_MARK -> {
                        double ox = buf.readDouble();
                        double oy = buf.readDouble();
                        double oz = buf.readDouble();
                        byte styleByte = buf.readByte();
                        int n = count(buf);
                        short[] indices = new short[n];
                        byte[] masks = new byte[n];
                        for (int i = 0; i < n; i++) {
                            indices[i] = buf.readShort();
                            masks[i] = buf.readByte();
                        }
                        ops.add(new Op.SurfaceMark(ox, oy, oz, indices, masks, styleByte));
                    }
                    default -> throw new IllegalArgumentException("Unknown voxel op " + kind);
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

package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * 客户端主线程在拆离时收集受热材料。16³ 位图负责判定接触，8³ 温度场供同一格的所有碎片共享。
 * 每个温度样本占一个字节，每四个相邻 X 样本写入同一整数。
 */
public final class FragmentHeatField {
    private static final Direction[] FACES = Direction.values();
    private final long[] contact = new long[VoxelBitMath.WORD_COUNT];
    private final int[] packed = new int[128];

    /**
     * 客户端主线程将一组热体素写入共享温度场。
     * @param word 16³ 掩码内的字序号，范围 0 至 63
     * @param bits 当前字的受热位
     * @param heat 归一化温度
     */
    void addWord(int word, long bits, float heat) {
        for (; bits != 0; bits &= bits - 1) {
            mark(word * 64 + Long.numberOfTrailingZeros(bits), heat);
        }
    }

    /**
     * 客户端主线程收集同格最后一次雕刻直接接触的材料。
     * @param pos 方块存储坐标
     * @param origin 命中参考点，空值表示无径向中心
     * @param hot 本次切面邻接位图
     * @param heat 指令中的归一化温度
     */
    public void addCut(BlockPos pos, @Nullable Vec3 origin, long[] hot, float heat) {
        for (int w = 0; w < hot.length; w++) {
            for (long bits = hot[w]; bits != 0; bits &= bits - 1) {
                int i = w * 64 + Long.numberOfTrailingZeros(bits);
                float falloff = VoxelCarveMath.radialHeatFactor(origin, pos.getX() + ((i & 15) + 0.5) / 16,
                        pos.getY() + (((i >> 4) & 15) + 0.5) / 16, pos.getZ() + ((i >> 8) + 0.5) / 16);
                mark(i, heat * falloff);
            }
        }
    }

    /**
     * 客户端主线程把整面热标记限制在相应的外层体素。
     * @param mask 六个方向的位掩码
     * @param heat 表面的归一化余温
     */
    void addFaces(int mask, float heat) {
        for (Direction face : FACES) {
            if ((mask & 1 << face.get3DDataValue()) == 0) continue;
            var axis = face.getAxis();
            int plane = face.getAxisDirection() == Direction.AxisDirection.POSITIVE ? 15 : 0;
            for (int i = 0; i < 256; i++) {
                int u = i & 15, v = i >> 4;
                mark(switch (axis) {
                    case X -> VoxelBitMath.index(plane, u, v);
                    case Y -> VoxelBitMath.index(u, plane, v);
                    case Z -> VoxelBitMath.index(u, v, plane);
                }, heat);
            }
        }
    }

    /**
     * 客户端主线程保留相邻八个体素的最高温，避免薄切面缩小后丢失。
     * @param voxel 材料体素位序，范围 0 至 4095
     * @param heat 归一化温度，超出上限时取 1
     */
    void mark(int voxel, float heat) {
        if (!(heat > VoxelCarveMath.VISIBLE_TEMP_CUTOFF)) return;
        VoxelBitMath.setBit(contact, voxel);
        int cell = cell(voxel);
        int word = cell >> 2, shift = (cell & 3) * 8;
        int value = Math.min(255, Math.round(heat * 255));
        if (value > (packed[word] >>> shift & 255)) {
            packed[word] = (packed[word] & ~(255 << shift)) | (value << shift);
        }
    }

    /**
     * 客户端主线程将每轴相邻的两个材料体素映射到一个温度样本。
     * @param voxel 16³ 位序
     * @return 8³ 位序，范围 0 至 511
     */
    private static int cell(int voxel) {
        return (voxel >> 1 & 7) | (voxel >> 2 & 56) | (voxel >> 3 & 448);
    }

    /**
     * 客户端主线程按碎片的真实材料集合查询峰值。
     * @param piece 当前碎片的体素位序
     * @return 碎片接触到的归一化余温，完全未接触热区时为零
     */
    public float peak(int[] piece) {
        int max = 0;
        for (int voxel : piece) {
            if (!VoxelBitMath.isBitSet(contact, voxel)) continue;
            int cell = cell(voxel);
            max = Math.max(max, packed[cell >> 2] >>> ((cell & 3) * 8) & 255);
        }
        return max / 255f;
    }

    /**
     * 渲染线程获取着色器使用的紧凑温度场。
     * @return 128 个整数的只读视图
     */
    public int[] packed() {
        return packed;
    }
}

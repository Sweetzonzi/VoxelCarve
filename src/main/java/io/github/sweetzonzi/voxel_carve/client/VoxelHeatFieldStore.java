package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * 屏幕空间延迟红热着色器的稀疏 GPU 热力数据表（纯 Java 数据结构，无 OpenGL 依赖，可独立单测）。
 * <p>
 * 以开放寻址哈希表（{@value #HASH_SIZE} 槽位）索引最多 {@value #MAX_BLOCKS} 个并发活跃红热方块，
 * 并为微体素雕刻 / 穿孔投影方块按需分配最多 {@value #MAX_MASK_SLOTS} 个 {@code 16×16×16} 位图槽位
 * （纯表面暴露块 {@code SurfaceMark} 不占微体素位图槽位，仅占 64 字节元数据头）。
 * <p>
 * 支持按 {@code (VoxelSpaceProvider, spaceKey)} 隔离分槽（槽 {@code 0} 为固定世界地形，槽 {@code 1..31}
 * 为最多 {@value #MAX_MOVING_SPACES} 个同时活跃发红热的移动子空间），各空间独立维护紧凑包围盒与计数，
 * 在元数据 {@code flags} 中使用连续位布局编码 {@code maskSlot}（bits {@code 15..26}）与 {@code spaceSlot}
 * （bits {@code 27..31}），零额外显存占用。
 * <p>
 * 所有时间戳以单调秒数（相对首条记录起点）编码为 {@code float}，配合相对方块原点的局部爆心坐标，
 * 避免大世界坐标与大时间戳下的 32 位浮点精度损失。
 * <p>
 * <b>线程安全契约：</b>仅限客户端主线程 / 渲染线程调用。
 */
public final class VoxelHeatFieldStore {

    /** 最大并发活跃红热方块数量（每块 64 字节元数据头，总计 1 MB）。 */
    public static final int MAX_BLOCKS = 16384;

    /** 空间槽总数（槽 {@code 0} 为固定地形，槽 {@code 1..31} 为移动子空间）。 */
    public static final int MAX_SPACES = 32;
    /** 可同时处于活跃红热状态的最大移动子空间数量。 */
    public static final int MAX_MOVING_SPACES = MAX_SPACES - 1;

    /** GPU 开放寻址哈希表槽位数（2 的幂，满载时负载因子 ≤ 50%）。 */
    public static final int HASH_SIZE = 32768;
    public static final int HASH_MASK = HASH_SIZE - 1;

    /** 哈希表 2D 纹理尺寸（{@code GL_R32UI}，{@code 256 × 128 = 32768}）。 */
    public static final int HASH_TEX_WIDTH = 256;
    public static final int HASH_TEX_HEIGHT = 128;

    /** 元数据 2D 纹理尺寸（{@code GL_RGBA32UI}，每条占 4 texel = 16 int，{@code 1024 × 64}）。 */
    public static final int META_TEXELS_PER_ENTRY = 4;
    public static final int META_INTS_PER_ENTRY = META_TEXELS_PER_ENTRY * 4; // 16 ints = 64 bytes
    public static final int META_ENTRIES_PER_ROW = 256;
    public static final int META_TEX_WIDTH = META_ENTRIES_PER_ROW * META_TEXELS_PER_ENTRY; // 1024
    public static final int META_TEX_HEIGHT = MAX_BLOCKS / META_ENTRIES_PER_ROW; // 64

    /** 微体素 16×16×16 位图池最大槽位数（每槽 512 字节，总计 2 MB）。 */
    public static final int MAX_MASK_SLOTS = 4096;
    public static final int MASK_TEXELS_PER_SLOT = 32; // 32 * uvec4 = 128 uint32 = 4096 bits
    public static final int MASK_INTS_PER_SLOT = 128;
    public static final int MASK_SLOTS_PER_ROW = 16;
    public static final int MASK_TEX_WIDTH = MASK_SLOTS_PER_ROW * MASK_TEXELS_PER_SLOT; // 512
    public static final int MASK_TEX_HEIGHT = MAX_MASK_SLOTS / MASK_SLOTS_PER_ROW; // 256

    // flags 连续位布局（存储在元数据 Texel 0 的 w 分量，共 32 位）
    static final int FLAG_SURFACE_MASK_BITS = 0x3F;              // bits 0..5: 6-bit Direction.get3DDataValue() 掩码
    static final int FLAG_RADIUS_SHIFT = 6;                      // bits 6..11: 热力特征半径量化值（0..63，步长 0.5m，覆盖 0..31.5m）
    static final int FLAG_RADIUS_MASK = 0x3F << FLAG_RADIUS_SHIFT;
    static final int FLAG_CARVE_HAS_ORIGIN = 1 << 12;            // bit 12: 微体素热源带径向爆心
    static final int FLAG_HAS_VOXEL_MASK = 1 << 13;              // bit 13: 已分配 16³ 微体素热力位图槽位
    static final int FLAG_SURF_HAS_ORIGIN = 1 << 14;             // bit 14: 表面热源带径向爆心
    static final int FLAG_MASK_SLOT_SHIFT = 15;                  // bits 15..26: 12-bit 位图槽位索引（0..4095）
    static final int FLAG_MASK_SLOT_RAW_MASK = 0xFFF;
    static final int FLAG_MASK_SLOT_MASK = FLAG_MASK_SLOT_RAW_MASK << FLAG_MASK_SLOT_SHIFT;
    static final int FLAG_SPACE_SLOT_SHIFT = 27;                 // bits 27..31: 5-bit 空间槽索引（0..31）
    static final int FLAG_SPACE_SLOT_RAW_MASK = 0x1F;
    static final int FLAG_SPACE_SLOT_MASK = FLAG_SPACE_SLOT_RAW_MASK << FLAG_SPACE_SLOT_SHIFT;

    private static final float RADIUS_QUANT_STEP = 0.5f;
    private static final float DEFAULT_RADIAL_EXTENT = 0.85f;

    private static final long SAME_EVENT_DEDUPE_MS = 120L;
    private static final float MAX_THERMAL_RADIAL_BOOST = 1.15f;
    private static final float MAX_GEOM_TAU_FACTOR = 1.30f;

    private final Long2IntOpenHashMap posToSlot = new Long2IntOpenHashMap();

    // 元数据热数组（按紧凑索引 [0, activeCount) 存放）
    private final int[] blockX = new int[MAX_BLOCKS];
    private final int[] blockY = new int[MAX_BLOCKS];
    private final int[] blockZ = new int[MAX_BLOCKS];
    private final int[] flags = new int[MAX_BLOCKS];
    private final byte[] entrySpaceSlot = new byte[MAX_BLOCKS];

    // 微体素通道（KIND_CARVE / KIND_PROJECTED）
    private final float[] carveHeat = new float[MAX_BLOCKS];
    private final float[] carveInvTau = new float[MAX_BLOCKS];
    private final long[] carveSpawnMs = new long[MAX_BLOCKS];
    private final long[] carveExpireMs = new long[MAX_BLOCKS];
    private final float[] carveOriginLx = new float[MAX_BLOCKS];
    private final float[] carveOriginLy = new float[MAX_BLOCKS];
    private final float[] carveOriginLz = new float[MAX_BLOCKS];

    // 整面通道（KIND_SURFACE）
    private final float[] surfHeat = new float[MAX_BLOCKS];
    private final float[] surfInvTau = new float[MAX_BLOCKS];
    private final long[] surfSpawnMs = new long[MAX_BLOCKS];
    private final long[] surfExpireMs = new long[MAX_BLOCKS];
    private final float[] surfOriginLx = new float[MAX_BLOCKS];
    private final float[] surfOriginLy = new float[MAX_BLOCKS];
    private final float[] surfOriginLz = new float[MAX_BLOCKS];

    // 分空间槽表（槽 0 = 普通世界地形，槽 1..31 = 活跃移动子空间）
    private final @Nullable VoxelSpaceProvider[] spaceProviders = new VoxelSpaceProvider[MAX_SPACES];
    private final @Nullable Object[] spaceKeys = new Object[MAX_SPACES];
    private final @Nullable VoxelSpaceProvider.ChunkTransform[] spaceTransforms = new VoxelSpaceProvider.ChunkTransform[MAX_SPACES];
    private final int[] spaceBlockCounts = new int[MAX_SPACES];
    private final int[] spaceMinX = new int[MAX_SPACES];
    private final int[] spaceMinY = new int[MAX_SPACES];
    private final int[] spaceMinZ = new int[MAX_SPACES];
    private final int[] spaceMaxX = new int[MAX_SPACES];
    private final int[] spaceMaxY = new int[MAX_SPACES];
    private final int[] spaceMaxZ = new int[MAX_SPACES];
    private final boolean[] spaceBoundsDirty = new boolean[MAX_SPACES];
    private boolean anySpaceBoundsDirty = false;
    private int activeNonZeroSpaceCount = 0;

    // GPU 16³ 位图槽位池（128 个 uint32 / 槽）
    private final int[] maskPool = new int[MAX_MASK_SLOTS * MASK_INTS_PER_SLOT];
    private final int[] maskOwnerEntry = new int[MAX_MASK_SLOTS]; // 反向指针：slot -> entryIdx，-1 表示空闲
    private final int[] freeMaskStack = new int[MAX_MASK_SLOTS];
    private int freeMaskTop = 0;
    private int maskRecycleCursor = 0;

    // CPU -> GPU 上传脏标记与缓冲
    private final int[] gpuHashTable = new int[HASH_SIZE];
    private final int[] gpuMetaStaging = new int[MAX_BLOCKS * META_INTS_PER_ENTRY];
    private final boolean[] dirtyMetaRows = new boolean[META_TEX_HEIGHT];
    private final boolean[] dirtyMaskSlots = new boolean[MAX_MASK_SLOTS];
    private boolean hashDirty = false;
    private boolean anyMetaDirty = false;
    private boolean anyMaskDirty = false;
    private boolean fullUploadRequired = true;

    private int activeCount = 0;
    private long epochMs = 0L;

    // 复用临时 64-long 掩码缓冲，避免热路径分配
    private final long[] scratchMask = new long[VoxelBitMath.WORD_COUNT];

    public VoxelHeatFieldStore() {
        posToSlot.defaultReturnValue(-1);
        Arrays.fill(maskOwnerEntry, -1);
        for (int i = MAX_MASK_SLOTS - 1; i >= 0; i--) {
            freeMaskStack[freeMaskTop++] = i;
        }
        resetAllSpaceBounds();
    }

    static int unpackMaskSlot(int flagWord) {
        return (flagWord >>> FLAG_MASK_SLOT_SHIFT) & FLAG_MASK_SLOT_RAW_MASK;
    }

    static int packMaskSlot(int slot) {
        return (slot & FLAG_MASK_SLOT_RAW_MASK) << FLAG_MASK_SLOT_SHIFT;
    }

    static int unpackSpaceSlot(int flagWord) {
        return (flagWord >>> FLAG_SPACE_SLOT_SHIFT) & FLAG_SPACE_SLOT_RAW_MASK;
    }

    static int packSpaceSlot(int spaceSlot) {
        return (spaceSlot & FLAG_SPACE_SLOT_RAW_MASK) << FLAG_SPACE_SLOT_SHIFT;
    }

    /**
     * 按块世界/存储坐标计算 GPU 与 CPU 共用的开放寻址哈希桶索引（与 GLSL {@code hashBlock} 逐位一致）。
     *
     * @param bx 方块 X 坐标
     * @param by 方块 Y 坐标
     * @param bz 方块 Z 坐标
     * @return 哈希桶索引，范围 {@code 0..32767}
     */
    public static int hashBlock(int bx, int by, int bz) {
        int h = (bx * 73856093) ^ (by * 19349663) ^ (bz * 83492791);
        h ^= (h >>> 16);
        h *= 0x7feb352d;
        h ^= (h >>> 15);
        return h & HASH_MASK;
    }

    /**
     * 位并行计算本次新挖增量 {@code delta} 的 6-邻域膨胀热实心体素掩码：
     * {@code (solid & ~allHoles) & dilate6(delta)}，同时覆盖腔体内壁与暴露外表面 1 体素熔融唇边。
     *
     * @param solid    方块原始实心位图（{@code long[64]}）
     * @param allHoles 方块当前累积空洞位图（{@code long[64]}，可为 {@code null}）
     * @param delta    本次新挖增量位图（{@code long[64]}）
     * @param out      输出热体素掩码（{@code long[64]}）
     * @return 若存在至少 1 个受热实心体素返回 {@code true}
     */
    public static boolean computeCarveHotMask(
        long @NotNull [] solid,
        long @Nullable [] allHoles,
        long @NotNull [] delta,
        long @NotNull [] out
    ) {
        boolean any = false;
        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            long d = delta[w];
            int yGroup = w & 3;
            long plusX = (d & 0x7FFF7FFF7FFF7FFFL) << 1;
            long minusX = (d & 0xFFFEFFFEFFFEFFFEL) >>> 1;
            long plusY = (d << 16) | (yGroup > 0 ? (delta[w - 1] >>> 48) : 0L);
            long minusY = (d >>> 16) | (yGroup < 3 ? (delta[w + 1] << 48) : 0L);
            long plusZ = w >= 4 ? delta[w - 4] : 0L;
            long minusZ = w < 60 ? delta[w + 4] : 0L;
            long dilated = plusX | minusX | plusY | minusY | plusZ | minusZ;
            long rem = allHoles != null ? (solid[w] & ~allHoles[w]) : solid[w];
            long hot = rem & dilated;
            out[w] = hot;
            if (hot != 0L) any = true;
        }
        return any;
    }

    /**
     * 位并行计算穿孔源块 {@code srcDelta} 沿方向 {@code sourceToNeighbor} 投影到紧贴邻块剩余实心表层的热体素掩码。
     *
     * @param neighborSolid    邻块原始实心位图（{@code long[64]}）
     * @param neighborHoles    邻块当前空洞位图（可为 {@code null}）
     * @param sourceDelta      源块新挖增量位图（{@code long[64]}）
     * @param sourceToNeighbor 从源块指向邻块的方向
     * @param out              输出热体素掩码（{@code long[64]}，调用方无需预先清零）
     * @return 若存在至少 1 个投影受热体素返回 {@code true}
     */
    public static boolean computeProjectedHotMask(
        long @NotNull [] neighborSolid,
        long @Nullable [] neighborHoles,
        long @NotNull [] sourceDelta,
        @NotNull Direction sourceToNeighbor,
        long @NotNull [] out
    ) {
        Arrays.fill(out, 0L);
        boolean any = false;
        switch (sourceToNeighbor) {
            case EAST -> {
                for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
                    long proj = (sourceDelta[w] & 0x8000800080008000L) >>> 15;
                    if (proj == 0L) continue;
                    long rem = neighborHoles != null ? (neighborSolid[w] & ~neighborHoles[w]) : neighborSolid[w];
                    long hot = rem & proj;
                    out[w] = hot;
                    if (hot != 0L) any = true;
                }
            }
            case WEST -> {
                for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
                    long proj = (sourceDelta[w] & 0x0001000100010001L) << 15;
                    if (proj == 0L) continue;
                    long rem = neighborHoles != null ? (neighborSolid[w] & ~neighborHoles[w]) : neighborSolid[w];
                    long hot = rem & proj;
                    out[w] = hot;
                    if (hot != 0L) any = true;
                }
            }
            case UP -> {
                for (int z = 0; z < 16; z++) {
                    int srcW = (z << 2) | 3;
                    long proj = sourceDelta[srcW] >>> 48;
                    if (proj == 0L) continue;
                    int dstW = z << 2;
                    long rem = neighborHoles != null ? (neighborSolid[dstW] & ~neighborHoles[dstW]) : neighborSolid[dstW];
                    long hot = rem & proj;
                    out[dstW] = hot;
                    if (hot != 0L) any = true;
                }
            }
            case DOWN -> {
                for (int z = 0; z < 16; z++) {
                    int srcW = z << 2;
                    long proj = sourceDelta[srcW] << 48;
                    if (proj == 0L) continue;
                    int dstW = (z << 2) | 3;
                    long rem = neighborHoles != null ? (neighborSolid[dstW] & ~neighborHoles[dstW]) : neighborSolid[dstW];
                    long hot = rem & proj;
                    out[dstW] = hot;
                    if (hot != 0L) any = true;
                }
            }
            case SOUTH -> {
                for (int i = 0; i < 4; i++) {
                    long proj = sourceDelta[60 + i];
                    if (proj == 0L) continue;
                    long rem = neighborHoles != null ? (neighborSolid[i] & ~neighborHoles[i]) : neighborSolid[i];
                    long hot = rem & proj;
                    out[i] = hot;
                    if (hot != 0L) any = true;
                }
            }
            case NORTH -> {
                for (int i = 0; i < 4; i++) {
                    long proj = sourceDelta[i];
                    if (proj == 0L) continue;
                    int dstW = 60 + i;
                    long rem = neighborHoles != null ? (neighborSolid[dstW] & ~neighborHoles[dstW]) : neighborSolid[dstW];
                    long hot = rem & proj;
                    out[dstW] = hot;
                    if (hot != 0L) any = true;
                }
            }
        }
        return any;
    }

    /** 将特征热力半径（米）量化编码进 {@code flags} 的 bits 6..11（步长 0.5m，覆盖 0..31.5m）。 */
    static int packRadiusBits(float radialExtent) {
        if (!Float.isFinite(radialExtent) || radialExtent <= 0f) return 0;
        int q = Math.max(0, Math.min(63, Math.round(radialExtent / RADIUS_QUANT_STEP)));
        return q << FLAG_RADIUS_SHIFT;
    }

    /** 记录一次微体素雕刻受热（自动计算 6-邻域内壁与外表面唇边位图，默认归属普通世界地形）。 */
    public void addCarveHeat(
        int bx, int by, int bz,
        long @NotNull [] solid,
        long @Nullable [] allHoles,
        long @NotNull [] delta,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase
    ) {
        addCarveHeat(bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT);
    }

    /** 记录一次微体素雕刻受热（带热力特征半径，默认归属普通世界地形）。 */
    public void addCarveHeat(
        int bx, int by, int bz,
        long @NotNull [] solid,
        long @Nullable [] allHoles,
        long @NotNull [] delta,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent
    ) {
        addCarveHeat(
            bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, radialExtent,
            null, null, null
        );
    }

    /** 记录一次可归属移动子空间的微体素雕刻受热。 */
    public void addCarveHeat(
        int bx, int by, int bz,
        long @NotNull [] solid,
        long @Nullable [] allHoles,
        long @NotNull [] delta,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform
    ) {
        addCarveHeatAt(
            bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, radialExtent,
            spaceProvider, spaceKey, spaceTransform, System.currentTimeMillis()
        );
    }

    void addCarveHeatAt(
        int bx, int by, int bz,
        long @NotNull [] solid,
        long @Nullable [] allHoles,
        long @NotNull [] delta,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        long nowMs
    ) {
        addCarveHeatAt(
            bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT,
            null, null, null, nowMs
        );
    }

    void addCarveHeatAt(
        int bx, int by, int bz,
        long @NotNull [] solid,
        long @Nullable [] allHoles,
        long @NotNull [] delta,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        long nowMs
    ) {
        addCarveHeatAt(
            bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, radialExtent,
            null, null, null, nowMs
        );
    }

    void addCarveHeatAt(
        int bx, int by, int bz,
        long @NotNull [] solid,
        long @Nullable [] allHoles,
        long @NotNull [] delta,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform,
        long nowMs
    ) {
        if (baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return;
        if (VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0.001f) return;
        if (!computeCarveHotMask(solid, allHoles, delta, scratchMask)) return;
        addVoxelMaskHeatAt(
            bx, by, bz, scratchMask, origin, baseHeat, blockTauBase, radialExtent,
            spaceProvider, spaceKey, spaceTransform, nowMs
        );
    }

    /** 记录一次穿孔邻块暴露面的投影红热（默认归属普通世界地形）。 */
    public void addProjectedHeat(
        int nbX, int nbY, int nbZ,
        long @NotNull [] neighborSolid,
        long @Nullable [] neighborHoles,
        long @NotNull [] sourceDelta,
        @NotNull Direction sourceToNeighbor,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase
    ) {
        addProjectedHeat(
            nbX, nbY, nbZ, neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor,
            origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT
        );
    }

    /** 记录一次穿孔邻块暴露面的投影红热（带热力特征半径，默认归属普通世界地形）。 */
    public void addProjectedHeat(
        int nbX, int nbY, int nbZ,
        long @NotNull [] neighborSolid,
        long @Nullable [] neighborHoles,
        long @NotNull [] sourceDelta,
        @NotNull Direction sourceToNeighbor,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent
    ) {
        addProjectedHeat(
            nbX, nbY, nbZ, neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor,
            origin, baseHeat, blockTauBase, radialExtent, null, null, null
        );
    }

    /** 记录一次可归属移动子空间的穿孔邻块暴露面投影红热。 */
    public void addProjectedHeat(
        int nbX, int nbY, int nbZ,
        long @NotNull [] neighborSolid,
        long @Nullable [] neighborHoles,
        long @NotNull [] sourceDelta,
        @NotNull Direction sourceToNeighbor,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform
    ) {
        addProjectedHeatAt(
            nbX, nbY, nbZ, neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor,
            origin, baseHeat, blockTauBase, radialExtent, spaceProvider, spaceKey, spaceTransform, System.currentTimeMillis()
        );
    }

    void addProjectedHeatAt(
        int nbX, int nbY, int nbZ,
        long @NotNull [] neighborSolid,
        long @Nullable [] neighborHoles,
        long @NotNull [] sourceDelta,
        @NotNull Direction sourceToNeighbor,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform,
        long nowMs
    ) {
        if (baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return;
        if (VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0.001f) return;
        if (!computeProjectedHotMask(neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor, scratchMask)) return;
        addVoxelMaskHeatAt(
            nbX, nbY, nbZ, scratchMask, origin, baseHeat, blockTauBase, radialExtent,
            spaceProvider, spaceKey, spaceTransform, nowMs
        );
    }

    /** 记录一次邻块崩毁/爆炸清空产生的整块暴露面红热（零微体素位图槽占用，默认归属普通世界地形）。 */
    public void addSurfaceHeat(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase
    ) {
        addSurfaceHeat(bx, by, bz, faceMask, origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT);
    }

    /** 记录一次整块暴露面红热（带热力特征半径，默认归属普通世界地形）。 */
    public void addSurfaceHeat(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent
    ) {
        addSurfaceHeat(bx, by, bz, faceMask, origin, baseHeat, blockTauBase, radialExtent, null, null, null);
    }

    /** 记录一次可归属移动子空间的整块暴露面红热。 */
    public void addSurfaceHeat(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform
    ) {
        addSurfaceHeatAt(
            bx, by, bz, faceMask, origin, baseHeat, blockTauBase, radialExtent,
            spaceProvider, spaceKey, spaceTransform, System.currentTimeMillis()
        );
    }

    void addSurfaceHeatAt(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        long nowMs
    ) {
        addSurfaceHeatAt(
            bx, by, bz, faceMask, origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT,
            null, null, null, nowMs
        );
    }

    void addSurfaceHeatAt(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        long nowMs
    ) {
        addSurfaceHeatAt(
            bx, by, bz, faceMask, origin, baseHeat, blockTauBase, radialExtent,
            null, null, null, nowMs
        );
    }

    void addSurfaceHeatAt(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform,
        long nowMs
    ) {
        int cleanMask = faceMask & FLAG_SURFACE_MASK_BITS;
        if (cleanMask == 0 || baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return;
        if (VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0.001f) return;

        ensureEpoch(nowMs);
        int targetSpaceSlot = findOrReserveSpaceSlot(spaceProvider, spaceKey, spaceTransform, nowMs);
        if (targetSpaceSlot < 0) return;

        float baseNewHeat = Math.min(1.0f, baseHeat);
        float baseNewInvTau = 1.0f / blockTauBase;
        if (computeConservativeLifetimeMs(baseNewHeat, baseNewInvTau) <= 0L) return;

        int idx = getOrCreateEntry(bx, by, bz, targetSpaceSlot, spaceProvider, spaceKey, spaceTransform, nowMs);
        if (idx < 0) return;

        float newHeat = baseNewHeat;
        float newInvTau = baseNewInvTau;
        int prevFlags = flags[idx];
        int prevSurfMask = prevFlags & FLAG_SURFACE_MASK_BITS;

        if (prevSurfMask != 0 && surfExpireMs[idx] > nowMs) {
            long elapsed = Math.max(0L, nowMs - surfSpawnMs[idx]);
            float residual = VoxelCarveMath.bernoulliCoolingTemp(surfHeat[idx], surfInvTau[idx], elapsed * 0.001f);
            if (residual > VoxelCarveMath.VISIBLE_TEMP_CUTOFF) {
                boolean sameEvent = elapsed <= SAME_EVENT_DEDUPE_MS;
                newHeat = sameEvent
                    ? Math.max(residual, newHeat)
                    : Math.min(1.0f, Math.max(residual, newHeat) + 0.35f * Math.min(residual, newHeat));
                newInvTau = Math.min(surfInvTau[idx], newInvTau);
            }
        }

        // 若该块此前有未冷完的微体素穿孔投影余温，大面暴露时吸收其余温（不叠双倍）
        if ((prevFlags & FLAG_HAS_VOXEL_MASK) != 0 && carveExpireMs[idx] > nowMs) {
            long cElapsed = Math.max(0L, nowMs - carveSpawnMs[idx]);
            if (cElapsed > SAME_EVENT_DEDUPE_MS) {
                float cResidual = VoxelCarveMath.bernoulliCoolingTemp(carveHeat[idx], carveInvTau[idx], cElapsed * 0.001f);
                if (cResidual > VoxelCarveMath.VISIBLE_TEMP_CUTOFF) {
                    newHeat = Math.min(1.0f, Math.max(cResidual, newHeat) + 0.35f * Math.min(cResidual, newHeat));
                    newInvTau = Math.min(carveInvTau[idx], newInvTau);
                }
            }
        }

        long lifeMs = computeConservativeLifetimeMs(newHeat, newInvTau);
        if (lifeMs <= 0L) return;

        int prevRadQ = (prevFlags & FLAG_RADIUS_MASK) >>> FLAG_RADIUS_SHIFT;
        int newRadQ = packRadiusBits(radialExtent) >>> FLAG_RADIUS_SHIFT;
        int mergedRadBits = Math.max(prevRadQ, newRadQ) << FLAG_RADIUS_SHIFT;
        int nextFlags = (prevFlags & ~(FLAG_SURF_HAS_ORIGIN | FLAG_RADIUS_MASK | FLAG_SPACE_SLOT_MASK))
            | cleanMask
            | mergedRadBits
            | packSpaceSlot(targetSpaceSlot);
        if (origin != null) {
            nextFlags |= FLAG_SURF_HAS_ORIGIN;
            surfOriginLx[idx] = (float) (origin.x - bx);
            surfOriginLy[idx] = (float) (origin.y - by);
            surfOriginLz[idx] = (float) (origin.z - bz);
        } else {
            surfOriginLx[idx] = 0.5f;
            surfOriginLy[idx] = 0.5f;
            surfOriginLz[idx] = 0.5f;
        }
        flags[idx] = nextFlags;
        surfHeat[idx] = newHeat;
        surfInvTau[idx] = newInvTau;
        surfSpawnMs[idx] = nowMs;
        surfExpireMs[idx] = nowMs + lifeMs;
        markMetaDirty(idx);
    }

    private void addVoxelMaskHeatAt(
        int bx, int by, int bz,
        long[] hotMask64,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent,
        @Nullable VoxelSpaceProvider spaceProvider,
        @Nullable Object spaceKey,
        @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform,
        long nowMs
    ) {
        ensureEpoch(nowMs);
        // 先确认空间槽可用再触发位图槽回收，避免空间满载拒绝时误淘汰无辜方块的位图槽
        int targetSpaceSlot = findOrReserveSpaceSlot(spaceProvider, spaceKey, spaceTransform, nowMs);
        if (targetSpaceSlot < 0) return;

        float baseNewHeat = Math.min(1.0f, baseHeat);
        float baseNewInvTau = 1.0f / blockTauBase;
        if (computeConservativeLifetimeMs(baseNewHeat, baseNewInvTau) <= 0L) return;

        int existingIdx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        boolean needsNewMask = existingIdx < 0 || (flags[existingIdx] & FLAG_HAS_VOXEL_MASK) == 0;
        if (needsNewMask && freeMaskTop == 0) {
            purgeExpired(nowMs);
            if (freeMaskTop == 0) {
                recycleOneMaskSlot();
            }
        }
        int idx = getOrCreateEntry(bx, by, bz, targetSpaceSlot, spaceProvider, spaceKey, spaceTransform, nowMs);
        if (idx < 0) return;

        float newHeat = baseNewHeat;
        float newInvTau = baseNewInvTau;
        int prevFlags = flags[idx];
        boolean hadMask = (prevFlags & FLAG_HAS_VOXEL_MASK) != 0;
        int slot;

        if (hadMask && carveExpireMs[idx] > nowMs) {
            slot = unpackMaskSlot(prevFlags);
            long elapsed = Math.max(0L, nowMs - carveSpawnMs[idx]);
            float residual = VoxelCarveMath.bernoulliCoolingTemp(carveHeat[idx], carveInvTau[idx], elapsed * 0.001f);
            if (residual > VoxelCarveMath.VISIBLE_TEMP_CUTOFF) {
                boolean sameEvent = elapsed <= SAME_EVENT_DEDUPE_MS;
                newHeat = sameEvent
                    ? Math.max(residual, newHeat)
                    : Math.min(1.0f, Math.max(residual, newHeat) + 0.35f * Math.min(residual, newHeat));
                newInvTau = Math.min(carveInvTau[idx], newInvTau);
            }
            orIntoMaskSlot(slot, hotMask64);
        } else {
            slot = hadMask ? unpackMaskSlot(prevFlags) : allocateMaskSlot(idx);
            if (slot < 0) return;
            writeMaskSlot(slot, hotMask64);
        }

        long lifeMs = computeConservativeLifetimeMs(newHeat, newInvTau);
        if (lifeMs <= 0L) return;

        int prevRadQ = (prevFlags & FLAG_RADIUS_MASK) >>> FLAG_RADIUS_SHIFT;
        int newRadQ = packRadiusBits(radialExtent) >>> FLAG_RADIUS_SHIFT;
        int mergedRadBits = Math.max(prevRadQ, newRadQ) << FLAG_RADIUS_SHIFT;
        int nextFlags = (prevFlags & ~(FLAG_CARVE_HAS_ORIGIN | FLAG_HAS_VOXEL_MASK | FLAG_RADIUS_MASK
            | FLAG_MASK_SLOT_MASK | FLAG_SPACE_SLOT_MASK))
            | FLAG_HAS_VOXEL_MASK
            | mergedRadBits
            | packMaskSlot(slot)
            | packSpaceSlot(targetSpaceSlot);
        if (origin != null) {
            nextFlags |= FLAG_CARVE_HAS_ORIGIN;
            carveOriginLx[idx] = (float) (origin.x - bx);
            carveOriginLy[idx] = (float) (origin.y - by);
            carveOriginLz[idx] = (float) (origin.z - bz);
        } else {
            carveOriginLx[idx] = 0.5f;
            carveOriginLy[idx] = 0.5f;
            carveOriginLz[idx] = 0.5f;
        }
        flags[idx] = nextFlags;
        carveHeat[idx] = newHeat;
        carveInvTau[idx] = newInvTau;
        carveSpawnMs[idx] = nowMs;
        carveExpireMs[idx] = nowMs + lifeMs;
        markMetaDirty(idx);
    }

    /**
     * 二次雕刻时清除方块既有微体素热力位图中已被挖空的体素位（{@code O(1)} 定位 + 64 次位与）。
     */
    public void pruneBlock(int bx, int by, int bz, long @NotNull [] mergedHoles) {
        if (activeCount == 0) return;
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        if (idx < 0) return;
        int f = flags[idx];
        if ((f & FLAG_HAS_VOXEL_MASK) == 0) return;
        int slot = unpackMaskSlot(f);
        int base = slot * MASK_INTS_PER_SLOT;
        boolean anyLeft = false;
        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            long h = mergedHoles[w];
            int lo = maskPool[base + (w << 1)] & ~((int) h);
            int hi = maskPool[base + (w << 1) + 1] & ~((int) (h >>> 32));
            maskPool[base + (w << 1)] = lo;
            maskPool[base + (w << 1) + 1] = hi;
            if ((lo | hi) != 0) anyLeft = true;
        }
        if (anyLeft) {
            markMaskDirty(slot);
        } else {
            releaseMaskSlot(slot);
            flags[idx] = f & ~(FLAG_HAS_VOXEL_MASK | FLAG_MASK_SLOT_MASK);
            carveHeat[idx] = 0f;
            carveExpireMs[idx] = 0L;
            if ((flags[idx] & FLAG_SURFACE_MASK_BITS) == 0) {
                removeEntryAt(idx);
            } else {
                markMetaDirty(idx);
            }
        }
    }

    /** O(1) 移除指定方块关联的全部红热记录。 */
    public void removeBlock(int bx, int by, int bz) {
        if (activeCount == 0) return;
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        if (idx >= 0) {
            removeEntryAt(idx);
        }
    }

    /**
     * 清理指定区块内全部活跃红热条目（含纯热未焦痕或邻块投影条目），供区块卸载/子空间离场瞬间回收槽位。
     *
     * @param chunkX 区块 X 坐标
     * @param chunkZ 区块 Z 坐标
     */
    public void removeChunk(int chunkX, int chunkZ) {
        if (activeCount == 0) return;
        int i = 0;
        while (i < activeCount) {
            if ((blockX[i] >> 4) == chunkX && (blockZ[i] >> 4) == chunkZ) {
                removeEntryAt(i);
            } else {
                i++;
            }
        }
    }

    /** 清空全部活跃红热条目、分空间槽位引用并重置脏状态。 */
    public void clear() {
        if (activeCount == 0 && epochMs == 0L && activeNonZeroSpaceCount == 0) return;
        for (int i = 0; i < activeCount; i++) {
            int f = flags[i];
            if ((f & FLAG_HAS_VOXEL_MASK) != 0) {
                int slot = unpackMaskSlot(f);
                maskOwnerEntry[slot] = -1;
            }
        }
        activeCount = 0;
        posToSlot.clear();
        freeMaskTop = 0;
        for (int i = MAX_MASK_SLOTS - 1; i >= 0; i--) {
            freeMaskStack[freeMaskTop++] = i;
        }
        Arrays.fill(spaceProviders, null);
        Arrays.fill(spaceKeys, null);
        Arrays.fill(spaceTransforms, null);
        Arrays.fill(spaceBlockCounts, 0);
        activeNonZeroSpaceCount = 0;
        resetAllSpaceBounds();
        epochMs = 0L;
        hashDirty = true;
        anyMetaDirty = false;
        anyMaskDirty = false;
        Arrays.fill(dirtyMetaRows, false);
        Arrays.fill(dirtyMaskSlots, false);
        fullUploadRequired = true;
    }

    /**
     * 清理全部已冷却过期的红热条目，并返回剩余活跃方块数。
     */
    public int purgeExpired(long nowMs) {
        int i = 0;
        while (i < activeCount) {
            boolean carveAlive = (flags[i] & FLAG_HAS_VOXEL_MASK) != 0 && carveExpireMs[i] > nowMs;
            boolean surfAlive = (flags[i] & FLAG_SURFACE_MASK_BITS) != 0 && surfExpireMs[i] > nowMs;
            if (!carveAlive && !surfAlive) {
                removeEntryAt(i);
                continue;
            }
            if (!carveAlive && (flags[i] & FLAG_HAS_VOXEL_MASK) != 0) {
                int slot = unpackMaskSlot(flags[i]);
                releaseMaskSlot(slot);
                flags[i] &= ~(FLAG_HAS_VOXEL_MASK | FLAG_MASK_SLOT_MASK);
                carveHeat[i] = 0f;
                carveExpireMs[i] = 0L;
                markMetaDirty(i);
            }
            if (!surfAlive && (flags[i] & FLAG_SURFACE_MASK_BITS) != 0) {
                flags[i] &= ~(FLAG_SURFACE_MASK_BITS | FLAG_SURF_HAS_ORIGIN);
                surfHeat[i] = 0f;
                surfExpireMs[i] = 0L;
                markMetaDirty(i);
            }
            i++;
        }
        if (activeCount == 0) {
            epochMs = 0L;
        }
        return activeCount;
    }

    /** 返回当前活跃红热方块总数量（{@code 0..16384}）。 */
    public int activeBlockCount() {
        return activeCount;
    }

    /** 返回当前处于活跃红热状态的非 0 移动子空间数量（{@code 0..31}）。 */
    public int activeMovingSpaceCount() {
        return activeNonZeroSpaceCount;
    }

    /** 返回指定空间槽（{@code 0..31}）内的活跃红热方块数量。 */
    public int spaceBlockCount(int spaceSlot) {
        return spaceBlockCounts[spaceSlot];
    }

    /** 返回指定非 0 空间槽的归属提供者（空闲槽或槽 0 返回 {@code null}）。 */
    public @Nullable VoxelSpaceProvider spaceProvider(int spaceSlot) {
        return spaceProviders[spaceSlot];
    }

    /** 返回指定非 0 空间槽的子空间身份键（空闲槽或槽 0 返回 {@code null}）。 */
    public @Nullable Object spaceKey(int spaceSlot) {
        return spaceKeys[spaceSlot];
    }

    /** 返回指定非 0 空间槽的变换句柄（空闲槽或槽 0 返回 {@code null}）。 */
    public @Nullable VoxelSpaceProvider.ChunkTransform spaceTransform(int spaceSlot) {
        return spaceTransforms[spaceSlot];
    }

    /** 返回当前已分配的 16³ 微体素位图槽数量（{@code 0..4096}）。 */
    public int activeMaskSlotCount() {
        return MAX_MASK_SLOTS - freeMaskTop;
    }

    /** 将系统毫秒时间转换为相对当前 epoch 的浮点秒数（供着色器 uniform {@code uNowSec} 使用）。 */
    public float currentTimeSeconds(long nowMs) {
        if (epochMs == 0L) return 0f;
        return Math.max(0f, (nowMs - epochMs) * 0.001f);
    }

    public int entryBlockX(int idx) { return blockX[idx]; }
    public int entryBlockY(int idx) { return blockY[idx]; }
    public int entryBlockZ(int idx) { return blockZ[idx]; }
    public int entrySpaceSlot(int idx) { return entrySpaceSlot[idx] & 0xFF; }

    /** 计算指定条目在时刻 {@code nowMs} 时的代表温度（用于客户端余烟粒子触发）。 */
    public float representativeTempAt(int idx, long nowMs) {
        float t = 0f;
        if ((flags[idx] & FLAG_HAS_VOXEL_MASK) != 0 && carveExpireMs[idx] > nowMs) {
            float dt = Math.max(0f, (nowMs - carveSpawnMs[idx]) * 0.001f);
            t = Math.max(t, VoxelCarveMath.bernoulliCoolingTemp(carveHeat[idx], carveInvTau[idx], dt));
        }
        if ((flags[idx] & FLAG_SURFACE_MASK_BITS) != 0 && surfExpireMs[idx] > nowMs) {
            float dt = Math.max(0f, (nowMs - surfSpawnMs[idx]) * 0.001f);
            t = Math.max(t, VoxelCarveMath.bernoulliCoolingTemp(surfHeat[idx], surfInvTau[idx], dt));
        }
        return t;
    }

    /**
     * 客户端主线程按方块坐标查询拆离时的余热。
     * @param pos 来源格子的存储坐标
     * @param nowMs 当前时间，单位为毫秒
     * @return 雕刻面与表面标记的最高代表温度，无热量时为零
     */
    public float temperatureAt(BlockPos pos, long nowMs) {
        int idx = posToSlot.get(pos.asLong());
        return idx < 0 ? 0 : representativeTempAt(idx, nowMs);
    }

    /**
     * 客户端主线程在拆离前按热力位图保存每处材料的余热。
     * @param pos 方块存储坐标
     * @param nowMs 采样时间，单位为毫秒
     * @param out 本格的碎片热场
     */
    public void copyHeat(BlockPos pos, long nowMs, FragmentHeatField out) {
        int i = posToSlot.get(pos.asLong());
        if (i < 0) return;
        int f = flags[i];
        if ((f & FLAG_HAS_VOXEL_MASK) != 0 && nowMs < carveExpireMs[i]) {
            float heat = VoxelCarveMath.bernoulliCoolingTemp(carveHeat[i], carveInvTau[i],
                    (nowMs - carveSpawnMs[i]) * 0.001f);
            int base = unpackMaskSlot(f) * MASK_INTS_PER_SLOT;
            for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
                int j = base + w * 2;
                long bits = Integer.toUnsignedLong(maskPool[j]) | ((long) maskPool[j + 1] << 32);
                out.addWord(w, bits, heat);
            }
        }
        if ((f & FLAG_SURFACE_MASK_BITS) != 0 && nowMs < surfExpireMs[i]) {
            out.addFaces(f & FLAG_SURFACE_MASK_BITS, VoxelCarveMath.bernoulliCoolingTemp(surfHeat[i], surfInvTau[i],
                    (nowMs - surfSpawnMs[i]) * 0.001f));
        }
    }

    /** 按坐标查询当前最大初始温度（供测试校验）。 */
    float maxInitialTempOfBlock(int bx, int by, int bz) {
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        if (idx < 0) return 0f;
        float t = 0f;
        if ((flags[idx] & FLAG_HAS_VOXEL_MASK) != 0) t = Math.max(t, carveHeat[idx]);
        if ((flags[idx] & FLAG_SURFACE_MASK_BITS) != 0) t = Math.max(t, surfHeat[idx]);
        return t;
    }

    /** 按坐标查询当前最小时间常数倒数（供测试校验）。 */
    float minInvTauOfBlock(int bx, int by, int bz) {
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        if (idx < 0) return Float.POSITIVE_INFINITY;
        float inv = Float.POSITIVE_INFINITY;
        if ((flags[idx] & FLAG_HAS_VOXEL_MASK) != 0 && carveInvTau[idx] > 0f) inv = Math.min(inv, carveInvTau[idx]);
        if ((flags[idx] & FLAG_SURFACE_MASK_BITS) != 0 && surfInvTau[idx] > 0f) inv = Math.min(inv, surfInvTau[idx]);
        return inv;
    }

    /** 按坐标查询微体素热力掩码的指定位（供测试校验 GPU 位布局一致性）。 */
    boolean isHotVoxelSet(int bx, int by, int bz, int lx, int ly, int lz) {
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        if (idx < 0 || (flags[idx] & FLAG_HAS_VOXEL_MASK) == 0) return false;
        int slot = unpackMaskSlot(flags[idx]);
        int vIdx = VoxelBitMath.index(lx, ly, lz);
        int word32 = vIdx >>> 5;
        return ((maskPool[slot * MASK_INTS_PER_SLOT + word32] >>> (vIdx & 31)) & 1) != 0;
    }

    /** 按坐标查询表面热掩码（供测试校验）。 */
    int surfaceFaceMaskOfBlock(int bx, int by, int bz) {
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        if (idx < 0) return 0;
        return flags[idx] & FLAG_SURFACE_MASK_BITS;
    }

    /** 按坐标查询编码后的热力特征半径（米，供测试校验）。 */
    float decodedRadialExtentOfBlock(int bx, int by, int bz) {
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        if (idx < 0) return 0f;
        return ((flags[idx] & FLAG_RADIUS_MASK) >>> FLAG_RADIUS_SHIFT) * RADIUS_QUANT_STEP;
    }

    /** 按坐标查询所属空间槽（未命中返回 {@code -1}，供测试校验）。 */
    int spaceSlotOfBlock(int bx, int by, int bz) {
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        return idx < 0 ? -1 : (entrySpaceSlot[idx] & 0xFF);
    }

    /** 按坐标查询 GPU {@code flags} 中打包的空间槽（未命中返回 {@code -1}，供测试校验）。 */
    int packedSpaceSlotOfBlock(int bx, int by, int bz) {
        int idx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        return idx < 0 ? -1 : unpackSpaceSlot(flags[idx]);
    }

    /** 单遍刷新全部脏空间槽的紧凑包围盒，供着色器做像素级 AABB 早退与 Scissor 裁剪。 */
    public void ensureAllDirtySpaceBounds() {
        if (!anySpaceBoundsDirty) return;
        for (int s = 0; s < MAX_SPACES; s++) {
            if (spaceBoundsDirty[s]) {
                spaceMinX[s] = spaceMinY[s] = spaceMinZ[s] = Integer.MAX_VALUE;
                spaceMaxX[s] = spaceMaxY[s] = spaceMaxZ[s] = Integer.MIN_VALUE;
            }
        }
        for (int i = 0; i < activeCount; i++) {
            int s = entrySpaceSlot[i] & 0xFF;
            if (!spaceBoundsDirty[s]) continue;
            int x = blockX[i], y = blockY[i], z = blockZ[i];
            if (x < spaceMinX[s]) spaceMinX[s] = x;
            if (x > spaceMaxX[s]) spaceMaxX[s] = x;
            if (y < spaceMinY[s]) spaceMinY[s] = y;
            if (y > spaceMaxY[s]) spaceMaxY[s] = y;
            if (z < spaceMinZ[s]) spaceMinZ[s] = z;
            if (z > spaceMaxZ[s]) spaceMaxZ[s] = z;
        }
        Arrays.fill(spaceBoundsDirty, false);
        anySpaceBoundsDirty = false;
    }

    /** 刷新槽 0（普通世界地形）及全部脏空间槽的紧凑包围盒。 */
    public void ensureBounds() {
        ensureAllDirtySpaceBounds();
    }

    public int boundsMinX() { ensureAllDirtySpaceBounds(); return spaceMinX[0]; }
    public int boundsMinY() { ensureAllDirtySpaceBounds(); return spaceMinY[0]; }
    public int boundsMinZ() { ensureAllDirtySpaceBounds(); return spaceMinZ[0]; }
    public int boundsMaxX() { ensureAllDirtySpaceBounds(); return spaceMaxX[0]; }
    public int boundsMaxY() { ensureAllDirtySpaceBounds(); return spaceMaxY[0]; }
    public int boundsMaxZ() { ensureAllDirtySpaceBounds(); return spaceMaxZ[0]; }

    public int spaceBoundsMinX(int spaceSlot) { ensureAllDirtySpaceBounds(); return spaceMinX[spaceSlot]; }
    public int spaceBoundsMinY(int spaceSlot) { ensureAllDirtySpaceBounds(); return spaceMinY[spaceSlot]; }
    public int spaceBoundsMinZ(int spaceSlot) { ensureAllDirtySpaceBounds(); return spaceMinZ[spaceSlot]; }
    public int spaceBoundsMaxX(int spaceSlot) { ensureAllDirtySpaceBounds(); return spaceMaxX[spaceSlot]; }
    public int spaceBoundsMaxY(int spaceSlot) { ensureAllDirtySpaceBounds(); return spaceMaxY[spaceSlot]; }
    public int spaceBoundsMaxZ(int spaceSlot) { ensureAllDirtySpaceBounds(); return spaceMaxZ[spaceSlot]; }

    /** 按需重建 GPU 开放寻址哈希表，返回哈希表缓冲。 */
    public int @NotNull [] rebuildGpuHashTableIfDirty() {
        if (!hashDirty && !fullUploadRequired) return gpuHashTable;
        Arrays.fill(gpuHashTable, 0);
        for (int i = 0; i < activeCount; i++) {
            int h = hashBlock(blockX[i], blockY[i], blockZ[i]);
            while (gpuHashTable[h] != 0) {
                h = (h + 1) & HASH_MASK;
            }
            gpuHashTable[h] = i + 1;
        }
        return gpuHashTable;
    }

    /** 将指定元数据行 {@code row}（最多 256 个方块条目）打包进 {@link #gpuMetaStaging} 对应区段。 */
    public void packMetaRow(int row) {
        int start = row * META_ENTRIES_PER_ROW;
        int end = Math.min(activeCount, start + META_ENTRIES_PER_ROW);
        for (int i = start; i < end; i++) {
            int off = i * META_INTS_PER_ENTRY;
            gpuMetaStaging[off]      = blockX[i];
            gpuMetaStaging[off + 1]  = blockY[i];
            gpuMetaStaging[off + 2]  = blockZ[i];
            gpuMetaStaging[off + 3]  = flags[i];

            gpuMetaStaging[off + 4]  = Float.floatToRawIntBits(carveOriginLx[i]);
            gpuMetaStaging[off + 5]  = Float.floatToRawIntBits(carveOriginLy[i]);
            gpuMetaStaging[off + 6]  = Float.floatToRawIntBits(carveOriginLz[i]);
            gpuMetaStaging[off + 7]  = Float.floatToRawIntBits(carveHeat[i]);

            float cSpawnSec = carveSpawnMs[i] >= epochMs ? (carveSpawnMs[i] - epochMs) * 0.001f : 0f;
            gpuMetaStaging[off + 8]  = Float.floatToRawIntBits(carveInvTau[i]);
            gpuMetaStaging[off + 9]  = Float.floatToRawIntBits(cSpawnSec);
            gpuMetaStaging[off + 10] = Float.floatToRawIntBits(surfHeat[i]);
            gpuMetaStaging[off + 11] = Float.floatToRawIntBits(surfInvTau[i]);

            float sSpawnSec = surfSpawnMs[i] >= epochMs ? (surfSpawnMs[i] - epochMs) * 0.001f : 0f;
            gpuMetaStaging[off + 12] = Float.floatToRawIntBits(sSpawnSec);
            gpuMetaStaging[off + 13] = Float.floatToRawIntBits(surfOriginLx[i]);
            gpuMetaStaging[off + 14] = Float.floatToRawIntBits(surfOriginLy[i]);
            gpuMetaStaging[off + 15] = Float.floatToRawIntBits(surfOriginLz[i]);
        }
    }

    public boolean isHashDirty() { return hashDirty || fullUploadRequired; }
    public boolean isAnyMetaDirty() { return anyMetaDirty || fullUploadRequired; }
    public boolean isAnyMaskDirty() { return anyMaskDirty || fullUploadRequired; }
    public boolean isFullUploadRequired() { return fullUploadRequired; }
    public boolean[] dirtyMetaRows() { return dirtyMetaRows; }
    public boolean[] dirtyMaskSlots() { return dirtyMaskSlots; }
    public boolean isMaskSlotOccupied(int slot) { return slot >= 0 && slot < MAX_MASK_SLOTS && maskOwnerEntry[slot] >= 0; }
    public int[] gpuMetaStaging() { return gpuMetaStaging; }
    public int[] maskPool() { return maskPool; }

    public void clearUploadDirtyFlags() {
        hashDirty = false;
        anyMetaDirty = false;
        anyMaskDirty = false;
        fullUploadRequired = false;
        Arrays.fill(dirtyMetaRows, false);
        Arrays.fill(dirtyMaskSlots, false);
    }

    public void markFullUploadRequired() {
        fullUploadRequired = true;
    }

    // ==================== 内部空间槽、条目与位图池管理 ====================

    private void resetAllSpaceBounds() {
        Arrays.fill(spaceMinX, Integer.MAX_VALUE);
        Arrays.fill(spaceMinY, Integer.MAX_VALUE);
        Arrays.fill(spaceMinZ, Integer.MAX_VALUE);
        Arrays.fill(spaceMaxX, Integer.MIN_VALUE);
        Arrays.fill(spaceMaxY, Integer.MIN_VALUE);
        Arrays.fill(spaceMaxZ, Integer.MIN_VALUE);
        Arrays.fill(spaceBoundsDirty, false);
        anySpaceBoundsDirty = false;
    }

    private int findOrReserveSpaceSlot(
        @Nullable VoxelSpaceProvider provider,
        @Nullable Object key,
        @Nullable VoxelSpaceProvider.ChunkTransform transform,
        long nowMs
    ) {
        if (provider == null || key == null || transform == null) {
            return 0;
        }
        int slot = findExistingOrFreeSpaceSlot(provider, key);
        if (slot > 0) {
            return slot;
        }
        // 31 个非 0 槽满时先清理一次已冷却过期条目，避免僵尸槽拒绝新子空间
        purgeExpired(nowMs);
        return findExistingOrFreeSpaceSlot(provider, key);
    }

    private int findExistingOrFreeSpaceSlot(@NotNull VoxelSpaceProvider provider, @NotNull Object key) {
        int freeSlot = -1;
        for (int s = 1; s < MAX_SPACES; s++) {
            if (spaceBlockCounts[s] > 0) {
                if (spaceProviders[s] == provider && Objects.equals(spaceKeys[s], key)) {
                    return s;
                }
            } else if (freeSlot < 0) {
                freeSlot = s;
            }
        }
        return freeSlot;
    }

    private void attachBlockToSpace(
        int spaceSlot, int bx, int by, int bz,
        @Nullable VoxelSpaceProvider provider,
        @Nullable Object key,
        @Nullable VoxelSpaceProvider.ChunkTransform transform
    ) {
        int prevCount = spaceBlockCounts[spaceSlot];
        spaceBlockCounts[spaceSlot] = prevCount + 1;
        if (prevCount == 0) {
            if (spaceSlot != 0) {
                spaceProviders[spaceSlot] = provider;
                spaceKeys[spaceSlot] = key;
                spaceTransforms[spaceSlot] = transform;
                activeNonZeroSpaceCount++;
            }
            spaceMinX[spaceSlot] = spaceMaxX[spaceSlot] = bx;
            spaceMinY[spaceSlot] = spaceMaxY[spaceSlot] = by;
            spaceMinZ[spaceSlot] = spaceMaxZ[spaceSlot] = bz;
            spaceBoundsDirty[spaceSlot] = false;
        } else {
            if (spaceSlot != 0 && transform != null) {
                spaceTransforms[spaceSlot] = transform;
            }
            if (!spaceBoundsDirty[spaceSlot]) {
                if (bx < spaceMinX[spaceSlot]) spaceMinX[spaceSlot] = bx;
                if (bx > spaceMaxX[spaceSlot]) spaceMaxX[spaceSlot] = bx;
                if (by < spaceMinY[spaceSlot]) spaceMinY[spaceSlot] = by;
                if (by > spaceMaxY[spaceSlot]) spaceMaxY[spaceSlot] = by;
                if (bz < spaceMinZ[spaceSlot]) spaceMinZ[spaceSlot] = bz;
                if (bz > spaceMaxZ[spaceSlot]) spaceMaxZ[spaceSlot] = bz;
            }
        }
    }

    private void detachBlockFromSpace(int spaceSlot, int bx, int by, int bz) {
        int nextCount = spaceBlockCounts[spaceSlot] - 1;
        spaceBlockCounts[spaceSlot] = nextCount;
        if (nextCount <= 0) {
            spaceBlockCounts[spaceSlot] = 0;
            spaceMinX[spaceSlot] = spaceMinY[spaceSlot] = spaceMinZ[spaceSlot] = Integer.MAX_VALUE;
            spaceMaxX[spaceSlot] = spaceMaxY[spaceSlot] = spaceMaxZ[spaceSlot] = Integer.MIN_VALUE;
            spaceBoundsDirty[spaceSlot] = false;
            if (spaceSlot != 0) {
                spaceProviders[spaceSlot] = null;
                spaceKeys[spaceSlot] = null;
                spaceTransforms[spaceSlot] = null;
                activeNonZeroSpaceCount--;
            }
        } else if (!spaceBoundsDirty[spaceSlot]) {
            if (bx == spaceMinX[spaceSlot] || bx == spaceMaxX[spaceSlot]
                || by == spaceMinY[spaceSlot] || by == spaceMaxY[spaceSlot]
                || bz == spaceMinZ[spaceSlot] || bz == spaceMaxZ[spaceSlot]) {
                spaceBoundsDirty[spaceSlot] = true;
                anySpaceBoundsDirty = true;
            }
        }
    }

    private void ensureEpoch(long nowMs) {
        if (epochMs == 0L || (nowMs - epochMs > 3_600_000L && activeCount == 0)) {
            epochMs = nowMs;
        }
    }

    private int getOrCreateEntry(
        int bx, int by, int bz,
        int targetSpaceSlot,
        @Nullable VoxelSpaceProvider provider,
        @Nullable Object key,
        @Nullable VoxelSpaceProvider.ChunkTransform transform,
        long nowMs
    ) {
        long posKey = BlockPos.asLong(bx, by, bz);
        int existing = posToSlot.get(posKey);
        if (existing >= 0) {
            int oldSlot = entrySpaceSlot[existing] & 0xFF;
            if (oldSlot != targetSpaceSlot) {
                detachBlockFromSpace(oldSlot, bx, by, bz);
                attachBlockToSpace(targetSpaceSlot, bx, by, bz, provider, key, transform);
                entrySpaceSlot[existing] = (byte) targetSpaceSlot;
                flags[existing] = (flags[existing] & ~FLAG_SPACE_SLOT_MASK) | packSpaceSlot(targetSpaceSlot);
                markMetaDirty(existing);
            } else if (targetSpaceSlot != 0 && transform != null) {
                spaceTransforms[targetSpaceSlot] = transform;
            }
            return existing;
        }

        if (activeCount >= MAX_BLOCKS) {
            purgeExpired(nowMs);
            if (activeCount >= MAX_BLOCKS) {
                int victim = findEarliestExpiringEntry();
                removeEntryAt(victim);
            }
        }

        int idx = activeCount++;
        blockX[idx] = bx;
        blockY[idx] = by;
        blockZ[idx] = bz;
        flags[idx] = packSpaceSlot(targetSpaceSlot);
        entrySpaceSlot[idx] = (byte) targetSpaceSlot;
        carveHeat[idx] = 0f;
        carveInvTau[idx] = 0f;
        carveSpawnMs[idx] = nowMs;
        carveExpireMs[idx] = 0L;
        carveOriginLx[idx] = 0.5f;
        carveOriginLy[idx] = 0.5f;
        carveOriginLz[idx] = 0.5f;
        surfHeat[idx] = 0f;
        surfInvTau[idx] = 0f;
        surfSpawnMs[idx] = nowMs;
        surfExpireMs[idx] = 0L;
        surfOriginLx[idx] = 0.5f;
        surfOriginLy[idx] = 0.5f;
        surfOriginLz[idx] = 0.5f;

        posToSlot.put(posKey, idx);
        attachBlockToSpace(targetSpaceSlot, bx, by, bz, provider, key, transform);
        hashDirty = true;
        markMetaDirty(idx);
        return idx;
    }

    private void removeEntryAt(int idx) {
        int rx = blockX[idx];
        int ry = blockY[idx];
        int rz = blockZ[idx];
        int removedSpaceSlot = entrySpaceSlot[idx] & 0xFF;

        long removedKey = BlockPos.asLong(rx, ry, rz);
        posToSlot.remove(removedKey);
        detachBlockFromSpace(removedSpaceSlot, rx, ry, rz);

        int f = flags[idx];
        if ((f & FLAG_HAS_VOXEL_MASK) != 0) {
            releaseMaskSlot(unpackMaskSlot(f));
        }

        int last = --activeCount;
        if (idx != last) {
            blockX[idx] = blockX[last];
            blockY[idx] = blockY[last];
            blockZ[idx] = blockZ[last];
            flags[idx] = flags[last];
            entrySpaceSlot[idx] = entrySpaceSlot[last];
            carveHeat[idx] = carveHeat[last];
            carveInvTau[idx] = carveInvTau[last];
            carveSpawnMs[idx] = carveSpawnMs[last];
            carveExpireMs[idx] = carveExpireMs[last];
            carveOriginLx[idx] = carveOriginLx[last];
            carveOriginLy[idx] = carveOriginLy[last];
            carveOriginLz[idx] = carveOriginLz[last];
            surfHeat[idx] = surfHeat[last];
            surfInvTau[idx] = surfInvTau[last];
            surfSpawnMs[idx] = surfSpawnMs[last];
            surfExpireMs[idx] = surfExpireMs[last];
            surfOriginLx[idx] = surfOriginLx[last];
            surfOriginLy[idx] = surfOriginLy[last];
            surfOriginLz[idx] = surfOriginLz[last];

            long movedKey = BlockPos.asLong(blockX[idx], blockY[idx], blockZ[idx]);
            posToSlot.put(movedKey, idx);
            if ((flags[idx] & FLAG_HAS_VOXEL_MASK) != 0) {
                int movedSlot = unpackMaskSlot(flags[idx]);
                maskOwnerEntry[movedSlot] = idx;
            }
            markMetaDirty(idx);
        }
        hashDirty = true;
    }

    private int findEarliestExpiringEntry() {
        int victim = 0;
        long earliest = Long.MAX_VALUE;
        for (int i = 0; i < activeCount; i++) {
            long exp = Math.max(carveExpireMs[i], surfExpireMs[i]);
            if (exp < earliest) {
                earliest = exp;
                victim = i;
            }
        }
        return victim;
    }

    private void recycleOneMaskSlot() {
        int slot = maskRecycleCursor;
        maskRecycleCursor = (maskRecycleCursor + 1) & (MAX_MASK_SLOTS - 1);
        int oldOwner = maskOwnerEntry[slot];
        if (oldOwner >= 0 && oldOwner < activeCount) {
            if ((flags[oldOwner] & FLAG_SURFACE_MASK_BITS) == 0) {
                removeEntryAt(oldOwner);
            } else {
                releaseMaskSlot(slot);
                flags[oldOwner] &= ~(FLAG_HAS_VOXEL_MASK | FLAG_MASK_SLOT_MASK);
                carveHeat[oldOwner] = 0f;
                carveExpireMs[oldOwner] = 0L;
                markMetaDirty(oldOwner);
            }
        }
    }

    private int allocateMaskSlot(int ownerIdx) {
        if (freeMaskTop <= 0) return -1;
        int slot = freeMaskStack[--freeMaskTop];
        maskOwnerEntry[slot] = ownerIdx;
        return slot;
    }

    private void releaseMaskSlot(int slot) {
        if (slot < 0 || slot >= MAX_MASK_SLOTS) return;
        if (maskOwnerEntry[slot] == -1) return;
        maskOwnerEntry[slot] = -1;
        freeMaskStack[freeMaskTop++] = slot;
    }

    private void writeMaskSlot(int slot, long[] mask64) {
        int base = slot * MASK_INTS_PER_SLOT;
        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            long v = mask64[w];
            maskPool[base + (w << 1)] = (int) v;
            maskPool[base + (w << 1) + 1] = (int) (v >>> 32);
        }
        markMaskDirty(slot);
    }

    private void orIntoMaskSlot(int slot, long[] mask64) {
        int base = slot * MASK_INTS_PER_SLOT;
        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            long v = mask64[w];
            if (v == 0L) continue;
            maskPool[base + (w << 1)] |= (int) v;
            maskPool[base + (w << 1) + 1] |= (int) (v >>> 32);
        }
        markMaskDirty(slot);
    }

    private void markMetaDirty(int idx) {
        dirtyMetaRows[idx / META_ENTRIES_PER_ROW] = true;
        anyMetaDirty = true;
    }

    private void markMaskDirty(int slot) {
        dirtyMaskSlots[slot] = true;
        anyMaskDirty = true;
    }

    private static long computeConservativeLifetimeMs(float baseHeat, float invBlockTau) {
        float maxT0 = Math.min(1.0f, baseHeat * MAX_THERMAL_RADIAL_BOOST);
        float minInvTau = invBlockTau / MAX_GEOM_TAU_FACTOR;
        float sec = VoxelCarveMath.maxVisibleCoolingSeconds(maxT0, minInvTau);
        return sec <= 0f ? 0L : (long) Math.ceil(sec * 1000.0);
    }
}

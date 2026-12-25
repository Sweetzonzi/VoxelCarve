package io.github.sweetzonzi.voxel_carve.client;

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

/**
 * 屏幕空间延迟红热着色器的稀疏 GPU 热力数据表（纯 Java 数据结构，无 OpenGL 依赖，可独立单测）。
 * <p>
 * 以开放寻址哈希表（{@value #HASH_SIZE} 槽位）索引最多 {@value #MAX_BLOCKS} 个并发活跃红热方块，
 * 并为微体素雕刻 / 穿孔投影方块按需分配最多 {@value #MAX_MASK_SLOTS} 个 {@code 16×16×16} 位图槽位
 * （纯表面暴露块 {@code SurfaceMark} 不占微体素位图槽位，仅占 64 字节元数据头）。
 * <p>
 * 所有时间戳以单调秒数（相对首条记录起点）编码为 {@code float}，配合相对方块原点的局部爆心坐标，
 * 避免大世界坐标与大时间戳下的 32 位浮点精度损失。
 * <p>
 * <b>线程安全契约：</b>仅限客户端主线程 / 渲染线程调用。
 */
public final class VoxelHeatFieldStore {

    /** 最大并发活跃红热方块数量（每块 64 字节元数据头，总计 1 MB）。 */
    public static final int MAX_BLOCKS = 16384;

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

    // flags 位布局（存储在元数据 Texel 0 的 w 分量）
    static final int FLAG_SURFACE_MASK_BITS = 0x3F;      // bits 0..5: 6-bit Direction.get3DDataValue() 掩码
    static final int FLAG_RADIUS_SHIFT = 6;              // bits 6..11: 热力特征半径量化值（0..63，步长 0.5m，覆盖 0..31.5m）
    static final int FLAG_RADIUS_MASK = 0x3F << FLAG_RADIUS_SHIFT;
    static final int FLAG_CARVE_HAS_ORIGIN = 1 << 12;    // bit 12: 微体素热源带径向爆心
    static final int FLAG_HAS_VOXEL_MASK = 1 << 13;      // bit 13: 已分配 16³ 微体素热力位图槽位
    static final int FLAG_SURF_HAS_ORIGIN = 1 << 14;     // bit 14: 表面热源带径向爆心
    static final int FLAG_MASK_SLOT_SHIFT = 16;          // bits 16..31: 位图槽位索引（0..4095）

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
    private int minX = Integer.MAX_VALUE, minY = Integer.MAX_VALUE, minZ = Integer.MAX_VALUE;
    private int maxX = Integer.MIN_VALUE, maxY = Integer.MIN_VALUE, maxZ = Integer.MIN_VALUE;
    private boolean boundsDirty = false;

    // 线程局部/复用临时 64-long 掩码缓冲，避免热路径分配
    private final long[] scratchMask = new long[VoxelBitMath.WORD_COUNT];

    public VoxelHeatFieldStore() {
        posToSlot.defaultReturnValue(-1);
        Arrays.fill(maskOwnerEntry, -1);
        for (int i = MAX_MASK_SLOTS - 1; i >= 0; i--) {
            freeMaskStack[freeMaskTop++] = i;
        }
    }

    /**
     * 按块世界坐标计算 GPU 与 CPU 共用的开放寻址哈希桶索引（与 GLSL {@code hashBlock} 逐位一致）。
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

    /** 记录一次微体素雕刻受热（自动计算 6-邻域内壁与外表面唇边位图）。 */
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

    /** 记录一次微体素雕刻受热（带热力特征半径，使大型弹坑/长激光槽壁保持应有炽热亮度）。 */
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
        addCarveHeatAt(bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, radialExtent, System.currentTimeMillis());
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
        addCarveHeatAt(bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT, nowMs);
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
        if (baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return;
        if (VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0.001f) return;
        if (!computeCarveHotMask(solid, allHoles, delta, scratchMask)) return;
        addVoxelMaskHeatAt(bx, by, bz, scratchMask, origin, baseHeat, blockTauBase, radialExtent, nowMs);
    }

    /** 记录一次穿孔邻块暴露面的投影红热。 */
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

    /** 记录一次穿孔邻块暴露面的投影红热（带热力特征半径）。 */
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
        addProjectedHeatAt(
            nbX, nbY, nbZ, neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor,
            origin, baseHeat, blockTauBase, radialExtent, System.currentTimeMillis()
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
        long nowMs
    ) {
        if (baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return;
        if (VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0.001f) return;
        if (!computeProjectedHotMask(neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor, scratchMask)) return;
        addVoxelMaskHeatAt(nbX, nbY, nbZ, scratchMask, origin, baseHeat, blockTauBase, radialExtent, nowMs);
    }

    /** 记录一次邻块崩毁/爆炸清空产生的整块暴露面红热（零微体素位图槽占用）。 */
    public void addSurfaceHeat(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase
    ) {
        addSurfaceHeat(bx, by, bz, faceMask, origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT);
    }

    /** 记录一次邻块崩毁/爆炸清空产生的整块暴露面红热（带热力特征半径）。 */
    public void addSurfaceHeat(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent
    ) {
        addSurfaceHeatAt(bx, by, bz, faceMask, origin, baseHeat, blockTauBase, radialExtent, System.currentTimeMillis());
    }

    void addSurfaceHeatAt(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        long nowMs
    ) {
        addSurfaceHeatAt(bx, by, bz, faceMask, origin, baseHeat, blockTauBase, DEFAULT_RADIAL_EXTENT, nowMs);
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
        int cleanMask = faceMask & FLAG_SURFACE_MASK_BITS;
        if (cleanMask == 0 || baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return;
        if (VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0.001f) return;

        ensureEpoch(nowMs);
        int idx = getOrCreateEntry(bx, by, bz, nowMs);
        if (idx < 0) return;

        float newHeat = Math.min(1.0f, baseHeat);
        float newInvTau = 1.0f / blockTauBase;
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
        int nextFlags = (prevFlags & ~(FLAG_SURF_HAS_ORIGIN | FLAG_RADIUS_MASK)) | cleanMask | mergedRadBits;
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
        long nowMs
    ) {
        ensureEpoch(nowMs);
        int existingIdx = posToSlot.get(BlockPos.asLong(bx, by, bz));
        boolean needsNewMask = existingIdx < 0 || (flags[existingIdx] & FLAG_HAS_VOXEL_MASK) == 0;
        if (needsNewMask && freeMaskTop == 0) {
            purgeExpired(nowMs);
            if (freeMaskTop == 0) {
                recycleOneMaskSlot();
            }
        }
        int idx = getOrCreateEntry(bx, by, bz, nowMs);
        if (idx < 0) return;

        float newHeat = Math.min(1.0f, baseHeat);
        float newInvTau = 1.0f / blockTauBase;
        int prevFlags = flags[idx];
        boolean hadMask = (prevFlags & FLAG_HAS_VOXEL_MASK) != 0;
        int slot;

        if (hadMask && carveExpireMs[idx] > nowMs) {
            slot = (prevFlags >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF;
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
            slot = hadMask ? ((prevFlags >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF) : allocateMaskSlot(idx);
            if (slot < 0) return;
            writeMaskSlot(slot, hotMask64);
        }

        long lifeMs = computeConservativeLifetimeMs(newHeat, newInvTau);
        if (lifeMs <= 0L) return;

        int prevRadQ = (prevFlags & FLAG_RADIUS_MASK) >>> FLAG_RADIUS_SHIFT;
        int newRadQ = packRadiusBits(radialExtent) >>> FLAG_RADIUS_SHIFT;
        int mergedRadBits = Math.max(prevRadQ, newRadQ) << FLAG_RADIUS_SHIFT;
        int nextFlags = (prevFlags & ~(FLAG_CARVE_HAS_ORIGIN | FLAG_HAS_VOXEL_MASK | FLAG_RADIUS_MASK | 0xFFFF0000))
            | FLAG_HAS_VOXEL_MASK
            | mergedRadBits
            | (slot << FLAG_MASK_SLOT_SHIFT);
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
        int slot = (f >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF;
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
            flags[idx] = f & ~(FLAG_HAS_VOXEL_MASK | 0xFFFF0000);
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

    /** 清空全部活跃红热条目并重置脏状态。 */
    public void clear() {
        if (activeCount == 0 && epochMs == 0L) return;
        for (int i = 0; i < activeCount; i++) {
            int f = flags[i];
            if ((f & FLAG_HAS_VOXEL_MASK) != 0) {
                int slot = (f >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF;
                maskOwnerEntry[slot] = -1;
            }
        }
        activeCount = 0;
        posToSlot.clear();
        freeMaskTop = 0;
        for (int i = MAX_MASK_SLOTS - 1; i >= 0; i--) {
            freeMaskStack[freeMaskTop++] = i;
        }
        epochMs = 0L;
        minX = minY = minZ = Integer.MAX_VALUE;
        maxX = maxY = maxZ = Integer.MIN_VALUE;
        boundsDirty = false;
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
                int slot = (flags[i] >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF;
                releaseMaskSlot(slot);
                flags[i] &= ~(FLAG_HAS_VOXEL_MASK | 0xFFFF0000);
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

    /** 返回当前活跃红热方块数量（{@code 0..16384}）。 */
    public int activeBlockCount() {
        return activeCount;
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
        int slot = (flags[idx] >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF;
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

    /** 刷新紧凑包围盒，供着色器做像素级 AABB 早退。 */
    public void ensureBounds() {
        if (!boundsDirty) return;
        if (activeCount == 0) {
            minX = minY = minZ = Integer.MAX_VALUE;
            maxX = maxY = maxZ = Integer.MIN_VALUE;
            boundsDirty = false;
            return;
        }
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
        int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        for (int i = 0; i < activeCount; i++) {
            int x = blockX[i], y = blockY[i], z = blockZ[i];
            if (x < x0) x0 = x;
            if (x > x1) x1 = x;
            if (y < y0) y0 = y;
            if (y > y1) y1 = y;
            if (z < z0) z0 = z;
            if (z > z1) z1 = z;
        }
        minX = x0; minY = y0; minZ = z0;
        maxX = x1; maxY = y1; maxZ = z1;
        boundsDirty = false;
    }

    public int boundsMinX() { ensureBounds(); return minX; }
    public int boundsMinY() { ensureBounds(); return minY; }
    public int boundsMinZ() { ensureBounds(); return minZ; }
    public int boundsMaxX() { ensureBounds(); return maxX; }
    public int boundsMaxY() { ensureBounds(); return maxY; }
    public int boundsMaxZ() { ensureBounds(); return maxZ; }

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

    // ==================== 内部条目与槽位管理 ====================

    private void ensureEpoch(long nowMs) {
        if (epochMs == 0L || nowMs - epochMs > 3_600_000L && activeCount == 0) {
            epochMs = nowMs;
        }
    }

    private int getOrCreateEntry(int bx, int by, int bz, long nowMs) {
        long key = BlockPos.asLong(bx, by, bz);
        int existing = posToSlot.get(key);
        if (existing >= 0) return existing;

        if (activeCount >= MAX_BLOCKS) {
            // 优先清理过期条目；若仍满，按最临近过期者淘汰（O(1) 近似或快速扫描）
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
        flags[idx] = 0;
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

        posToSlot.put(key, idx);
        if (!boundsDirty) {
            if (bx < minX) minX = bx;
            if (bx > maxX) maxX = bx;
            if (by < minY) minY = by;
            if (by > maxY) maxY = by;
            if (bz < minZ) minZ = bz;
            if (bz > maxZ) maxZ = bz;
        }
        hashDirty = true;
        markMetaDirty(idx);
        return idx;
    }

    private void removeEntryAt(int idx) {
        long removedKey = BlockPos.asLong(blockX[idx], blockY[idx], blockZ[idx]);
        posToSlot.remove(removedKey);

        int f = flags[idx];
        if ((f & FLAG_HAS_VOXEL_MASK) != 0) {
            releaseMaskSlot((f >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF);
        }

        int last = --activeCount;
        if (idx != last) {
            blockX[idx] = blockX[last];
            blockY[idx] = blockY[last];
            blockZ[idx] = blockZ[last];
            flags[idx] = flags[last];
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
                int movedSlot = (flags[idx] >>> FLAG_MASK_SLOT_SHIFT) & 0xFFFF;
                maskOwnerEntry[movedSlot] = idx;
            }
            markMetaDirty(idx);
        }
        hashDirty = true;
        boundsDirty = true;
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
                flags[oldOwner] &= ~(FLAG_HAS_VOXEL_MASK | 0xFFFF0000);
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

package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import net.minecraft.client.renderer.FaceInfo;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 微体素受损方块的客户端网格生成器（全位并行 16-bit 行掩码条带合并 + 线程局部复写缓冲 + 零 {@code FaceBakery} 直写）。
 * <p>
 * 包含四项核心职责：
 * <ul>
 *     <li>外表面镂空与两级烟熏外晕：以 16-bit 行位图表示每行保留格，通过位并行 8-邻域膨胀在 O(16) 内分离
 *         距离 1（重熏）、距离 2（轻熏）与原色区域，再按位图行条带合并输出裁剪后的 {@link BakedQuad}；</li>
 *     <li>孔洞内壁直写烘焙：沿 6 个方向扫描 {@code holes} 与剩余实心交界，直接组装 {@code DefaultVertexFormat.BLOCK}
 *         的 32-int 顶点数组（免去 {@code FaceBakery} 与临时数组/Lambda 分配），叠加方向光 + 腔体深度 + 焦黑着色；</li>
 *     <li>红热发光面片提取：将增量 {@code deltaHoles} 的内壁与外表面熔融唇边直接打包为单个紧凑原始
 *         {@code float[]}（每面片 {@link VoxelHeatOverlayRenderer#FLOATS_PER_QUAD} 个 {@code float}），零面片对象分配；</li>
 *     <li>带容量上限的 LRU 缓存，避免同 Section 内其他方块变更时反复重建未变动块。</li>
 * </ul>
 */
public final class VoxelDamageMeshBuilder {

    private static final int N = VoxelBitMath.GRID_SIZE;
    private static final float INV_N = VoxelBitMath.VOXEL_SIZE_F;
    private static final int MAX_CACHE_SIZE = 2048;
    private static final float HEAT_NORMAL_OFFSET = 0.003f;
    private static final int BLOCK_VERTEX_STRIDE = 8;
    private static final int HEAT_STRIDE = VoxelHeatOverlayRenderer.FLOATS_PER_QUAD;
    private static final int SCORCH_FEATHER_VOXELS = 6;
    private static final float SCORCH_FEATHER_SPAN = SCORCH_FEATHER_VOXELS * INV_N;
    private static final float INTERIOR_SCORCH_R = 0.40f;
    private static final float INTERIOR_SCORCH_G = 0.45f;
    private static final float INTERIOR_SCORCH_B = 0.50f;
    private static final int MAX_GRADIENT_HEAT_STRIP = 4;
    private static final float[] EMPTY_FLOAT_ARRAY = new float[0];

    private static final Direction[] DIRECTIONS = Direction.values();
    private static final int[] PACKED_FACE_NORMALS = new int[DIRECTIONS.length];

    static {
        for (Direction dir : DIRECTIONS) {
            int nx = (byte) (dir.getStepX() * 127) & 0xFF;
            int ny = (byte) (dir.getStepY() * 127) & 0xFF;
            int nz = (byte) (dir.getStepZ() * 127) & 0xFF;
            PACKED_FACE_NORMALS[dir.ordinal()] = nx | (ny << 8) | (nz << 16);
        }
    }

    /** 每线程复用的纯原始类型草稿缓冲（不持有任何世界/方块对象引用，零泄漏风险）。 */
    private static final class MeshScratch {
        final int[] keepRows = new int[N];
        final int[] holeRows = new int[N];
        final int[] dilate1 = new int[N];
        final int[] dilate2 = new int[N];
        final int[] cleanRows = new int[N];
        final int[] rim1Rows = new int[N];
        final int[] rim2Rows = new int[N];
        /** 展平的 {@code (N + 1) × N} 平面行位图，索引 {@code (planeIdx << 4) | row}。 */
        final int[] planeRowMasks = new int[(N + 1) * N];
        final float[] quadBounds = new float[6];
        float[] heatBuf = new float[64 * HEAT_STRIDE];
        int heatLen = 0;

        void ensureHeatCapacity(int additionalFloats) {
            int needed = heatLen + additionalFloats;
            if (needed <= heatBuf.length) return;
            int next = Math.max(needed, heatBuf.length << 1);
            heatBuf = Arrays.copyOf(heatBuf, next);
        }

        void pushHeatQuad(
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            float faceWeight,
            float t0,
            float invTau
        ) {
            ensureHeatCapacity(HEAT_STRIDE);
            int off = heatLen;
            float[] buf = heatBuf;
            buf[off] = x0;
            buf[off + 1] = y0;
            buf[off + 2] = z0;
            buf[off + 3] = x1;
            buf[off + 4] = y1;
            buf[off + 5] = z1;
            buf[off + 6] = x2;
            buf[off + 7] = y2;
            buf[off + 8] = z2;
            buf[off + 9] = x3;
            buf[off + 10] = y3;
            buf[off + 11] = z3;
            buf[off + 12] = faceWeight;
            buf[off + 13] = t0;
            buf[off + 14] = invTau;
            heatLen = off + HEAT_STRIDE;
        }
    }

    private static final ThreadLocal<MeshScratch> SCRATCH = ThreadLocal.withInitial(MeshScratch::new);

    /** 受损方块客户端烘焙结果缓存键（预计算哈希，仅在区块重烘焙时参与 LRU 查询）。 */
    public static final class CacheKey {
        private final BlockState state;
        private final int damageVersion;
        private final int revealedFaceBits;
        private final int sideOrdinal;
        private final @Nullable RenderType layer;
        private final int scorchLevel;
        private final int cleanNeighborMask;
        private final int surfaceScorchFaceMask;
        private final int surfaceScorchLevel;
        private final int hash;

        public CacheKey(
            BlockState state,
            int damageVersion,
            int revealedFaceBits,
            int sideOrdinal,
            @Nullable RenderType layer,
            int scorchLevel
        ) {
            this(state, damageVersion, revealedFaceBits, sideOrdinal, layer, scorchLevel, 0, 0, 0);
        }

        public CacheKey(
            BlockState state,
            int damageVersion,
            int revealedFaceBits,
            int sideOrdinal,
            @Nullable RenderType layer,
            int scorchLevel,
            int cleanNeighborMask
        ) {
            this(state, damageVersion, revealedFaceBits, sideOrdinal, layer, scorchLevel, cleanNeighborMask, 0, 0);
        }

        public CacheKey(
            BlockState state,
            int damageVersion,
            int revealedFaceBits,
            int sideOrdinal,
            @Nullable RenderType layer,
            int scorchLevel,
            int cleanNeighborMask,
            int surfaceScorchFaceMask,
            int surfaceScorchLevel
        ) {
            this.state = state;
            this.damageVersion = damageVersion;
            this.revealedFaceBits = revealedFaceBits;
            this.sideOrdinal = sideOrdinal;
            this.layer = layer;
            this.scorchLevel = scorchLevel;
            this.cleanNeighborMask = cleanNeighborMask;
            this.surfaceScorchFaceMask = surfaceScorchFaceMask;
            this.surfaceScorchLevel = surfaceScorchLevel;
            int h = Objects.hashCode(state);
            h = 31 * h + damageVersion;
            h = 31 * h + revealedFaceBits;
            h = 31 * h + sideOrdinal;
            h = 31 * h + Objects.hashCode(layer);
            h = 31 * h + scorchLevel;
            h = 31 * h + cleanNeighborMask;
            h = 31 * h + surfaceScorchFaceMask;
            h = 31 * h + surfaceScorchLevel;
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CacheKey other)) return false;
            return hash == other.hash
                && damageVersion == other.damageVersion
                && revealedFaceBits == other.revealedFaceBits
                && sideOrdinal == other.sideOrdinal
                && scorchLevel == other.scorchLevel
                && cleanNeighborMask == other.cleanNeighborMask
                && surfaceScorchFaceMask == other.surfaceScorchFaceMask
                && surfaceScorchLevel == other.surfaceScorchLevel
                && state == other.state
                && Objects.equals(layer, other.layer);
        }
    }

    private static final Map<CacheKey, List<BakedQuad>> QUAD_CACHE = Collections.synchronizedMap(
        new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<CacheKey, List<BakedQuad>> eldest) {
                return size() > MAX_CACHE_SIZE;
            }
        }
    );

    private VoxelDamageMeshBuilder() {
    }

    public static @Nullable List<BakedQuad> getCachedQuads(@NotNull CacheKey key) {
        return QUAD_CACHE.get(key);
    }

    public static void putCachedQuads(@NotNull CacheKey key, @NotNull List<BakedQuad> quads) {
        QUAD_CACHE.put(key, quads);
    }

    public static void clearCache() {
        QUAD_CACHE.clear();
    }

    /**
     * 对单个原始外表面 {@link BakedQuad} 按 {@code holes} 镂空裁剪，并在 {@code scorch > 0.05} 时
     * 使用位并行 8-邻域膨胀对紧邻孔洞的 1~2 格边缘施加两级烟熏压暗。
     */
    public static void cutOuterQuad(
        @NotNull BakedQuad quad,
        long @NotNull [] holes,
        @NotNull List<BakedQuad> out,
        float scorch
    ) {
        cutOuterQuad(quad, holes, out, scorch, 0f, 0);
    }

    /**
     * 对单个原始外表面 {@link BakedQuad} 按 {@code holes} 镂空裁剪，并支持叠加邻块崩毁导致的整面表面焦黑与羽化。
     */
    public static void cutOuterQuad(
        @NotNull BakedQuad quad,
        long @NotNull [] holes,
        @NotNull List<BakedQuad> out,
        float scorch,
        float surfaceScorch,
        int cleanNeighborMask
    ) {
        int[] src = quad.getVertices();
        if (src.length < 32 || (src.length & 3) != 0) {
            out.add(quad);
            return;
        }
        int stride = src.length >>> 2;
        Direction face = quad.getDirection();

        float x0 = readFloat(src, 0, 0), y0 = readFloat(src, 0, 1), z0 = readFloat(src, 0, 2);
        float x1 = readFloat(src, stride, 0), y1 = readFloat(src, stride, 1), z1 = readFloat(src, stride, 2);
        float x2 = readFloat(src, stride * 2, 0), y2 = readFloat(src, stride * 2, 1), z2 = readFloat(src, stride * 2, 2);
        float x3 = readFloat(src, stride * 3, 0), y3 = readFloat(src, stride * 3, 1), z3 = readFloat(src, stride * 3, 2);

        int cols = quantizeEdgeCells(x1 - x0, y1 - y0, z1 - z0);
        int rows = quantizeEdgeCells(x3 - x0, y3 - y0, z3 - z0);
        int fullRowBits = (1 << cols) - 1;

        MeshScratch scratch = SCRATCH.get();
        int[] keepRows = scratch.keepRows;
        int keptTotal = 0;
        float invCols = 1f / cols;
        float invRows = 1f / rows;
        float inwardX = face.getStepX() * 1e-4f;
        float inwardY = face.getStepY() * 1e-4f;
        float inwardZ = face.getStepZ() * 1e-4f;

        for (int r = 0; r < rows; r++) {
            float t = (r + 0.5f) * invRows;
            float omt = 1f - t;
            int rowMask = 0;
            for (int c = 0; c < cols; c++) {
                float s = (c + 0.5f) * invCols;
                float oms = 1f - s;
                float px = omt * (oms * x0 + s * x1) + t * (oms * x3 + s * x2) - inwardX;
                float py = omt * (oms * y0 + s * y1) + t * (oms * y3 + s * y2) - inwardY;
                float pz = omt * (oms * z0 + s * z1) + t * (oms * z3 + s * z2) - inwardZ;
                int vx = toVoxelCoord(px);
                int vy = toVoxelCoord(py);
                int vz = toVoxelCoord(pz);
                if (!VoxelBitMath.isBitSet(holes, vx, vy, vz)) {
                    rowMask |= (1 << c);
                    keptTotal++;
                }
            }
            keepRows[r] = rowMask;
        }

        if (keptTotal == 0) return;
        float effSurfScorch = Math.max(0f, Math.min(1f, surfaceScorch));
        if (keptTotal == cols * rows) {
            if (effSurfScorch > 0.02f) {
                tintScorchedOuterQuad(quad, effSurfScorch, cleanNeighborMask, out);
            } else {
                out.add(quad);
            }
            return;
        }

        float effScorch = Math.max(0f, Math.min(1f, scorch));
        if (effScorch <= 0.05f && effSurfScorch <= 0.02f) {
            emitSlicedRows(quad, src, stride, cols, rows, keepRows, 1f, 1f, 1f, out);
            return;
        }

        // 位并行 8-邻域膨胀求孔洞外缘距离 1（重熏）与距离 2（轻熏）位图（复用线程局部草稿数组）
        int[] holeRows = scratch.holeRows;
        for (int r = 0; r < rows; r++) {
            holeRows[r] = fullRowBits & ~keepRows[r];
        }
        int[] dilate1 = scratch.dilate1;
        int[] dilate2 = scratch.dilate2;
        dilate8BitRows(holeRows, dilate1, rows, fullRowBits);
        dilate8BitRows(dilate1, dilate2, rows, fullRowBits);

        int[] cleanRows = scratch.cleanRows;
        int[] rim1Rows = scratch.rim1Rows;
        int[] rim2Rows = scratch.rim2Rows;
        boolean anyRim1 = false;
        boolean anyRim2 = false;

        for (int r = 0; r < rows; r++) {
            int keep = keepRows[r];
            int r1 = keep & dilate1[r];
            int r2 = keep & dilate2[r] & ~r1;
            int cl = keep & ~(r1 | r2);
            cleanRows[r] = cl;
            rim1Rows[r] = r1;
            rim2Rows[r] = r2;
            if (r1 != 0) anyRim1 = true;
            if (r2 != 0) anyRim2 = true;
        }

        float baseR = 1f - INTERIOR_SCORCH_R * effSurfScorch;
        float baseG = 1f - INTERIOR_SCORCH_G * effSurfScorch;
        float baseB = 1f - INTERIOR_SCORCH_B * effSurfScorch;
        emitSlicedRows(quad, src, stride, cols, rows, cleanRows, baseR, baseG, baseB, out);
        if (anyRim2) {
            emitSlicedRows(
                quad, src, stride, cols, rows, rim2Rows,
                Math.min(baseR, 1f - 0.18f * effScorch),
                Math.min(baseG, 1f - 0.21f * effScorch),
                Math.min(baseB, 1f - 0.24f * effScorch), out
            );
        }
        if (anyRim1) {
            emitSlicedRows(
                quad, src, stride, cols, rows, rim1Rows,
                Math.min(baseR, 1f - 0.38f * effScorch),
                Math.min(baseG, 1f - 0.43f * effScorch),
                Math.min(baseB, 1f - 0.47f * effScorch), out
            );
        }
    }

    /**
     * 对整块裸露外表面 {@link BakedQuad} 施加与内壁一致的焦黑着色，并在触及未受损实心邻块的切向边界
     * 做 6 微体素平滑羽化（用于爆炸核心或崩毁块后方裸露的完整方块外表面）。
     */
    public static void tintScorchedOuterQuad(
        @NotNull BakedQuad quad,
        float scorch,
        int cleanNeighborMask,
        @NotNull List<BakedQuad> out
    ) {
        float effScorch = Math.max(0f, Math.min(1f, scorch));
        if (effScorch <= 0.02f) {
            out.add(quad);
            return;
        }
        int[] src = quad.getVertices();
        if (src.length < 32 || (src.length & 3) != 0) {
            out.add(quad);
            return;
        }
        int stride = src.length >>> 2;
        Direction face = quad.getDirection();
        int tangentClean = tangentCleanBits(face, cleanNeighborMask);
        if (tangentClean == 0) {
            out.add(sliceQuad(
                quad, src, stride, 0f, 0f, 1f, 1f, true,
                1f - INTERIOR_SCORCH_R * effScorch,
                1f - INTERIOR_SCORCH_G * effScorch,
                1f - INTERIOR_SCORCH_B * effScorch
            ));
            return;
        }

        float[] cuts = {0f, SCORCH_FEATHER_SPAN, 1f - SCORCH_FEATHER_SPAN, 1f};
        for (int ti = 0; ti < 3; ti++) {
            float t0 = cuts[ti];
            float t1 = cuts[ti + 1];
            for (int si = 0; si < 3; si++) {
                float s0 = cuts[si];
                float s1 = cuts[si + 1];
                out.add(sliceQuadFeathered(quad, src, stride, s0, t0, s1, t1, face, effScorch, tangentClean));
            }
        }
    }

    /**
     * 对穿孔邻块背后补绘的外表面 {@link BakedQuad} 仅在被邻块孔洞投影覆盖的微体素区域施加焦黑与 1 格软边，
     * 消除挖穿方块后露出的背后冷白平面断层。
     */
    public static void tintRevealedThroughHoleQuad(
        @NotNull BakedQuad quad,
        int @NotNull [] exposedHoleRows,
        float scorch,
        @NotNull List<BakedQuad> out
    ) {
        float effScorch = Math.max(0f, Math.min(1f, scorch));
        if (effScorch <= 0.02f) {
            out.add(quad);
            return;
        }
        int[] src = quad.getVertices();
        if (src.length < 32 || (src.length & 3) != 0) {
            out.add(quad);
            return;
        }
        int stride = src.length >>> 2;
        Direction face = quad.getDirection();
        Direction.Axis axis = face.getAxis();

        float x0 = readFloat(src, 0, 0), y0 = readFloat(src, 0, 1), z0 = readFloat(src, 0, 2);
        float x1 = readFloat(src, stride, 0), y1 = readFloat(src, stride, 1), z1 = readFloat(src, stride, 2);
        float x2 = readFloat(src, stride * 2, 0), y2 = readFloat(src, stride * 2, 1), z2 = readFloat(src, stride * 2, 2);
        float x3 = readFloat(src, stride * 3, 0), y3 = readFloat(src, stride * 3, 1), z3 = readFloat(src, stride * 3, 2);

        int cols = quantizeEdgeCells(x1 - x0, y1 - y0, z1 - z0);
        int rows = quantizeEdgeCells(x3 - x0, y3 - y0, z3 - z0);
        int fullRowBits = (1 << cols) - 1;
        float invCols = 1f / cols;
        float invRows = 1f / rows;

        MeshScratch scratch = SCRATCH.get();
        int[] hitRows = scratch.holeRows;
        boolean anyHit = false;
        for (int r = 0; r < rows; r++) {
            float t = (r + 0.5f) * invRows;
            float omt = 1f - t;
            int rowMask = 0;
            for (int c = 0; c < cols; c++) {
                float s = (c + 0.5f) * invCols;
                float oms = 1f - s;
                float px = omt * (oms * x0 + s * x1) + t * (oms * x3 + s * x2);
                float py = omt * (oms * y0 + s * y1) + t * (oms * y3 + s * y2);
                float pz = omt * (oms * z0 + s * z1) + t * (oms * z3 + s * z2);
                int u = axis == Direction.Axis.X ? toVoxelCoord(pz) : toVoxelCoord(px);
                int v = axis == Direction.Axis.Y ? toVoxelCoord(pz) : toVoxelCoord(py);
                if ((exposedHoleRows[v] & (1 << u)) != 0) {
                    rowMask |= (1 << c);
                    anyHit = true;
                }
            }
            hitRows[r] = rowMask;
        }
        if (!anyHit) {
            out.add(quad);
            return;
        }

        int[] dilate1 = scratch.dilate1;
        dilate8BitRows(hitRows, dilate1, rows, fullRowBits);
        int[] rim1Rows = scratch.rim1Rows;
        int[] cleanRows = scratch.cleanRows;
        boolean anyRim = false;
        boolean anyClean = false;
        for (int r = 0; r < rows; r++) {
            int hit = hitRows[r];
            int r1 = dilate1[r] & ~hit;
            int cl = fullRowBits & ~(hit | r1);
            rim1Rows[r] = r1;
            cleanRows[r] = cl;
            if (r1 != 0) anyRim = true;
            if (cl != 0) anyClean = true;
        }

        if (anyClean) {
            emitSlicedRows(quad, src, stride, cols, rows, cleanRows, 1f, 1f, 1f, out);
        }
        if (anyRim) {
            emitSlicedRows(
                quad, src, stride, cols, rows, rim1Rows,
                1f - INTERIOR_SCORCH_R * 0.55f * effScorch,
                1f - INTERIOR_SCORCH_G * 0.55f * effScorch,
                1f - INTERIOR_SCORCH_B * 0.55f * effScorch,
                out
            );
        }
        emitSlicedRows(
            quad, src, stride, cols, rows, hitRows,
            1f - INTERIOR_SCORCH_R * effScorch,
            1f - INTERIOR_SCORCH_G * effScorch,
            1f - INTERIOR_SCORCH_B * effScorch,
            out
        );
    }

    /**
     * 提取空洞位图 {@code holes} 落在指定外边界面 {@code face} 上的 16 行掩码（行索引 {@code v}，位索引 {@code u}）。
     * 若该边界面没有任何空洞位则返回 {@code null}。
     */
    public static int @Nullable [] extractBoundaryHoleRows(long @NotNull [] holes, @NotNull Direction face) {
        Direction.Axis axis = face.getAxis();
        int layer = face.getAxisDirection() == Direction.AxisDirection.POSITIVE ? N - 1 : 0;
        int[] rows = null;
        for (int v = 0; v < N; v++) {
            int rowMask = 0;
            for (int u = 0; u < N; u++) {
                int idx = outerFaceVoxelIndex(axis, layer, u, v);
                if (VoxelBitMath.isBitSet(holes, idx)) {
                    rowMask |= (1 << u);
                }
            }
            if (rowMask != 0) {
                if (rows == null) rows = new int[N];
                rows[v] = rowMask;
            }
        }
        return rows;
    }

    /**
     * 沿 6 个方向扫描实心与空洞的内部交界面，按 16-bit 行位图条带合并后，直接构建标准
     * {@code DefaultVertexFormat.BLOCK} 顶点数组输出孔洞内壁 {@link BakedQuad}（不经 {@code FaceBakery}）。
     */
    public static void buildInteriorWalls(
        long @NotNull [] solid,
        long @NotNull [] holes,
        @NotNull TextureAtlasSprite sprite,
        int tintIndex,
        @NotNull List<BakedQuad> out,
        float scorch
    ) {
        buildInteriorWalls(solid, holes, sprite, tintIndex, out, scorch, 0);
    }

    /**
     * 沿 6 个方向扫描实心与空洞的内部交界面，输出孔洞内壁 {@link BakedQuad}，并在
     * {@code cleanNeighborMask} 标记的未受损实心邻块切向边界处通过顶点色做连续线性羽化，消除方块硬黑边。
     *
     * @param solid             方块原始实心位图
     * @param holes             微体素空洞位图
     * @param sprite            内壁采样贴图
     * @param tintIndex         着色索引
     * @param out               输出面片列表
     * @param scorch            焦黑强度（{@code [0, 1]}）
     * @param cleanNeighborMask 6-bit 未受损实心邻块掩码（bit {@code dir.get3DDataValue()}）
     */
    public static void buildInteriorWalls(
        long @NotNull [] solid,
        long @NotNull [] holes,
        @NotNull TextureAtlasSprite sprite,
        int tintIndex,
        @NotNull List<BakedQuad> out,
        float scorch,
        int cleanNeighborMask
    ) {
        float effScorch = Math.max(0f, Math.min(1f, scorch));
        float scorchR = 1f - INTERIOR_SCORCH_R * effScorch;
        float scorchG = 1f - INTERIOR_SCORCH_G * effScorch;
        float scorchB = 1f - INTERIOR_SCORCH_B * effScorch;

        MeshScratch scratch = SCRATCH.get();
        int[] planeRowMasks = scratch.planeRowMasks;
        float[] bounds = scratch.quadBounds;

        for (Direction face : DIRECTIONS) {
            int nonEmptyPlanes = collectFaceInterfacePlanes(solid, holes, holes, face, planeRowMasks);
            if (nonEmptyPlanes == 0) continue;

            int tangentClean = effScorch > 0.02f ? tangentCleanBits(face, cleanNeighborMask) : 0;
            boolean cleanUNeg = (tangentClean & 1) != 0;
            boolean cleanUPos = (tangentClean & 2) != 0;
            boolean cleanVNeg = (tangentClean & 4) != 0;
            boolean cleanVPos = (tangentClean & 8) != 0;

            int packedNormal = PACKED_FACE_NORMALS[face.ordinal()];
            FaceInfo faceInfo = FaceInfo.fromFacing(face);
            while (nonEmptyPlanes != 0) {
                int p = Integer.numberOfTrailingZeros(nonEmptyPlanes);
                nonEmptyPlanes &= (nonEmptyPlanes - 1);
                float baseShade = interiorShadeFor(face, p);
                int flatAbgr = packAbgr(baseShade * scorchR, baseShade * scorchG, baseShade * scorchB);
                int planeOff = p << 4;

                for (int r = 0; r < N; r++) {
                    int rowLimit = featherZoneLimit(r, cleanVNeg, cleanVPos);
                    int mask;
                    while ((mask = planeRowMasks[planeOff + r]) != 0) {
                        int col = Integer.numberOfTrailingZeros(mask);
                        int spanCols = Integer.numberOfTrailingZeros(~(mask >>> col));
                        if (cleanUNeg || cleanUPos) {
                            int colLimit = featherZoneLimit(col, cleanUNeg, cleanUPos);
                            if (col + spanCols > colLimit) {
                                spanCols = colLimit - col;
                            }
                        }
                        int runBits = ((1 << spanCols) - 1) << col;

                        int spanRows = 1;
                        while (r + spanRows < rowLimit
                            && (planeRowMasks[planeOff + r + spanRows] & runBits) == runBits) {
                            spanRows++;
                        }
                        for (int dr = 0; dr < spanRows; dr++) {
                            planeRowMasks[planeOff + r + dr] &= ~runBits;
                        }
                        out.add(buildDirectBlockQuad(
                            face, faceInfo, bounds, p, col, r, spanCols, spanRows, sprite, tintIndex,
                            flatAbgr, baseShade, effScorch, tangentClean, packedNormal
                        ));
                    }
                }
            }
        }
    }

    /**
     * 从本次新挖增量 {@code deltaHoles} 提取腔体内壁与暴露外表面 1 体素熔融唇边的紧凑红热面片数组。
     *
     * @return 紧凑原始 {@code float[]}（每 {@value #HEAT_STRIDE} 个元素为一个面片）；无面片时返回空数组
     */
    public static float @NotNull [] extractHeatQuads(
        long @NotNull [] solid,
        long @NotNull [] allHoles,
        long @NotNull [] deltaHoles
    ) {
        return extractHeatQuads(solid, allHoles, deltaHoles, 0x3F);
    }

    /**
     * 从本次新挖增量 {@code deltaHoles} 提取已合并的红热发光四边形（块局部坐标 {@code [0, 1]}），
     * 打包为单个紧凑原始 {@code float[]}（每面片 {@link VoxelHeatOverlayRenderer#FLOATS_PER_QUAD} 个浮点，零面片对象分配）。
     */
    public static float @NotNull [] extractHeatQuads(
        long @NotNull [] solid,
        long @NotNull [] allHoles,
        long @NotNull [] deltaHoles,
        int exposedOuterFaceMask
    ) {
        return extractHeatQuads(solid, allHoles, deltaHoles, exposedOuterFaceMask, 0, 0, 0, null);
    }

    /**
     * 从本次新挖增量 {@code deltaHoles} 提取已合并的红热发光四边形（块局部坐标 {@code [0, 1]}），
     * 按世界坐标到 {@code origin} 的径向距离与空间起伏计算逐面片 {@code heatFactor}，打包为单个紧凑原始
     * {@code float[]}（每面片 {@link VoxelHeatOverlayRenderer#FLOATS_PER_QUAD} 个浮点，零面片对象分配）。
     */
    public static float @NotNull [] extractHeatQuads(
        long @NotNull [] solid,
        long @NotNull [] allHoles,
        long @NotNull [] deltaHoles,
        int exposedOuterFaceMask,
        int blockX,
        int blockY,
        int blockZ,
        @Nullable Vec3 origin
    ) {
        return extractHeatQuads(solid, allHoles, deltaHoles, exposedOuterFaceMask, blockX, blockY, blockZ, origin, 0.8f, 4.0f);
    }

    /**
     * 从本次新挖增量 {@code deltaHoles} 提取已合并的红热发光四边形（块局部坐标 {@code [0, 1]}），
     * 按世界坐标到 {@code origin} 的径向距离、腔体内壁深度与块基准时间常数 {@code blockTauBase}
     * 计算逐面片 {@code (t0, invTau)}，打包为单个紧凑原始 {@code float[]}（每面片 15 浮点）。
     */
    public static float @NotNull [] extractHeatQuads(
        long @NotNull [] solid,
        long @NotNull [] allHoles,
        long @NotNull [] deltaHoles,
        int exposedOuterFaceMask,
        int blockX,
        int blockY,
        int blockZ,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase
    ) {
        if (baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return EMPTY_FLOAT_ARRAY;
        MeshScratch scratch = SCRATCH.get();
        scratch.heatLen = 0;
        int[] planeRowMasks = scratch.planeRowMasks;
        int maxStrip = origin != null ? MAX_GRADIENT_HEAT_STRIP : N;

        // 1) 腔体内壁红热面（按腔体深度赋予更高的辐射角系数保温倍率）
        for (Direction face : DIRECTIONS) {
            int nonEmptyPlanes = collectFaceInterfacePlanes(solid, allHoles, deltaHoles, face, planeRowMasks);
            if (nonEmptyPlanes == 0) continue;

            Direction.Axis axis = face.getAxis();
            boolean positive = face.getAxisDirection() == Direction.AxisDirection.POSITIVE;
            float faceWeight = heatFaceWeight(face);

            while (nonEmptyPlanes != 0) {
                int p = Integer.numberOfTrailingZeros(nonEmptyPlanes);
                nonEmptyPlanes &= (nonEmptyPlanes - 1);
                int edgeDist = Math.max(1, Math.min(p, N - p));
                float planePos = p * INV_N + (positive ? HEAT_NORMAL_OFFSET : -HEAT_NORMAL_OFFSET);
                emitHotStrips(
                    axis, planePos, planeRowMasks, p << 4, faceWeight, edgeDist,
                    blockX, blockY, blockZ, origin, baseHeat, blockTauBase, maxStrip, scratch
                );
            }
        }

        // 2) 暴露外表面的 1 体素熔融孔口唇边（4-邻域位并行；敞开散热，edgeDist = 0）
        if (exposedOuterFaceMask != 0) {
            int fullMask = (1 << N) - 1;
            int[] solidRows = scratch.keepRows;
            int[] deltaRows = scratch.holeRows;
            int[] rimRows = scratch.cleanRows;

            for (Direction face : DIRECTIONS) {
                if ((exposedOuterFaceMask & (1 << face.get3DDataValue())) == 0) continue;
                Direction.Axis axis = face.getAxis();
                boolean positive = face.getAxisDirection() == Direction.AxisDirection.POSITIVE;
                int layer = positive ? N - 1 : 0;
                boolean anyDelta = false;

                for (int v = 0; v < N; v++) {
                    int sRow = 0;
                    int dRow = 0;
                    for (int u = 0; u < N; u++) {
                        int idx = outerFaceVoxelIndex(axis, layer, u, v);
                        if (VoxelBitMath.isBitSet(deltaHoles, idx)) {
                            dRow |= (1 << u);
                            anyDelta = true;
                        } else if (VoxelBitMath.isBitSet(solid, idx) && !VoxelBitMath.isBitSet(allHoles, idx)) {
                            sRow |= (1 << u);
                        }
                    }
                    solidRows[v] = sRow;
                    deltaRows[v] = dRow;
                }
                if (!anyDelta) continue;

                boolean anyRim = false;
                for (int v = 0; v < N; v++) {
                    int dCur = deltaRows[v];
                    int adj = ((dCur << 1) | (dCur >>> 1)) & fullMask;
                    if (v > 0) adj |= deltaRows[v - 1];
                    if (v + 1 < N) adj |= deltaRows[v + 1];
                    int rim = solidRows[v] & adj;
                    rimRows[v] = rim;
                    if (rim != 0) anyRim = true;
                }
                if (!anyRim) continue;

                float planePos = positive ? (1f + HEAT_NORMAL_OFFSET) : -HEAT_NORMAL_OFFSET;
                emitHotStrips(
                    axis, planePos, rimRows, 0, 0.58f, 0,
                    blockX, blockY, blockZ, origin, baseHeat, blockTauBase, maxStrip, scratch
                );
            }
        }

        return scratch.heatLen == 0 ? EMPTY_FLOAT_ARRAY : Arrays.copyOf(scratch.heatBuf, scratch.heatLen);
    }

    /**
     * 将穿孔源块 {@code srcDelta} 触及边界 {@code srcToNb} 的 16×16 洞口投影到紧贴邻块仍为实心的朝向面上，
     * 生成与洞口严丝合缝的红热接力面片（使用默认传热参数重载）。
     */
    public static float @NotNull [] extractProjectedFaceHeatQuads(
        long @NotNull [] neighborSolid,
        long @Nullable [] neighborHoles,
        long @NotNull [] sourceDelta,
        @NotNull Direction sourceToNeighbor,
        int nbX,
        int nbY,
        int nbZ,
        @Nullable Vec3 origin
    ) {
        return extractProjectedFaceHeatQuads(
            neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor, nbX, nbY, nbZ, origin, 0.8f, 4.0f
        );
    }

    /**
     * 将穿孔源块 {@code srcDelta} 触及边界 {@code srcToNb} 的 16×16 洞口投影到紧贴邻块仍为实心的朝向面上，
     * 按传热学参数 {@code (baseHeat, blockTauBase)} 生成每面片独立冷却的红热接力面片。
     */
    public static float @NotNull [] extractProjectedFaceHeatQuads(
        long @NotNull [] neighborSolid,
        long @Nullable [] neighborHoles,
        long @NotNull [] sourceDelta,
        @NotNull Direction sourceToNeighbor,
        int nbX,
        int nbY,
        int nbZ,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase
    ) {
        if (baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) return EMPTY_FLOAT_ARRAY;
        Direction nbFace = sourceToNeighbor.getOpposite();
        Direction.Axis axis = nbFace.getAxis();
        boolean nbPositive = nbFace.getAxisDirection() == Direction.AxisDirection.POSITIVE;
        int nbLayer = nbPositive ? N - 1 : 0;
        int srcLayer = nbPositive ? 0 : N - 1;

        MeshScratch scratch = SCRATCH.get();
        scratch.heatLen = 0;
        int[] rowMasks = scratch.cleanRows;
        boolean any = false;
        for (int v = 0; v < N; v++) {
            int row = 0;
            for (int u = 0; u < N; u++) {
                int srcIdx = outerFaceVoxelIndex(axis, srcLayer, u, v);
                if (!VoxelBitMath.isBitSet(sourceDelta, srcIdx)) continue;
                int nbIdx = outerFaceVoxelIndex(axis, nbLayer, u, v);
                if (VoxelBitMath.isBitSet(neighborSolid, nbIdx)
                    && (neighborHoles == null || !VoxelBitMath.isBitSet(neighborHoles, nbIdx))) {
                    row |= (1 << u);
                    any = true;
                }
            }
            rowMasks[v] = row;
        }
        if (!any) return EMPTY_FLOAT_ARRAY;

        float planePos = nbPositive ? (1f + HEAT_NORMAL_OFFSET) : -HEAT_NORMAL_OFFSET;
        emitHotStrips(
            axis, planePos, rowMasks, 0, heatFaceWeight(nbFace), 4,
            nbX, nbY, nbZ, origin, baseHeat, blockTauBase, MAX_GRADIENT_HEAT_STRIP, scratch
        );
        return scratch.heatLen == 0 ? EMPTY_FLOAT_ARRAY : Arrays.copyOf(scratch.heatBuf, scratch.heatLen);
    }

    /**
     * 为因邻块崩毁或爆炸核心清空而暴露的指定外表面 {@code faceMask} 提取 1/4 格粒度的红热接力面片（默认参数重载）。
     */
    public static float @NotNull [] extractSurfaceMarkHeatQuads(
        long @NotNull [] solid,
        long @Nullable [] holes,
        int faceMask,
        int blockX,
        int blockY,
        int blockZ,
        @Nullable Vec3 origin
    ) {
        return extractSurfaceMarkHeatQuads(solid, holes, faceMask, blockX, blockY, blockZ, origin, 0.8f, 4.0f);
    }

    /**
     * 为因邻块崩毁或爆炸核心清空而暴露的指定外表面 {@code faceMask} 提取 1/4 格粒度的红热接力面片，
     * 按传热参数 {@code (baseHeat, blockTauBase)} 使大块裸露表面也能呈现面内平滑径向冷却前沿。
     */
    public static float @NotNull [] extractSurfaceMarkHeatQuads(
        long @NotNull [] solid,
        long @Nullable [] holes,
        int faceMask,
        int blockX,
        int blockY,
        int blockZ,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase
    ) {
        if (faceMask == 0 || baseHeat <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF || blockTauBase <= 0.001f) {
            return EMPTY_FLOAT_ARRAY;
        }
        MeshScratch scratch = SCRATCH.get();
        scratch.heatLen = 0;
        int[] rowMasks = scratch.cleanRows;

        for (Direction face : DIRECTIONS) {
            if ((faceMask & (1 << face.get3DDataValue())) == 0) continue;
            Direction.Axis axis = face.getAxis();
            boolean positive = face.getAxisDirection() == Direction.AxisDirection.POSITIVE;
            int layer = positive ? N - 1 : 0;
            boolean any = false;
            for (int v = 0; v < N; v++) {
                int row = 0;
                for (int u = 0; u < N; u++) {
                    int idx = outerFaceVoxelIndex(axis, layer, u, v);
                    if (VoxelBitMath.isBitSet(solid, idx)
                        && (holes == null || !VoxelBitMath.isBitSet(holes, idx))) {
                        row |= (1 << u);
                        any = true;
                    }
                }
                rowMasks[v] = row;
            }
            if (!any) continue;
            float planePos = positive ? (1f + HEAT_NORMAL_OFFSET) : -HEAT_NORMAL_OFFSET;
            emitHotStrips(
                axis, planePos, rowMasks, 0, heatFaceWeight(face), 3,
                blockX, blockY, blockZ, origin, baseHeat, blockTauBase, MAX_GRADIENT_HEAT_STRIP, scratch
            );
        }
        return scratch.heatLen == 0 ? EMPTY_FLOAT_ARRAY : Arrays.copyOf(scratch.heatBuf, scratch.heatLen);
    }

    private static float heatFaceWeight(Direction face) {
        return switch (face) {
            case UP -> 1.00f;
            case NORTH, SOUTH -> 0.92f;
            case EAST, WEST -> 0.86f;
            case DOWN -> 0.80f;
        };
    }

    /** 按内壁朝向与离块边缘的腔体深度计算轻度压暗系数（主方向光由原版 {@code shade=true} 提供，避免双重压暗）。 */
    public static float interiorShadeFor(@NotNull Direction face, int planeIdx) {
        float dirShade = switch (face) {
            case UP -> 0.98f;
            case NORTH, SOUTH -> 0.94f;
            case EAST, WEST -> 0.90f;
            case DOWN -> 0.86f;
        };
        int edgeDist = Math.max(0, Math.min(planeIdx, N - planeIdx));
        float depthFactor = 1.0f - (edgeDist / 8.0f) * 0.08f;
        return dirShade * depthFactor;
    }

    // ==================== 16-bit 行位图工具与直写 BakedQuad ====================

    /**
     * 扫描 {@code scanHoles} 中所有面向 {@code face} 紧贴剩余实心的交界面，写入展平的
     * {@code planeRowMasks[(planeIdx << 4) | row]} 并返回非空平面位掩码（bit {@code 0..16}）。
     * 仅对首次命中的平面清零 16 个 int，无命中平面零写入、零堆分配。
     */
    private static int collectFaceInterfacePlanes(
        long[] solid,
        long[] allHoles,
        long[] scanHoles,
        Direction face,
        int[] planeRowMasks
    ) {
        int nonEmptyPlanes = 0;
        int stepX = face.getStepX();
        int stepY = face.getStepY();
        int stepZ = face.getStepZ();
        Direction.Axis axis = face.getAxis();
        boolean positive = face.getAxisDirection() == Direction.AxisDirection.POSITIVE;

        for (int w = 0; w < VoxelBitMath.WORD_COUNT; w++) {
            long bits = scanHoles[w];
            while (bits != 0L) {
                int tz = Long.numberOfTrailingZeros(bits);
                bits &= (bits - 1L);
                int holeIdx = (w << 6) + tz;
                int hx = holeIdx & 15;
                int hy = (holeIdx >>> 4) & 15;
                int hz = (holeIdx >>> 8) & 15;

                int sx = hx - stepX;
                int sy = hy - stepY;
                int sz = hz - stepZ;
                if (!VoxelBitMath.isInside(sx) || !VoxelBitMath.isInside(sy) || !VoxelBitMath.isInside(sz)) continue;
                int solidIdx = VoxelBitMath.index(sx, sy, sz);
                if (!VoxelBitMath.isBitSet(solid, solidIdx) || VoxelBitMath.isBitSet(allHoles, solidIdx)) continue;

                int planeIdx = axis.choose(sx, sy, sz) + (positive ? 1 : 0);
                int planeBit = 1 << planeIdx;
                int planeOff = planeIdx << 4;
                if ((nonEmptyPlanes & planeBit) == 0) {
                    Arrays.fill(planeRowMasks, planeOff, planeOff + N, 0);
                    nonEmptyPlanes |= planeBit;
                }
                int u = axis == Direction.Axis.X ? sz : sx;
                int v = axis == Direction.Axis.Y ? sz : sy;
                planeRowMasks[planeOff + v] |= (1 << u);
            }
        }
        return nonEmptyPlanes;
    }

    /** 16-bit 行位图 8-邻域单步膨胀（写入复用的 {@code dst} 缓冲）。 */
    private static void dilate8BitRows(int[] src, int[] dst, int rows, int fullRowBits) {
        for (int r = 0; r < rows; r++) {
            int band = src[r];
            if (r > 0) band |= src[r - 1];
            if (r + 1 < rows) band |= src[r + 1];
            dst[r] = (band | (band << 1) | (band >>> 1)) & fullRowBits;
        }
    }

    private static void emitSlicedRows(
        BakedQuad template,
        int[] src,
        int stride,
        int cols,
        int rows,
        int[] rowMasks,
        float rMul,
        float gMul,
        float bMul,
        List<BakedQuad> out
    ) {
        float invCols = 1f / cols;
        float invRows = 1f / rows;
        boolean applyTint = rMul < 0.999f || gMul < 0.999f || bMul < 0.999f;

        for (int r = 0; r < rows; r++) {
            int mask;
            while ((mask = rowMasks[r]) != 0) {
                int col = Integer.numberOfTrailingZeros(mask);
                int spanCols = Integer.numberOfTrailingZeros(~(mask >>> col));
                int runBits = ((1 << spanCols) - 1) << col;

                int spanRows = 1;
                while (r + spanRows < rows && (rowMasks[r + spanRows] & runBits) == runBits) {
                    spanRows++;
                }
                for (int dr = 0; dr < spanRows; dr++) {
                    rowMasks[r + dr] &= ~runBits;
                }

                float s0 = col * invCols;
                float t0 = r * invRows;
                float s1 = (col + spanCols) * invCols;
                float t1 = (r + spanRows) * invRows;
                out.add(sliceQuad(template, src, stride, s0, t0, s1, t1, applyTint, rMul, gMul, bMul));
            }
        }
    }

    private static BakedQuad sliceQuad(
        BakedQuad template,
        int[] src,
        int stride,
        float s0, float t0, float s1, float t1,
        boolean applyTint, float rMul, float gMul, float bMul
    ) {
        int[] dst = src.clone();
        for (int corner = 0; corner < 4; corner++) {
            float s = (corner == 1 || corner == 2) ? s1 : s0;
            float t = (corner >= 2) ? t1 : t0;
            float oms = 1f - s;
            float omt = 1f - t;
            float w0 = oms * omt;
            float w1 = s * omt;
            float w2 = s * t;
            float w3 = oms * t;

            int off = corner * stride;
            dst[off] = Float.floatToRawIntBits(weighted4(src, stride, 0, w0, w1, w2, w3));
            dst[off + 1] = Float.floatToRawIntBits(weighted4(src, stride, 1, w0, w1, w2, w3));
            dst[off + 2] = Float.floatToRawIntBits(weighted4(src, stride, 2, w0, w1, w2, w3));
            if (applyTint) {
                int abgr = dst[off + 3];
                int r = clampByte(Math.round((abgr & 0xFF) * rMul));
                int g = clampByte(Math.round(((abgr >>> 8) & 0xFF) * gMul));
                int b = clampByte(Math.round(((abgr >>> 16) & 0xFF) * bMul));
                dst[off + 3] = (abgr & 0xFF000000) | r | (g << 8) | (b << 16);
            }
            dst[off + 4] = Float.floatToRawIntBits(weighted4(src, stride, 4, w0, w1, w2, w3));
            dst[off + 5] = Float.floatToRawIntBits(weighted4(src, stride, 5, w0, w1, w2, w3));
        }
        return new BakedQuad(
            dst, template.getTintIndex(), template.getDirection(), template.getSprite(),
            template.isShade(), template.hasAmbientOcclusion()
        );
    }

    /**
     * 直接按 {@code DefaultVertexFormat.BLOCK} 与 {@link FaceInfo} 绕序构建内壁 {@link BakedQuad}，
     * 复用线程局部 {@code bounds} 缓冲，零 {@code FaceBakery} 中间对象分配。
     */
    private static BakedQuad buildDirectBlockQuad(
        Direction face,
        FaceInfo faceInfo,
        float[] bounds,
        int planeIdx,
        int u, int v, int rw, int rh,
        TextureAtlasSprite sprite,
        int tintIndex,
        int flatAbgr,
        float baseShade,
        float effScorch,
        int tangentClean,
        int packedNormal
    ) {
        Direction.Axis axis = face.getAxis();
        switch (axis) {
            case X -> {
                float px = planeIdx * INV_N;
                bounds[0] = v * INV_N;
                bounds[1] = (v + rh) * INV_N;
                bounds[2] = u * INV_N;
                bounds[3] = (u + rw) * INV_N;
                bounds[4] = px;
                bounds[5] = px;
            }
            case Y -> {
                float py = planeIdx * INV_N;
                bounds[0] = py;
                bounds[1] = py;
                bounds[2] = v * INV_N;
                bounds[3] = (v + rh) * INV_N;
                bounds[4] = u * INV_N;
                bounds[5] = (u + rw) * INV_N;
            }
            default -> {
                float pz = planeIdx * INV_N;
                bounds[0] = v * INV_N;
                bounds[1] = (v + rh) * INV_N;
                bounds[2] = pz;
                bounds[3] = pz;
                bounds[4] = u * INV_N;
                bounds[5] = (u + rw) * INV_N;
            }
        }

        boolean cleanUNeg = (tangentClean & 1) != 0;
        boolean cleanUPos = (tangentClean & 2) != 0;
        boolean cleanVNeg = (tangentClean & 4) != 0;
        boolean cleanVPos = (tangentClean & 8) != 0;

        int[] vertices = new int[4 * BLOCK_VERTEX_STRIDE];
        for (int i = 0; i < 4; i++) {
            FaceInfo.VertexInfo vi = faceInfo.getVertexInfo(i);
            float vx = bounds[vi.xFace];
            float vy = bounds[vi.yFace];
            float vz = bounds[vi.zFace];

            int vertexAbgr = flatAbgr;
            if (tangentClean != 0) {
                float uCoord = axis == Direction.Axis.X ? vz : vx;
                float vCoord = axis == Direction.Axis.Y ? vz : vy;
                float fu = 1f;
                if (cleanUNeg && uCoord < SCORCH_FEATHER_SPAN) {
                    fu = Math.min(fu, smoothstep01(uCoord / SCORCH_FEATHER_SPAN));
                }
                if (cleanUPos && uCoord > 1f - SCORCH_FEATHER_SPAN) {
                    fu = Math.min(fu, smoothstep01((1f - uCoord) / SCORCH_FEATHER_SPAN));
                }
                float fv = 1f;
                if (cleanVNeg && vCoord < SCORCH_FEATHER_SPAN) {
                    fv = Math.min(fv, smoothstep01(vCoord / SCORCH_FEATHER_SPAN));
                }
                if (cleanVPos && vCoord > 1f - SCORCH_FEATHER_SPAN) {
                    fv = Math.min(fv, smoothstep01((1f - vCoord) / SCORCH_FEATHER_SPAN));
                }
                float vScorch = effScorch * fu * fv;
                vertexAbgr = packAbgr(
                    baseShade * (1f - INTERIOR_SCORCH_R * vScorch),
                    baseShade * (1f - INTERIOR_SCORCH_G * vScorch),
                    baseShade * (1f - INTERIOR_SCORCH_B * vScorch)
                );
            }

            float texU;
            float texV;
            switch (face) {
                case UP -> { texU = vx; texV = vz; }
                case DOWN -> { texU = vx; texV = 1f - vz; }
                case NORTH -> { texU = 1f - vx; texV = 1f - vy; }
                case SOUTH -> { texU = vx; texV = 1f - vy; }
                case WEST -> { texU = vz; texV = 1f - vy; }
                default -> { texU = 1f - vz; texV = 1f - vy; } // EAST
            }

            int off = i * BLOCK_VERTEX_STRIDE;
            vertices[off] = Float.floatToRawIntBits(vx);
            vertices[off + 1] = Float.floatToRawIntBits(vy);
            vertices[off + 2] = Float.floatToRawIntBits(vz);
            vertices[off + 3] = vertexAbgr;
            vertices[off + 4] = Float.floatToRawIntBits(sprite.getU(texU * 16.0));
            vertices[off + 5] = Float.floatToRawIntBits(sprite.getV(texV * 16.0));
            vertices[off + 6] = 0;
            vertices[off + 7] = packedNormal;
        }

        return new BakedQuad(vertices, tintIndex, face, sprite, true, true);
    }

    private static int tangentCleanBits(Direction face, int cleanNeighborMask) {
        if (cleanNeighborMask == 0) return 0;
        Direction uNeg, uPos, vNeg, vPos;
        switch (face.getAxis()) {
            case X -> {
                uNeg = Direction.NORTH; uPos = Direction.SOUTH;
                vNeg = Direction.DOWN; vPos = Direction.UP;
            }
            case Y -> {
                uNeg = Direction.WEST; uPos = Direction.EAST;
                vNeg = Direction.NORTH; vPos = Direction.SOUTH;
            }
            default -> {
                uNeg = Direction.WEST; uPos = Direction.EAST;
                vNeg = Direction.DOWN; vPos = Direction.UP;
            }
        }
        int bits = 0;
        if ((cleanNeighborMask & (1 << uNeg.get3DDataValue())) != 0) bits |= 1;
        if ((cleanNeighborMask & (1 << uPos.get3DDataValue())) != 0) bits |= 2;
        if ((cleanNeighborMask & (1 << vNeg.get3DDataValue())) != 0) bits |= 4;
        if ((cleanNeighborMask & (1 << vPos.get3DDataValue())) != 0) bits |= 8;
        return bits;
    }

    private static int featherZoneLimit(int startCell, boolean cleanNeg, boolean cleanPos) {
        int limit = N;
        if (cleanNeg && startCell < SCORCH_FEATHER_VOXELS) {
            limit = Math.min(limit, SCORCH_FEATHER_VOXELS);
        }
        int posBoundary = N - SCORCH_FEATHER_VOXELS;
        if (cleanPos && startCell < posBoundary) {
            limit = Math.min(limit, posBoundary);
        }
        return limit;
    }

    private static float smoothstep01(float t) {
        float c = Math.max(0f, Math.min(1f, t));
        return c * c * (3f - 2f * c);
    }

    private static BakedQuad sliceQuadFeathered(
        BakedQuad template,
        int[] src,
        int stride,
        float s0, float t0, float s1, float t1,
        Direction face,
        float effScorch,
        int tangentClean
    ) {
        Direction.Axis axis = face.getAxis();
        boolean cleanUNeg = (tangentClean & 1) != 0;
        boolean cleanUPos = (tangentClean & 2) != 0;
        boolean cleanVNeg = (tangentClean & 4) != 0;
        boolean cleanVPos = (tangentClean & 8) != 0;

        int[] dst = src.clone();
        for (int corner = 0; corner < 4; corner++) {
            float s = (corner == 1 || corner == 2) ? s1 : s0;
            float t = (corner >= 2) ? t1 : t0;
            float oms = 1f - s;
            float omt = 1f - t;
            float w0 = oms * omt;
            float w1 = s * omt;
            float w2 = s * t;
            float w3 = oms * t;

            float px = weighted4(src, stride, 0, w0, w1, w2, w3);
            float py = weighted4(src, stride, 1, w0, w1, w2, w3);
            float pz = weighted4(src, stride, 2, w0, w1, w2, w3);

            float uCoord = axis == Direction.Axis.X ? pz : px;
            float vCoord = axis == Direction.Axis.Y ? pz : py;
            float fu = 1f;
            if (cleanUNeg && uCoord < SCORCH_FEATHER_SPAN) {
                fu = Math.min(fu, smoothstep01(uCoord / SCORCH_FEATHER_SPAN));
            }
            if (cleanUPos && uCoord > 1f - SCORCH_FEATHER_SPAN) {
                fu = Math.min(fu, smoothstep01((1f - uCoord) / SCORCH_FEATHER_SPAN));
            }
            float fv = 1f;
            if (cleanVNeg && vCoord < SCORCH_FEATHER_SPAN) {
                fv = Math.min(fv, smoothstep01(vCoord / SCORCH_FEATHER_SPAN));
            }
            if (cleanVPos && vCoord > 1f - SCORCH_FEATHER_SPAN) {
                fv = Math.min(fv, smoothstep01((1f - vCoord) / SCORCH_FEATHER_SPAN));
            }
            float vScorch = effScorch * fu * fv;

            int off = corner * stride;
            dst[off] = Float.floatToRawIntBits(px);
            dst[off + 1] = Float.floatToRawIntBits(py);
            dst[off + 2] = Float.floatToRawIntBits(pz);
            int abgr = dst[off + 3];
            int r = clampByte(Math.round((abgr & 0xFF) * (1f - INTERIOR_SCORCH_R * vScorch)));
            int g = clampByte(Math.round(((abgr >>> 8) & 0xFF) * (1f - INTERIOR_SCORCH_G * vScorch)));
            int b = clampByte(Math.round(((abgr >>> 16) & 0xFF) * (1f - INTERIOR_SCORCH_B * vScorch)));
            dst[off + 3] = (abgr & 0xFF000000) | r | (g << 8) | (b << 16);
            dst[off + 4] = Float.floatToRawIntBits(weighted4(src, stride, 4, w0, w1, w2, w3));
            dst[off + 5] = Float.floatToRawIntBits(weighted4(src, stride, 5, w0, w1, w2, w3));
        }
        return new BakedQuad(
            dst, template.getTintIndex(), template.getDirection(), template.getSprite(),
            template.isShade(), template.hasAmbientOcclusion()
        );
    }

    private static void emitHotStrips(
        Direction.Axis axis,
        float planePos,
        int[] rowMasks,
        int baseOffset,
        float faceWeight,
        int edgeDist,
        int blockX,
        int blockY,
        int blockZ,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        int maxStripLen,
        MeshScratch scratch
    ) {
        int cap = Math.max(1, Math.min(N, maxStripLen));
        for (int r = 0; r < N; r++) {
            int mask;
            while ((mask = rowMasks[baseOffset + r]) != 0) {
                int col = Integer.numberOfTrailingZeros(mask);
                int spanCols = Math.min(cap, Integer.numberOfTrailingZeros(~(mask >>> col)));
                int runBits = ((1 << spanCols) - 1) << col;

                int spanRows = 1;
                while (spanRows < cap && r + spanRows < N
                    && (rowMasks[baseOffset + r + spanRows] & runBits) == runBits) {
                    spanRows++;
                }
                for (int dr = 0; dr < spanRows; dr++) {
                    rowMasks[baseOffset + r + dr] &= ~runBits;
                }

                float u0 = col * INV_N;
                float v0 = r * INV_N;
                float u1 = (col + spanCols) * INV_N;
                float v1 = (r + spanRows) * INV_N;
                float uMid = (u0 + u1) * 0.5f;
                float vMid = (v0 + v1) * 0.5f;
                double wx, wy, wz;
                switch (axis) {
                    case X -> { wx = blockX + planePos; wy = blockY + vMid; wz = blockZ + uMid; }
                    case Y -> { wx = blockX + uMid; wy = blockY + planePos; wz = blockZ + vMid; }
                    default -> { wx = blockX + uMid; wy = blockY + vMid; wz = blockZ + planePos; }
                }
                float radialFactor = VoxelCarveMath.radialHeatFactor(origin, wx, wy, wz);
                float t0 = Math.max(0f, Math.min(1f, baseHeat * radialFactor));
                if (t0 <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF) continue;
                float geomFactor = VoxelCarveMath.cavityGeometryFactor(edgeDist, radialFactor);
                float localTau = Math.max(0.25f, blockTauBase * geomFactor);
                float invTau = 1.0f / localTau;
                switch (axis) {
                    case X -> scratch.pushHeatQuad(
                        planePos, v0, u0, planePos, v1, u0, planePos, v1, u1, planePos, v0, u1, faceWeight, t0, invTau
                    );
                    case Y -> scratch.pushHeatQuad(
                        u0, planePos, v0, u0, planePos, v1, u1, planePos, v1, u1, planePos, v0, faceWeight, t0, invTau
                    );
                    case Z -> scratch.pushHeatQuad(
                        u0, v0, planePos, u0, v1, planePos, u1, v1, planePos, u1, v0, planePos, faceWeight, t0, invTau
                    );
                }
            }
        }
    }

    private static int outerFaceVoxelIndex(Direction.Axis axis, int layer, int u, int v) {
        return switch (axis) {
            case X -> VoxelBitMath.index(layer, v, u);
            case Y -> VoxelBitMath.index(u, layer, v);
            case Z -> VoxelBitMath.index(u, v, layer);
        };
    }

    private static int quantizeEdgeCells(float dx, float dy, float dz) {
        float span = Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz)));
        return Math.max(1, Math.min(N, Math.round(span * N)));
    }

    private static int toVoxelCoord(float coord) {
        int c = (int) Math.floor(coord * N);
        return Math.max(0, Math.min(N - 1, c));
    }

    private static float readFloat(int[] data, int offset, int field) {
        return Float.intBitsToFloat(data[offset + field]);
    }

    private static float weighted4(int[] data, int stride, int field, float w0, float w1, float w2, float w3) {
        return w0 * readFloat(data, 0, field)
            + w1 * readFloat(data, stride, field)
            + w2 * readFloat(data, stride * 2, field)
            + w3 * readFloat(data, stride * 3, field);
    }

    private static int packAbgr(float rMul, float gMul, float bMul) {
        int r = clampByte(Math.round(255f * rMul));
        int g = clampByte(Math.round(255f * gMul));
        int b = clampByte(Math.round(255f * bMul));
        return 0xFF000000 | r | (g << 8) | (b << 16);
    }

    private static int clampByte(int v) {
        return Math.max(0, Math.min(255, v));
    }
}

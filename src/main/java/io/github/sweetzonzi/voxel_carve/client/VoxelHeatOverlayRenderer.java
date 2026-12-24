package io.github.sweetzonzi.voxel_carve.client;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.RenderStateShard;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.jetbrains.annotations.NotNull;
import org.joml.Matrix4f;

import java.util.Arrays;

/**
 * 地形微体素红热余温实时叠画渲染器（区块零重烘、视锥剔除、零每帧堆分配与余烟粒子）。
 * <p>
 * 当热能武器、光束或爆炸在客户端重放雕刻原语且 {@code heat > 0.03} 时，本渲染器将新增切面以紧凑原始数组
 * {@code float[]}（每面片 {@value #FLOATS_PER_QUAD} 个 {@code float}）封装为 {@link HotCarvePatch} 加入定长队列，
 * 在 {@link RenderLevelStageEvent.Stage#AFTER_BLOCK_ENTITIES} 阶段经视距与视锥裁剪后，按黑体辐射色温曲线逐帧叠画，
 * 冷却到期自动回收，全程不触发区块网格重烘焙，且每帧热路径不产生临时对象或迭代器分配。
 * <p>
 * <b>线程安全契约：</b>除纯函数 {@link #sampleBlackbodyArgb(float)} 外，其余实例方法与事件回调
 * <b>仅限客户端主线程 / 渲染线程</b>调用。
 */
public final class VoxelHeatOverlayRenderer {

    /** 客户端红热余温渲染器全局单例。 */
    public static final VoxelHeatOverlayRenderer INSTANCE = new VoxelHeatOverlayRenderer();

    /**
     * 紧凑 {@code float[]} 缓冲中单个红热四边形面片占用的浮点数量：
     * {@code [x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3, faceWeight, heatFactor]}，坐标位于方块局部空间（米）。
     */
    public static final int FLOATS_PER_QUAD = 14;

    private static final int MAX_ACTIVE_PATCHES = 320;
    private static final int MAX_SMOKE_WISPS_PER_TICK = 4;
    private static final byte KIND_CARVE = 0;
    private static final byte KIND_PROJECTED = 1;
    private static final byte KIND_SURFACE = 2;
    private static final long DEDUPE_WINDOW_MS = 160L;

    /**
     * 附着于单个方块的一次独立雕刻红热贴片组（紧凑原始字段 + 预构建视锥包围盒，支持逐面片异步冷却）。
     */
    private static final class HotCarvePatch {
        final int blockX;
        final int blockY;
        final int blockZ;
        final AABB bounds;
        final float[] quadData;
        final int quadCount;
        final float initialHeat;
        final long spawnTimeMs;
        final long durationMs;
        final byte kind;
        final int faceMask;

        HotCarvePatch(
            int blockX, int blockY, int blockZ,
            float[] quadData, float initialHeat, long spawnTimeMs, long durationMs,
            byte kind, int faceMask
        ) {
            this.blockX = blockX;
            this.blockY = blockY;
            this.blockZ = blockZ;
            this.bounds = new AABB(blockX, blockY, blockZ, blockX + 1.0, blockY + 1.0, blockZ + 1.0);
            this.quadData = quadData;
            this.quadCount = quadData.length / FLOATS_PER_QUAD;
            this.initialHeat = initialHeat;
            this.spawnTimeMs = spawnTimeMs;
            this.durationMs = durationMs;
            this.kind = kind;
            this.faceMask = faceMask;
        }
    }

    private static final class RenderTypeHolder {
        static final RenderType HEAT_RENDER_TYPE = RenderType.create(
            "voxel_carve_heat_glow",
            DefaultVertexFormat.POSITION_COLOR,
            VertexFormat.Mode.QUADS,
            1536,
            false,
            true,
            RenderType.CompositeState.builder()
                .setShaderState(RenderStateShard.RENDERTYPE_LIGHTNING_SHADER)
                .setWriteMaskState(RenderStateShard.COLOR_WRITE)
                .setTransparencyState(RenderStateShard.LIGHTNING_TRANSPARENCY)
                .setCullState(RenderStateShard.NO_CULL)
                .createCompositeState(false)
        );
    }

    private final HotCarvePatch[] activePatches = new HotCarvePatch[MAX_ACTIVE_PATCHES];
    private int activeCount = 0;

    private VoxelHeatOverlayRenderer() {
    }

    /**
     * 追加一组新的红热冷却面片；超过全局上限（{@code 320} 组）时按 FIFO 淘汰最早条目。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用。
     *
     * @param blockPos    目标方块世界坐标
     * @param quadData    紧凑打包的面片数组（长度须为 {@link #FLOATS_PER_QUAD} 的正整数倍，不足时忽略）
     * @param initialHeat 初始热强度，范围 {@code [0, 1]}（{@code <= 0.03f} 时忽略）
     */
    public void addPatch(@NotNull BlockPos blockPos, float @NotNull [] quadData, float initialHeat) {
        addPatch(blockPos.getX(), blockPos.getY(), blockPos.getZ(), quadData, initialHeat);
    }

    /**
     * 按原始整型方块坐标追加一组新的红热冷却面片（免去 {@link BlockPos} 包装）。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用。
     *
     * @param blockX      目标方块世界 X 坐标
     * @param blockY      目标方块世界 Y 坐标
     * @param blockZ      目标方块世界 Z 坐标
     * @param quadData    紧凑打包的面片数组（长度须为 {@link #FLOATS_PER_QUAD} 的正整数倍）
     * @param initialHeat 初始热强度，范围 {@code [0, 1]}（{@code <= 0.03f} 时忽略）
     */
    public void addPatch(int blockX, int blockY, int blockZ, float @NotNull [] quadData, float initialHeat) {
        addPatchInternal(blockX, blockY, blockZ, quadData, initialHeat, KIND_CARVE, 0);
    }

    /**
     * 追加穿孔邻块暴露面的红热接力贴片（同块同面短窗去重，避免多次加色叠加过曝）。
     */
    public void addProjectedPatch(
        int blockX, int blockY, int blockZ, int faceMask, float @NotNull [] quadData, float initialHeat
    ) {
        addPatchInternal(blockX, blockY, blockZ, quadData, initialHeat, KIND_PROJECTED, faceMask);
    }

    /**
     * 追加崩毁/炸毁空腔暴露面的红热接力贴片（同块同面短窗去重，兼容多材质分桶同时触发）。
     */
    public void addSurfacePatch(
        int blockX, int blockY, int blockZ, int faceMask, float @NotNull [] quadData, float initialHeat
    ) {
        addPatchInternal(blockX, blockY, blockZ, quadData, initialHeat, KIND_SURFACE, faceMask);
    }

    private void addPatchInternal(
        int blockX, int blockY, int blockZ, float[] quadData, float initialHeat, byte kind, int faceMask
    ) {
        if (quadData.length < FLOATS_PER_QUAD || initialHeat <= 0.03f) return;
        float clamped = Math.max(0f, Math.min(1f, initialHeat));
        long now = System.currentTimeMillis();
        long durationMs = 2400L + (long) (clamped * 4600f);

        if (kind != KIND_CARVE && faceMask != 0) {
            for (int i = activeCount - 1; i >= 0; i--) {
                HotCarvePatch existing = activePatches[i];
                if (now - existing.spawnTimeMs > DEDUPE_WINDOW_MS) break;
                if (existing.kind == kind && existing.blockX == blockX && existing.blockY == blockY
                    && existing.blockZ == blockZ && (existing.faceMask & faceMask) == faceMask) {
                    if (clamped > existing.initialHeat) {
                        activePatches[i] = new HotCarvePatch(
                            blockX, blockY, blockZ, quadData, clamped, now, durationMs, kind, existing.faceMask | faceMask
                        );
                    }
                    return;
                }
            }
        }

        if (activeCount >= MAX_ACTIVE_PATCHES) {
            System.arraycopy(activePatches, 1, activePatches, 0, MAX_ACTIVE_PATCHES - 1);
            activeCount = MAX_ACTIVE_PATCHES - 1;
        }
        activePatches[activeCount++] = new HotCarvePatch(
            blockX, blockY, blockZ, quadData, clamped, now, durationMs, kind, faceMask
        );
    }

    /**
     * 移除指定方块关联的全部活跃红热贴片（方块破坏、替换或完全恢复时调用）。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用。
     *
     * @param blockPos 目标方块坐标
     */
    public void removeBlock(@NotNull BlockPos blockPos) {
        removeBlock(blockPos.getX(), blockPos.getY(), blockPos.getZ());
    }

    /**
     * 按原始整型方块坐标移除指定方块关联的全部活跃红热贴片。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用。
     *
     * @param blockX 目标方块世界 X 坐标
     * @param blockY 目标方块世界 Y 坐标
     * @param blockZ 目标方块世界 Z 坐标
     */
    public void removeBlock(int blockX, int blockY, int blockZ) {
        int count = activeCount;
        if (count == 0) return;
        int write = 0;
        for (int read = 0; read < count; read++) {
            HotCarvePatch patch = activePatches[read];
            if (patch.blockX == blockX && patch.blockY == blockY && patch.blockZ == blockZ) {
                continue;
            }
            if (write != read) {
                activePatches[write] = patch;
            }
            write++;
        }
        if (write < count) {
            Arrays.fill(activePatches, write, count, null);
            activeCount = write;
        }
    }

    /**
     * 清空全部活跃红热贴片（客户端世界卸载时调用，仅限客户端主线程）。
     */
    public void clear() {
        if (activeCount > 0) {
            Arrays.fill(activePatches, 0, activeCount, null);
            activeCount = 0;
        }
    }

    /**
     * 返回当前队列中尚未过期的红热贴片组数量（仅限客户端主线程）。
     *
     * @return 活跃贴片组数量，范围 {@code 0..320}
     */
    public int activePatchCount() {
        return activeCount;
    }

    /**
     * 每客户端 tick 清理过期红热贴片，并为高温贴片按每 tick 预算随机生成少量上升余烟粒子。
     * <p>
     * <b>线程安全：</b>仅限客户端主线程调用。
     */
    public void tickCoolingSmoke() {
        int count = activeCount;
        if (count == 0) return;
        Level level = Minecraft.getInstance().level;
        if (level == null) return;
        long now = System.currentTimeMillis();
        RandomSource rand = level.getRandom();
        int wisps = 0;

        int write = 0;
        for (int read = 0; read < count; read++) {
            HotCarvePatch patch = activePatches[read];
            long elapsed = now - patch.spawnTimeMs;
            if (elapsed >= patch.durationMs) {
                continue;
            }
            if (write != read) {
                activePatches[write] = patch;
            }
            write++;

            if (wisps < MAX_SMOKE_WISPS_PER_TICK && patch.quadCount > 0 && rand.nextInt(14) == 0) {
                float elapsedNorm = (float) elapsed / (float) patch.durationMs;
                int off = rand.nextInt(patch.quadCount) * FLOATS_PER_QUAD;
                float[] data = patch.quadData;
                float temp = localQuadTemp(patch.initialHeat, data[off + 13], elapsedNorm);
                if (temp > 0.25f) {
                    double px = patch.blockX + (data[off] + data[off + 6]) * 0.5;
                    double py = patch.blockY + (data[off + 1] + data[off + 7]) * 0.5;
                    double pz = patch.blockZ + (data[off + 2] + data[off + 8]) * 0.5;
                    level.addParticle(
                        ParticleTypes.SMOKE,
                        px, py, pz,
                        (rand.nextDouble() - 0.5) * 0.015,
                        0.025 + rand.nextDouble() * 0.02,
                        (rand.nextDouble() - 0.5) * 0.015
                    );
                    wisps++;
                }
            }
        }
        if (write < count) {
            Arrays.fill(activePatches, write, count, null);
            activeCount = write;
        }
    }

    /**
     * 在 {@link RenderLevelStageEvent.Stage#AFTER_BLOCK_ENTITIES} 阶段以加色混合渲染全部位于视锥内的红热冷却面片
     * （不设额外硬编码距离上限，支持远距离载具炮击与倍镜观察），并顺带压缩清理已过期条目。
     * <p>
     * 相机相对位移在 {@code double} 精度下逐块求差后转为 {@code float}，避免大世界坐标下的浮点抖动，
     * 全程零临时对象与零迭代器分配。
     * <p>
     * <b>调用线程：</b>客户端渲染主线程。
     *
     * @param event NeoForge 世界阶段渲染事件
     */
    @SubscribeEvent
    public void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_BLOCK_ENTITIES) return;
        int count = activeCount;
        if (count == 0) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            clear();
            return;
        }

        long now = System.currentTimeMillis();
        Vec3 cam = event.getCamera().getPosition();
        double camX = cam.x;
        double camY = cam.y;
        double camZ = cam.z;
        Frustum frustum = event.getFrustum();
        Matrix4f matrix = event.getPoseStack().last().pose();

        MultiBufferSource.BufferSource bufferSource = mc.renderBuffers().bufferSource();
        VertexConsumer consumer = null;

        int write = 0;
        for (int read = 0; read < count; read++) {
            HotCarvePatch patch = activePatches[read];
            long elapsed = now - patch.spawnTimeMs;
            if (elapsed >= patch.durationMs) {
                continue;
            }
            if (write != read) {
                activePatches[write] = patch;
            }
            write++;

            if (!frustum.isVisible(patch.bounds)) continue;

            float elapsedNorm = (float) elapsed / (float) patch.durationMs;
            float ox = (float) (patch.blockX - camX);
            float oy = (float) (patch.blockY - camY);
            float oz = (float) (patch.blockZ - camZ);

            float[] data = patch.quadData;
            int limit = patch.quadCount * FLOATS_PER_QUAD;
            for (int off = 0; off < limit; off += FLOATS_PER_QUAD) {
                float temp = localQuadTemp(patch.initialHeat, data[off + 13], elapsedNorm);
                if (temp <= 0.005f) continue;
                int argb = sampleBlackbodyArgb(temp);
                int baseA = (argb >>> 24) & 0xFF;
                if (baseA <= 2) continue;

                if (consumer == null) {
                    consumer = bufferSource.getBuffer(RenderTypeHolder.HEAT_RENDER_TYPE);
                }

                int baseR = (argb >>> 16) & 0xFF;
                int baseG = (argb >>> 8) & 0xFF;
                int baseB = argb & 0xFF;
                float fw = data[off + 12];
                if (fw < 0f) fw = 0f;
                else if (fw > 1f) fw = 1f;
                int r = (int) (baseR * fw);
                int g = (int) (baseG * fw);
                int b = (int) (baseB * fw);
                consumer.addVertex(matrix, ox + data[off],     oy + data[off + 1],  oz + data[off + 2]).setColor(r, g, b, baseA);
                consumer.addVertex(matrix, ox + data[off + 3], oy + data[off + 4],  oz + data[off + 5]).setColor(r, g, b, baseA);
                consumer.addVertex(matrix, ox + data[off + 6], oy + data[off + 7],  oz + data[off + 8]).setColor(r, g, b, baseA);
                consumer.addVertex(matrix, ox + data[off + 9], oy + data[off + 10], oz + data[off + 11]).setColor(r, g, b, baseA);
            }
        }

        if (write < count) {
            Arrays.fill(activePatches, write, count, null);
            activeCount = write;
        }
        if (consumer != null) {
            bufferSource.endBatch(RenderTypeHolder.HEAT_RENDER_TYPE);
        }
    }

    /**
     * 计算单个红热面片在归一化流逝时间 {@code elapsedNorm} 处的局部瞬时温度（纯函数、零分配）。
     * <p>
     * 局部冷却寿命随 {@code heatFactor} 缩放，低热度外缘面片先熄灭，高热度坑芯面片后熄灭，
     * 呈现由外向内收缩的异步冷却前沿。
     *
     * @param initialHeat 贴片组基础初始热强度（{@code [0, 1]}）
     * @param heatFactor  面片局部热度系数（通常来自 {@link io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath#radialHeatFactor}）
     * @param elapsedNorm 相对于整组最长寿命的归一化时间（{@code [0, 1]}）
     * @return 面片当前瞬时温度（{@code [0, 1]}；冷却完成后返回 {@code 0f}）
     */
    public static float localQuadTemp(float initialHeat, float heatFactor, float elapsedNorm) {
        if (initialHeat <= 0f || elapsedNorm >= 1.0f) return 0f;
        float hf = Math.max(0.15f, Math.min(1.25f, heatFactor));
        float localScale = Math.min(1.0f, 0.36f + 0.64f * hf);
        float localProgress = Math.max(0f, elapsedNorm) / localScale;
        if (localProgress >= 1.0f) return 0f;
        float frac = 1.0f - localProgress;
        return Math.min(1.0f, initialHeat * hf * frac * (float) Math.sqrt(frac));
    }

    /**
     * 黑体辐射冷却色温曲线采样（纯函数、零堆分配、任意线程安全）：
     * 随温度 {@code temp} 从 {@code 1.0} 降至 {@code 0.0} 依次呈现炽白黄 → 亮橙 → 炽红 → 暗余烬 → 熄灭。
     *
     * @param temp 归一化热温度，范围 {@code [0, 1]}（越界值自动钳位）
     * @return 打包为 {@code 0xAARRGGBB} 的 32 位颜色值（熄灭时返回 {@code 0}）
     */
    public static int sampleBlackbodyArgb(float temp) {
        float t = Math.max(0f, Math.min(1f, temp));
        if (t <= 0.005f) return 0;
        float r, g, b, a;
        if (t >= 0.72f) {
            float k = (t - 0.72f) / 0.28f;
            r = 1.0f;
            g = 0.68f + 0.30f * k;
            b = 0.16f + 0.64f * k;
            a = 0.94f;
        } else if (t >= 0.36f) {
            float k = (t - 0.36f) / 0.36f;
            r = 1.0f;
            g = 0.18f + 0.50f * k;
            b = 0.01f + 0.15f * k;
            a = 0.72f + 0.22f * k;
        } else if (t >= 0.10f) {
            float k = (t - 0.10f) / 0.26f;
            r = 0.42f + 0.58f * k;
            g = 0.02f + 0.16f * k;
            b = 0.01f * k;
            a = 0.34f + 0.38f * k;
        } else {
            float k = t / 0.10f;
            r = 0.42f * k;
            g = 0.02f * k;
            b = 0f;
            a = 0.34f * k;
        }
        int ai = Math.round(a * 255f) & 0xFF;
        int ri = Math.round(r * 255f) & 0xFF;
        int gi = Math.round(g * 255f) & 0xFF;
        int bi = Math.round(b * 255f) & 0xFF;
        return (ai << 24) | (ri << 16) | (gi << 8) | bi;
    }
}

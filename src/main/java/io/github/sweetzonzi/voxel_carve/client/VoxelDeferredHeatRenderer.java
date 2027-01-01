package io.github.sweetzonzi.voxel_carve.client;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import io.github.sweetzonzi.voxel_carve.api.VoxelSpaceProvider;
import io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings;
import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import io.github.sweetzonzi.voxel_carve.core.VoxelSpaceRegistry;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.client.event.RenderLevelStageEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Quaternionf;
import org.joml.Vector4f;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;

/**
 * 屏幕空间深度反投影延迟红热渲染器（OpenGL 3.3 Core，零 CPU 抽面、支持 16384 并发红热块、兼容 Sodium 与 Iris）。
 * <p>
 * 渲染管线分两条路径自动适配：
 * <ul>
 *     <li><b>原版 / 仅 Sodium（无 Iris 光影包）：</b>在 {@link RenderLevelStageEvent.Stage#AFTER_CUTOUT_BLOCKS}
 *         阶段（固态与镂空地形刚绘制完毕、实体与水体尚未绘制）拷贝纯地形深度至 {@code GL_R32F}，
 *         随即以一次全屏三角形 pass 反投影世界坐标并查稀疏 GPU 热力哈希表，直接叠画至主渲染目标。
 *         天然避免误涂机娘/载具/玩家实体，且水下红热完好、水面与烟雾自然盖在红热之上；</li>
 *     <li><b>Iris 光影包启用：</b>在 {@code AFTER_CUTOUT_BLOCKS} 抓取纯地形深度 {@code terrainDepth}，
 *         在 {@code LevelRenderer.renderLevel} 调用 {@code RenderType.translucent()} 之前
 *         （Iris 批量实体与实心手部已全部刷新至主深度缓冲、水体尚未绘制）抓取不透明深度 {@code opaqueDepth}，
 *         随后在 {@code LevelRenderer.renderLevel} 返回前（Iris {@code FinalPass} 写回主目标后）执行全屏延迟红热 pass：
 *         以 {@code opaqueDepth < terrainDepth} 剔除前景实体/手部遮挡，以 {@code finalDepth < terrainDepth}
 *         柔和衰减水下红热，全程不侵入光影包 GBuffer。</li>
 * </ul>
 * <p>
 * 若目标显卡或驱动不支持 OpenGL 3.3 整数纹理/着色器编译，本渲染器将记录一次警告并自动回退至传统
 * {@link VoxelHeatOverlayRenderer}，保证绝不崩溃。
 * <p>
 * <b>线程安全契约：</b>所有方法仅限客户端主线程 / 渲染线程调用。
 */
public final class VoxelDeferredHeatRenderer {

    /** 延迟红热渲染器全局单例。 */
    public static final VoxelDeferredHeatRenderer INSTANCE = new VoxelDeferredHeatRenderer();

    private static final ResourceLocation VERT_LOC =
        new ResourceLocation(VoxelCarve.MOD_ID, "shaders/heat/fullscreen.vsh");
    private static final ResourceLocation DEPTH_COPY_FRAG_LOC =
        new ResourceLocation(VoxelCarve.MOD_ID, "shaders/heat/depth_copy.fsh");
    private static final ResourceLocation DEFERRED_HEAT_FRAG_LOC =
        new ResourceLocation(VoxelCarve.MOD_ID, "shaders/heat/deferred_heat.fsh");

    private static final int MAX_SMOKE_WISPS_PER_TICK = 4;
    private static final int MAX_LIVE_CHECKS_PER_TICK = 192;

    private final VoxelHeatFieldStore store = new VoxelHeatFieldStore();
    private final BlockPos.MutableBlockPos liveCheckPos = new BlockPos.MutableBlockPos();
    private int liveCheckCursor = 0;

    // OpenGL 资源句柄（懒初始化）
    private boolean initialized = false;
    private boolean failed = false;
    private int vao = 0;
    private int depthCopyProgram = 0;
    private int heatProgram = 0;
    private int depthSamplerObj = 0;

    private int depthWidth = 0;
    private int depthHeight = 0;
    private int terrainDepthFbo = 0;
    private int terrainDepthTex = 0;
    private int opaqueDepthFbo = 0;
    private int opaqueDepthTex = 0;
    private int finalDepthFbo = 0;
    private int finalDepthTex = 0;

    private int hashTex = 0;
    private int metaTex = 0;
    private int maskTex = 0;

    // 预分配上传缓冲与可复用 GL 状态快照，零渲染帧堆分配
    private final GlState glState = new GlState();
    private final FloatBuffer matrixBuf = BufferUtils.createFloatBuffer(16);
    private final IntBuffer hashUploadBuf = BufferUtils.createIntBuffer(VoxelHeatFieldStore.HASH_SIZE);
    private final IntBuffer metaRowUploadBuf = BufferUtils.createIntBuffer(
        VoxelHeatFieldStore.META_ENTRIES_PER_ROW * VoxelHeatFieldStore.META_INTS_PER_ENTRY
    );
    private final IntBuffer maskSlotUploadBuf = BufferUtils.createIntBuffer(VoxelHeatFieldStore.MASK_INTS_PER_SLOT);

    // 缓存 uniform location
    private int locCopyDepthSampler = -1;
    private int locTerrainDepth = -1;
    private int locOpaqueDepth = -1;
    private int locFinalDepth = -1;
    private int locHashTex = -1;
    private int locMetaTex = -1;
    private int locMaskTex = -1;
    private int locInvViewProj = -1;
    private int locInvScreenSize = -1;
    private int locCamBlock = -1;
    private int locCamFrac = -1;
    private int locBoundsMin = -1;
    private int locBoundsMax = -1;
    private int locNowSec = -1;
    private int locFogStart = -1;
    private int locFogEnd = -1;
    private int locCheckOpaque = -1;
    private int locCheckFinal = -1;
    private int locTargetSpaceSlot = -1;
    private int locSpaceScale = -1;

    // 帧级与多空间延迟绘制复用的零 GC 临时对象
    private final Matrix4f capturedView = new Matrix4f();
    private final Matrix4f capturedProj = new Matrix4f();
    private final Matrix4f viewProjMat = new Matrix4f();
    private final Matrix4f worldInvViewProj = new Matrix4f();
    private final Matrix4f spaceInvViewProj = new Matrix4f();
    private final Matrix4f linearW2LMat = new Matrix4f();
    private final Quaternionf scratchInvQuat = new Quaternionf();
    private final Vector4f scratchClip = new Vector4f();
    private final VoxelSpaceProvider.RenderPose scratchPose = new VoxelSpaceProvider.RenderPose();
    private final VoxelSpaceProvider.RenderPose[] capturedSpacePoses =
        new VoxelSpaceProvider.RenderPose[VoxelHeatFieldStore.MAX_SPACES];
    private final boolean[] capturedSpaceValid = new boolean[VoxelHeatFieldStore.MAX_SPACES];
    private final int[] scissorRect = new int[4];
    private double capturedCamX, capturedCamY, capturedCamZ;
    private boolean irisTerrainCaptured = false;
    private boolean irisOpaqueCaptured = false;

    private VoxelDeferredHeatRenderer() {
        for (int s = 1; s < VoxelHeatFieldStore.MAX_SPACES; s++) {
            capturedSpacePoses[s] = new VoxelSpaceProvider.RenderPose();
        }
    }

    /** 当前是否应走延迟红热路径（受配置开关与硬件可用性双控）。 */
    public boolean isEnabled() {
        return !failed && VoxelDamageSettings.useDeferredHeatShader();
    }

    /** 暴露底层纯 Java 热力存储（用于单测与诊断）。 */
    public @NotNull VoxelHeatFieldStore store() {
        return store;
    }

    public int activeBlockCount() {
        return store.activeBlockCount();
    }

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
        store.addCarveHeat(bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, radialExtent);
    }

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
        store.addCarveHeat(
            bx, by, bz, solid, allHoles, delta, origin, baseHeat, blockTauBase, radialExtent,
            spaceProvider, spaceKey, spaceTransform
        );
    }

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
        store.addProjectedHeat(
            nbX, nbY, nbZ, neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor,
            origin, baseHeat, blockTauBase, radialExtent
        );
    }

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
        store.addProjectedHeat(
            nbX, nbY, nbZ, neighborSolid, neighborHoles, sourceDelta, sourceToNeighbor,
            origin, baseHeat, blockTauBase, radialExtent, spaceProvider, spaceKey, spaceTransform
        );
    }

    public void addSurfaceHeat(
        int bx, int by, int bz,
        int faceMask,
        @Nullable Vec3 origin,
        float baseHeat,
        float blockTauBase,
        float radialExtent
    ) {
        store.addSurfaceHeat(bx, by, bz, faceMask, origin, baseHeat, blockTauBase, radialExtent);
    }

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
        store.addSurfaceHeat(
            bx, by, bz, faceMask, origin, baseHeat, blockTauBase, radialExtent,
            spaceProvider, spaceKey, spaceTransform
        );
    }

    public void pruneBlock(int bx, int by, int bz, long @NotNull [] mergedHoles) {
        store.pruneBlock(bx, by, bz, mergedHoles);
    }

    public void removeBlock(int bx, int by, int bz) {
        store.removeBlock(bx, by, bz);
    }

    public void removeBlock(@NotNull BlockPos pos) {
        store.removeBlock(pos.getX(), pos.getY(), pos.getZ());
    }

    public void removeChunk(int chunkX, int chunkZ) {
        store.removeChunk(chunkX, chunkZ);
    }

    public void clear() {
        store.clear();
        Arrays.fill(capturedSpaceValid, false);
        irisTerrainCaptured = false;
        irisOpaqueCaptured = false;
        liveCheckCursor = 0;
    }

    /**
     * 每客户端 tick 清理已冷却过期条目、分摊抽检方块存活状态，并生成少量高温余烟粒子。
     */
    public void tickCoolingSmoke() {
        if (store.activeBlockCount() == 0) return;
        Level level = Minecraft.getInstance().level;
        if (level == null) {
            clear();
            return;
        }
        long now = System.currentTimeMillis();
        int count = store.purgeExpired(now);
        if (count == 0) return;

        // 分摊抽检（每 tick 至多 192 块），避免万级红热块在主线程高频查询 getBlockState
        int checks = Math.min(count, MAX_LIVE_CHECKS_PER_TICK);
        for (int c = 0; c < checks && count > 0; c++) {
            if (liveCheckCursor >= count) liveCheckCursor = 0;
            int bx = store.entryBlockX(liveCheckCursor);
            int by = store.entryBlockY(liveCheckCursor);
            int bz = store.entryBlockZ(liveCheckCursor);
            liveCheckPos.set(bx, by, bz);
            BlockState liveState = level.getBlockState(liveCheckPos);
            if (liveState.isAir() || VoxelSolidMaskCache.getSolidCount(liveState) <= 0) {
                store.removeBlock(bx, by, bz);
                count = store.activeBlockCount();
            } else {
                liveCheckCursor++;
            }
        }
        if (count == 0) return;

        // 高温余烟粒子（固定常数预算，不随活跃块数膨胀）
        RandomSource rand = level.getRandom();
        int wisps = 0;
        int samples = Math.min(count, 24);
        for (int s = 0; s < samples && wisps < MAX_SMOKE_WISPS_PER_TICK; s++) {
            if (rand.nextInt(5) != 0) continue;
            int idx = rand.nextInt(count);
            float temp = store.representativeTempAt(idx, now);
            if (temp > 0.24f) {
                double px = store.entryBlockX(idx) + 0.15 + rand.nextDouble() * 0.70;
                double py = store.entryBlockY(idx) + 0.20 + rand.nextDouble() * 0.75;
                double pz = store.entryBlockZ(idx) + 0.15 + rand.nextDouble() * 0.70;
                int spaceSlot = store.entrySpaceSlot(idx);
                if (spaceSlot != 0) {
                    VoxelSpaceProvider provider = store.spaceProvider(spaceSlot);
                    VoxelSpaceProvider.ChunkTransform transform = store.spaceTransform(spaceSlot);
                    if (provider == null || transform == null
                        || !VoxelSpaceRegistry.fillRenderPoseSafe(provider, transform, level, 1.0f, scratchPose)) {
                        continue;
                    }
                    Vec3 worldSmoke = scratchPose.transformPoint(px, py, pz);
                    px = worldSmoke.x;
                    py = worldSmoke.y;
                    pz = worldSmoke.z;
                }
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

    /** 资源包重载（F3+T）时释放旧着色器程序，下帧重新编译以支持热重载调试。 */
    public void reloadShaders() {
        RenderSystem.recordRenderCall(() -> {
            if (depthCopyProgram != 0) {
                GL20.glDeleteProgram(depthCopyProgram);
                depthCopyProgram = 0;
            }
            if (heatProgram != 0) {
                GL20.glDeleteProgram(heatProgram);
                heatProgram = 0;
            }
            if (initialized && !failed) {
                try {
                    String vertSrc = readShaderResource(VERT_LOC);
                    String copyFragSrc = readShaderResource(DEPTH_COPY_FRAG_LOC);
                    String heatFragSrc = readShaderResource(DEFERRED_HEAT_FRAG_LOC);
                    depthCopyProgram = compileProgram("depth_copy", vertSrc, copyFragSrc);
                    heatProgram = compileProgram("deferred_heat", vertSrc, heatFragSrc);
                    cacheUniformLocations();
                    VoxelCarve.LOGGER.info("VoxelCarve deferred heat shaders reloaded");
                } catch (RuntimeException | IOException e) {
                    failRenderer("Failed to reload deferred heat shaders", e);
                }
            } else if (failed) {
                initialized = false;
                failed = false;
            }
        });
    }

    @SubscribeEvent
    public void onRenderLevelStage(RenderLevelStageEvent event) {
        if (!isEnabled() || VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0.001f) return;
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) return;
        if (IrisCompat.isRenderingShadowPass()) return;

        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            clear();
            return;
        }
        if (store.activeBlockCount() == 0) {
            irisTerrainCaptured = false;
            irisOpaqueCaptured = false;
            return;
        }

        irisTerrainCaptured = false;
        irisOpaqueCaptured = false;
        if (!ensureInitialized()) return;

        RenderTarget mainTarget = mc.getMainRenderTarget();
        int depthTexId = mainTarget.getDepthTextureId();
        if (depthTexId <= 0 || mainTarget.width <= 0 || mainTarget.height <= 0) return;

        Camera camera = event.getCamera();
        Vec3 camPos = camera.getPosition();
        float partialTick = event.getPartialTick();
        Matrix4f viewMatrix = event.getPoseStack().last().pose();
        if (IrisCompat.isShaderPackInUse()) {
            // Iris / Oculus 模式：在固态/镂空地形刚画完时仅拷贝纯地形深度并同步快照活跃子空间位姿，确保与地形深度同帧同姿态
            capturedView.set(viewMatrix);
            capturedProj.set(event.getProjectionMatrix());
            capturedCamX = camPos.x;
            capturedCamY = camPos.y;
            capturedCamZ = camPos.z;
            Arrays.fill(capturedSpaceValid, false);
            if (store.activeMovingSpaceCount() > 0) {
                for (int s = 1; s < VoxelHeatFieldStore.MAX_SPACES; s++) {
                    if (store.spaceBlockCount(s) <= 0) continue;
                    VoxelSpaceProvider provider = store.spaceProvider(s);
                    VoxelSpaceProvider.ChunkTransform transform = store.spaceTransform(s);
                    if (provider != null && transform != null
                        && VoxelSpaceRegistry.fillRenderPoseSafe(provider, transform, mc.level, partialTick, capturedSpacePoses[s])) {
                        capturedSpaceValid[s] = true;
                    }
                }
            }
            glState.capture();
            try {
                ensureDepthTargets(mainTarget.width, mainTarget.height);
                copyDepthToR32F(depthTexId, terrainDepthFbo, depthWidth, depthHeight);
                irisTerrainCaptured = true;
            } finally {
                glState.restore();
            }
        } else {
            // 非光影模式：直接在 AFTER_CUTOUT_BLOCKS 一遍出图（实体/水/粒子尚未绘制）
            renderNonIrisPass(mc.level, mainTarget, viewMatrix, event.getProjectionMatrix(), camPos, partialTick);
        }
    }

    /**
     * 由客户端 Mixin {@code LevelRendererHeatMixin} 在 {@code RenderType.translucent()} 绘制前调用；
     * 此时 Iris 的批量实体（{@code FullyBufferedMultiBufferSource}）与实心手部已全部刷新至主深度缓冲，
     * 而水体/玻璃尚未绘制，用于准确抓取不透明遮挡深度 {@code opaqueDepth}。
     */
    public void onBeforeTranslucentLayer() {
        if (!irisTerrainCaptured || irisOpaqueCaptured) return;
        if (!isEnabled() || store.activeBlockCount() == 0 || IrisCompat.isRenderingShadowPass()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        RenderTarget mainTarget = mc.getMainRenderTarget();
        int depthTexId = mainTarget.getDepthTextureId();
        if (depthTexId <= 0 || mainTarget.width != depthWidth || mainTarget.height != depthHeight) return;
        glState.capture();
        try {
            copyDepthToR32F(depthTexId, opaqueDepthFbo, depthWidth, depthHeight);
            irisOpaqueCaptured = true;
        } finally {
            glState.restore();
        }
    }

    /**
     * 由客户端 Mixin {@code LevelRendererHeatMixin} 在
     * {@code LevelRenderer.renderLevel} 返回前调用；仅当 Iris 光影开启且本帧已抓取地形深度时执行延迟合成。
     */
    public void onRenderLevelReturn() {
        if (!irisTerrainCaptured) return;
        boolean hadOpaque = irisOpaqueCaptured;
        irisTerrainCaptured = false;
        irisOpaqueCaptured = false;

        if (!isEnabled() || store.activeBlockCount() == 0 || IrisCompat.isRenderingShadowPass()) return;
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) return;
        RenderTarget mainTarget = mc.getMainRenderTarget();
        int finalDepthId = mainTarget.getDepthTextureId();
        if (mainTarget.width != depthWidth || mainTarget.height != depthHeight) return;

        long nowMs = System.currentTimeMillis();
        if (store.purgeExpired(nowMs) == 0) return;

        glState.capture();
        try {
            boolean hasFinal = finalDepthId > 0;
            if (hasFinal) {
                copyDepthToR32F(finalDepthId, finalDepthFbo, depthWidth, depthHeight);
            }
            uploadDirtyStoreData();
            computeViewProjAndInverse(capturedView, capturedProj);

            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, mainTarget.frameBufferId);
            GL11.glViewport(0, 0, mainTarget.width, mainTarget.height);
            drawAllSpacePasses(
                mc.level, nowMs, capturedCamX, capturedCamY, capturedCamZ,
                hadOpaque, hasFinal,
                // Iris FinalPass 后已做完光影雾，使用温和远距衰减避免超远穿雾
                64.0f, 224.0f,
                true, 0f
            );
        } catch (RuntimeException e) {
            failRenderer("Deferred heat Iris pass failed", e);
        } finally {
            Arrays.fill(capturedSpaceValid, false);
            glState.restore();
        }
    }

    private void renderNonIrisPass(
        Level level, RenderTarget mainTarget, Matrix4f view, Matrix4f proj, Vec3 camPos, float partialTick
    ) {
        long nowMs = System.currentTimeMillis();
        if (store.purgeExpired(nowMs) == 0) return;

        int depthTexId = mainTarget.getDepthTextureId();
        if (depthTexId <= 0) return;

        glState.capture();
        try {
            ensureDepthTargets(mainTarget.width, mainTarget.height);
            copyDepthToR32F(depthTexId, terrainDepthFbo, depthWidth, depthHeight);
            uploadDirtyStoreData();
            computeViewProjAndInverse(view, proj);

            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, mainTarget.frameBufferId);
            GL11.glViewport(0, 0, mainTarget.width, mainTarget.height);
            float fogStart = RenderSystem.getShaderFogStart();
            float fogEnd = RenderSystem.getShaderFogEnd();
            drawAllSpacePasses(
                level, nowMs, camPos.x, camPos.y, camPos.z,
                false, false, fogStart, fogEnd,
                false, partialTick
            );
        } catch (RuntimeException e) {
            failRenderer("Deferred heat non-Iris pass failed", e);
        } finally {
            glState.restore();
        }
    }

    private void drawAllSpacePasses(
        Level level,
        long nowMs,
        double camX, double camY, double camZ,
        boolean checkOpaque,
        boolean checkFinal,
        float fogStart,
        float fogEnd,
        boolean useCapturedPoses,
        float partialTick
    ) {
        store.ensureAllDirtySpaceBounds();
        beginHeatPasses(nowMs, checkOpaque, checkFinal, fogStart, fogEnd);

        // 1) 槽 0：固定世界地形
        if (store.spaceBlockCount(0) > 0) {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
            drawSingleSpacePass(
                worldInvViewProj,
                camX, camY, camZ,
                store.spaceBoundsMinX(0), store.spaceBoundsMinY(0), store.spaceBoundsMinZ(0),
                store.spaceBoundsMaxX(0), store.spaceBoundsMaxY(0), store.spaceBoundsMaxZ(0),
                0, 1.0f, 1.0f, 1.0f
            );
        }

        // 2) 槽 1..31：处于活跃红热状态的移动子空间（复用同一张深度与热力纹理，按局部反投影绘制）
        if (store.activeMovingSpaceCount() > 0) {
            for (int s = 1; s < VoxelHeatFieldStore.MAX_SPACES; s++) {
                if (store.spaceBlockCount(s) <= 0) continue;
                VoxelSpaceProvider.RenderPose pose;
                if (useCapturedPoses) {
                    if (!capturedSpaceValid[s]) continue;
                    pose = capturedSpacePoses[s];
                } else {
                    VoxelSpaceProvider provider = store.spaceProvider(s);
                    VoxelSpaceProvider.ChunkTransform transform = store.spaceTransform(s);
                    if (provider == null || transform == null
                        || !VoxelSpaceRegistry.fillRenderPoseSafe(provider, transform, level, partialTick, scratchPose)) {
                        continue;
                    }
                    pose = scratchPose;
                }

                // CPU double 精度计算局部相机坐标：camLocal = localPivot + (R^-1 * (camWorld - worldPos)) / scale
                double dx = camX - pose.worldPosX;
                double dy = camY - pose.worldPosY;
                double dz = camZ - pose.worldPosZ;
                double qx = -pose.rotX;
                double qy = -pose.rotY;
                double qz = -pose.rotZ;
                double qw = pose.rotW;
                double tx = 2.0 * (qy * dz - qz * dy);
                double ty = 2.0 * (qz * dx - qx * dz);
                double tz = 2.0 * (qx * dy - qy * dx);
                double rx = dx + qw * tx + (qy * tz - qz * ty);
                double ry = dy + qw * ty + (qz * tx - qx * tz);
                double rz = dz + qw * tz + (qx * ty - qy * tx);
                double camLx = pose.localPivotX + rx / pose.scaleX;
                double camLy = pose.localPivotY + ry / pose.scaleY;
                double camLz = pose.localPivotZ + rz / pose.scaleZ;
                if (!Double.isFinite(camLx) || !Double.isFinite(camLy) || !Double.isFinite(camLz)
                    || Math.abs(camLx) > 1.0e9 || Math.abs(camLy) > 1.0e9 || Math.abs(camLz) > 1.0e9) {
                    continue;
                }

                int minX = store.spaceBoundsMinX(s);
                int minY = store.spaceBoundsMinY(s);
                int minZ = store.spaceBoundsMinZ(s);
                int maxX = store.spaceBoundsMaxX(s);
                int maxY = store.spaceBoundsMaxY(s);
                int maxZ = store.spaceBoundsMaxZ(s);

                int scissorState = computeSubspaceScissor(
                    pose, camX, camY, camZ, minX, minY, minZ, maxX, maxY, maxZ, scissorRect
                );
                if (scissorState < 0) {
                    // 整块活跃热区位于视锥之外，0 GPU 开销跳过
                    continue;
                }
                if (scissorState > 0) {
                    GL11.glEnable(GL11.GL_SCISSOR_TEST);
                    GL11.glScissor(scissorRect[0], scissorRect[1], scissorRect[2], scissorRect[3]);
                } else {
                    // 跨越近平面时显式关闭 Scissor 回退全屏，避免沿用上一子空间裁剪框
                    GL11.glDisable(GL11.GL_SCISSOR_TEST);
                }

                // 严格按 S^-1 * R^T 顺序构造世界→局部线性矩阵，兼容非均匀缩放
                scratchInvQuat.set((float) qx, (float) qy, (float) qz, (float) qw);
                linearW2LMat.scaling(
                    (float) (1.0 / pose.scaleX),
                    (float) (1.0 / pose.scaleY),
                    (float) (1.0 / pose.scaleZ)
                ).rotate(scratchInvQuat);
                linearW2LMat.mul(worldInvViewProj, spaceInvViewProj);

                drawSingleSpacePass(
                    spaceInvViewProj,
                    camLx, camLy, camLz,
                    minX, minY, minZ, maxX, maxY, maxZ,
                    s, (float) pose.scaleX, (float) pose.scaleY, (float) pose.scaleZ
                );
            }
        }
    }

    private void beginHeatPasses(
        long nowMs,
        boolean checkOpaque,
        boolean checkFinal,
        float fogStart,
        float fogEnd
    ) {
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(false);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glColorMask(true, true, true, false);
        GL11.glEnable(GL11.GL_BLEND);
        GL14.glBlendFuncSeparate(
            GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA,
            GL11.GL_ZERO, GL11.GL_ONE
        );
        GL20.glBlendEquationSeparate(GL14.GL_FUNC_ADD, GL14.GL_FUNC_ADD);

        GL20.glUseProgram(heatProgram);

        bindTexture2D(0, terrainDepthTex);
        bindTexture2D(1, checkOpaque ? opaqueDepthTex : terrainDepthTex);
        bindTexture2D(2, checkFinal ? finalDepthTex : terrainDepthTex);
        bindTexture2D(3, hashTex);
        bindTexture2D(4, metaTex);
        bindTexture2D(5, maskTex);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);

        set1i(locTerrainDepth, 0);
        set1i(locOpaqueDepth, 1);
        set1i(locFinalDepth, 2);
        set1i(locHashTex, 3);
        set1i(locMetaTex, 4);
        set1i(locMaskTex, 5);

        if (locInvScreenSize >= 0) {
            GL20.glUniform2f(locInvScreenSize, 1.0f / depthWidth, 1.0f / depthHeight);
        }
        if (locNowSec >= 0) {
            GL20.glUniform1f(locNowSec, store.currentTimeSeconds(nowMs));
        }
        if (locFogStart >= 0) {
            GL20.glUniform1f(locFogStart, fogStart);
        }
        if (locFogEnd >= 0) {
            GL20.glUniform1f(locFogEnd, fogEnd);
        }
        set1i(locCheckOpaque, checkOpaque ? 1 : 0);
        set1i(locCheckFinal, checkFinal ? 1 : 0);

        GL30.glBindVertexArray(vao);
    }

    private void drawSingleSpacePass(
        Matrix4f invVp,
        double camX, double camY, double camZ,
        int minX, int minY, int minZ,
        int maxX, int maxY, int maxZ,
        int spaceSlot,
        float scaleX, float scaleY, float scaleZ
    ) {
        if (locInvViewProj >= 0) {
            matrixBuf.clear();
            invVp.get(matrixBuf);
            GL20.glUniformMatrix4fv(locInvViewProj, false, matrixBuf);
        }
        int camBx = (int) Math.floor(camX);
        int camBy = (int) Math.floor(camY);
        int camBz = (int) Math.floor(camZ);
        if (locCamBlock >= 0) {
            GL20.glUniform3i(locCamBlock, camBx, camBy, camBz);
        }
        if (locCamFrac >= 0) {
            GL20.glUniform3f(locCamFrac, (float) (camX - camBx), (float) (camY - camBy), (float) (camZ - camBz));
        }
        if (locBoundsMin >= 0) {
            GL20.glUniform3i(locBoundsMin, minX, minY, minZ);
        }
        if (locBoundsMax >= 0) {
            GL20.glUniform3i(locBoundsMax, maxX, maxY, maxZ);
        }
        set1i(locTargetSpaceSlot, spaceSlot);
        if (locSpaceScale >= 0) {
            GL20.glUniform3f(locSpaceScale, scaleX, scaleY, scaleZ);
        }
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
    }

    /**
     * 对移动子空间热区存储包围盒做 8 角点视锥剔除与屏幕 Scissor 框投影（零堆分配）。
     *
     * @return {@code -1} 表示完全在视锥外可跳过；{@code 0} 表示跨近平面需回退全屏；{@code 1} 表示 {@code outRect} 已填入紧致 Scissor 框
     */
    private int computeSubspaceScissor(
        VoxelSpaceProvider.RenderPose pose,
        double camX, double camY, double camZ,
        int minX, int minY, int minZ,
        int maxX, int maxY, int maxZ,
        int[] outRect
    ) {
        double loX = minX - 1.0, hiX = maxX + 2.0;
        double loY = minY - 1.0, hiY = maxY + 2.0;
        double loZ = minZ - 1.0, hiZ = maxZ + 2.0;
        double baseWx = pose.worldPosX - camX;
        double baseWy = pose.worldPosY - camY;
        double baseWz = pose.worldPosZ - camZ;

        int allOut = 0x3F;
        boolean canScissor = true;
        float minNdcX = Float.POSITIVE_INFINITY;
        float minNdcY = Float.POSITIVE_INFINITY;
        float maxNdcX = Float.NEGATIVE_INFINITY;
        float maxNdcY = Float.NEGATIVE_INFINITY;

        for (int mask = 0; mask < 8; mask++) {
            double lx = (mask & 1) == 0 ? loX : hiX;
            double ly = (mask & 2) == 0 ? loY : hiY;
            double lz = (mask & 4) == 0 ? loZ : hiZ;

            double sx = (lx - pose.localPivotX) * pose.scaleX;
            double sy = (ly - pose.localPivotY) * pose.scaleY;
            double sz = (lz - pose.localPivotZ) * pose.scaleZ;
            double tx = 2.0 * (pose.rotY * sz - pose.rotZ * sy);
            double ty = 2.0 * (pose.rotZ * sx - pose.rotX * sz);
            double tz = 2.0 * (pose.rotX * sy - pose.rotY * sx);
            double relWx = baseWx + sx + pose.rotW * tx + (pose.rotY * tz - pose.rotZ * ty);
            double relWy = baseWy + sy + pose.rotW * ty + (pose.rotZ * tx - pose.rotX * tz);
            double relWz = baseWz + sz + pose.rotW * tz + (pose.rotX * ty - pose.rotY * tx);

            scratchClip.set((float) relWx, (float) relWy, (float) relWz, 1.0f);
            viewProjMat.transform(scratchClip);
            float cx = scratchClip.x;
            float cy = scratchClip.y;
            float cz = scratchClip.z;
            float cw = scratchClip.w;

            int out = 0;
            if (cx < -cw) out |= 1;
            if (cx > cw) out |= 2;
            if (cy < -cw) out |= 4;
            if (cy > cw) out |= 8;
            if (cz < -cw) out |= 16;
            if (cz > cw) out |= 32;
            allOut &= out;

            // 严格要求角点位于近平面之前（z >= -w 且 w > 1e-4），避免眼平面与近平面间 NDC 爆炸
            if (cw <= 1.0e-4f || cz < -cw) {
                canScissor = false;
            } else if (canScissor) {
                float invW = 1.0f / cw;
                float nx = cx * invW;
                float ny = cy * invW;
                if (nx < minNdcX) minNdcX = nx;
                if (nx > maxNdcX) maxNdcX = nx;
                if (ny < minNdcY) minNdcY = ny;
                if (ny > maxNdcY) maxNdcY = ny;
            }
        }

        if (allOut != 0) {
            return -1;
        }
        if (!canScissor) {
            return 0;
        }

        float cMinX = Math.max(-1.0f, Math.min(1.0f, minNdcX));
        float cMaxX = Math.max(-1.0f, Math.min(1.0f, maxNdcX));
        float cMinY = Math.max(-1.0f, Math.min(1.0f, minNdcY));
        float cMaxY = Math.max(-1.0f, Math.min(1.0f, maxNdcY));

        int px0 = Math.max(0, (int) Math.floor((cMinX * 0.5f + 0.5f) * depthWidth) - 2);
        int py0 = Math.max(0, (int) Math.floor((cMinY * 0.5f + 0.5f) * depthHeight) - 2);
        int px1 = Math.min(depthWidth, (int) Math.ceil((cMaxX * 0.5f + 0.5f) * depthWidth) + 2);
        int py1 = Math.min(depthHeight, (int) Math.ceil((cMaxY * 0.5f + 0.5f) * depthHeight) + 2);
        int pw = px1 - px0;
        int ph = py1 - py0;
        if (pw <= 0 || ph <= 0) {
            return -1;
        }
        outRect[0] = px0;
        outRect[1] = py0;
        outRect[2] = pw;
        outRect[3] = ph;
        return 1;
    }

    private void computeViewProjAndInverse(Matrix4f view, Matrix4f proj) {
        viewProjMat.set(proj).mul(view);
        worldInvViewProj.set(viewProjMat).invert();
    }

    private void copyDepthToR32F(int srcDepthTex, int dstFbo, int w, int h) {
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, dstFbo);
        GL11.glViewport(0, 0, w, h);
        GL11.glDisable(GL11.GL_DEPTH_TEST);
        GL11.glDepthMask(false);
        GL11.glDisable(GL11.GL_BLEND);
        GL11.glDisable(GL11.GL_CULL_FACE);
        GL11.glDisable(GL11.GL_SCISSOR_TEST);
        GL11.glColorMask(true, false, false, false);

        GL20.glUseProgram(depthCopyProgram);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, srcDepthTex);
        GL33.glBindSampler(0, depthSamplerObj);
        set1i(locCopyDepthSampler, 0);

        GL30.glBindVertexArray(vao);
        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 3);
        GL33.glBindSampler(0, 0);
    }

    private void uploadDirtyStoreData() {
        boolean needHash = store.isHashDirty();
        boolean needMeta = store.isAnyMetaDirty();
        boolean needMask = store.isAnyMaskDirty();
        if (!needHash && !needMeta && !needMask) return;

        int prevUnpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);

        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);

            if (needHash) {
                int[] table = store.rebuildGpuHashTableIfDirty();
                hashUploadBuf.clear();
                hashUploadBuf.put(table);
                hashUploadBuf.flip();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, hashTex);
                GL11.glTexSubImage2D(
                    GL11.GL_TEXTURE_2D, 0, 0, 0,
                    VoxelHeatFieldStore.HASH_TEX_WIDTH, VoxelHeatFieldStore.HASH_TEX_HEIGHT,
                    GL30.GL_RED_INTEGER, GL11.GL_UNSIGNED_INT, hashUploadBuf
                );
            }

            if (needMeta) {
                boolean full = store.isFullUploadRequired();
                boolean[] dirtyRows = store.dirtyMetaRows();
                int activeRows = (store.activeBlockCount() + VoxelHeatFieldStore.META_ENTRIES_PER_ROW - 1)
                    / VoxelHeatFieldStore.META_ENTRIES_PER_ROW;
                int[] staging = store.gpuMetaStaging();
                int rowInts = VoxelHeatFieldStore.META_ENTRIES_PER_ROW * VoxelHeatFieldStore.META_INTS_PER_ENTRY;
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, metaTex);
                for (int row = 0; row < activeRows; row++) {
                    if (!full && !dirtyRows[row]) continue;
                    store.packMetaRow(row);
                    metaRowUploadBuf.clear();
                    metaRowUploadBuf.put(staging, row * rowInts, rowInts);
                    metaRowUploadBuf.flip();
                    GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D, 0, 0, row,
                        VoxelHeatFieldStore.META_TEX_WIDTH, 1,
                        GL30.GL_RGBA_INTEGER, GL11.GL_UNSIGNED_INT, metaRowUploadBuf
                    );
                }
            }

            if (needMask) {
                boolean full = store.isFullUploadRequired();
                boolean[] dirtySlots = store.dirtyMaskSlots();
                int[] pool = store.maskPool();
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, maskTex);
                for (int slot = 0; slot < VoxelHeatFieldStore.MAX_MASK_SLOTS; slot++) {
                    if (!dirtySlots[slot] && !(full && store.isMaskSlotOccupied(slot))) continue;
                    maskSlotUploadBuf.clear();
                    maskSlotUploadBuf.put(pool, slot * VoxelHeatFieldStore.MASK_INTS_PER_SLOT, VoxelHeatFieldStore.MASK_INTS_PER_SLOT);
                    maskSlotUploadBuf.flip();
                    int x = (slot & (VoxelHeatFieldStore.MASK_SLOTS_PER_ROW - 1)) * VoxelHeatFieldStore.MASK_TEXELS_PER_SLOT;
                    int y = slot / VoxelHeatFieldStore.MASK_SLOTS_PER_ROW;
                    GL11.glTexSubImage2D(
                        GL11.GL_TEXTURE_2D, 0, x, y,
                        VoxelHeatFieldStore.MASK_TEXELS_PER_SLOT, 1,
                        GL30.GL_RGBA_INTEGER, GL11.GL_UNSIGNED_INT, maskSlotUploadBuf
                    );
                }
            }

            store.clearUploadDirtyFlags();
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpack);
        }
    }

    private boolean ensureInitialized() {
        if (initialized) return !failed;
        initialized = true;
        glState.capture();
        int prevUnpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        try {
            String vertSrc = readShaderResource(VERT_LOC);
            String copyFragSrc = readShaderResource(DEPTH_COPY_FRAG_LOC);
            String heatFragSrc = readShaderResource(DEFERRED_HEAT_FRAG_LOC);

            depthCopyProgram = compileProgram("depth_copy", vertSrc, copyFragSrc);
            heatProgram = compileProgram("deferred_heat", vertSrc, heatFragSrc);
            cacheUniformLocations();

            vao = GL30.glGenVertexArrays();
            depthSamplerObj = GL33.glGenSamplers();
            GL33.glSamplerParameteri(depthSamplerObj, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL33.glSamplerParameteri(depthSamplerObj, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GL33.glSamplerParameteri(depthSamplerObj, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL33.glSamplerParameteri(depthSamplerObj, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL33.glSamplerParameteri(depthSamplerObj, GL14.GL_TEXTURE_COMPARE_MODE, GL11.GL_NONE);

            hashTex = createIntegerTexture2D(
                VoxelHeatFieldStore.HASH_TEX_WIDTH, VoxelHeatFieldStore.HASH_TEX_HEIGHT,
                GL30.GL_R32UI, GL30.GL_RED_INTEGER
            );
            metaTex = createIntegerTexture2D(
                VoxelHeatFieldStore.META_TEX_WIDTH, VoxelHeatFieldStore.META_TEX_HEIGHT,
                GL30.GL_RGBA32UI, GL30.GL_RGBA_INTEGER
            );
            maskTex = createIntegerTexture2D(
                VoxelHeatFieldStore.MASK_TEX_WIDTH, VoxelHeatFieldStore.MASK_TEX_HEIGHT,
                GL30.GL_RGBA32UI, GL30.GL_RGBA_INTEGER
            );

            terrainDepthFbo = GL30.glGenFramebuffers();
            terrainDepthTex = GL11.glGenTextures();
            opaqueDepthFbo = GL30.glGenFramebuffers();
            opaqueDepthTex = GL11.glGenTextures();
            finalDepthFbo = GL30.glGenFramebuffers();
            finalDepthTex = GL11.glGenTextures();

            store.markFullUploadRequired();
            VoxelCarve.LOGGER.info("VoxelCarve deferred heat shader initialized (max {} hot blocks, {} voxel mask slots)",
                VoxelHeatFieldStore.MAX_BLOCKS, VoxelHeatFieldStore.MAX_MASK_SLOTS);
            return true;
        } catch (RuntimeException | IOException e) {
            failRenderer("Failed to initialize deferred heat shader; falling back to legacy overlay renderer", e);
            return false;
        } finally {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpack);
            glState.restore();
        }
    }

    private void cacheUniformLocations() {
        locCopyDepthSampler = GL20.glGetUniformLocation(depthCopyProgram, "uDepthSampler");
        locTerrainDepth = GL20.glGetUniformLocation(heatProgram, "uTerrainDepth");
        locOpaqueDepth = GL20.glGetUniformLocation(heatProgram, "uOpaqueDepth");
        locFinalDepth = GL20.glGetUniformLocation(heatProgram, "uFinalDepth");
        locHashTex = GL20.glGetUniformLocation(heatProgram, "uHashTex");
        locMetaTex = GL20.glGetUniformLocation(heatProgram, "uMetaTex");
        locMaskTex = GL20.glGetUniformLocation(heatProgram, "uMaskTex");
        locInvViewProj = GL20.glGetUniformLocation(heatProgram, "uInvViewProj");
        locInvScreenSize = GL20.glGetUniformLocation(heatProgram, "uInvScreenSize");
        locCamBlock = GL20.glGetUniformLocation(heatProgram, "uCamBlock");
        locCamFrac = GL20.glGetUniformLocation(heatProgram, "uCamFrac");
        locBoundsMin = GL20.glGetUniformLocation(heatProgram, "uBoundsMin");
        locBoundsMax = GL20.glGetUniformLocation(heatProgram, "uBoundsMax");
        locNowSec = GL20.glGetUniformLocation(heatProgram, "uNowSec");
        locFogStart = GL20.glGetUniformLocation(heatProgram, "uFogStart");
        locFogEnd = GL20.glGetUniformLocation(heatProgram, "uFogEnd");
        locCheckOpaque = GL20.glGetUniformLocation(heatProgram, "uCheckOpaque");
        locCheckFinal = GL20.glGetUniformLocation(heatProgram, "uCheckFinal");
        locTargetSpaceSlot = GL20.glGetUniformLocation(heatProgram, "uTargetSpaceSlot");
        locSpaceScale = GL20.glGetUniformLocation(heatProgram, "uSpaceScale");
    }

    private void ensureDepthTargets(int w, int h) {
        if (w == depthWidth && h == depthHeight) return;
        int prevUnpack = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        try {
            allocateR32FTarget(terrainDepthFbo, terrainDepthTex, w, h);
            allocateR32FTarget(opaqueDepthFbo, opaqueDepthTex, w, h);
            allocateR32FTarget(finalDepthFbo, finalDepthTex, w, h);
            depthWidth = w;
            depthHeight = h;
        } finally {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevUnpack);
        }
    }

    private static void allocateR32FTarget(int fbo, int tex, int w, int h) {
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R32F, w, h, 0, GL11.GL_RED, GL11.GL_FLOAT, 0L);

        GL30.glBindFramebuffer(GL30.GL_FRAMEBUFFER, fbo);
        GL30.glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, tex, 0);
        GL11.glDrawBuffer(GL30.GL_COLOR_ATTACHMENT0);
        int status = GL30.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("R32F depth copy FBO incomplete: 0x" + Integer.toHexString(status));
        }
    }

    private static int createIntegerTexture2D(int w, int h, int internalFormat, int format) {
        int tex = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, GL11.GL_UNSIGNED_INT, 0L);
        return tex;
    }

    private static void bindTexture2D(int unit, int tex) {
        GL13.glActiveTexture(GL13.GL_TEXTURE0 + unit);
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, tex);
        GL33.glBindSampler(unit, 0);
    }

    private static void set1i(int loc, int val) {
        if (loc >= 0) GL20.glUniform1i(loc, val);
    }

    private void failRenderer(String message, Throwable cause) {
        if (!failed) {
            failed = true;
            VoxelCarve.LOGGER.warn("{}: {}", message, cause.getMessage(), cause);
        }
    }

    private static String readShaderResource(ResourceLocation loc) throws IOException {
        Optional<Resource> res = Minecraft.getInstance().getResourceManager().getResource(loc);
        if (res.isPresent()) {
            try (InputStream in = res.get().open()) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        String cpPath = "/assets/" + loc.getNamespace() + "/" + loc.getPath();
        try (InputStream in = VoxelDeferredHeatRenderer.class.getResourceAsStream(cpPath)) {
            if (in == null) throw new IOException("Missing shader resource: " + loc);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static int compileProgram(String name, String vertSrc, String fragSrc) {
        int vs = compileShader(name + ".vsh", GL20.GL_VERTEX_SHADER, vertSrc);
        int fs = 0;
        int prog = 0;
        try {
            fs = compileShader(name + ".fsh", GL20.GL_FRAGMENT_SHADER, fragSrc);
            prog = GL20.glCreateProgram();
            GL20.glAttachShader(prog, vs);
            GL20.glAttachShader(prog, fs);
            GL20.glLinkProgram(prog);
            if (GL20.glGetProgrami(prog, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
                String log = GL20.glGetProgramInfoLog(prog);
                throw new IllegalStateException("Program link failed [" + name + "]: " + log);
            }
            return prog;
        } catch (RuntimeException e) {
            if (prog != 0) GL20.glDeleteProgram(prog);
            throw e;
        } finally {
            GL20.glDeleteShader(vs);
            if (fs != 0) GL20.glDeleteShader(fs);
        }
    }

    private static int compileShader(String name, int type, String src) {
        int id = GL20.glCreateShader(type);
        GL20.glShaderSource(id, src);
        GL20.glCompileShader(id);
        if (GL20.glGetShaderi(id, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(id);
            GL20.glDeleteShader(id);
            throw new IllegalStateException("Shader compile failed [" + name + "]: " + log);
        }
        return id;
    }

    /** 零硬依赖 Iris / Oculus API 反射桥（兼容 Oculus 1.7+ 与 1.6.x 两种包路径，首次解析后零反射开销）。 */
    private static final class IrisCompat {
        private static final String[] API_CLASSES = {
            "net.irisshaders.iris.api.v0.IrisApi",
            "net.coderbot.iris.api.v0.IrisApi"
        };
        private static boolean resolved = false;
        private static @Nullable Object irisApiInstance;
        private static @Nullable Method isShaderPackInUse;
        private static @Nullable Method isRenderingShadowPass;

        private static void resolve() {
            if (resolved) return;
            resolved = true;
            for (String className : API_CLASSES) {
                try {
                    Class<?> apiClass = Class.forName(className);
                    Method getInstance = apiClass.getMethod("getInstance");
                    irisApiInstance = getInstance.invoke(null);
                    isShaderPackInUse = apiClass.getMethod("isShaderPackInUse");
                    isRenderingShadowPass = apiClass.getMethod("isRenderingShadowPass");
                    return;
                } catch (Throwable ignored) {
                    irisApiInstance = null;
                }
            }
        }

        static boolean isShaderPackInUse() {
            resolve();
            if (irisApiInstance == null || isShaderPackInUse == null) return false;
            try {
                return Boolean.TRUE.equals(isShaderPackInUse.invoke(irisApiInstance));
            } catch (Throwable ignored) {
                return false;
            }
        }

        static boolean isRenderingShadowPass() {
            resolve();
            if (irisApiInstance == null || isRenderingShadowPass == null) return false;
            try {
                return Boolean.TRUE.equals(isRenderingShadowPass.invoke(irisApiInstance));
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /** 完整保存并恢复被修改的 OpenGL 状态（零每帧堆分配），确保 Blaze3D / Sodium / Iris 状态缓存零漂移。 */
    private static final class GlState {
        private static final int UNITS = 6;

        int drawFbo;
        int readFbo;
        int program;
        int vao;
        int activeTexture;
        final int[] textures = new int[UNITS];
        final int[] samplers = new int[UNITS];
        final int[] viewport = new int[4];
        final int[] scissorBox = new int[4];
        boolean depthTest;
        boolean blend;
        boolean cull;
        boolean scissor;
        boolean depthMask;
        final ByteBuffer colorMaskBuf = BufferUtils.createByteBuffer(4);
        int blendSrcRgb;
        int blendDstRgb;
        int blendSrcAlpha;
        int blendDstAlpha;
        int blendEqRgb;
        int blendEqAlpha;

        void capture() {
            drawFbo = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            readFbo = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
            vao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
            activeTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
            for (int i = 0; i < UNITS; i++) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
                textures[i] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
                samplers[i] = GL11.glGetInteger(GL33.GL_SAMPLER_BINDING);
            }
            GL13.glActiveTexture(activeTexture);
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, scissorBox);
            depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST);
            blend = GL11.glIsEnabled(GL11.GL_BLEND);
            cull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
            scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            depthMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
            colorMaskBuf.clear();
            GL11.glGetBooleanv(GL11.GL_COLOR_WRITEMASK, colorMaskBuf);
            blendSrcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB);
            blendDstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
            blendSrcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA);
            blendDstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
            blendEqRgb = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_RGB);
            blendEqAlpha = GL11.glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA);
        }

        void restore() {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, drawFbo);
            GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFbo);
            GL20.glUseProgram(program);
            GL30.glBindVertexArray(vao);
            for (int i = 0; i < UNITS; i++) {
                GL13.glActiveTexture(GL13.GL_TEXTURE0 + i);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, textures[i]);
                GL33.glBindSampler(i, samplers[i]);
            }
            GL13.glActiveTexture(activeTexture);
            GL11.glViewport(viewport[0], viewport[1], viewport[2], viewport[3]);
            GL11.glScissor(scissorBox[0], scissorBox[1], scissorBox[2], scissorBox[3]);
            toggle(GL11.GL_DEPTH_TEST, depthTest);
            toggle(GL11.GL_BLEND, blend);
            toggle(GL11.GL_CULL_FACE, cull);
            toggle(GL11.GL_SCISSOR_TEST, scissor);
            GL11.glDepthMask(depthMask);
            GL11.glColorMask(
                colorMaskBuf.get(0) != 0,
                colorMaskBuf.get(1) != 0,
                colorMaskBuf.get(2) != 0,
                colorMaskBuf.get(3) != 0
            );
            GL14.glBlendFuncSeparate(blendSrcRgb, blendDstRgb, blendSrcAlpha, blendDstAlpha);
            GL20.glBlendEquationSeparate(blendEqRgb, blendEqAlpha);
        }

        private static void toggle(int cap, boolean enable) {
            if (enable) GL11.glEnable(cap);
            else GL11.glDisable(cap);
        }
    }
}

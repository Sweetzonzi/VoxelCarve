package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import io.github.sweetzonzi.voxel_carve.client.FragmentHeatField;
import io.github.sweetzonzi.voxel_carve.client.VoxelDeferredHeatRenderer;
import io.github.sweetzonzi.voxel_carve.client.VoxelHeatFieldStore;
import io.github.sweetzonzi.voxel_carve.client.VoxelHeatOverlayRenderer;
import io.github.sweetzonzi.voxel_carve.core.LevelVoxelDamageManager;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelCarveMath;
import io.github.sweetzonzi.voxel_carve.core.VoxelDamageSettings;
import io.github.sweetzonzi.voxel_carve.network.VoxelCarveReplay;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.diebuddies.physics.PhysicsEntity;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundExplodePacket;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.WeakHashMap;

/**
 * 客户端主线程保存碎屑的独立热历史。热源短暂跟随方块更新，飞离后的碎屑仅按自身时钟冷却。
 * @param initial 初始归一化温度，范围 0 至 1
 * @param invTau 材质和尺寸修正后的冷却速率，单位为每秒
 * @param bornMs 受热时间，单位为毫秒
 * @param seed 大碎块的局部噪声偏移，零表示使用均匀热层的小颗粒
 * @param field 体素碎片共用的方块局部余温，空值表示没有切面热源
 * @param peak 碎片所在区域的温度上限，用于归一化局部采样值
 * @param blast 爆炸直接加热的温度下限，零表示仅继承切面余热
 * @param directBlast 物理模组由整格爆炸直接生成的碎块为真，体素碎片和小颗粒为假
 */
public record DebrisHeat(float initial, float invTau, long bornMs, float seed,
                         @Nullable FragmentHeatField field, float peak, float blast, boolean directBlast) {
    private static final Long2ObjectOpenHashMap<Source> sources = new Long2ObjectOpenHashMap<>();
    private static final WeakHashMap<PhysicsEntity, DebrisHeat> active = new WeakHashMap<>();
    private static int tick;
    private static @Nullable DebrisHeat dust;

    /** 客户端主线程保留方块更新与物理破裂之间的热量，期限与坍塌重放一致。 */
    private static final class Source {
        int until;
        @Nullable Blast explosion;
        @Nullable FragmentHeatField field;

        /**
         * 客户端主线程为存在热切面的格子分配共享存储。
         * @return 本格的局部热场
         */
        FragmentHeatField field() {
            if (field == null) field = new FragmentHeatField();
            return field;
        }

        /**
         * 客户端主线程在碎片出生时按其实际位置采样爆炸热量。
         * @param x 世界坐标 X，单位为格
         * @param y 世界坐标 Y，单位为格
         * @param z 世界坐标 Z，单位为格
         * @return 归一化温度，非直接爆炸时为零
         */
        float blastAt(double x, double y, double z) {
            return explosion == null ? 0 : explosion.at(x, y, z);
        }
    }

    /** 同一爆炸的候选格共用爆心与温度衰减系数。 */
    private record Blast(Vec3 center, float peak, float attenuation) {
        /**
         * 客户端主线程按爆心距离评估直接加热。
         * @param x 世界坐标 X，单位为格
         * @param y 世界坐标 Y，单位为格
         * @param z 世界坐标 Z，单位为格
         * @return 归一化温度，范围 0 至 1
         */
        float at(double x, double y, double z) {
            return (float) (peak / (1 + center.distanceToSqr(x, y, z) * attenuation));
        }
    }

    /**
     * 客户端主线程关联同一位置的地形余热、爆心和当前切面。
     * @param pos 方块存储坐标
     * @return 可在三刻内等待物理模组拆分的热源
     */
    private static Source source(BlockPos pos) {
        var source = sources.computeIfAbsent(pos.asLong(), key -> new Source());
        source.until = tick + 3;
        return source;
    }

    /**
     * 客户端主线程记录标准破坏性爆炸的候选格。只在实际生成碎块时使用，空气和未破坏的位置不会产生碎屑。
     * @param level 即将处理爆炸的客户端世界
     * @param packet 含爆心、强度与直接破坏坐标的原版网络包
     */
    public static void explosion(ClientLevel level, ClientboundExplodePacket packet) {
        if (packet.getToBlow().isEmpty()) return;
        if (VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0) return;
        float power = packet.getPower();
        if (!(power > 0)) return;
        float peak = Math.min(1f, 0.42f + 0.12f * power);
        var blast = new Blast(new Vec3(packet.getX(), packet.getY(), packet.getZ()), peak, 0.65f / (power * power));
        for (var pos : packet.getToBlow()) {
            if (level.getBlockState(pos).isAir()) continue;
            var s = source(pos);
            var p = pos.getCenter();
            if (blast.at(p.x, p.y, p.z) > s.blastAt(p.x, p.y, p.z)) s.explosion = blast;
        }
    }

    /**
     * 客户端主线程检查爆炸包中列出的直接破坏目标，供物理更新在本帧使用热源。
     * @param pos 方块世界坐标
     * @return 此位置有尚未过期的爆炸热源时为真
     */
    static boolean hasDirectBlast(BlockPos pos) {
        var source = sources.get(pos.asLong());
        return source != null && source.explosion != null;
    }

    /**
     * 客户端主线程在地形热量清理前保存受热体素及表面标记。
     * @param pos 本轮破坏的存储坐标
     */
    public static void rememberSurface(BlockPos pos) {
        if (surface(pos) <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF) return;
        var field = source(pos).field();
        long now = System.currentTimeMillis();
        var renderer = VoxelDeferredHeatRenderer.INSTANCE;
        if (renderer.isEnabled()) renderer.store().copyHeat(pos, now, field);
        else VoxelHeatOverlayRenderer.INSTANCE.copyHeat(pos, now, field);
    }

    /**
     * 客户端主线程在坍塌重放期间采集本次切面的六邻域，排除空洞。
     * @param pos 方块存储坐标
     * @param solid 完整材料掩码
     * @param holes 本步完成后的累计空洞
     * @param delta 本步削去的体素
     * @param replay 当前操作的重放参数
     */
    static void rememberCut(BlockPos pos, long[] solid, long[] holes, long[] delta, VoxelCarveReplay replay) {
        if (replay.heat() <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF
                || VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0) return;
        long[] hot = new long[VoxelBitMath.WORD_COUNT];
        if (VoxelHeatFieldStore.computeCarveHotMask(solid, holes, delta, hot)) {
            source(pos).field().addCut(pos, replay.origin(), hot, replay.heat());
        }
    }

    /**
     * 客户端主线程采样消失前的地形余热。
     * @param pos 方块的存储坐标
     * @return 当前归一化温度，未受热时为零
     */
    public static float surface(BlockPos pos) {
        long now = System.currentTimeMillis();
        var renderer = VoxelDeferredHeatRenderer.INSTANCE;
        return renderer.isEnabled() ? renderer.store().temperatureAt(pos, now)
                : VoxelHeatOverlayRenderer.INSTANCE.temperatureAt(pos, now);
    }

    /**
     * 客户端主线程按材料与特征边长计算冷却。基准配置下小粒约 0.35 秒，大块约 2 秒。
     * @param state 来源方块
     * @param heat 初始温度，范围 0 至 1
     * @param size 等效边长，单位为格，零表示喷射小粒
     * @param now 受热时间，单位为毫秒
     * @return 可见热量，关闭红热或冷材质时为空
     */
    static @Nullable DebrisHeat create(BlockState state, float heat, float size, long now) {
        if (!(heat > VoxelCarveMath.VISIBLE_TEMP_CUTOFF) || LevelVoxelDamageManager.isColdSurfaceBlock(state)) return null;
        float base = VoxelDamageSettings.heatCoolingTimeConstantSeconds();
        if (base <= 0) return null;
        float scale = size <= 0 ? 0.09f : 0.12f + 0.5f * Math.min(1, size);
        float tau = base * VoxelCarveMath.materialThermalFactor(state) * scale;
        return new DebrisHeat(Math.min(1, heat), 1f / tau, now, 0, null, 0, 0, false);
    }

    /**
     * 客户端主线程限定一次同步方块粒子创建所携带的温度，防止影响挖掘、物品等其他粒子。
     * @param state 粒子材质
     * @param heat 本次命中及地形余热的峰值
     * @param emit 向客户端世界提交方块粒子的调用
     */
    public static void withDust(BlockState state, float heat, Runnable emit) {
        var previous = dust;
        dust = create(state, heat, 0, System.currentTimeMillis());
        try {
            emit.run();
        } finally {
            dust = previous;
        }
    }

    /**
     * 客户端主线程按实际剩余体积给自定义碎块绑定热量。
     * @param entity 新建的碎块
     * @param state 来源方块材质
     * @param pos 来源方块的存储坐标
     * @param piece 本片的实心体素位序，长度为 1 至 4096
     */
    public static void fragment(PhysicsEntity entity, BlockState state, BlockPos pos, int[] piece) {
        var s = sources.get(pos.asLong());
        if (s == null) return;
        int sx = 0, sy = 0, sz = 0;
        for (int i : piece) {
            sx += i & 15;
            sy += i >> 4 & 15;
            sz += i >> 8;
        }
        double x = pos.getX() + (sx / (double) piece.length + 0.5) / 16;
        double y = pos.getY() + (sy / (double) piece.length + 0.5) / 16;
        double z = pos.getZ() + (sz / (double) piece.length + 0.5) / 16;
        float blast = s.blastAt(x, y, z);
        float local = s.field != null ? s.field.peak(piece) : 0;
        var data = fragmentHeat(state, (float) Math.cbrt(piece.length) / 16, local, blast, s.field, seed(x, y, z), false);
        if (data != null) active.put(entity, data);
    }

    /**
     * 客户端主线程在物理模组登记碎屑时绑定热量，仅读取入世时的渲染描述。
     * @param entity 物理模组的渲染实体
     * @param x 出生世界坐标 X，单位为格
     * @param y 出生世界坐标 Y，单位为格
     * @param z 出生世界坐标 Z，单位为格
     */
    public static void spawn(PhysicsEntity entity, double x, double y, double z) {
        if (entity.type == PhysicsEntity.Type.PARTICLE) {
            if (dust != null) active.put(entity, dust);
        } else if (entity.type == PhysicsEntity.Type.BLOCK && !sources.isEmpty()
                && entity.info instanceof BlockState state && !active.containsKey(entity)) {
            var source = sources.get(BlockPos.asLong((int) Math.floor(x), (int) Math.floor(y), (int) Math.floor(z)));
            if (source == null || source.explosion == null) return;
            var data = fragmentHeat(state, entity.getBoundingSphereRadius() * 1.15f, 0,
                    source.blastAt(x, y, z), null, seed(x, y, z), true);
            if (data != null) active.put(entity, data);
        }
    }

    /**
     * 客户端主线程按出生时的质心固定噪声种子，避免运动和绘制顺序改变热斑。
     * @param x 世界坐标 X，单位为格
     * @param y 世界坐标 Y，单位为格
     * @param z 世界坐标 Z，单位为格
     * @return 确定性种子
     */
    static int seed(double x, double y, double z) {
        // 世界边界处的 1/256 格量化坐标需要超过 32 位。
        long hash = Mth.lfloor(x * 256) * 73471 ^ Mth.lfloor(y * 256) * 19391 ^ Mth.lfloor(z * 256) * 83431;
        return Mth.murmurHash3Mixer((int) hash);
    }

    /**
     * 客户端主线程分别扰动大碎块的初温、热惯性和局部纹理相位。
     * @param state 来源材料
     * @param size 等效边长，单位为格
     * @param local 碎片接触到的切面峰值
     * @param blast 质心处的直接爆炸温度
     * @param field 共享切面热场，普通整块碎裂时为空
     * @param seed 由质心确定的种子
     * @param directBlast 仅物理模组直接炸碎整格时为真，受爆炸加热的体素碎片也取假
     * @return 独立的冷却参数，冷碎片为空
     */
    static @Nullable DebrisHeat fragmentHeat(BlockState state, float size, float local, float blast,
                                              @Nullable FragmentHeatField field, int seed, boolean directBlast) {
        float peak = Math.max(blast, local);
        float gain = 0.65f + 0.51f * (seed & 1023) / 1023f;
        var heat = create(state, peak * gain, size, System.currentTimeMillis());
        if (heat == null) return null;
        float inertia = 0.75f + 0.5f * (seed >>> 10 & 1023) / 1023f;
        float phase = (1 + (seed >>> 20)) / 64f;
        return new DebrisHeat(heat.initial, heat.invTau / inertia, heat.bornMs, phase,
                local > blast ? field : null, peak, blast, directBlast);
    }

    /**
     * 渲染线程取得当前实体的热层参数。
     * @param entity 正在绘制的实体
     * @return 仍在冷却的参数，未受热时为空
     */
    static @Nullable DebrisHeat lookup(PhysicsEntity entity) {
        return active.get(entity);
    }

    /**
     * 渲染线程读取某个碎片的黑体颜色，冷却完成即释放计时器。
     * @param entity 当前绘制的物理实体
     * @return 非预乘 ARGB，无红热时为零
     */
    public static int color(PhysicsEntity entity) {
        var data = active.get(entity);
        if (data == null) return 0;
        float t = data.temperature(System.currentTimeMillis());
        if (t <= VoxelCarveMath.VISIBLE_TEMP_CUTOFF) {
            active.remove(entity);
            return 0;
        }
        return VoxelHeatOverlayRenderer.sampleBlackbodyArgb(t);
    }

    /**
     * 客户端主线程按地形使用的热辐射及对流模型计算余温。
     * @param now 当前时间，单位为毫秒
     * @return 归一化温度，低于可见阈值时为零
     */
    float temperature(long now) {
        return VoxelCarveMath.bernoulliCoolingTemp(initial, invTau, (now - bornMs) * 0.001f);
    }

    /** 客户端主线程在游戏刻结束时释放逾期的热源。 */
    static void nextTick() {
        tick++;
        if ((!active.isEmpty() || !sources.isEmpty()) && VoxelDamageSettings.heatCoolingTimeConstantSeconds() <= 0) {
            unload(null);
            return;
        }
        if (!sources.isEmpty()) sources.values().removeIf(s -> tick > s.until);
    }

    /**
     * 客户端主线程清理区块或世界的热量索引。
     * @param chunk 卸载区块，空值表示离开世界
     */
    static void unload(@Nullable ChunkPos chunk) {
        if (chunk == null) {
            active.clear();
            sources.clear();
            dust = null;
        } else if (!sources.isEmpty()) {
            sources.keySet().removeIf((long k) -> (BlockPos.getX(k) >> 4) == chunk.x && (BlockPos.getZ(k) >> 4) == chunk.z);
        }
    }
}

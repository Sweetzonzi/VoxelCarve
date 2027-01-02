package io.github.sweetzonzi.voxel_carve.client.yuushya;

import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaCompat;
import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaPartBlock;
import io.github.sweetzonzi.voxel_carve.client.VoxelDamageBakedModel;
import io.github.sweetzonzi.voxel_carve.client.VoxelDamageMeshBuilder;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.BlockModelShaper;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.event.ModelEvent;
import net.minecraftforge.client.model.BakedModelWrapper;
import net.minecraftforge.client.model.data.ModelData;
import net.minecraftforge.client.model.data.ModelProperty;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.StringJoiner;

/** 客户端将跨格家具的战损限制在本格，并让独立薄面的正反两面共用同一层材料。 */
public final class YuushyaLocalModel extends BakedModelWrapper<VoxelDamageBakedModel> {
    private static final ModelProperty<Long> MODEL_SEED = new ModelProperty<>();
    private final boolean clipped;
    private final boolean sheets;

    /**
     * 模型烘焙线程复用微体素模型的状态、光照和渲染层。
     * @param model 对应方块状态的战损模型
     * @param clipped 是否需要保留本格外的完整面片
     * @param sheets 是否需要修正薄面的空气侧采样
     */
    private YuushyaLocalModel(VoxelDamageBakedModel model, boolean clipped, boolean sheets) {
        super(model);
        this.clipped = clipped;
        this.sheets = sheets;
    }

    /**
     * 模型烘焙线程在战损包装前分配中段模型，含水、朝向及外观属性随变体保留。
     * @param event 当前资源重载的烘焙结果
     */
    public static void splitColumns(ModelEvent.ModifyBakingResult event) {
        if (YuushyaCompat.columns().isEmpty()) return;
        var models = event.getModels();
        var split = new HashMap<ModelResourceLocation, BakedModel>();
        var cache = new IdentityHashMap<BakedModel, List<BakedModel>>();
        models.forEach((location, model) -> {
            if (!(location instanceof ModelResourceLocation key) || !key.getNamespace().equals("yuushya")) return;
            var id = new ResourceLocation(key.getNamespace(), key.getPath());
            if (!YuushyaCompat.columns().contains(id) || !key.getVariant().contains("pos=middle")) return;
            var bottom = new ModelResourceLocation(id, key.getVariant().replace("pos=middle", "pos=bottom"));
            var top = new ModelResourceLocation(id, key.getVariant().replace("pos=middle", "pos=top"));
            if (!models.containsKey(bottom) || !models.containsKey(top) || model.isCustomRenderer()) return;
            var source = YuushyaPartBlock.Source.find(id);
            var facing = Direction.Plane.HORIZONTAL.stream()
                .filter(dir -> key.getVariant().contains("facing=" + dir.getSerializedName())).findFirst().orElseThrow();
            if (source != null && key.getVariant().contains("vb_parts=1") && !source.sides(facing).isEmpty()) {
                split.put(bottom, new YuushyaColumnModel(model, BlockPos.ZERO.below(), true));
                split.put(key, new YuushyaColumnModel(model, BlockPos.ZERO, true));
                split.put(top, new YuushyaColumnModel(model, BlockPos.ZERO.above(), true));
                for (var offset : source.sides(facing).keySet()) {
                    var target = BlockModelShaper.stateToModelLocation(YuushyaPartBlock.state(source, facing, offset));
                    split.computeIfAbsent(target, ignored -> new YuushyaColumnModel(model, offset, true));
                }
            } else {
                var column = cache.computeIfAbsent(model, m -> List.of(
                    new YuushyaColumnModel(m, BlockPos.ZERO.below(), false), new YuushyaColumnModel(m, BlockPos.ZERO, false),
                    new YuushyaColumnModel(m, BlockPos.ZERO.above(), false)));
                split.put(bottom, column.get(0));
                split.put(key, column.get(1));
                split.put(top, column.get(2));
            }
        });
        models.putAll(split);
    }

    /**
     * 模型烘焙线程只包装具有跨格裁剪或网格边界薄面的方块模型。
     * @param event 当前资源重载的烘焙结果
     */
    public static void onBake(ModelEvent.ModifyBakingResult event) {
        var cache = new IdentityHashMap<VoxelDamageBakedModel, BakedModel>();
        event.getModels().replaceAll((location, model) -> {
            if (!(location instanceof ModelResourceLocation key)) return model;
            if (!(model instanceof VoxelDamageBakedModel damaged)) return model;
            if (key.getNamespace().equals(YuushyaPartBlock.PART_NAMESPACE) && key.getPath().equals("yuushya_part")) {
                return cache.computeIfAbsent(damaged, m -> new YuushyaLocalModel(m, true, true));
            }
            if (!key.getNamespace().equals("yuushya")) return model;
            var id = new ResourceLocation(key.getNamespace(), key.getPath());
            var variants = YuushyaCompat.clippedVariants(id);
            boolean sheets = YuushyaCompat.hasBoundarySheet(id);
            boolean column = YuushyaCompat.columns().contains(id) && !key.getVariant().contains("pos=none");
            if (variants.isEmpty() && !sheets && !column) return model;
            var variant = new StringJoiner(",");
            for (String field : key.getVariant().split(",")) {
                if (!field.startsWith("waterlogged=")) variant.add(field);
            }
            boolean clipped = column || variants.contains(variant.toString());
            if (sheets) return new YuushyaLocalModel(damaged, clipped, true);
            return clipped ? cache.computeIfAbsent(damaged, m -> new YuushyaLocalModel(m, true, false)) : model;
        });
    }

    /**
     * 区块网格线程记录受损方块的位置种子，确保本格与格外面片采样同一个加权模型。
     * @param level 当前渲染区域
     * @param pos 方块世界坐标
     * @param state 参与模型选择的方块状态
     * @param data 方块提供的模型数据
     * @return 有孔洞时附带位置种子的战损快照，其余情况返回委托结果
     */
    @Override
    public @NotNull ModelData getModelData(@NotNull BlockAndTintGetter level, @NotNull BlockPos pos,
            @NotNull BlockState state, @NotNull ModelData data) {
        var result = originalModel.getModelData(level, pos, state, data);
        var snapshot = result.get(VoxelDamageBakedModel.DAMAGE_PROPERTY);
        if (!clipped || snapshot == null || snapshot.holes == null) return result;
        return result.derive().with(MODEL_SEED, state.getSeed(pos)).build();
    }

    /**
     * 区块网格线程保留本格内的孔壁和残余表面。格外面片从无孔模型采样，避免边缘体素带走整个外伸件。
     * @param state 渲染的方块状态，物品路径可为空
     * @param side 按面剔除的方向，空值表示常显面
     * @param random 渲染线程提供的模型随机源，两次取样使用相同的位置种子
     * @param data 方块模型数据及损伤快照
     * @param layer 渲染层，空值表示全部
     * @return 互不重叠的本格战损面和格外完整面，无孔时直接返回委托结果
     */
    @Override
    public @NotNull List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side,
            @NotNull RandomSource random, @NotNull ModelData data, @Nullable RenderType layer) {
        var damage = data.get(VoxelDamageBakedModel.DAMAGE_PROPERTY);
        if (state == null || damage == null || damage.holes == null) return originalModel.getQuads(state, side, random, data, layer);
        Long seed = data.get(MODEL_SEED);
        if (seed != null) random.setSeed(seed);
        var damaged = originalModel.getQuads(state, side, random, data, layer);
        if (sheets && damage.solid != null && !damaged.isEmpty()) {
            damaged = cutSheets(damaged, damage.solid, damage.holes);
        }
        if (seed == null) return damaged;
        var clean = data.derive().with(VoxelDamageBakedModel.DAMAGE_PROPERTY, null).build();
        random.setSeed(seed);
        var intact = originalModel.getQuads(state, side, random, clean, layer);
        if (intact.isEmpty() && damaged.isEmpty()) return damaged;
        TextureAtlasSprite missing = null;
        TextureAtlasSprite surface = null;
        if (side == null && !intact.isEmpty()) {
            var particle = originalModel.getParticleIcon(data);
            if (particle.contents().name().equals(MissingTextureAtlasSprite.getLocation())) {
                missing = particle;
                for (var face : intact) {
                    if (face.getSprite() == particle) continue;
                    surface = face.getSprite();
                    break;
                }
            }
        }
        List<BakedQuad> result = new ArrayList<>(damaged.size());
        for (var face : damaged) {
            if (surface != null && face.getSprite() == missing) face = withSprite(face, surface);
            clip(face, true, result);
        }
        for (var face : intact) clip(face, false, result);
        return result;
    }

    /**
     * 区块网格线程补裁落在体素分界线上的薄面。正反面沿各自法线向内取样时，只有一侧读到材料。
     * 空气侧仅借用紧邻的已破损材料，不扩大实体上的孔洞，也不修改碰撞或共享网格。
     * @param faces 战损模型已裁剪的面片
     * @param solid 完好材料位图，每轴 16 格
     * @param holes 已雕刻体素位图，位序与材料相同
     * @return 两侧均已裁剪的面片，未触及薄面时保持表面与贴图
     */
    static List<BakedQuad> cutSheets(List<BakedQuad> faces, long[] solid, long[] holes) {
        long[][] masks = new long[6][];
        var out = new ArrayList<BakedQuad>(faces.size());
        for (var face : faces) {
            Direction dir = face.getDirection();
            int axis = dir.getAxis().ordinal();
            int[] vertices = face.getVertices();
            int stride = vertices.length / 4;
            int value = vertices[axis];
            float plane = Float.intBitsToFloat(value) * 16;
            if (plane <= 0 || plane >= 16 || plane != (int) plane || vertices[axis + stride] != value
                || vertices[axis + 2 * stride] != value || vertices[axis + 3 * stride] != value) {
                out.add(face);
                continue;
            }
            int index = dir.ordinal();
            if (masks[index] == null) {
                int step = dir.getAxisDirection().getStep();
                int shift = axis * 4;
                long[] mask = new long[VoxelBitMath.WORD_COUNT];
                for (int w = 0; w < holes.length; w++) {
                    for (long bits = holes[w] & solid[w]; bits != 0; bits &= bits - 1) {
                        int hit = (w << 6) + Long.numberOfTrailingZeros(bits);
                        if (!VoxelBitMath.isInside(((hit >> shift) & 15) - step)) continue;
                        int sample = hit - (step << shift);
                        if (!VoxelBitMath.isBitSet(solid, sample)) VoxelBitMath.setBit(mask, sample);
                    }
                }
                masks[index] = VoxelBitMath.isAllZero(mask) ? VoxelBitMath.EMPTY_MASK : mask;
            }
            if (masks[index] == VoxelBitMath.EMPTY_MASK) out.add(face);
            else VoxelDamageMeshBuilder.cutOuterQuad(face, masks[index], out, 0);
        }
        return out;
    }

    /**
     * 区块网格线程用本次选中的模型表面为缺图孔壁提供材质。按图集局部 UV 映射，避免修改共享网格。
     * @param face 使用缺失纹理的面片
     * @param sprite 完整模型的有效表面纹理
     * @return 保留位置、朝向与光照数据的面片副本
     */
    private static BakedQuad withSprite(BakedQuad face, TextureAtlasSprite sprite) {
        var source = face.getSprite();
        int[] vertices = face.getVertices().clone();
        for (int i = 0; i < vertices.length; i += vertices.length / 4) {
            float u = source.getUOffset(Float.intBitsToFloat(vertices[i + 4]));
            float v = source.getVOffset(Float.intBitsToFloat(vertices[i + 5]));
            vertices[i + 4] = Float.floatToRawIntBits(sprite.getU(u));
            vertices[i + 5] = Float.floatToRawIntBits(sprite.getV(v));
        }
        return new BakedQuad(vertices, face.getTintIndex(), face.getDirection(), sprite, face.isShade(), face.hasAmbientOcclusion());
    }

    /**
     * 区块网格线程沿六个边界平面依次切割凸面片。每次只传递尚在格内的多边形，格外碎片只输出一次。
     * @param quad Minecraft 方块面片，坐标单位为格
     * @param inside 为 true 时保留本格交集，为 false 时保留差集
     * @param out 接收裁剪结果，边界共面部分归本格所有
     */
    static void clip(BakedQuad quad, boolean inside, List<BakedQuad> out) {
        clip(quad, inside, out, false);
    }

    /**
     * 模型烘焙线程按高度分段，区块网格线程按整格分离完好外伸面与战损面。
     * @param quad 坐标已平移至目标格的面片
     * @param inside 为 true 时保留交集，为 false 时保留差集
     * @param out 接收裁剪结果，不修改输入顶点
     * @param vertical 仅沿上下两面裁剪，保留水平外伸部分
     */
    static void clip(BakedQuad quad, boolean inside, List<BakedQuad> out, boolean vertical) {
        int[] raw = quad.getVertices();
        int stride = raw.length / 4;
        int mask = 0;
        for (int axis = 0; axis < 3; axis++) {
            if (vertical && axis != 1) continue;
            float min = Float.POSITIVE_INFINITY;
            float max = Float.NEGATIVE_INFINITY;
            for (int i = axis; i < raw.length; i += stride) {
                float coord = Float.intBitsToFloat(raw[i]);
                min = Math.min(min, coord);
                max = Math.max(max, coord);
            }
            if (max <= 0 && min < 0 || min >= 1 && max > 1) {
                if (!inside) out.add(quad);
                return;
            }
            if (min < 0) mask |= 1 << (axis * 2);
            if (max > 1) mask |= 2 << (axis * 2);
        }
        if (mask == 0) {
            if (inside) out.add(quad);
            return;
        }

        List<int[]> polygon = new ArrayList<>(4);
        for (int i = 0; i < raw.length; i += stride) polygon.add(Arrays.copyOfRange(raw, i, i + stride));
        while (mask != 0 && polygon.size() >= 3) {
            int plane = Integer.numberOfTrailingZeros(mask);
            mask &= mask - 1;
            int axis = plane >> 1;
            int limit = plane & 1;
            int sign = limit == 0 ? 1 : -1;
            List<int[]> kept = new ArrayList<>(polygon.size() + 1);
            List<int[]> outside = inside ? null : new ArrayList<>(polygon.size() + 1);
            int[] a = polygon.get(polygon.size() - 1);
            float da = sign * (Float.intBitsToFloat(a[axis]) - limit);
            for (int[] b : polygon) {
                float db = sign * (Float.intBitsToFloat(b[axis]) - limit);
                if (da * db < 0) {
                    float t = da / (da - db);
                    int[] cut = a.clone();
                    for (int k = 0; k <= 5; k++) {
                        if (k == 3) continue;
                        float start = Float.intBitsToFloat(a[k]);
                        cut[k] = Float.floatToRawIntBits(start + t * (Float.intBitsToFloat(b[k]) - start));
                    }
                    cut[axis] = Float.floatToRawIntBits(limit);
                    kept.add(cut);
                    if (!inside) outside.add(cut);
                }
                if (db >= 0) kept.add(b);
                if (!inside && db <= 0) outside.add(b);
                a = b;
                da = db;
            }
            if (!inside) emit(quad, outside, out);
            polygon = kept;
        }
        if (inside) emit(quad, polygon, out);
    }

    /**
     * 区块网格线程按绕序将凸多边形拆成四边形，末尾三角形复用最后一个顶点。
     * @param source 提供材质、法向和光照属性的模型面
     * @param vertices 已插值位置和 UV 的顶点，少于三个时无输出
     * @param out 接收烘焙面片
     */
    private static void emit(BakedQuad source, List<int[]> vertices, List<BakedQuad> out) {
        for (int i = 1; i + 1 < vertices.size(); i += 2) {
            int stride = vertices.get(0).length;
            int[] data = new int[stride * 4];
            for (int j = 0; j < 4; j++) {
                int index = j == 0 ? 0 : Math.min(i + j - 1, vertices.size() - 1);
                System.arraycopy(vertices.get(index), 0, data, j * stride, stride);
            }
            out.add(new BakedQuad(data, source.getTintIndex(), source.getDirection(), source.getSprite(),
                source.isShade(), source.hasAmbientOcclusion()));
        }
    }
}

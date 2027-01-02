package io.github.sweetzonzi.voxel_carve.client.yuushya;

import io.github.sweetzonzi.voxel_carve.compat.yuushya.YuushyaPartBlock;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.ChunkRenderTypeSet;
import net.neoforged.neoforge.client.model.BakedModelWrapper;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

/** 三段结构的单格静态网格。每个朝向和外观使用已烘焙的中段贴图、粒子与渲染层。 */
final class YuushyaColumnModel extends BakedModelWrapper<BakedModel> {
    private final List<BakedQuad> unculled;
    private final EnumMap<Direction, List<BakedQuad>> culled = new EnumMap<>(Direction.class);

    /**
     * 模型烘焙线程切分完整模型，按格模式裁剪六面，三段模式仅沿 Y 轴裁剪。
     * @param source 来源中段的静态模型
     * @param offset 目标格相对中段的偏移，单位为格
     * @param expanded 按格模式在横向边界终止，不保留相邻格的面
     */
    YuushyaColumnModel(BakedModel source, BlockPos offset, boolean expanded) {
        super(source);
        var random = RandomSource.create(0);
        unculled = slice(source.getQuads(null, null, random, ModelData.EMPTY, null), offset, expanded);
        for (var dir : Direction.values()) {
            culled.put(dir, slice(source.getQuads(null, dir, random, ModelData.EMPTY, null), offset, expanded));
        }
    }

    /**
     * 模型烘焙线程平移和裁剪静态网格。跨格面在边界插值 UV，共面表面归法线内侧的一格。
     * @param faces 以中段为原点的完整网格
     * @param offset 相对中段的格坐标，各轴范围 -1 到 1
     * @param expanded 是否包含独立侧格
     * @return 本格持有的面片，空交集返回空列表
     */
    static List<BakedQuad> slice(List<BakedQuad> faces, BlockPos offset, boolean expanded) {
        if (faces.isEmpty()) return List.of();
        var out = new ArrayList<BakedQuad>();
        int[] shifts = {offset.getX(), offset.getY(), offset.getZ()};
        faceLoop:
        for (var face : faces) {
            int[] vertices = face.getVertices();
            int stride = vertices.length / 4;
            for (int axis = 0; axis < 3; axis++) {
                if (!expanded && axis != 1) continue;
                float lo = Float.POSITIVE_INFINITY, hi = Float.NEGATIVE_INFINITY;
                for (int i = axis; i < vertices.length; i += stride) {
                    float v = Float.intBitsToFloat(vertices[i]) - shifts[axis];
                    lo = Math.min(lo, v);
                    hi = Math.max(hi, v);
                }
                if (hi < 0 || lo > 1) continue faceLoop;
                if (lo == hi) {
                    boolean positive = face.getDirection().getAxis().ordinal() == axis
                        && face.getDirection().getAxisDirection() == Direction.AxisDirection.POSITIVE;
                    if (lo == 0 && shifts[axis] > -1 && positive || lo == 1 && shifts[axis] < 1 && !positive) continue faceLoop;
                }
            }
            if (!offset.equals(BlockPos.ZERO)) {
                vertices = vertices.clone();
                for (int i = 0; i < vertices.length; i += stride) {
                    for (int axis = 0; axis < 3; axis++) {
                        vertices[i + axis] = Float.floatToRawIntBits(Float.intBitsToFloat(vertices[i + axis]) - shifts[axis]);
                    }
                }
                face = new BakedQuad(vertices, face.getTintIndex(), face.getDirection(), face.getSprite(),
                    face.isShade(), face.hasAmbientOcclusion());
            }
            YuushyaLocalModel.clip(face, true, out, !expanded);
        }
        return List.copyOf(out);
    }

    /**
     * 区块网格线程使用来源装饰物的渲染层，让透明窗和镂空纹理按完整模型绘制。
     * @param state 当前主列或侧格
     * @param random 渲染随机源
     * @param data 模型数据
     * @return 完整模型声明的渲染层
     */
    @Override
    public @NotNull ChunkRenderTypeSet getRenderTypes(@NotNull BlockState state, @NotNull RandomSource random, @NotNull ModelData data) {
        return originalModel.getRenderTypes(state.getBlock() instanceof YuushyaPartBlock
            ? YuushyaPartBlock.owner(state) : state, random, data);
    }

    /**
     * 渲染线程读取单格网格。
     * @param state 方块状态，物品路径可为空
     * @param side 剔除方向，空值表示常显面
     * @param random 渲染随机源，静态模型无需取样
     * @return 该方向在本段的面片，无面片时为空列表
     */
    @Override
    public @NotNull List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side, @NotNull RandomSource random) {
        return side == null ? unculled : culled.get(side);
    }

    /**
     * 区块网格线程向战损模型提供单格网格。
     * @param state 方块状态，物品路径可为空
     * @param side 剔除方向，空值表示常显面
     * @param random 渲染随机源
     * @param data 模型数据，战损由外层包装处理
     * @param layer 中段模型声明的渲染层，空值表示全部
     * @return 与静态单层模型一致的分段面片
     */
    @Override
    public @NotNull List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side, @NotNull RandomSource random,
            @NotNull ModelData data, @Nullable RenderType layer) {
        return getQuads(state, side, random);
    }
}

package io.github.sweetzonzi.voxel_carve.client;

import io.github.sweetzonzi.voxel_carve.core.VoxelSolidMaskCache;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.ChunkRenderTypeSet;
import net.neoforged.neoforge.client.model.BakedModelWrapper;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.client.model.data.ModelProperty;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * 地形微体素破坏的客户端方块模型包装器。
 * <p>
 * 无损 Section 在 {@link #getModelData} 入口即 O(1) 早退；邻块暴露面由 {@link ClientVoxelDamage}
 * 在状态写入时预计算缓存，区块网格线程仅在命中预计算位时才核对 {@link Block#shouldRenderFace}。
 */
public final class VoxelDamageBakedModel extends BakedModelWrapper<BakedModel> {

    /** 传递至 {@link #getQuads} 的单方块微体素损伤快照。 */
    public static final class DamageData {
        public final @Nullable long[] holes;
        public final int version;
        public final @Nullable long[] solid;
        /** 需补绘的原本被邻块剔除的外表面位掩码（bit {@code dir.get3DDataValue()}）。 */
        public final int revealedFaceBits;
        public final int scorchLevel;
        /** 6-bit 未受损实心邻块掩码（bit {@code dir.get3DDataValue()}），用于内壁焦黑的切向边缘羽化。 */
        public final int cleanNeighborMask;

        public DamageData(
            @Nullable long[] holes,
            int version,
            @Nullable long[] solid,
            int revealedFaceBits,
            int scorchLevel,
            int cleanNeighborMask
        ) {
            this.holes = holes;
            this.version = version;
            this.solid = solid;
            this.revealedFaceBits = revealedFaceBits;
            this.scorchLevel = scorchLevel;
            this.cleanNeighborMask = cleanNeighborMask;
        }
    }

    public static final ModelProperty<DamageData> DAMAGE_PROPERTY = new ModelProperty<>();
    private static final Direction[] BY_3D_DATA = {
        Direction.DOWN, Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST
    };

    public VoxelDamageBakedModel(@NotNull BakedModel original) {
        super(original);
    }

    @Override
    public @NotNull ModelData getModelData(
        @NotNull BlockAndTintGetter level,
        @NotNull BlockPos pos,
        @NotNull BlockState state,
        @NotNull ModelData modelData
    ) {
        ModelData base = originalModel.getModelData(level, pos, state, modelData);
        if (!ClientVoxelDamage.INSTANCE.affectsSection(pos)) return base;

        ClientVoxelDamage.ClientBlockDamage self = ClientVoxelDamage.INSTANCE.get(pos);
        int candidateBits = ClientVoxelDamage.INSTANCE.getExposedNeighborFaceMask(pos);
        int revealedBits = 0;
        if (candidateBits != 0) {
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            int remaining = candidateBits;
            while (remaining != 0) {
                int dirIdx = Integer.numberOfTrailingZeros(remaining);
                remaining &= (remaining - 1);
                Direction face = BY_3D_DATA[dirIdx];
                cursor.setWithOffset(pos, face);
                if (!Block.shouldRenderFace(state, level, pos, face, cursor)) {
                    revealedBits |= (1 << dirIdx);
                }
            }
        }
        if (self == null && revealedBits == 0) return base;

        int cleanNeighborMask = 0;
        if (self != null && self.scorchLevel > 0) {
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int dirIdx = 0; dirIdx < BY_3D_DATA.length; dirIdx++) {
                if ((candidateBits & (1 << dirIdx)) != 0) continue;
                cursor.setWithOffset(pos, BY_3D_DATA[dirIdx]);
                BlockState nb = level.getBlockState(cursor);
                if (!nb.isAir() && !nb.canBeReplaced()) {
                    cleanNeighborMask |= (1 << dirIdx);
                }
            }
        }

        long[] solid = self != null ? VoxelSolidMaskCache.getMask(state) : null;
        DamageData payload = new DamageData(
            self != null ? self.holes : null,
            self != null ? self.version : 0,
            solid,
            revealedBits,
            self != null ? self.scorchLevel : 0,
            cleanNeighborMask
        );
        return base.derive().with(DAMAGE_PROPERTY, payload).build();
    }

    @Override
    public @NotNull List<BakedQuad> getQuads(
        @Nullable BlockState state,
        @Nullable Direction side,
        @NotNull RandomSource random,
        @NotNull ModelData extraData,
        @Nullable RenderType renderType
    ) {
        DamageData damage = extraData.get(DAMAGE_PROPERTY);
        List<BakedQuad> originals = originalModel.getQuads(state, side, random, extraData, renderType);
        if (damage == null || state == null) return originals;

        VoxelDamageMeshBuilder.CacheKey cacheKey = null;
        if (damage.holes != null && damage.version > 0) {
            cacheKey = new VoxelDamageMeshBuilder.CacheKey(
                state,
                damage.version,
                damage.revealedFaceBits,
                side != null ? side.ordinal() : -1,
                renderType,
                damage.scorchLevel,
                damage.cleanNeighborMask
            );
            List<BakedQuad> cached = VoxelDamageMeshBuilder.getCachedQuads(cacheKey);
            if (cached != null) return cached;
        }

        float scorch = damage.scorchLevel / 15f;
        List<BakedQuad> built = new ArrayList<>(originals.size() + 8);
        appendSurfaceQuads(originals, damage.holes, scorch, built);

        if (side == null) {
            int revealed = damage.revealedFaceBits;
            while (revealed != 0) {
                int dirIdx = Integer.numberOfTrailingZeros(revealed);
                revealed &= (revealed - 1);
                Direction face = BY_3D_DATA[dirIdx];
                appendSurfaceQuads(originalModel.getQuads(state, face, random, extraData, renderType), damage.holes, scorch, built);
            }
            if (damage.holes != null && damage.solid != null && isPrimaryLayer(state, random, extraData, renderType)) {
                TextureAtlasSprite sprite = originalModel.getParticleIcon(extraData);
                VoxelDamageMeshBuilder.buildInteriorWalls(
                    damage.solid, damage.holes, sprite, -1, built, scorch, damage.cleanNeighborMask
                );
            }
        }

        if (cacheKey != null) {
            VoxelDamageMeshBuilder.putCachedQuads(cacheKey, built);
        }
        return built;
    }

    private static void appendSurfaceQuads(
        List<BakedQuad> source,
        @Nullable long[] holes,
        float scorch,
        List<BakedQuad> out
    ) {
        if (holes == null) {
            out.addAll(source);
            return;
        }
        for (BakedQuad quad : source) {
            VoxelDamageMeshBuilder.cutOuterQuad(quad, holes, out, scorch);
        }
    }

    private boolean isPrimaryLayer(
        BlockState state,
        RandomSource random,
        ModelData data,
        @Nullable RenderType renderType
    ) {
        if (renderType == null) return true;
        ChunkRenderTypeSet types = originalModel.getRenderTypes(state, random, data);
        if (types.isEmpty()) return renderType == RenderType.solid();
        return renderType == types.iterator().next();
    }
}

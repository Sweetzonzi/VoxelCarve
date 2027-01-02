package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import net.diebuddies.compat.SableCreate;
import net.diebuddies.physics.Mesh;
import net.diebuddies.physics.PhysicsEntity;
import net.diebuddies.physics.StarterClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Vector2f;
import org.joml.Vector3f;

import java.util.BitSet;

/** 在 Physics Mod 客户端更新阶段构建剩余材料的表面和凸包采样点。 */
public final class PhysicsFragmentModel {
    private PhysicsFragmentModel() {}

    /**
     * 渲染线程为独立碎片创建方块刚体的描述。顶点按方块局部坐标取材质，平移到碎片中心后交给物理世界。
     * @param level 当前客户端世界
     * @param pos 方块消失前的位置，单位为格
     * @param state 碎片的来源材质
     * @param piece 一个非空连通片的体素位序
     * @return 可交给 PhysicsWorld 的独立模型，显存和刚体寿命由物理模组管理
     */
    public static PhysicsEntity create(ClientLevel level, BlockPos pos, BlockState state, int[] piece) {
        var mc = Minecraft.getInstance();
        var entity = new PhysicsEntity(PhysicsEntity.Type.BLOCK, state);
        var model = entity.models.getFirst();
        model.texture = mc.getBlockRenderer().getBlockModel(state).getParticleIcon();
        model.textureID = mc.getTextureManager().getTexture(model.texture.atlasLocation()).getId();
        entity.setColor(mc.getBlockColors().getColor(state, level, pos, 0));
        entity.getTransformation().translation(pos.getX(), pos.getY(), pos.getZ());
        entity.getOldTransformation().set(entity.getTransformation());
        var mesh = model.mesh = new Mesh();
        var filled = new BitSet(4096);
        for (int index : piece) filled.set(index);
        int[] rows = new int[17 * 16];
        for (int axis = 0; axis < 3; axis++) {
            surface(mesh, piece, filled, rows, axis, false);
            surface(mesh, piece, filled, rows, axis, true);
        }
        mesh.calculateOffset();
        if (StarterClient.iris || StarterClient.optifabric) mesh.calculatePBRData(false);
        if (mesh.positions.size() > 64) model.physicsMesh = hull(mesh);
        // 相邻碎片在切面上共享顶点，碰撞体略向内收，避免入世时挤飞。
        entity.enlargeHitbox.set(0.92f);
        if (StarterClient.sable) SableCreate.transformPhysicsEntity(level, pos, entity);
        DebrisHeat.fragment(entity, state, pos, piece);
        return entity;
    }

    /**
     * 渲染线程收集指定朝向的外露面，以 16 位行掩码将同一平面上相邻小面合成矩形。
     * @param mesh 当前碎片网格
     * @param piece 当前碎片体素位序
     * @param filled 当前碎片占用的单元
     * @param rows 17 个平面各 16 行的工作区，进入和退出时均为空
     * @param axis 法线轴，0 到 2 依次为 X、Y、Z
     * @param positive 是否朝坐标正向
     */
    private static void surface(Mesh mesh, int[] piece, BitSet filled, int[] rows, int axis, boolean positive) {
        int step = 1 << (4 * axis);
        for (int i : piece) {
            int c = (i >>> (4 * axis)) & 15;
            if (positive ? c < 15 && filled.get(i + step) : c > 0 && filled.get(i - step)) continue;
            int u = (i >>> (4 * ((axis + 1) % 3))) & 15;
            int v = (i >>> (4 * ((axis + 2) % 3))) & 15;
            rows[(c + (positive ? 1 : 0)) * 16 + v] |= 1 << u;
        }
        for (int row = 0; row < rows.length; row++) {
            while (rows[row] != 0) {
                int u = Integer.numberOfTrailingZeros(rows[row]);
                int width = Integer.numberOfTrailingZeros(~(rows[row] >>> u));
                int strip = ((1 << width) - 1) << u;
                int v = row & 15;
                int height = 1;
                while (v + height < 16 && (rows[row + height] & strip) == strip) height++;
                for (int n = 0; n < height; n++) rows[row + n] &= ~strip;
                int base = mesh.positions.size();
                for (int j = 0; j < 4; j++) {
                    int k = positive ? j : (4 - j) & 3;
                    var p = new Vector3f();
                    p.setComponent(axis, (row >>> 4) / 16f);
                    p.setComponent((axis + 1) % 3, (u + (k == 1 || k == 2 ? width : 0)) / 16f);
                    p.setComponent((axis + 2) % 3, (v + (k >= 2 ? height : 0)) / 16f);
                    mesh.positions.add(p);
                    mesh.normals.add(new Vector3f().setComponent(axis, positive ? 1f : -1f));
                    mesh.uvs.add(switch (axis) {
                        case 0 -> new Vector2f(positive ? 1 - p.z : p.z, 1 - p.y);
                        case 1 -> new Vector2f(p.x, positive ? p.z : 1 - p.z);
                        default -> new Vector2f(positive ? p.x : 1 - p.x, 1 - p.y);
                    });
                }
                mesh.indices.add(base);
                mesh.indices.add(base + 1);
                mesh.indices.add(base + 2);
                mesh.indices.add(base);
                mesh.indices.add(base + 2);
                mesh.indices.add(base + 3);
            }
        }
    }

    /**
     * 渲染线程沿 26 个方向选取凸包支撑点，限制传给 PhysX 的点数。
     * @param mesh 已移至自身中心的非空碎片网格
     * @return 与可见网格共用局部坐标的碰撞点集
     */
    private static Mesh hull(Mesh mesh) {
        var result = new Mesh();
        for (int i = 0; i < 27; i++) {
            if (i == 13) continue;
            int x = i % 3 - 1, y = (i / 3) % 3 - 1, z = (i / 9) - 1;
            Vector3f best = mesh.positions.getFirst();
            float max = Float.NEGATIVE_INFINITY;
            for (var p : mesh.positions) {
                float dot = p.dot(x, y, z);
                if (dot > max) {
                    best = p;
                    max = dot;
                }
            }
            if (!result.positions.contains(best)) result.positions.add(best);
        }
        return result;
    }
}

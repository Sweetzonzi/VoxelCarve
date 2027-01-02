package io.github.sweetzonzi.voxel_carve.client.physicsmod;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import io.github.sweetzonzi.voxel_carve.VoxelCarve;
import net.diebuddies.physics.Model;
import net.diebuddies.physics.PhysicsEntity;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;

/** 物理碎屑的非照明热层，使用当前物理模组顶点数组、纹理、深度测试与透明混合。 */
public final class DebrisHeatRenderer {
    private static final Matrix4f IDENTITY = new Matrix4f();
    private static ShaderInstance shader;
    private static int heatLocation;
    private static int directBlastLocation;
    private static int offsetLocation;
    private static int gridLocation;

    private DebrisHeatRenderer() {}

    /**
     * 客户端加载阶段交给游戏管理着色器生命周期，资源不可用时使用调色路径。
     * @param event 客户端着色器注册事件
     */
    public static void register(RegisterShadersEvent event) {
        shader = null;
        try {
            var id = ResourceLocation.fromNamespaceAndPath(VoxelCarve.MOD_ID, "debris_heat");
            event.registerShader(new ShaderInstance(event.getResourceProvider(), id, DefaultVertexFormat.NEW_ENTITY),
                    loaded -> {
                        if (loaded.MODEL_VIEW_MATRIX != null && loaded.PROJECTION_MATRIX != null
                                && loaded.TEXTURE_MATRIX != null && loaded.COLOR_MODULATOR != null) {
                            heatLocation = GL32C.glGetUniformLocation(loaded.getId(), "FragmentHeat");
                            directBlastLocation = GL32C.glGetUniformLocation(loaded.getId(), "DirectBlast");
                            offsetLocation = GL32C.glGetUniformLocation(loaded.getId(), "LocalOffset");
                            gridLocation = GL32C.glGetUniformLocation(loaded.getId(), "HeatGrid[0]");
                            if (heatLocation >= 0 && offsetLocation >= 0 && gridLocation >= 0) shader = loaded;
                        }
                    });
        } catch (IOException e) {
            VoxelCarve.LOGGER.warn("Cannot load debris heat shader, using particle tint", e);
        }
    }

    /**
     * 渲染线程检查当前资源是否支持独立绘制。
     * @return 当前热层程序就绪时为真
     */
    public static boolean available() {
        return shader != null;
    }

    /**
     * 渲染线程在物理模组绘制之后使用同一组顶点，保留纹理细节和实体淡出透明度。
     * @param pose 插值后的模型视图矩阵，仅读取
     * @param entity 当前绘制的物理实体
     * @param model 含局部网格与纹理变换的物理模型
     * @param color 非预乘黑体 ARGB
     * @param first 当前网格首个顶点的索引
     * @param count 当前网格顶点数，三角形列表
     */
    public static void draw(Matrix4f pose, PhysicsEntity entity, Model model, int color, int first, int count) {
        var texture = model.textureMatrix;
        var previous = RenderSystem.getShader();
        if (previous == null || shader == null) return;
        // 物理模组在同一批网格之间缓存了光照和纹理矩阵，热层只切换程序，不改动该批次的缓存。
        GL32C.glUseProgram(shader.getId());
        try (var stack = MemoryStack.stackPush()) {
            var data = stack.mallocFloat(16);
            GL32C.glUniformMatrix4fv(shader.MODEL_VIEW_MATRIX.getLocation(), false, pose.get(data));
            GL32C.glUniformMatrix4fv(shader.PROJECTION_MATRIX.getLocation(), false, RenderSystem.getProjectionMatrix().get(data));
            GL32C.glUniformMatrix4fv(shader.TEXTURE_MATRIX.getLocation(), false, (texture == null ? IDENTITY : texture).get(data));
            float opacity = RenderSystem.getShaderColor()[3];
            var heat = DebrisHeat.lookup(entity);
            if (heat != null && heat.seed() > 0) {
                float elapsed = Math.max(0, System.currentTimeMillis() - heat.bornMs()) * 0.001f;
                GL32C.glUniform4f(heatLocation, heat.initial(), elapsed * heat.invTau(), heat.seed(),
                        heat.field() == null ? 1 : heat.blast() / heat.peak());
                GL32C.glUniform1i(directBlastLocation, heat.directBlast() ? 1 : 0);
                if (heat.field() != null) {
                    var offset = model.mesh.offset;
                    GL32C.glUniform4f(offsetLocation, offset.x, offset.y, offset.z, 1.45f / heat.peak());
                    GL32C.glUniform4iv(gridLocation, heat.field().packed());
                }
                GL32C.glUniform4f(shader.COLOR_MODULATOR.getLocation(), 1, 1, 1, opacity);
            } else {
                GL32C.glUniform4f(heatLocation, 0, 0, 0, 0);
                GL32C.glUniform4f(shader.COLOR_MODULATOR.getLocation(),
                        (color >> 16 & 255) / 255f, (color >> 8 & 255) / 255f, (color & 255) / 255f,
                        (color >>> 24) / 255f * opacity);
            }
            GL32C.glDrawArrays(GL32C.GL_TRIANGLES, first, count);
        } finally {
            GL32C.glUseProgram(previous.getId());
        }
    }
}

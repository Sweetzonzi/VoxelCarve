package io.github.sweetzonzi.voxel_carve.client.yuushya;

import io.github.sweetzonzi.voxel_carve.client.VoxelDamageMeshBuilder;
import io.github.sweetzonzi.voxel_carve.core.VoxelBitMath;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 使用方块顶点格式验证跨格贴图裁剪，测试线程无需启动渲染器。 */
class YuushyaLocalModelTest {
    /** 测试线程对照实际破口裁剪，薄面两侧各缺一个单元，紧邻的实体表面保持完整。 */
    @Test
    void cutsBothSidesOfBoundarySheetButPreservesSolidBacking() {
        var quad = panel(0, 0, 1, 0, 1, 1, 0, 1);
        int[] data = quad.getVertices();
        for (int i = 2; i < data.length; i += 8) data[i] = Float.floatToRawIntBits(0.5f);
        int[] intact = data.clone();
        for (int z : List.of(7, 8)) {
            long[] holes = new long[VoxelBitMath.WORD_COUNT];
            VoxelBitMath.setBit(holes, 5, 6, z);
            long[] solid = holes.clone();
            for (var dir : List.of(Direction.NORTH, Direction.SOUTH)) {
                var face = new BakedQuad(data, -1, dir, null, true, false);
                var sliced = new ArrayList<BakedQuad>();
                VoxelDamageMeshBuilder.cutOuterQuad(face, holes, sliced, 0);
                var result = YuushyaLocalModel.cutSheets(sliced, solid, holes);
                assertEquals(255./256, area(result, true), 1e-6);
            }
            assertArrayEquals(holes, solid);
            assertArrayEquals(intact, data);
            VoxelBitMath.setBit(solid, 5, 6, 15 - z);
            assertEquals(List.of(quad), YuushyaLocalModel.cutSheets(List.of(quad), solid, holes));
        }
    }

    /** 测试线程验证三格宽的表面，中心开洞时左右外伸区域的 UV 和面积保持完整。 */
    @Test
    void keepsBothWingsAndTheirTextureCoordinates() {
        BakedQuad face = panel(-1, 0, 2, 0, 2, 1, -1, 1);
        var inside = new ArrayList<BakedQuad>();
        var outside = new ArrayList<BakedQuad>();
        YuushyaLocalModel.clip(face, true, inside);
        YuushyaLocalModel.clip(face, false, outside);
        assertEquals(1, area(inside, true), 1e-6);
        assertEquals(2, area(outside, false), 1e-6);
        assertEquals(2, outside.size());
    }

    /** 测试线程检查斜向四边形的跨角裁剪，内外多边形拼接后覆盖完整菱形。 */
    @Test
    void preservesWindingAcrossAllFourBoundaries() {
        BakedQuad face = panel(0.5f, -0.25f, 1.25f, 0.5f, 0.5f, 1.25f, -0.25f, 0.5f);
        var inside = new ArrayList<BakedQuad>();
        var outside = new ArrayList<BakedQuad>();
        YuushyaLocalModel.clip(face, true, inside);
        YuushyaLocalModel.clip(face, false, outside);
        assertEquals(0.875, area(inside, true), 1e-6);
        assertEquals(0.25, area(outside, false), 1e-6);
    }

    /** 测试线程检查边界共面部分归本格，贴边的格外部分只绘制一次。 */
    @Test
    void ownsTheBoundaryExactlyOnce() {
        BakedQuad local = panel(0, 0, 1, 0, 1, 1, 0, 1);
        BakedQuad outer = panel(1, 0, 2, 0, 2, 1, 1, 1);
        var inside = new ArrayList<BakedQuad>();
        var outside = new ArrayList<BakedQuad>();
        for (var face : List.of(local, outer)) {
            YuushyaLocalModel.clip(face, true, inside);
            YuushyaLocalModel.clip(face, false, outside);
        }
        assertEquals(List.of(local), inside);
        assertEquals(List.of(outer), outside);
    }

    /** 测试线程验证三段贴图衔接、水平外伸范围和共享输入面片的完整性。 */
    @Test
    void slicesColumnAtBothSeamsWithoutLosingOverhangs() {
        var face = panel(-0.25f, -1, 1.25f, -1, 1.25f, 2, -0.25f, 2);
        var intact = face.getVertices().clone();
        for (int layer = -1; layer <= 1; layer++) {
            var faces = YuushyaColumnModel.slice(List.of(face), new BlockPos(0, layer, 0), false);
            assertEquals(1, faces.size());
            var data = faces.getFirst().getVertices();
            for (int i = 0; i < data.length; i += 8) {
                float x = Float.intBitsToFloat(data[i]), y = Float.intBitsToFloat(data[i + 1]);
                assertTrue(x == -0.25f || x == 1.25f);
                assertTrue(y == 0 || y == 1);
                assertEquals(0.5 + x / 8, Float.intBitsToFloat(data[i + 4]), 1e-6);
                assertEquals(0.5 - (y + layer) / 4, Float.intBitsToFloat(data[i + 5]), 1e-6);
            }
        }
        assertArrayEquals(intact, face.getVertices());
    }

    /** 测试线程检查车顶跨四格时共享的 UV、面片归属和局部坐标，确保拼接处没有重叠面。 */
    @Test
    void slicesRoofIntoFourCellsWithContinuousTexture() {
        var data = panel(-1, 0, -1, 2, 1, 2, 1, 0).getVertices();
        for (int i = 0; i < data.length; i += 8) {
            data[i + 2] = data[i + 1];
            data[i + 1] = Float.floatToRawIntBits(1);
        }
        var roof = new BakedQuad(data, -1, Direction.UP, null, true, false);
        int[] intact = data.clone();
        for (int x = -1; x <= 0; x++) {
            for (int z = 0; z <= 1; z++) {
                var offset = new BlockPos(x, 0, z);
                assertTrue(YuushyaColumnModel.slice(List.of(roof), offset.above(), true).isEmpty());
                var faces = YuushyaColumnModel.slice(List.of(roof), offset, true);
                assertEquals(1, faces.size());
                int[] vertices = faces.getFirst().getVertices();
                int corners = 0;
                for (int i = 0; i < vertices.length; i += 8) {
                    float u = Float.intBitsToFloat(vertices[i]), v = Float.intBitsToFloat(vertices[i + 2]);
                    assertTrue((u == 0 || u == 1) && (v == 0 || v == 1));
                    corners |= 1 << (int) (u + v * 2);
                    assertEquals(1, Float.intBitsToFloat(vertices[i + 1]));
                    assertEquals(0.5 + (x + u) / 8, Float.intBitsToFloat(vertices[i + 4]), 1e-6);
                    assertEquals(0.5 - (z + v) / 4, Float.intBitsToFloat(vertices[i + 5]), 1e-6);
                }
                assertEquals(15, corners);
            }
        }
        assertArrayEquals(intact, data);
    }

    /** 测试线程检查接缝处共面顶底面分别由面朝向内侧的段绘制一次。 */
    @Test
    void assignsCoplanarColumnFacesToExactlyOneLayer() {
        for (int seam : List.of(0, 1)) {
            int[] raw = panel(0, 0, 1, 0, 1, 1, 0, 1).getVertices();
            for (int i = 0; i < raw.length; i += 8) {
                raw[i + 2] = raw[i + 1];
                raw[i + 1] = Float.floatToRawIntBits(seam);
            }
            for (var dir : List.of(Direction.DOWN, Direction.UP)) {
                var face = new BakedQuad(raw, -1, dir, null, true, false);
                for (int layer = -1; layer <= 1; layer++) {
                    int owner = dir == Direction.UP ? seam - 1 : seam;
                    assertEquals(layer == owner ? 1 : 0, YuushyaColumnModel.slice(List.of(face), new BlockPos(0, layer, 0), false).size());
                }
            }
        }
    }

    /**
     * 测试线程在 Z 正边界构造带线性 UV 的面片。
     * @param xy 四个顶点的 X、Y 坐标，单位为格
     * @return 不参与纹理采样的合成面片
     */
    private static BakedQuad panel(float... xy) {
        int[] data = new int[32];
        for (int i = 0; i < 4; i++) {
            float x = xy[i * 2], y = xy[i * 2 + 1];
            data[i * 8] = Float.floatToRawIntBits(x);
            data[i * 8 + 1] = Float.floatToRawIntBits(y);
            data[i * 8 + 2] = Float.floatToRawIntBits(1);
            data[i * 8 + 4] = Float.floatToRawIntBits(0.5f + x / 8);
            data[i * 8 + 5] = Float.floatToRawIntBits(0.5f - y / 4);
        }
        return new BakedQuad(data, -1, Direction.SOUTH, null, true, false);
    }

    /**
     * 测试线程核对裁剪后的顶点范围、UV 和面绕序。
     * @param faces 同一片区域输出的面片
     * @param inside 为 true 时检查本格交集，否则检查外伸部分
     * @return 面片的有向面积和，单位为平方格
     */
    private static double area(List<BakedQuad> faces, boolean inside) {
        double total = 0;
        for (var face : faces) {
            int[] d = face.getVertices();
            double sum = 0;
            for (int i = 0; i < d.length; i += 8) {
                int j = (i + 8) % d.length;
                float x = Float.intBitsToFloat(d[i]), y = Float.intBitsToFloat(d[i + 1]);
                if (inside) assertTrue(x >= 0 && x <= 1 && y >= 0 && y <= 1);
                else assertTrue(x <= 0 || x >= 1 || y <= 0 || y >= 1);
                assertEquals(0.5 + x / 8, Float.intBitsToFloat(d[i + 4]), 1e-6);
                assertEquals(0.5 - y / 4, Float.intBitsToFloat(d[i + 5]), 1e-6);
                sum += x * Float.intBitsToFloat(d[j + 1]) - y * Float.intBitsToFloat(d[j]);
            }
            assertTrue(sum > 0);
            total += sum / 2;
        }
        return total;
    }
}

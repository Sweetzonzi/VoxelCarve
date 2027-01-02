package io.github.sweetzonzi.voxel_carve.compat.yuushya;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

import static org.junit.jupiter.api.Assertions.*;

/** 无需安装 Yuushya 的公共端模型解析测试，使用最小资源夹具。 */
class YuushyaModelShapesTest {
    @TempDir Path assets;

    /**
     * 测试线程检查父模型、非中心旋转轴、状态朝向和不足一像素的材料。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void inheritsAndRotatesSmallElementsAroundTheirOwnPivot() throws IOException {
        write("models/base", """
            {"elements":[{"from":[1,2,3],"to":[2,3,3.25],
            "rotation":{"axis":"z","angle":90,"origin":[4,4,4]}}]}
            """);
        write("models/child", """
            {"parent":"yuushya:base"}
            """);
        write("blockstates/test", """
            {"variants":{"north":{"model":"yuushya:child"},"east":{"model":"yuushya:child","y":90},
                         "up":{"model":"yuushya:child","x":90}}}
            """);
        var result = new YuushyaModelShapes(assets).resolve("test", Set.of("north", "east", "up"));
        assertEquals(new AABB(5./16, 1./16, 3./16, 6./16, 2./16, 3.25/16), result.get("north").bounds());
        assertEquals(new AABB(12.75/16, 1./16, 5./16, 13./16, 2./16, 6./16), result.get("east").bounds());
        assertEquals(new AABB(5./16, 3./16, 14./16, 6./16, 3.25/16, 15./16), result.get("up").bounds());
    }

    /**
     * 测试线程检查格外空交集、空模型、不支持的旋转、缺失变体和循环继承均按完整 ID 回退。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void rejectsTheWholeBlockIfOneVariantIsUnsafe() throws IOException {
        write("blockstates/test", """
            {"variants":{"a":{"model":"yuushya:unit"},"b":{"model":"yuushya:other"}}}
            """);
        write("models/unit", """
            {"elements":[{"from":[0,0,0],"to":[1,1,1]}]}
            """);
        assertTrue(new YuushyaModelShapes(assets).resolve("test", Set.of("a")).isEmpty());
        for (String other : new String[]{
            "{\"elements\":[{\"from\":[5,5,5],\"to\":[8,8,8],\"rotation\":{\"axis\":\"y\",\"angle\":30,\"origin\":[5,5,5]}}]}",
            "{\"elements\":[{\"from\":[5,5,5],\"to\":[8,8,8],\"rotation\":{\"axis\":\"y\",\"angle\":45,\"origin\":[5,5,5],\"rescale\":true}}]}",
            "{\"parent\":\"yuushya:other\"}",
            "{\"elements\":[{\"from\":[0,16,0],\"to\":[16,18.0001,16]}]}",
            "{\"elements\":[{\"from\":[-2.0001,0,0],\"to\":[0,1,1]}]}",
            "{\"elements\":[]}",
            "{\"elements\":[{\"from\":[0,19,0],\"to\":[16,19,16]}]}",
            "{\"elements\":[{\"from\":[16,0,0],\"to\":[21,6,3],\"rotation\":{\"axis\":\"x\",\"angle\":-22.5,\"origin\":[0,0,0]}}]}"
        }) {
            write("models/other", other);
            assertTrue(new YuushyaModelShapes(assets).resolve("test", Set.of("a", "b")).isEmpty(), other);
        }
    }

    /**
     * 测试线程验证贴面顺序、多层覆盖、正负方向和状态旋转，补厚只发生在投影范围内。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void fillsOnlyTheGapBetweenEachPlaneAndItsSupport() throws IOException {
        write("blockstates/test", """
            {"variants":{"north":{"model":"yuushya:panel"},"east":{"model":"yuushya:panel","y":90}}}
            """);
        write("models/panel", """
            {"elements":[
                {"from":[4,4,12.5],"to":[8,8,12.5]},
                {"from":[4,4,12.1],"to":[8,8,12.1]},
                {"from":[4,4,11.9],"to":[8,8,11.9]},
                {"from":[2,2,2],"to":[14,14,12]},
                {"from":[1.75,4,4],"to":[1.75,8,8]},
                {"from":[4,14.25,4],"to":[8,14.25,8]}
            ]}
            """);
        var shapes = new YuushyaModelShapes(assets).resolve("test", Set.of("north", "east"));
        var north = shapes.get("north");
        assertEquals(new AABB(1.75/16, 2./16, 2./16, 14./16, 14.25/16, 12.5/16), north.bounds());
        assertEquals(new AABB(3.5/16, 2./16, 1.75/16, 14./16, 14.25/16, 14./16), shapes.get("east").bounds());
        assertTrue(north.toAabbs().stream().anyMatch(b -> b.contains(6./16, 6./16, 12.4/16)));
        assertFalse(north.toAabbs().stream().anyMatch(b -> b.contains(9./16, 6./16, 12.4/16)));
        double volume = north.toAabbs().stream().mapToDouble(b -> b.getXsize() * b.getYsize() * b.getZsize()).sum();
        assertEquals((12 * 12 * 10 + 4 * 4 * (0.5 + 0.25 + 0.25)) / 4096., volume, 1e-10);
    }

    /**
     * 测试线程检查只有平面的模型在边界、跨格和朝向旋转时的单层占用，碰撞表保持资源键序。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void rasterizesStandalonePlanesAndSortsClippedModelProperties() throws IOException {
        write("blockstates/test", """
            {"variants":{"bottom":{"model":"yuushya:base"},"top":{"model":"yuushya:base","x":180},
                         "zpos=middle,xpos=east":{"model":"yuushya:span","y":90}}}
            """);
        write("models/base", """
            {"elements":[{"from":[0,0,0],"to":[16,0,16]}]}
            """);
        write("models/span", """
            {"elements":[{"from":[-4,3,8],"to":[20,5,8]}]}
            """);
        var parser = new YuushyaModelShapes(assets);
        var result = parser.resolve("test", Set.of("bottom", "top", "zpos=middle,xpos=east"));
        assertEquals(List.of(new AABB(0, 0, 0, 1, 1./16, 1)), result.get("bottom").toAabbs());
        assertEquals(List.of(new AABB(0, 15./16, 0, 1, 1, 1)), result.get("top").toAabbs());
        assertEquals(List.of(new AABB(7./16, 3./16, 0, 8./16, 5./16, 1)), result.get("zpos=middle,xpos=east").toAabbs());
        assertEquals(Set.of("xpos=east,zpos=middle"), parser.clippedVariants.get(ResourceLocation.parse("yuushya:test")));
    }

    /**
     * 测试线程检查独立薄面、角接触和多层薄面只占相交的体素，间隙保持空白。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void preservesDisconnectedPlanesWithoutBridgingTheirGaps() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:panel"}}}
            """);
        write("models/panel", """
            {"elements":[
              {"from":[2,2,2],"to":[14,14,12]},
              {"from":[3,3,16.1],"to":[6,6,16.1]},
              {"from":[3,3,13],"to":[6,6,13]},
              {"from":[0,0,12.25],"to":[2,2,12.25]},
              {"from":[1,3,12.25],"to":[2,6,12.25]},
              {"from":[1,3,13],"to":[2,6,13]}
            ]}
            """);
        var boxes = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").toAabbs();
        for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) {
            boolean body = x >= 2 && x < 14 && y >= 2 && y < 14 && z >= 2 && z < 12;
            boolean sheets = x >= 3 && x < 6 && y >= 3 && y < 6 && (z == 13 || z == 15);
            boolean corner = x < 2 && y < 2 && z == 12;
            boolean pair = x == 1 && y >= 3 && y < 6 && (z == 12 || z == 13);
            double px = (x + 0.5) / 16, py = (y + 0.5) / 16, pz = (z + 0.5) / 16;
            assertEquals(body || sheets || corner || pair, boxes.stream().anyMatch(b -> b.contains(px, py, pz)));
        }
    }

    /**
     * 测试线程检查退化为点或线的元素按整块回退，包括带有旋转的元素。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void rejectsDegeneratePlanes() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:panel"}}}
            """);
        for (String invalid : new String[]{
            "{\"from\":[3,3,12],\"to\":[3,6,12],\"rotation\":{\"axis\":\"x\",\"angle\":22.5,\"origin\":[3,3,12]}}",
            "{\"from\":[3,3,12],\"to\":[3,6,12]}",
            "{\"from\":[3,3,12],\"to\":[3,3,12]}"
        }) {
            write("models/panel", """
                {"elements":[{"from":[2,2,2],"to":[14,14,12]},%s]}
                """.formatted(invalid));
            assertTrue(new YuushyaModelShapes(assets).resolve("test", Set.of("")).isEmpty(), invalid);
        }
    }

    /**
     * 测试线程检查跨支柱的平面及超出精确补厚间距的贴面独立占用一层，支柱间空隙保持畅通。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void attachesWideAndOffsetPlanesWithoutFillingUnderneath() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:panel"}}}
            """);
        String supports = """
            {"from":[2,0,2],"to":[3,8,12]},{"from":[13,0,2],"to":[14,8,12]}
            """;
        String sheets = """
            {"from":[1,8,2],"to":[15,8,12]},{"from":[2,3,12.51],"to":[3,6,12.51]}
            """;
        for (String elements : List.of(supports + "," + sheets, sheets + "," + supports)) {
            write("models/panel", "{\"elements\":[" + elements + "]}");
            var boxes = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").toAabbs();
            for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) {
                boolean solid = (x == 2 || x == 13) && y < 8 && z >= 2 && z < 12;
                boolean top = x >= 1 && x < 15 && y == 8 && z >= 2 && z < 12;
                boolean front = x == 2 && y >= 3 && y < 6 && z == 12;
                double px = (x + 0.5) / 16, py = (y + 0.5) / 16, pz = (z + 0.5) / 16;
                assertEquals(solid || top || front, boxes.stream().anyMatch(b -> b.contains(px, py, pz)));
            }
        }
    }

    /**
     * 测试线程检查相邻盒合并后保留小数坐标，分离盒较多时按一次状态旋转生成完整网格。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void keepsPreciseMergedBarsAndRasterizesComplexVariants() throws IOException {
        write("blockstates/test", """
            {"variants":{"north":{"model":"yuushya:bars"},"east":{"model":"yuushya:bars","y":90}}}
            """);
        for (int width : new int[]{2, 1}) {
            var elements = new StringJoiner(",", "[", "]");
            var east = new HashSet<AABB>();
            for (int i = 0; i < 24; i++) {
                int x = i % 8 * 2;
                int y = i / 8 * 2;
                elements.add("""
                    {"from":[%d,%d,0.25],"to":[%d,%d,0.75]}
                    """.formatted(x, y, x + width, y + 1));
                east.add(new AABB(15./16, y/16., x/16., 1, (y + 1)/16., (x + 1)/16.));
            }
            write("models/bars", "{\"elements\":" + elements + "}");
            var shapes = new YuushyaModelShapes(assets).resolve("test", Set.of("north", "east"));
            if (width == 2) {
                assertEquals(3, shapes.get("north").toAabbs().size());
                assertEquals(new AABB(0, 0, 0.25/16, 1, 5./16, 0.75/16), shapes.get("north").bounds());
            } else {
                assertEquals(24, shapes.get("north").toAabbs().size());
                assertEquals(east, Set.copyOf(shapes.get("east").toAabbs()));
            }
        }
    }

    /**
     * 测试线程按候选的最终朝向比较随机几何，验证纹理和权重不干扰碰撞，裁剪策略也必须一致。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void acceptsOnlyMatchingOrientedRandomChoices() throws IOException {
        write("models/a", """
            {"elements":[{"from":[0,0,0],"to":[2,4,16]}]}
            """);
        write("models/b", """
            {"textures":{"side":"yuushya:paint"},"elements":[{"from":[0,0,14],"to":[16,4,16]}]}
            """);
        write("models/span", """
            {"elements":[{"from":[0,0,-4],"to":[2,4,16]}]}
            """);
        write("models/notch", """
            {"elements":[{"from":[0,0,0],"to":[2,4,4]},{"from":[0,0,12],"to":[2,4,16]}]}
            """);
        String template = """
            {"variants":{"single":{"model":"yuushya:span"},"random":%s}}
            """;
        var name = ResourceLocation.fromNamespaceAndPath("yuushya", "test");
        var keys = Set.of("single", "random");
        write("blockstates/test", template.formatted("""
            [{"model":"yuushya:a","weight":2},{"model":"yuushya:b","y":90}]
            """));
        var parser = new YuushyaModelShapes(assets);
        var valid = parser.resolve("test", keys);
        assertEquals(List.of(new AABB(0, 0, 0, 2./16, 4./16, 1)), valid.get("random").toAabbs());
        assertEquals(Set.of("single"), parser.clippedVariants.get(name));
        for (String bad : List.of("[]", "[null]", "[{\"model\":\"yuushya:a\"},{}]",
                "[{\"model\":\"yuushya:a\"},{\"model\":\"yuushya:b\"}]",
                "[{\"model\":\"yuushya:a\"},{\"model\":\"yuushya:span\"}]",
                "[{\"model\":\"yuushya:a\"},{\"model\":\"yuushya:notch\"}]")) {
            write("blockstates/test", template.formatted(bad));
            var invalid = new YuushyaModelShapes(assets);
            assertTrue(invalid.resolve("test", keys).isEmpty(), bad);
            assertFalse(invalid.clippedVariants.containsKey(name));
        }
    }

    /**
     * 测试线程检查合法直角旋转也必须满足本格边界，非直角小数不能按整数截断。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void checksBoundsAfterRotationAndRejectsFractionalStateAngles() throws IOException {
        write("models/unit", """
            {"elements":[{"from":[1,2,3],"to":[2,3,4]}]}
            """);
        write("models/outside", """
            {"elements":[{"from":[1,2,3],"to":[2,3,4],"rotation":{"axis":"z","angle":90,"origin":[0,0,0]}}]}
            """);
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:outside"}}}
            """);
        assertTrue(new YuushyaModelShapes(assets).resolve("test", Set.of("")).isEmpty());
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:unit","y":90.5}}}
            """);
        assertTrue(new YuushyaModelShapes(assets).resolve("test", Set.of("")).isEmpty());
    }

    /**
     * 测试线程验证极薄斜条与方格有面积交叠时保留材料，包围盒的空角保持可穿过。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void rasterizesTheRotatedElementInsteadOfItsBounds() throws IOException {
        write("blockstates/test", """
            {"variants":{"north":{"model":"yuushya:strip"},"up":{"model":"yuushya:strip","x":90,"y":90}}}
            """);
        write("models/strip", """
            {"elements":[{"from":[3,4,2.1],"to":[11,4.1,2.2],
              "rotation":{"axis":"z","angle":45,"origin":[3,4,2]}}]}
            """);
        var shapes = new YuushyaModelShapes(assets).resolve("test", Set.of("north", "up"));
        var north = shapes.get("north").toAabbs();
        assertTrue(north.stream().anyMatch(b -> b.contains(2.5/16, 4.5/16, 2.5/16)));
        assertTrue(north.stream().anyMatch(b -> b.contains(7.5/16, 8.5/16, 2.5/16)));
        assertFalse(north.stream().anyMatch(b -> b.contains(7.5/16, 4.5/16, 2.5/16)));
        assertFalse(north.stream().anyMatch(b -> b.contains(7.5/16, 8.5/16, 3.5/16)));
        var up = shapes.get("up").toAabbs();
        assertTrue(up.stream().anyMatch(b -> b.contains(8.5/16, 2.5/16, 7.5/16)));
        assertFalse(up.stream().anyMatch(b -> b.contains(4.5/16, 2.5/16, 7.5/16)));
    }

    /**
     * 测试线程检查斜面独立存在或与实体共存时都保留自身轮廓，元素顺序不影响体素。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void rasterizesInclinedSheetsIndependentlyOfSolidMaterial() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:panel"}}}
            """);
        String ribbon = """
            {"from":[3,3,12],"to":[6,6,12],"rotation":{"axis":"x","angle":22.5,"origin":[3,3,12]}}
            """;
        String body = """
            {"from":[2,2,2],"to":[14,14,12]}
            """;
        String extension = """
            {"from":[3,3,14],"to":[6,6,14],"rotation":{"axis":"x","angle":22.5,"origin":[3,3,14]}}
            """;
        write("models/panel", "{\"elements\":[" + ribbon + "," + body + "]}");
        var shape = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("");
        assertTrue(shape.toAabbs().stream().anyMatch(b -> b.contains(4.5/16, 5.5/16, 13.5/16)));
        write("models/panel", "{\"elements\":[" + ribbon + "]}");
        var sheet = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("");
        assertEquals(new AABB(3./16, 3./16, 12./16, 6./16, 6./16, 14./16), sheet.bounds());
        assertFalse(sheet.toAabbs().stream().anyMatch(b -> b.contains(4.5/16, 3.5/16, 13.5/16)));
        for (String elements : List.of(body + "," + ribbon + "," + extension, extension + "," + body + "," + ribbon)) {
            write("models/panel", "{\"elements\":[" + elements + "]}");
            var boxes = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").toAabbs();
            assertTrue(boxes.stream().anyMatch(b -> b.contains(4.5/16, 5.5/16, 15.5/16)));
            assertFalse(boxes.stream().anyMatch(b -> b.contains(4.5/16, 3.5/16, 13.5/16)));
        }
    }

    /**
     * 测试线程检查位于两行首尾的斜面与实体各占一个体素，行内空白不受影响。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void keepsSheetAndSolidOnOppositeEdges() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:panel"}}}
            """);
        write("models/panel", """
            {"elements":[
              {"from":[0,5,4],"to":[1,6,5]},
              {"from":[15.25,4.25,4.5],"to":[15.75,4.75,4.5],
               "rotation":{"axis":"z","angle":45,"origin":[15.5,4.5,4.5]}}
            ]}
            """);
        var boxes = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").toAabbs();
        assertEquals(Set.of(new AABB(0, 5./16, 4./16, 1./16, 6./16, 5./16),
            new AABB(15./16, 4./16, 4./16, 1, 5./16, 5./16)), Set.copyOf(boxes));
    }

    /**
     * 测试线程逐个核对斜转模型在状态旋转后的分离体素和同组的简单变体。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void preservesSeparatedVoxelsInRotatedVariant() throws IOException {
        write("blockstates/test", """
            {"variants":{"a":{"model":"yuushya:unit"},"b":{"model":"yuushya:dots","y":90}}}
            """);
        write("models/unit", """
            {"elements":[{"from":[0,0,0],"to":[1,1,1]}]}
            """);
        var dots = new StringJoiner(",", "[", "]");
        dots.add("""
            {"from":[0.25,0.25,0.25],"to":[0.75,0.75,0.75],
             "rotation":{"axis":"y","angle":-45,"origin":[0.5,0.5,0.5]}}
            """);
        var expected = new HashSet<AABB>();
        for (int i = 0; i < 64; i++) {
            int x = (i % 8) * 2;
            int z = (i / 8) * 2;
            if (i > 0) dots.add("{\"from\":[%d,0,%d],\"to\":[%d,1,%d]}".formatted(x, z, x + 1, z + 1));
            expected.add(new AABB((15 - z) / 16., 0, x / 16., (16 - z) / 16., 1./16, (x + 1) / 16.));
        }
        write("models/dots", "{\"elements\":" + dots + "}");
        var result = new YuushyaModelShapes(assets).resolve("test", Set.of("a", "b"));
        assertEquals(List.of(new AABB(0, 0, 0, 1./16, 1./16, 1./16)), result.get("a").toAabbs());
        assertEquals(expected, Set.copyOf(result.get("b").toAabbs()));
    }

    /**
     * 测试线程检查两侧整层越界的实体、贴边的部分实体以及一像素越界。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void foldsAxisAlignedOverhangWithoutSnappingOtherAxes() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:lip"}}}
            """);
        write("models/lip", """
            {"elements":[
              {"from":[-1,2.25,3.5],"to":[0,2.75,4.5]},
              {"from":[4,17,10],"to":[5,16,11]},
              {"from":[9,5,-0.1],"to":[10,6,0.25]}
            ]}
            """);
        var boxes = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").toAabbs();
        assertEquals(Set.of(
            new AABB(0, 2.25/16, 3.5/16, 1./16, 2.75/16, 4.5/16),
            new AABB(4./16, 15./16, 10./16, 5./16, 1, 11./16),
            new AABB(9./16, 5./16, 0, 10./16, 6./16, 1./16)
        ), Set.copyOf(boxes));
        write("models/lip", """
            {"elements":[{"from":[0,0,0],"to":[16,17,16]}]}
            """);
        assertEquals(new AABB(0, 0, 0, 1, 1, 1),
            new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").bounds());
    }

    /**
     * 测试线程检查完全位于格外的旋转实体和贴面投到同一边界层，方块朝向只旋转一次。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void foldsRotatedSolidAndSheetBeforeChangingFacing() throws IOException {
        write("blockstates/test", """
            {"variants":{"north":{"model":"yuushya:stud"},"up":{"model":"yuushya:stud","x":90}}}
            """);
        write("models/stud", """
            {"elements":[
              {"from":[3.25,-0.1,5.25],"to":[3.75,0,5.75],
               "rotation":{"axis":"y","angle":45,"origin":[3.5,0,5.5]}},
              {"from":[4.25,-0.11,5.25],"to":[4.75,-0.11,5.75],
               "rotation":{"axis":"y","angle":-45,"origin":[4.5,0,5.5]}}
            ]}
            """);
        var result = new YuushyaModelShapes(assets).resolve("test", Set.of("north", "up"));
        assertEquals(new AABB(3./16, 0, 5./16, 5./16, 1./16, 6./16), result.get("north").bounds());
        assertEquals(new AABB(3./16, 5./16, 15./16, 5./16, 6./16, 1), result.get("up").bounds());
    }

    /**
     * 测试线程检查旋转平面中的格外占用向最近的角压回，不能绕回另一侧或丢掉整条斜面。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void foldsNearbyCornersAndRejectsDisjointRotatedSolids() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:corner"}}}
            """);
        write("models/corner", """
            {"elements":[{"from":[-0.75,16.25,3],"to":[-0.25,16.75,5],
              "rotation":{"axis":"z","angle":22.5,"origin":[-0.5,16.5,4]}}]}
            """);
        var shape = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("");
        assertEquals(new AABB(0, 15./16, 3./16, 1./16, 1, 5./16), shape.bounds());
        write("models/corner", """
            {"elements":[{"from":[-3,16,3],"to":[0,19,5],
              "rotation":{"axis":"z","angle":45,"origin":[-1.5,17.5,4]}}]}
            """);
        assertTrue(new YuushyaModelShapes(assets).resolve("test", Set.of("")).isEmpty());
    }

    /**
     * 测试线程验证扶手和完全落在第二层的装饰条均压在本格边界，空座区域保持中空。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void foldsTwoPixelOverhangAtBothEnds() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:arms"}}}
            """);
        write("models/arms", """
            {"elements":[
                {"from":[-2,4,2],"to":[2,12,16]},
                {"from":[14,4,2],"to":[18,12,16]},
                {"from":[-2,12,4],"to":[-1,13,9]},
                {"from":[18,13,9],"to":[17,12,4]}
            ]}
            """);
        var shape = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("");
        assertEquals(new AABB(0, 4./16, 2./16, 1, 13./16, 1), shape.bounds());
        var boxes = shape.toAabbs();
        for (double x : new double[]{0.5, 15.5}) {
            assertTrue(boxes.stream().anyMatch(box -> box.contains(x/16, 12.5/16, 6./16)));
        }
        for (double x : new double[]{1.5, 14.5}) {
            assertTrue(boxes.stream().anyMatch(box -> box.contains(x/16, 10./16, 6./16)));
            assertFalse(boxes.stream().anyMatch(box -> box.contains(x/16, 12.5/16, 6./16)));
        }
        assertFalse(boxes.stream().anyMatch(box -> box.contains(0.5, 10./16, 6./16)));
    }

    /**
     * 测试线程检查旋转后越出一到两像素的投影及沿转轴压回的最外层体素。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void foldsSecondLayerAfterRotating() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:strip"}}}
            """);
        write("models/strip", """
            {"elements":[{"from":[0,0,0],"to":[3,3,3],
              "rotation":{"axis":"x","angle":-22.5,"origin":[0,0,0]}}]}
            """);
        assertEquals(new AABB(0, 0, 0, 3./16, 4./16, 3./16),
            new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").bounds());
        write("models/strip", """
            {"elements":[{"from":[-1,15,17],"to":[1,17,18],
              "rotation":{"axis":"z","angle":45,"origin":[0,16,4]}}]}
            """);
        assertEquals(new AABB(0, 14./16, 15./16, 2./16, 1, 1),
            new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("").bounds());
    }

    /**
     * 测试线程检查跨格实体的交集、纯格外贴面及恰好接触格边的实体，结果与模型元素顺序无关。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void clipsTheWholeModelWithoutProjectingItsOuterPieces() throws IOException {
        write("blockstates/test", """
            {"variants":{"north":{"model":"yuushya:span"},"east":{"model":"yuushya:span","y":90}}}
            """);
        String outer = """
            {"from":[16,3,1],"to":[18,4,2]},
            {"from":[-2,3,2],"to":[-1,4,3]},
            {"from":[1,18,3],"to":[3,18,4]},
            {"from":[-4,4,2],"to":[-1,7,2],"rotation":{"axis":"x","angle":45,"origin":[0,4,2]}}
            """;
        for (String body : new String[]{
            "{\"from\":[16,18.0001,8],\"to\":[0,0,2]}",
            "{\"from\":[-2.0001,0,2],\"to\":[20,16,8]}"
        }) {
            for (String order : new String[]{body + "," + outer, outer + "," + body}) {
                write("models/span", "{\"elements\":[" + order + "]}");
                var shapes = new YuushyaModelShapes(assets).resolve("test", Set.of("north", "east"));
                assertEquals(List.of(new AABB(0, 0, 2./16, 1, 1, 8./16)), shapes.get("north").toAabbs());
                assertEquals(List.of(new AABB(8./16, 0, 0, 14./16, 1, 1)), shapes.get("east").toAabbs());
            }
        }
    }

    /**
     * 测试线程验证斜边只覆盖本格内真实相交的单元，投影包围盒的空角与格外零件均保持空白。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void clipsRotatedFootprintAndRotationAxis() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:corner"}}}
            """);
        write("models/corner", """
            {"elements":[{"from":[-1.5,14.5,3],"to":[1.5,17.5,5],
              "rotation":{"axis":"z","angle":45,"origin":[0,16,4]}},
              {"from":[4,4,-16],"to":[6,6,0],"rotation":{"axis":"z","angle":45,"origin":[5,5,0]}}]}
            """);
        var shape = new YuushyaModelShapes(assets).resolve("test", Set.of("")).get("");
        assertEquals(new AABB(0, 13./16, 3./16, 3./16, 1, 5./16), shape.bounds());
        for (int x = 0; x < 3; x++) for (int y = 13; y < 16; y++) {
            final double px = (x + 0.5) / 16, py = (y + 0.5) / 16;
            assertEquals(x <= y - 13, shape.toAabbs().stream().anyMatch(b -> b.contains(px, py, 4./16)));
        }
    }

    /**
     * 测试线程验证密集的跨格直条均裁剪到本格，条间空隙保持贯通。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void clipsEachSeparatedBarWithoutFillingGaps() throws IOException {
        write("blockstates/test", """
            {"variants":{"":{"model":"yuushya:bars"}}}
            """);
        var bars = new StringJoiner(",", "[", "]");
        var expected = new HashSet<AABB>();
        for (int i = 0; i < 64; i++) {
            int x = i % 8 * 2, z = i / 8 * 2;
            bars.add("{\"from\":[%d,-16,%d],\"to\":[%d,32,%d]}".formatted(x, z, x + 1, z + 1));
            expected.add(new AABB(x / 16., 0, z / 16., (x + 1) / 16., 1, (z + 1) / 16.));
        }
        write("models/bars", "{\"elements\":" + bars + "}");
        var shapes = new YuushyaModelShapes(assets).resolve("test", Set.of(""));
        assertEquals(expected, Set.copyOf(shapes.get("").toAabbs()));
    }

    /**
     * 测试线程检查父模型的跨段切分、水平旋转、空顶段以及不完整的占位组。
     * @throws IOException 临时模型读写失败
     */
    @Test
    void splitsOnlyCompleteColumnsByFacingAndForm() throws IOException {
        write("models/tall", """
            {"elements":[{"from":[2,-13,8],"to":[4,19,12]}]}
            """);
        write("models/child", """
            {"parent":"yuushya:tall"}
            """);
        write("models/short", """
            {"elements":[{"from":[2,0,8],"to":[4,16,12]},
                {"from":[2,-10,8],"to":[4,-6,12],"rotation":{"axis":"x","angle":45,"origin":[3,-8,10]}}]}
            """);
        var states = new StringJoiner(",", "{\"variants\":{", "}}");
        var keys = new HashSet<String>();
        for (int form : List.of(0, 1)) {
            for (var part : List.of("bottom", "middle", "top", "none")) {
                String key = "facing=east,form=" + form + ",pos=" + part;
                String model = part.equals("middle") ? (form == 0 ? "child" : "short") : "extra_building_material/blank";
                keys.add(key);
                states.add("\"%s\":{\"model\":\"yuushya:%s\",\"y\":90}".formatted(key, model));
            }
        }
        write("blockstates/test", states.toString());
        var shapes = new YuushyaModelShapes(assets).resolveColumn("test", keys);
        assertEquals(keys, shapes.keySet());
        String tall = "facing=east,form=0,pos=";
        String small = "facing=east,form=1,pos=";
        assertEquals(new AABB(4./16, 3./16, 2./16, 8./16, 1, 4./16), shapes.get(tall + "bottom").bounds());
        assertEquals(new AABB(4./16, 0, 2./16, 8./16, 1, 4./16), shapes.get(tall + "middle").bounds());
        assertEquals(new AABB(4./16, 0, 2./16, 8./16, 3./16, 4./16), shapes.get(tall + "top").bounds());
        assertTrue(shapes.get(tall + "none").isEmpty());
        assertTrue(shapes.get(small + "top").isEmpty());
        assertEquals(new AABB(3./16, 5./16, 2./16, 9./16, 11./16, 4./16), shapes.get(small + "bottom").bounds());
        write("blockstates/test", states.toString().replaceFirst("extra_building_material/blank", "child"));
        assertTrue(new YuushyaModelShapes(assets).resolveColumn("test", keys).isEmpty());
        write("blockstates/test", states.toString().replace("\"y\":90", "\"x\":90"));
        assertTrue(new YuushyaModelShapes(assets).resolveColumn("test", keys).isEmpty());
    }

    /**
     * 测试线程写入一个最小 JSON 资源。
     * @param path 相对临时目录的资源路径，省略扩展名
     * @param json 测试夹具正文
     * @throws IOException 临时文件不可写
     */
    private void write(String path, String json) throws IOException {
        var file = assets.resolve(path + ".json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, json);
    }
}

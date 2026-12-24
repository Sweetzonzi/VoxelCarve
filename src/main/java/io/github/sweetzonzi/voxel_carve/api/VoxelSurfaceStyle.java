package io.github.sweetzonzi.voxel_carve.api;

/** 世界格网上的几何切面，显式编号用于网络回放。 */
public enum VoxelSurfaceStyle {
    /** 双频毛刺，粗糙度为零时为普通平整切口。 */
    STANDARD(0),
    /** 沿方向相关的成片缺口与短棱。 */
    CHIPPED(1),
    /** 依局部尺寸对齐到 1、2、4 或 8 个微体素宽的方形台阶。 */
    BLOCKY(2);

    private final int id;

    VoxelSurfaceStyle(int id) {
        this.id = id;
    }

    /** 读取编码。
     * @return 稳定协议编号
     */
    public int id() {
        return id;
    }

    /**
     * 解码切面类型。
     * @param id 稳定协议编号
     * @return 对应切面，拒绝未知算法
     */
    public static VoxelSurfaceStyle fromId(int id) {
        return switch (id) {
            case 0 -> STANDARD;
            case 1 -> CHIPPED;
            case 2 -> BLOCKY;
            default -> throw new IllegalArgumentException("Unknown voxel surface " + id);
        };
    }
}

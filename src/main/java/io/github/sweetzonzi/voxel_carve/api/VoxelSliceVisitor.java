package io.github.sweetzonzi.voxel_carve.api;

/**
 * 微体素射线切片遍历回调接口。
 * <p>
 * <b>线程安全：</b>回调始终在发起 {@code walkSolidSlices} 调用的同一线程中同步执行。
 */
@FunctionalInterface
public interface VoxelSliceVisitor {

    /**
     * 每遇到一个包含至少 1 个实心微体素的切片回调一次（严格按 {@link VoxelRaySlice#startDistance()} 升序）。
     *
     * @param slice 当前切片只读视图（由遍历器复用，仅本次回调期间有效，不可为 {@code null}）
     * @return {@code true} 继续沿射线前进；{@code false} 立即终止遍历
     */
    boolean onSolidSlice(VoxelRaySlice slice);
}

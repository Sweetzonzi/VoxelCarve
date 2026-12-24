package io.github.sweetzonzi.voxel_carve.core;

import io.github.sweetzonzi.voxel_carve.api.VoxelCarveProfile;
import io.github.sweetzonzi.voxel_carve.api.VoxelSurfaceStyle;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/** World lattice in 1/32 blocks. Odd coordinates are microvoxel centers. */
final class VoxelSurfaceMath {
    private VoxelSurfaceMath() {}

    static double reach(float radius, VoxelCarveProfile profile) {
        if (profile.surface() == VoxelSurfaceStyle.STANDARD) {
            return (double) radius + VoxelCarveMath.maxJitterAmplitude(radius, profile.roughness());
        }
        // Group centers move by at most 7/32 on each axis.
        return radius + amplitude(radius, profile.roughness())
            + (profile.surface() == VoxelSurfaceStyle.BLOCKY ? 0.38 : 0);
    }

    private static double amplitude(float radius, float roughness) {
        return roughness * Math.min(1.5, radius * 0.85);
    }

    static int step(int x, int y, int z, float radius, VoxelCarveProfile profile) {
        if (profile.surface() != VoxelSurfaceStyle.BLOCKY || radius * 22 < 4) return 2;
        int seed = profile.seed();
        int size = band((x & ~15) + 8, (y & ~15) + 8, (z & ~15) + 8, 5, seed + 263) > 56 ? 16 : 8;
        if (size == 8 && band((x & ~7) + 4, (y & ~7) + 4, (z & ~7) + 4, 4, seed + 901) > 58) {
            size = hash(x >> 2, y >> 2, z >> 2, seed + 94) > 185 ? 2 : 4;
        }
        while (size > 2 && size > radius * 22) size >>= 1;
        return size;
    }

    static int center(int coord, int step) {
        return (coord & -step) + (step >> 1);
    }

    // Skip the four noise bands entirely away from the boundary.
    static double effectiveRadius(double distanceSquared, int x, int y, int z, Vec3 origin,
                                  float radius, VoxelCarveProfile profile) {
        double extent = amplitude(radius, profile.roughness());
        double inner = radius - extent;
        double outer = radius + extent;
        if (distanceSquared <= inner * inner || distanceSquared > outer * outer) return radius;
        return radius + offset(x, y, z, origin, radius, profile);
    }

    static double offset(int x, int y, int z, @Nullable Vec3 origin, float radius, VoxelCarveProfile profile) {
        if (profile.roughness() == 0) return 0;
        int seed = profile.seed();
        if (profile.surface() == VoxelSurfaceStyle.STANDARD) {
            return VoxelBitMath.fractalCarveNoise(x >> 1, y >> 1, z >> 1, seed)
                * VoxelCarveMath.maxJitterAmplitude(radius, profile.roughness());
        }
        int ax = 0, ay = 0, az = 0;
        if (origin != null) {
            long dx = x - Math.round(origin.x * 32);
            long dy = y - Math.round(origin.y * 32);
            long dz = z - Math.round(origin.z * 32);
            long r = Math.max(1, Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))));
            ax = (int) (dx * 6 / r);
            ay = (int) (dy * 6 / r);
            az = (int) (dz * 6 / r);
        }
        int broad = band(x, y, z, 6, seed + 114);
        int broken = (2 * band(x, y, z, 4, seed + 315)
            + band(x + ax, y + ay, z + az, 4, seed + 315)
            + band(x - ax, y - ay, z - az, 4, seed + 315)) / 4;
        int chip = Math.max(0, Math.min(240, (broken - 47) * 3));
        int splinter = Math.max(0, Math.min(135, (-broken - 48) * 2));
        int detail = broad * 3 / 4 + broken / 4 + chip - splinter
            + band(x, y, z, 3, seed + 121) / 3 + hash(x, y, z, seed) / 14;
        return Math.max(-1.0, Math.min(1.0, detail / 660.0)) * amplitude(radius, profile.roughness());
    }

    private static int hash(int x, int y, int z, int seed) {
        int h = x * 0x1f1f1f1f ^ seed ^ y * 0x9e3779b9 ^ z * 0x6c8e9cf5;
        h ^= h >>> 16;
        h *= 0x7feb352d;
        h ^= h >>> 15;
        h *= 0x846ca68b;
        h ^= h >>> 16;
        return h >> 23;
    }

    private static int mix(int x, int y, int f) {
        return x + (((y - x) * f) >> 10);
    }

    private static int band(int x, int y, int z, int shift, int seed) {
        x += seed & 63;
        y += (seed >> 6) & 63;
        z += (seed >> 12) & 63;
        int i = x >> shift, j = y >> shift, k = z >> shift;
        int mask = (1 << shift) - 1;
        int a = (x & mask) << (10 - shift), b = (y & mask) << (10 - shift), c = (z & mask) << (10 - shift);
        int u = mix(hash(i, j, k, seed), hash(i + 1, j, k, seed), a);
        int v = mix(hash(i, j + 1, k, seed), hash(i + 1, j + 1, k, seed), a);
        int w = mix(hash(i, j, k + 1, seed), hash(i + 1, j, k + 1, seed), a);
        int t = mix(hash(i, j + 1, k + 1, seed), hash(i + 1, j + 1, k + 1, seed), a);
        return mix(mix(u, v, b), mix(w, t, b), c);
    }
}

#version 330 core

uniform sampler2D uTerrainDepth;
uniform sampler2D uOpaqueDepth;
uniform sampler2D uFinalDepth;
uniform usampler2D uHashTex;
uniform usampler2D uMetaTex;
uniform usampler2D uMaskTex;

uniform mat4 uInvViewProj;
uniform vec2 uInvScreenSize;
uniform ivec3 uCamBlock;
uniform vec3 uCamFrac;
uniform ivec3 uBoundsMin;
uniform ivec3 uBoundsMax;
uniform float uNowSec;
uniform float uFogStart;
uniform float uFogEnd;
uniform int uCheckOpaque;
uniform int uCheckFinal;
uniform int uTargetSpaceSlot;
uniform vec3 uSpaceScale;

in vec2 vUv;
out vec4 fragColor;

const uint HASH_MASK = 32767u;
const uint FLAG_SURFACE_MASK_BITS = 63u;
const uint FLAG_CARVE_HAS_ORIGIN = 4096u;
const uint FLAG_HAS_VOXEL_MASK = 8192u;
const uint FLAG_SURF_HAS_ORIGIN = 16384u;
const float VISIBLE_TEMP_CUTOFF = 0.018;

vec3 unproject(vec2 uv, float depth) {
    vec4 clip = vec4(uv * 2.0 - 1.0, depth * 2.0 - 1.0, 1.0);
    vec4 world = uInvViewProj * clip;
    return world.xyz / world.w;
}

uint hashBlock(ivec3 p) {
    uint h = uint(p.x) * 73856093u ^ uint(p.y) * 19349663u ^ uint(p.z) * 83492791u;
    h ^= h >> 16u;
    h *= 0x7feb352du;
    h ^= h >> 15u;
    return h & HASH_MASK;
}

uvec4 fetchMeta(int entryIdx, int sub) {
    int tx = ((entryIdx & 255) << 2) | sub;
    int ty = entryIdx >> 8;
    return texelFetch(uMetaTex, ivec2(tx, ty), 0);
}

int lookupBlock(ivec3 target, out uvec4 outHeader) {
    uint h = hashBlock(target);
    for (int probe = 0; probe < 12; probe++) {
        uint slot = (h + uint(probe)) & HASH_MASK;
        uint stored = texelFetch(uHashTex, ivec2(int(slot & 255u), int(slot >> 8u)), 0).r;
        if (stored == 0u) return -1;
        int entryIdx = int(stored - 1u);
        uvec4 hdr = fetchMeta(entryIdx, 0);
        if (ivec3(int(hdr.x), int(hdr.y), int(hdr.z)) == target) {
            // 仅在坐标命中后再校验空间槽，绝不因探测链上遇到其他空间的不同坐标而提前终止
            if (int(hdr.w >> 27u) != uTargetSpaceSlot) return -1;
            outHeader = hdr;
            return entryIdx;
        }
    }
    return -1;
}

bool sampleHotVoxel(int slot, ivec3 v) {
    if (any(lessThan(v, ivec3(0))) || any(greaterThan(v, ivec3(15)))) return false;
    int vIdx = v.x | (v.y << 4) | (v.z << 8);
    int word = vIdx >> 5;
    int texInSlot = word >> 2;
    int comp = word & 3;
    ivec2 tc = ivec2(((slot & 15) << 5) | texInSlot, slot >> 4);
    uvec4 pack = texelFetch(uMaskTex, tc, 0);
    uint w = (comp == 0) ? pack.x : ((comp == 1) ? pack.y : ((comp == 2) ? pack.z : pack.w));
    return ((w >> uint(vIdx & 31)) & 1u) != 0u;
}

float hash13(vec3 p3) {
    p3 = fract(p3 * 0.1031);
    p3 += dot(p3, p3.zyx + 31.32);
    return fract((p3.x + p3.y) * p3.z);
}

float vnoise3Periodic(vec3 p, float period) {
    vec3 i = floor(p);
    vec3 f = fract(p);
    vec3 u = f * f * (3.0 - 2.0 * f);
    vec3 i0 = mod(i, period);
    vec3 i1 = mod(i + 1.0, period);
    float a = mix(mix(hash13(vec3(i0.x, i0.y, i0.z)), hash13(vec3(i1.x, i0.y, i0.z)), u.x),
                  mix(hash13(vec3(i0.x, i1.y, i0.z)), hash13(vec3(i1.x, i1.y, i0.z)), u.x), u.y);
    float b = mix(mix(hash13(vec3(i0.x, i0.y, i1.z)), hash13(vec3(i1.x, i0.y, i1.z)), u.x),
                  mix(hash13(vec3(i0.x, i1.y, i1.z)), hash13(vec3(i1.x, i1.y, i1.z)), u.x), u.y);
    return mix(a, b, u.z);
}

float moltenNoise(vec3 wp) {
    float n0 = vnoise3Periodic(wp * 4.0, 1024.0);
    float n1 = vnoise3Periodic(wp * 12.0 + vec3(7.0, 13.0, 5.0), 3072.0);
    return n0 * 0.65 + n1 * 0.35;
}

float radialHeatFactor(bool hasOrigin, vec3 localPos, vec3 originLocal, float radialRadius, float crack) {
    float radial = 1.0;
    if (hasOrigin) {
        float d = length(localPos - originLocal);
        float plateau = max(0.85, radialRadius * 0.92);
        if (d > plateau) {
            float excess = d - plateau;
            radial = 1.0 / (1.0 + 0.28 * pow(excess, 1.35));
        }
    }
    float jitter = 0.84 + 0.32 * crack;
    return clamp(radial * jitter, 0.22, 1.15);
}

float cavityGeometryFactor(int edgeDist, float radialFactor) {
    float enclosure = (edgeDist <= 0) ? 0.80 : (0.90 + 0.24 * (min(8.0, float(edgeDist)) / 8.0));
    float radialTerm = 0.58 + 0.42 * clamp(radialFactor, 0.22, 1.15);
    return clamp(enclosure * radialTerm, 0.45, 1.30);
}

float bernoulliCooling(float t0, float invTau, float elapsedSec) {
    if (t0 <= VISIBLE_TEMP_CUTOFF || invTau <= 0.0) return 0.0;
    float t0c = min(1.0, t0);
    if (elapsedSec <= 0.0) return t0c;
    float u = elapsedSec * invTau;
    if (u > 7.5) return 0.0;
    float e1 = exp(-u);
    float e3 = e1 * e1 * e1;
    float denom = 1.0 + 3.5 * t0c * t0c * t0c * (1.0 - e3);
    float temp = (t0c * e1) * pow(denom, -0.33333334);
    return temp <= VISIBLE_TEMP_CUTOFF ? 0.0 : temp;
}

float heatFaceWeight(int faceIdx) {
    if (faceIdx == 1) return 1.00; // UP
    if (faceIdx == 2 || faceIdx == 3) return 0.92; // NORTH / SOUTH
    if (faceIdx == 4 || faceIdx == 5) return 0.86; // EAST / WEST
    return 0.80; // DOWN
}

vec4 sampleBlackbody(float temp) {
    float t = clamp(temp, 0.0, 1.0);
    if (t <= 0.005) return vec4(0.0);
    vec3 rgb;
    float a;
    if (t >= 0.72) {
        float k = (t - 0.72) / 0.28;
        rgb = vec3(1.0, 0.68 + 0.30 * k, 0.16 + 0.64 * k);
        a = 0.94;
    } else if (t >= 0.36) {
        float k = (t - 0.36) / 0.36;
        rgb = vec3(1.0, 0.18 + 0.50 * k, 0.01 + 0.15 * k);
        a = 0.72 + 0.22 * k;
    } else if (t >= 0.10) {
        float k = (t - 0.10) / 0.26;
        rgb = vec3(0.42 + 0.58 * k, 0.02 + 0.16 * k, 0.01 * k);
        a = 0.34 + 0.38 * k;
    } else {
        float k = t / 0.10;
        rgb = vec3(0.42 * k, 0.02 * k, 0.0);
        a = 0.34 * k;
    }
    return vec4(rgb, a);
}

bool isOnOuterFace(vec3 localPos, int faceIdx) {
    if (faceIdx == 0) return localPos.y < 0.095;
    if (faceIdx == 1) return localPos.y > 0.905;
    if (faceIdx == 2) return localPos.z < 0.095;
    if (faceIdx == 3) return localPos.z > 0.905;
    if (faceIdx == 4) return localPos.x < 0.095;
    return localPos.x > 0.905;
}

int findFallbackSurfaceFace(vec3 localPos, uint surfMask, vec3 viewDir) {
    int bestFace = -1;
    float bestDist = 0.085;
    if ((surfMask & 1u) != 0u && localPos.y < bestDist && viewDir.y > -0.15) {
        bestDist = localPos.y;
        bestFace = 0;
    }
    if ((surfMask & 2u) != 0u && (1.0 - localPos.y) < bestDist && -viewDir.y > -0.15) {
        bestDist = 1.0 - localPos.y;
        bestFace = 1;
    }
    if ((surfMask & 4u) != 0u && localPos.z < bestDist && viewDir.z > -0.15) {
        bestDist = localPos.z;
        bestFace = 2;
    }
    if ((surfMask & 8u) != 0u && (1.0 - localPos.z) < bestDist && -viewDir.z > -0.15) {
        bestDist = 1.0 - localPos.z;
        bestFace = 3;
    }
    if ((surfMask & 16u) != 0u && localPos.x < bestDist && viewDir.x > -0.15) {
        bestDist = localPos.x;
        bestFace = 4;
    }
    if ((surfMask & 32u) != 0u && (1.0 - localPos.x) < bestDist && -viewDir.x > -0.15) {
        bestDist = 1.0 - localPos.x;
        bestFace = 5;
    }
    return bestFace;
}

bool evaluateProbe(
    vec3 shifted,
    int faceIdx,
    vec3 viewDir,
    float dist,
    out float outTemp,
    out float outWeight,
    out float outCrack,
    out bool outHitBlock
) {
    outTemp = 0.0;
    outWeight = heatFaceWeight(faceIdx);
    outCrack = 0.5;
    outHitBlock = false;

    ivec3 relBlock = ivec3(floor(shifted));
    ivec3 worldBlock = uCamBlock + relBlock;
    if (any(lessThan(worldBlock, uBoundsMin)) || any(greaterThan(worldBlock, uBoundsMax))) {
        return false;
    }

    uvec4 hdr;
    int entryIdx = lookupBlock(worldBlock, hdr);
    if (entryIdx < 0) return false;
    outHitBlock = true;

    uint flags = hdr.w;
    float radialRadius = float((flags >> 6u) & 63u) * 0.5;
    vec3 localPos = shifted - vec3(relBlock);
    vec3 noisePos = vec3(worldBlock & ivec3(255)) + localPos;
    float crack = moltenNoise(noisePos);
    outCrack = crack;

    uvec4 t1 = fetchMeta(entryIdx, 1);
    uvec4 t2 = fetchMeta(entryIdx, 2);
    uvec4 t3 = fetchMeta(entryIdx, 3);

    float bestTemp = 0.0;
    float bestWeight = heatFaceWeight(faceIdx);

    // 1) 微体素 16³ 精确热力通道（洞壁 + 1 体素熔融唇边 + 邻块穿孔投影）
    if ((flags & FLAG_HAS_VOXEL_MASK) != 0u) {
        int maskSlot = int((flags >> 15u) & 4095u);
        ivec3 v = clamp(ivec3(floor(localPos * 16.0)), ivec3(0), ivec3(15));
        float hitCov = sampleHotVoxel(maskSlot, v) ? 1.0 : 0.0;

        // 远距离防细微体素锯齿闪烁：>32 格时平滑扩展切向 1 格查表
        if (hitCov < 0.5 && dist > 32.0) {
            float farBlend = smoothstep(32.0, 68.0, dist);
            ivec3 tA = (faceIdx <= 1) ? ivec3(1, 0, 0) : ((faceIdx <= 3) ? ivec3(1, 0, 0) : ivec3(0, 1, 0));
            ivec3 tB = (faceIdx <= 1) ? ivec3(0, 0, 1) : ((faceIdx <= 3) ? ivec3(0, 1, 0) : ivec3(0, 0, 1));
            if (sampleHotVoxel(maskSlot, v + tA) || sampleHotVoxel(maskSlot, v - tA)
                || sampleHotVoxel(maskSlot, v + tB) || sampleHotVoxel(maskSlot, v - tB)) {
                hitCov = 0.65 * farBlend;
            }
        }

        if (hitCov > 0.01) {
            vec3 cOrigin = vec3(uintBitsToFloat(t1.x), uintBitsToFloat(t1.y), uintBitsToFloat(t1.z));
            float cBaseHeat = uintBitsToFloat(t1.w);
            float cInvTau = uintBitsToFloat(t2.x);
            float cSpawnSec = uintBitsToFloat(t2.y);

            bool hasOrigin = (flags & FLAG_CARVE_HAS_ORIGIN) != 0u;
            float rf = radialHeatFactor(hasOrigin, localPos, cOrigin, radialRadius, crack);
            int edgeDist = min(min(min(v.x, 15 - v.x), min(v.y, 15 - v.y)), min(v.z, 15 - v.z));
            float geom = cavityGeometryFactor(edgeDist, rf);
            float t0 = clamp(cBaseHeat * rf, 0.0, 1.0);
            float effInvTau = cInvTau / geom;
            float temp = bernoulliCooling(t0, effInvTau, max(0.0, uNowSec - cSpawnSec)) * hitCov;
            if (temp > bestTemp) {
                bestTemp = temp;
                // 暴露外表面 1 体素熔融唇边略柔和，腔体内壁保留高热亮度
                bestWeight = (edgeDist == 0 && isOnOuterFace(localPos, faceIdx))
                    ? (heatFaceWeight(faceIdx) * 0.72)
                    : heatFaceWeight(faceIdx);
            }
        }
    }

    // 2) 整块暴露表面通道（SurfaceMark，零位图槽占用，支持万级大弹坑）
    uint surfMask = flags & FLAG_SURFACE_MASK_BITS;
    if (surfMask != 0u) {
        bool hasMask = (flags & FLAG_HAS_VOXEL_MASK) != 0u;
        int effFace = -1;
        if ((surfMask & (1u << uint(faceIdx))) != 0u && (!hasMask || isOnOuterFace(localPos, faceIdx))) {
            effFace = faceIdx;
        } else {
            // 1 像素方块棱角处 4-tap 法线可能偏向邻面，按外表面近邻 + 面向相机回退消除棱边黑线
            effFace = findFallbackSurfaceFace(localPos, surfMask, viewDir);
        }
        if (effFace >= 0) {
            float sBaseHeat = uintBitsToFloat(t2.z);
            float sInvTau = uintBitsToFloat(t2.w);
            float sSpawnSec = uintBitsToFloat(t3.x);
            vec3 sOrigin = vec3(uintBitsToFloat(t3.y), uintBitsToFloat(t3.z), uintBitsToFloat(t3.w));

            bool hasOrigin = (flags & FLAG_SURF_HAS_ORIGIN) != 0u;
            float rf = radialHeatFactor(hasOrigin, localPos, sOrigin, radialRadius, crack);
            float geom = cavityGeometryFactor(3, rf);
            float t0 = clamp(sBaseHeat * rf, 0.0, 1.0);
            float effInvTau = sInvTau / geom;
            float temp = bernoulliCooling(t0, effInvTau, max(0.0, uNowSec - sSpawnSec));
            if (temp > bestTemp) {
                bestTemp = temp;
                bestWeight = heatFaceWeight(effFace);
            }
        }
    }

    outTemp = bestTemp;
    outWeight = bestWeight;
    return bestTemp > VISIBLE_TEMP_CUTOFF;
}

void main() {
    float d = texture(uTerrainDepth, vUv).r;
    if (d >= 0.99999) discard;

    // Iris 模式：不透明实体/第一人称手部深度严格更近时被前景遮挡，直接剔除
    if (uCheckOpaque != 0) {
        float dOpaque = texture(uOpaqueDepth, vUv).r;
        if (dOpaque < d - 2.0e-6) discard;
    }

    vec3 relC = unproject(vUv, d);

    // 粗包围盒早退（在 4-tap 法线重建之前剪枝，让绝大多数非热点屏幕像素零额外采样）
    vec3 rawPos = relC + uCamFrac;
    ivec3 rawBlock = uCamBlock + ivec3(floor(rawPos));
    if (any(lessThan(rawBlock, uBoundsMin - ivec3(1))) || any(greaterThan(rawBlock, uBoundsMax + ivec3(1)))) {
        discard;
    }

    float dist = length(relC);
    vec3 viewDir = relC * (1.0 / max(dist, 1e-5));

    // 4-tap 最小深度差法线重建，彻底消除轮廓边缘飞点
    float dL = texture(uTerrainDepth, vUv - vec2(uInvScreenSize.x, 0.0)).r;
    float dR = texture(uTerrainDepth, vUv + vec2(uInvScreenSize.x, 0.0)).r;
    float dD = texture(uTerrainDepth, vUv - vec2(0.0, uInvScreenSize.y)).r;
    float dU = texture(uTerrainDepth, vUv + vec2(0.0, uInvScreenSize.y)).r;

    vec3 dx = (abs(dR - d) < abs(d - dL))
        ? (unproject(vUv + vec2(uInvScreenSize.x, 0.0), dR) - relC)
        : (relC - unproject(vUv - vec2(uInvScreenSize.x, 0.0), dL));
    vec3 dy = (abs(dU - d) < abs(d - dD))
        ? (unproject(vUv + vec2(0.0, uInvScreenSize.y), dU) - relC)
        : (relC - unproject(vUv - vec2(0.0, uInvScreenSize.y), dD));

    vec3 rawN = cross(dx, dy);
    float nLenSq = dot(rawN, rawN);
    vec3 N = (nLenSq > 1e-12) ? (rawN * inversesqrt(nLenSq)) : -viewDir;
    if (dot(N, -viewDir) < 0.0) N = -N;

    vec3 aN = abs(N);
    int faceIdx;
    vec3 axisN;
    if (aN.y >= aN.x && aN.y >= aN.z) {
        faceIdx = N.y >= 0.0 ? 1 : 0;
        axisN = vec3(0.0, N.y >= 0.0 ? 1.0 : -1.0, 0.0);
    } else if (aN.z >= aN.x) {
        faceIdx = N.z >= 0.0 ? 3 : 2;
        axisN = vec3(0.0, 0.0, N.z >= 0.0 ? 1.0 : -1.0);
    } else {
        faceIdx = N.x >= 0.0 ? 5 : 4;
        axisN = vec3(N.x >= 0.0 ? 1.0 : -1.0, 0.0, 0.0);
    }

    vec3 nudgeDir = (max(aN.x, max(aN.y, aN.z)) > 0.80) ? axisN : N;

    // 多探针微体素防黑斑采样：仅在主探针未命中且落于热点块/块边界时触发回退探针
    float bestTemp = 0.0;
    float bestWeight = heatFaceWeight(faceIdx);
    float crack = 0.5;
    bool hitBlock = false;
    bool hit = evaluateProbe(
        relC - nudgeDir * clamp(dist * 0.0005, 0.005, 0.016) + uCamFrac,
        faceIdx, viewDir, dist, bestTemp, bestWeight, crack, hitBlock
    );

    if (!hit) {
        vec3 rawFrac = fract(rawPos);
        bool nearBlockBorder = any(lessThan(rawFrac, vec3(0.08))) || any(greaterThan(rawFrac, vec3(0.92)));
        if (hitBlock || nearBlockBorder) {
            bool tmpHit = false;
            // 沿视线进入实心（免疫 1 像素微体素台阶棱角的法线跳变）
            hit = evaluateProbe(
                relC + viewDir * clamp(dist * 0.0010, 0.008, 0.026) + uCamFrac,
                faceIdx, viewDir, dist, bestTemp, bestWeight, crack, tmpHit
            );
            hitBlock = hitBlock || tmpHit;
            if (!hit) {
                // 沿视线深步入（吸收中远距深度量化欠冲，严格 < 0.0625 防穿透薄壁）
                hit = evaluateProbe(
                    relC + viewDir * clamp(dist * 0.0020, 0.020, 0.042) + uCamFrac,
                    faceIdx, viewDir, dist, bestTemp, bestWeight, crack, tmpHit
                );
                hitBlock = hitBlock || tmpHit;
            }
            if (!hit) {
                // 沿法线深步入（吸收极端掠射欠冲）
                hit = evaluateProbe(
                    relC - nudgeDir * clamp(dist * 0.0016, 0.018, 0.040) + uCamFrac,
                    faceIdx, viewDir, dist, bestTemp, bestWeight, crack, tmpHit
                );
                hitBlock = hitBlock || tmpHit;
            }
            if (!hit && hitBlock) {
                // 仅在已确认位于热点块内时微回拉（吸收深度误差过冲进冷内核，永不向冷邻块溢色）
                hit = evaluateProbe(
                    relC - viewDir * clamp(dist * 0.0008, 0.010, 0.024) + uCamFrac,
                    faceIdx, viewDir, dist, bestTemp, bestWeight, crack, tmpHit
                );
            }
        }
    }

    if (!hit) discard;

    // 局部裂纹调制：保留炽热熔岩脉络与边缘有机质感
    float veinTemp = clamp(bestTemp * (0.86 + 0.28 * crack), 0.0, 1.0);
    vec4 bb = sampleBlackbody(veinTemp);
    if (bb.a <= 0.008) discard;

    // 原版雾效衰减（非 Iris 模式传入真实雾起止；Iris 模式下 uFogEnd 设为远距衰减；
    // 按 uSpaceScale 还原精确世界雾距，兼容非均匀缩放移动子空间）
    float fogAtten = 1.0;
    if (uFogEnd > uFogStart) {
        float worldDist = length(relC * uSpaceScale);
        fogAtten = 1.0 - smoothstep(uFogStart, uFogEnd, worldDist);
        if (fogAtten <= 0.005) discard;
    }

    // Iris 模式下若最终深度比地形深度更近（水面/玻璃等半透明遮挡），柔和衰减水下红热
    float waterAtten = 1.0;
    if (uCheckFinal != 0) {
        float dFinal = texture(uFinalDepth, vUv).r;
        if (dFinal < d - 2.0e-6) {
            waterAtten = 0.68;
        }
    }

    float atten = fogAtten * waterAtten;
    vec3 emit = bb.rgb * bb.a * bestWeight * atten;
    float charDarken = clamp(bestTemp * 0.26, 0.0, 0.26) * atten;
    // 配合 GL_ONE, GL_ONE_MINUS_SRC_ALPHA：out = emit + dst * (1 - charDarken)
    fragColor = vec4(emit, charDarken);
}

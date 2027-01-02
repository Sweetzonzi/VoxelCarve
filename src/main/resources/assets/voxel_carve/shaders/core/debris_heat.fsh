#version 150

uniform sampler2D Sampler0;
uniform vec4 ColorModulator;
// 初温、归一化冷却时间、局部相位、爆炸热量占比。相位为零时直接绘制小颗粒。
uniform vec4 FragmentHeat;
uniform bool DirectBlast;
// 网格中心在原方块内的坐标及采样归一化系数。
uniform vec4 LocalOffset;
uniform ivec4 HeatGrid[32];

in vec2 uv;
in float face;
in vec3 localPosition;
out vec4 fragColor;

float heatAt(ivec3 p) {
    int i = p.x + 8 * p.y + 64 * p.z;
    int word = HeatGrid[i >> 4][(i >> 2) & 3];
    return float((word >> (8 * (i & 3))) & 255) / 255.0;
}

float sampleHeat(vec3 position) {
    vec3 p = clamp(position * 8.0 - 0.5, 0.0, 7.0);
    ivec3 c = min(ivec3(p), ivec3(6));
    vec3 w = p - vec3(c);
    float a = mix(heatAt(c), heatAt(c + ivec3(1,0,0)), w.x);
    float b = mix(heatAt(c + ivec3(0,1,0)), heatAt(c + ivec3(1,1,0)), w.x);
    float d = mix(heatAt(c + ivec3(0,0,1)), heatAt(c + ivec3(1,0,1)), w.x);
    float e = mix(heatAt(c + ivec3(0,1,1)), heatAt(c + ivec3(1,1,1)), w.x);
    return mix(mix(a, b, w.y), mix(d, e, w.y), w.z);
}

float hashCell(vec3 cell) {
    vec3 p = fract(cell * vec3(0.1031, 0.1030, 0.0973));
    p += dot(p, p.yxz + 33.33);
    return fract((p.x + p.y) * p.z);
}

float valueNoise(vec3 point) {
    vec3 p = floor(point);
    vec3 w = smoothstep(vec3(0.0), vec3(1.0), fract(point));
    float a = mix(hashCell(p), hashCell(p + vec3(1,0,0)), w.x);
    float b = mix(hashCell(p + vec3(0,1,0)), hashCell(p + vec3(1,1,0)), w.x);
    float d = mix(hashCell(p + vec3(0,0,1)), hashCell(p + vec3(1,0,1)), w.x);
    float e = mix(hashCell(p + vec3(0,1,1)), hashCell(p + vec3(1,1,1)), w.x);
    return mix(mix(a, b, w.y), mix(d, e, w.y), w.z);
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

void main() {
    vec4 surface = texture(Sampler0, uv);
    if (surface.a < 0.1) discard;
    vec4 glow = ColorModulator;
    if (FragmentHeat.z > 0.0) {
        float contact = FragmentHeat.w;
        if (contact < 1.0) {
            float residual = sampleHeat(localPosition + LocalOffset.xyz);
            contact = max(contact, min(1.0, residual * LocalOffset.w));
        }
        if (contact < 0.018) discard;
        // 局部坐标随网格运动，噪声只改变温度和冷却速率，不改变实际接触范围。
        vec3 phase = FragmentHeat.z * vec3(1.0, 0.73, 1.31);
        vec3 samplePos = localPosition;
        if (DirectBlast) {
            samplePos = (floor(localPosition * 16.0 + 0.0001) + 0.5) / 16.0;
        }
        float coarse = valueNoise(samplePos * 5.5 + phase);
        float fine = valueNoise(samplePos * 19.0 - phase);
        float warm = smoothstep(0.22, 0.67, mix(coarse, fine, 0.32));
        float strength = 0.08 + 0.92 * warm;
        // 整格爆炸的暗斑保留微弱红热，亮斑峰值和冷却速率由同一噪声决定。
        if (DirectBlast) strength += 0.16 * (1.0 - warm) * (1.0 - warm);
        float initial = FragmentHeat.x * contact * strength;
        float decay = exp(-FragmentHeat.y * mix(2.1, 1.0, warm));
        float temp = initial * decay * pow(1.0 + 3.5 * initial * initial * initial *
                                         (1.0 - decay * decay * decay), -1.0 / 3.0);
        if (temp <= 0.018) discard;
        glow = sampleBlackbody(temp);
        glow.a *= ColorModulator.a;
    }
    float detail = 0.80 + 0.42 * dot(surface.rgb, vec3(0.3, 0.6, 0.1));
    if (FragmentHeat.z > 0.0 && DirectBlast) {
        float luma = dot(surface.rgb, vec3(0.3, 0.6, 0.1));
        float core = smoothstep(0.12, 0.61, glow.g);
        detail = clamp(0.52 + 1.22 * luma, 0.62, 1.32);
        glow.a *= mix(0.36, 0.86, core);
    }
    fragColor = vec4(glow.rgb * detail * face, glow.a * surface.a);
}

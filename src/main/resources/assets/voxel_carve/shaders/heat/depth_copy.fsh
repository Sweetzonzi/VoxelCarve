#version 330 core

uniform sampler2D uDepthSampler;

in vec2 vUv;
out vec4 fragColor;

void main() {
    fragColor = vec4(texture(uDepthSampler, vUv).r, 0.0, 0.0, 1.0);
}

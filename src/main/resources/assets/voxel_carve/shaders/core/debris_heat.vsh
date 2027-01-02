#version 150

in vec3 Position;
in vec2 UV0;
in vec3 Normal;

uniform mat4 ModelViewMat;
uniform mat4 ProjMat;
uniform mat4 TextureMat;

out vec2 uv;
out float face;
out vec3 localPosition;

void main() {
    localPosition = Position;
    gl_Position = ProjMat * ModelViewMat * vec4(Position, 1.0);
    uv = (TextureMat * vec4(UV0, 0.0, 1.0)).xy;
    face = 0.93 + 0.13 * dot(Normal, vec3(0.38, 0.82, 0.42));
}

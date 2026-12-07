/*
 * Distant terrain vertex shader. The mesh is built in world tiles around an origin and moved
 * into the scene's local coordinates here, so it stays put while the scene base shifts.
 */
#version 330

layout(location = 0) in vec3 vertf;  // local units relative to the mesh origin, y is height (down is positive)
layout(location = 1) in int rgb;
layout(location = 2) in float shade;

layout(std140) uniform uniforms {
  float cameraYaw;
  float cameraPitch;
  float cameraX;
  float cameraY;
  float cameraZ;
};

uniform mat4 worldProj;
uniform vec3 meshOffset;  // mesh origin in the scene's local coordinates
uniform float farViewDistance;
uniform float hazeStrength;

out vec3 fColor;
out vec2 fLocalXZ;
out float fFogAmount;

#include "farfog.glsl"

void main() {
  vec3 worldPos = vertf + meshOffset;
  gl_Position = worldProj * vec4(worldPos, 1.0);

  vec3 color = vec3(float(rgb >> 16 & 0xff), float(rgb >> 8 & 0xff), float(rgb & 0xff)) / 255.0;
  fColor = color * shade;

  fLocalXZ = worldPos.xz;
  fFogAmount = farViewFog(worldPos, hazeStrength);
}

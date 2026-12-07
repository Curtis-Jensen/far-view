/*
 * Distant terrain fragment shader. Cuts a hole where the normal, detailed scene is drawn,
 * and hazes everything else towards the sky color.
 */
#version 330

uniform vec4 fogColor;
uniform vec4 sceneRect;   // west, south, east, north of the loaded scene, in local units
uniform vec3 holeCircle;  // camera x, camera z, radius the detailed scene is sure to cover

in vec3 fColor;
in vec2 fLocalXZ;
in float fFogAmount;

out vec4 FragColor;

void main() {
  // The detailed scene only exists inside the loaded area, and only out to its draw distance.
  // Where both are true the detailed scene is drawn, so leave a hole for it.
  bool inScene = fLocalXZ.x > sceneRect.x && fLocalXZ.x < sceneRect.z && fLocalXZ.y > sceneRect.y && fLocalXZ.y < sceneRect.w;
  bool inDrawDistance = distance(fLocalXZ, holeCircle.xy) < holeCircle.z;
  if (inScene && inDrawDistance) {
    discard;
  }

  FragColor = vec4(mix(fColor, fogColor.rgb, fFogAmount), 1.0);
}

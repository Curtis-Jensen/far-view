/*
 * Far View distance haze, shared by the normal scene and the distant terrain so the two blend
 * into each other. Things fade towards the fog color the further they are from the camera,
 * reaching full fog at the far view distance.
 *
 * Needs cameraX, cameraZ (from the uniforms block) and farViewDistance in scope.
 */
float farViewFog(vec3 worldPos, float hazeStrength) {
  float dist = length(worldPos.xz - vec2(cameraX, cameraZ));
  float t = clamp(dist / farViewDistance, 0.0, 1.0);
  // Mostly clear up close, thickening with distance, always fully fogged at the very edge
  float haze = pow(t, 1.6) * hazeStrength;
  return max(haze, smoothstep(0.85, 1.0, t));
}

// Carcass: flying down the inside of a rib cage, lit from outside through torn membrane
#define STEPS 64
#define FAR 30.0
#define FOGD 0.0035
#define EMC vec3(1.0, 0.08, 0.03)
//@lib
float map(vec3 p) {
  vec3 q = p; q.xy -= path(p.z) * 0.45;
  vec2 sp = q.xy - vec2(0.0, 1.22);
  float mz = mod(p.z, 0.5) - 0.25;
  float vert = sdCyl(vec3(sp.x, mz, sp.y), 0.2, 0.16) - 0.035;
  vert = smin(vert, sdCap(vec3(sp.x, sp.y, mz), vec3(0.0), vec3(0.0, 0.42, -0.1), 0.05), 0.06);
  vert = smin(vert, sdCap(vec3(abs(sp.x), sp.y, mz), vec3(0.0), vec3(0.36, 0.05, 0.0), 0.045), 0.06);
  float cord = length(sp) - 0.11;
  float rr = length((q.xy - vec2(0.0, 0.05)) * vec2(1.0, 0.86));
  float mz2 = mod(p.z + (q.y - 1.2) * 0.22, 1.0) - 0.5;
  float rib = length(vec2(rr - 1.25, mz2)) - (0.07 + 0.012 * sin(rr * 30.0 + atan(q.y, q.x) * 9.0));
  float skin = abs(rr - 1.31) - 0.012;
  float holes = n3(p * vec3(1.3, 1.3, 0.9) + 3.0) - 0.52;
  skin = max(skin, holes * 0.6);
  float bone = smin(vert, rib, 0.08);
  float flesh = min(cord, skin);
  g_m = bone < flesh ? 2.0 : 1.0;
  g_em = 9.0;
  return min(min(bone, flesh), 0.7);
}
void camera(vec2 uv, out vec3 ro, out vec3 rd) {
  float z = u_flow * 1.0;
  ro = vec3(path(z) * 0.45 + vec2(0.0, -0.1), z);
  vec3 ta = vec3(path(z + 2.0) * 0.45 + vec2(0.15 * sin(u_time * 0.3), 0.0), z + 2.0);
  camLook(uv, ro, ta, 1.0, rd); g_lp = ro + vec3(0.0, 0.0, 0.8);
}
vec3 shade(vec3 p, vec3 n, vec3 rd, float t) {
  float m = g_m;
  return surf(m, p, n, rd, vec3(1.0, 0.8, 0.7) * (0.7 + 0.8 * u_lvl.w));
}
vec3 fogc(vec3 rd) {
  float k = 0.35 + 0.65 * pulse();
  return mix(vec3(0.10, 0.004, 0.004), vec3(0.75, 0.05, 0.02), smoothstep(-0.5, 0.9, rd.y + 0.3 * sin(rd.x * 3.0 + u_time * 0.2))) * k;
}

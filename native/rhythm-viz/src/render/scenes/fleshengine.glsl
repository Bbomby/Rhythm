// Flesh engine: rows of pistons crushing swollen sacs on the beat, ducts of gut along the walls
#define STEPS 80
#define FAR 26.0
#define FOGD 0.006
#define EMC vec3(1.0, 0.30, 0.06)
//@lib
float map(vec3 p) {
  float ci = floor(p.z / 2.2); float zl = p.z - (ci + 0.5) * 2.2;
  float side = p.x > 0.0 ? 1.0 : 0.0;
  vec3 q = vec3(abs(p.x) - 1.35, p.y, zl);
  float mine = mod(u_sync.w + ci + side, 2.0) < 1.0 ? 1.0 : 0.0;
  float s = mine * smoothstep(0.0, 0.1, u_sync.y) * exp(-max(u_sync.y - 0.1, 0.0) * 3.2);
  float fl = p.y + 1.3;
  g_m = abs(p.x) < 0.34 ? 6.0 : 7.0; g_em = 9.0;
  float d = fl;
  float wl = 2.3 - abs(p.x);
  float duct = length(vec2(wl, mod(p.y + 0.1 * sin(p.z * 0.7), 0.56) - 0.28)) - (0.15 + 0.03 * sin(p.z * 9.0) + 0.03 * pulse() * sin(p.z * 1.4 - u_flow * 3.0));
  float cl = 2.3 - p.y;
  if (wl < d) { d = wl; g_m = 7.0; }
  if (cl < d) { d = cl; g_m = 7.0; }
  if (duct < d) { d = duct; g_m = 1.0; }
  float hs = sdCyl(q - vec3(0.0, 1.65, 0.0), 0.45, 0.72);
  hs = min(hs, sdCyl(q - vec3(0.0, 0.95, 0.0), 0.5, 0.05));
  hs = min(hs, sdBox(q - vec3(0.0, -1.22, 0.0), vec3(0.72, 0.1, 0.72)));
  float hy = 0.72 - 0.86 * s;
  float pis = min(sdCyl(q - vec3(0.0, hy, 0.0), 0.38, 0.09), sdCap(q, vec3(0.0, hy, 0.0), vec3(0.0, 1.3, 0.0), 0.1));
  if (hs < d) { d = hs; g_m = 5.0; }
  if (pis < d) { d = pis; g_m = 4.0; }
  float sac = sdEll(q - vec3(0.0, -0.75, 0.0), vec3(0.5 + 0.2 * s, 0.62 - 0.12 * s, 0.5 + 0.2 * s));
  sac = smin(sac, sdCap(q, vec3(0.3, -0.85, 0.0), vec3(0.98, -0.25, 0.0), 0.07), 0.1);
  sac = smin(sac, sdCap(q, vec3(-0.3, -0.9, 0.0), vec3(-0.62, -1.3, 0.4), 0.06), 0.1);
  if (sac < 0.3) sac -= 0.05 * fbm3(vec3(q.x, q.y, p.z) * 4.0);
  if (sac < d) { d = sac; g_m = 1.0; }
  g_em = sdTorus(q - vec3(0.0, 0.9, 0.0), vec2(0.4, 0.02)) + (1.0 - s) * 0.5;
  return min(d, 0.8);
}
void camera(vec2 uv, out vec3 ro, out vec3 rd) {
  float z = u_flow * 0.7;
  ro = vec3(0.3 * sin(z * 0.3), 0.0, z);
  camLook(uv, ro, ro + vec3(0.25 * sin(u_time * 0.12), 0.1 * sin(u_time * 0.09), 1.0), 0.95, rd); g_lp = ro + vec3(0.0, 0.5, 0.9);
}
vec3 shade(vec3 p, vec3 n, vec3 rd, float t) {
  float m = g_m;
  return surf(m, p, n, rd, vec3(1.0, 0.8, 0.65) * (1.2 + 1.8 * u_lvl.w));
}
vec3 fogc(vec3 rd) { return vec3(0.035, 0.008, 0.004); }

// Catacomb: a tunnel walled with skulls; some scream on the kick, some watch
#define STEPS 56
#define FAR 22.0
#define FOGD 0.010
#define EMC vec3(1.0, 0.10, 0.04)
//@lib
float map(vec3 p) {
  vec3 q = p; q.xy -= path(p.z);
  float a = atan(q.y, q.x), r = length(q.xy);
  float wall = 1.52 - r;
  if (wall < 0.22) wall -= 0.12 * fbm3(p * 2.0);
  g_m = 7.0; g_em = 9.0;
  float d = wall;
  if (r > 0.75) {
    float zi = floor(p.z / 0.95); float zl = p.z - (zi + 0.5) * 0.95;
    float sa = 6.2831853 / 7.0; float ao = a + 3.14159265 + mod(zi, 2.0) * sa * 0.5;
    float ai = floor(ao / sa); float al = ao - (ai + 0.5) * sa;
    float h = hash(vec2(ai, zi));
    float iw = 1.28 - r;
    vec3 s = vec3(al * 1.28, zl * 0.62 + iw * 0.78, iw * 0.62 - zl * 0.78) / 0.82;
    s.xy *= rot((h - 0.5) * 0.7);
    float jaw = clamp(step(0.55, h) * u_sync.z * 1.3 + 0.15 * h, 0.0, 1.0);
    // the full skull only near it; a bounding ball everywhere else (most samples)
    float sk = (length(s - vec3(0.0, -0.04, -0.04)) - 0.70) * 0.82 * 0.8;
    if (sk < 0.06) sk = skull(s, jaw) * 0.82 * 0.8; else sk += 0.02;
    if (sk < d) { d = sk; g_m = 2.0; }
    if (h > 0.72) g_em = (length(vec3(abs(s.x) - 0.165, s.y + 0.005, s.z - 0.30)) - 0.035) * 0.82;
  }
  return min(d, 0.6);
}
void camera(vec2 uv, out vec3 ro, out vec3 rd) { camPath(uv, u_flow * 0.9, 0.95, 0.2 * sin(u_time * 0.17), ro, rd); }
vec3 shade(vec3 p, vec3 n, vec3 rd, float t) {
  float m = g_m, em = g_em;
  vec3 c = surf(m, p, n, rd, vec3(1.0, 0.78, 0.62) * (0.8 + 1.4 * u_lvl.w));
  return c + EMC * exp(-max(em, 0.0) * 14.0) * (0.8 + 2.0 * u_lvl.z);
}
vec3 fogc(vec3 rd) { return vec3(0.02, 0.003, 0.003); }

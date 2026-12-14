// Reliquary: one great skull hung on chains, crowned with wire; the jaw follows the bass
#define STEPS 72
#define FAR 14.0
#define FOGD 0.012
#define EMC vec3(1.0, 0.09, 0.03)
//@lib
float map(vec3 p) {
  vec3 s = p; s.xz *= rot(0.5 * sin(u_time * 0.23)); s.yz *= rot(0.12 * sin(u_time * 0.31) - 0.08);
  s /= 1.7;
  float jaw = clamp(0.1 + 0.9 * u_lvl.x, 0.0, 1.0);
  float sk = skull(s, jaw) * 1.7;
  vec3 w = s - vec3(0.0, 0.27, -0.08); w.yz *= rot(0.22);
  float wire = wireRing(w * 1.7 / 1.0, 0.76, 26.0);
  vec3 c = vec3(abs(p.x) - 0.42, p.y, p.z + 0.25); c.xy *= rot(-0.16);
  float ch = max(chain(c, 0.55), 0.95 - p.y);
  float eye = (length(vec3(abs(s.x) - 0.165, s.y + 0.005, s.z - 0.28)) - 0.04) * 1.7;
  g_em = eye; g_m = 2.0;
  float d = sk;
  if (wire < d) { d = wire; g_m = 4.0; }
  if (ch < d) { d = ch; g_m = 5.0; }
  if (eye < d) { d = eye; g_m = 3.0; }
  return d;
}
void camera(vec2 uv, out vec3 ro, out vec3 rd) {
  ro = vec3(0.35 * sin(u_time * 0.13), -0.1 + 0.1 * sin(u_time * 0.19), 2.35 - 0.25 * u_sync.z);
  camLook(uv, ro, vec3(0.0, -0.05, 0.0), 1.15, rd); g_lp = vec3(1.4, 1.8, 3.0);
}
vec3 shade(vec3 p, vec3 n, vec3 rd, float t) {
  float m = g_m;
  vec3 c = surf(m, p, n, rd, vec3(1.0, 0.86, 0.74) * (2.6 + 4.0 * u_lvl.w));
  c += vec3(0.9, 0.03, 0.01) * pow(max(dot(n, normalize(vec3(-0.5, 0.2, -1.0))), 0.0), 2.0) * (0.25 + 0.9 * u_lvl.x);
  return c;
}
vec3 fogc(vec3 rd) { return vec3(0.045, 0.003, 0.003) * (1.0 - 0.6 * abs(rd.y)); }

// Bound heart: a beating organ strung up on chains and cinched in barbed wire
#define STEPS 72
#define FAR 14.0
#define FOGD 0.012
#define EMC vec3(1.0, 0.07, 0.03)
//@lib
float map(vec3 p) {
  float beat = u_sync.z;
  float R = 0.80 + 0.09 * beat + 0.02 * sin(u_time * 1.3);
  vec3 q = p; q.xz *= rot(u_time * 0.17);
  float flesh = sdEll(q, vec3(R, R * 1.1, R * 0.92));
  flesh = smin(flesh, length(q - vec3(0.30, 0.52, 0.02)) - 0.44 * R, 0.2);
  flesh = smin(flesh, length(q - vec3(-0.30, 0.48, 0.06)) - 0.40 * R, 0.2);
  flesh = smin(flesh, sdCap(q, vec3(0.1, 0.7, 0.0), vec3(0.22, 1.28, -0.05), 0.13), 0.1);
  flesh = smin(flesh, sdCap(q, vec3(-0.2, 0.7, 0.1), vec3(-0.42, 1.12, 0.2), 0.09), 0.1);
  if (flesh < 0.4) flesh -= 0.07 * fbm3(q * 3.0) + 0.02 * (1.0 - veins(q * 3.0));
  vec3 w2 = q; w2.xy *= rot(1.15); vec3 w3 = q; w3.yz *= rot(1.0); w3.xy *= rot(-0.5);
  float wire = min(wireRing(q - vec3(0.0, -0.1, 0.0), 0.80, 24.0), min(wireRing(w2, 0.86, 24.0), wireRing(w3, 0.86, 24.0)));
  flesh = smax(flesh, -(wire - 0.05), 0.07);
  vec3 c = vec3(abs(p.x), p.y, abs(p.z)) - vec3(0.45, 0.55, 0.3); c.xy *= rot(0.75); c.yz *= rot(-0.3);
  float ch = max(chain(c, 0.5), 0.9 - length(p));
  float drip = sdCap(q, vec3(0.05, -R, 0.0), vec3(0.05, -R - 0.5 - 0.3 * beat, 0.0), 0.02);
  flesh = smin(flesh, drip, 0.08);
  g_em = flesh + 0.22; g_m = 1.0;
  float d = flesh;
  if (wire < d) { d = wire; g_m = 4.0; }
  if (ch < d) { d = ch; g_m = 5.0; }
  return d;
}
void camera(vec2 uv, out vec3 ro, out vec3 rd) {
  float a = 0.4 * sin(u_time * 0.11);
  ro = vec3(sin(a) * 3.0, 0.25 * sin(u_time * 0.17), cos(a) * 3.0);
  camLook(uv, ro, vec3(0.0, 0.1, 0.0), 1.2, rd); g_lp = vec3(-1.6, 2.0, 2.8);
}
vec3 shade(vec3 p, vec3 n, vec3 rd, float t) {
  float m = g_m;
  vec3 c = surf(m, p, n, rd, vec3(1.0, 0.85, 0.75) * (3.0 + 4.0 * u_lvl.w));
  c += vec3(0.9, 0.03, 0.01) * pow(max(dot(n, normalize(vec3(0.6, 0.1, -1.0))), 0.0), 2.0) * (0.3 + u_lvl.x);
  return c;
}
vec3 fogc(vec3 rd) { return vec3(0.04, 0.003, 0.003) * (1.0 - 0.6 * abs(rd.y)); }

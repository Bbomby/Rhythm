// Gullet: a ribbed throat of wet flesh that swallows in time with the bass
#define STEPS 60
#define FAR 24.0
#define FOGD 0.010
#define EMC vec3(1.0, 0.16, 0.06)
//@lib
float map(vec3 p) {
  vec3 q = p; q.xy -= path(p.z);
  float a = atan(q.y, q.x), r = length(q.xy);
  float squeeze = (0.5 + 0.5 * sin(p.z * 0.8 - u_flow * 2.2)) * pulse();
  float R = 1.2 + 0.14 * sin(p.z * 0.53 + a * 2.0) - 0.2 * squeeze;
  float wall = R - r;
  wall -= 0.07 * sin(a * 9.0 + 1.6 * sin(p.z * 1.3));
  if (wall < 0.4) wall -= 0.10 * fbm3(p * 2.3);
  float mz = mod(p.z, 2.0) - 1.0;
  float rib = length(vec2(r - (R - 0.06), mz)) - (0.10 + 0.025 * sin(a * 16.0));
  float nerve = length(q.xy - vec2(0.25 * sin(p.z * 1.1), R * 0.74)) - 0.028;
  float d = smin(wall, rib, 0.12);
  g_m = rib < wall ? 2.0 : 1.0;
  g_em = nerve;
  if (nerve < d) { d = nerve; g_m = 3.0; }
  return d;
}
void camera(vec2 uv, out vec3 ro, out vec3 rd) { camPath(uv, u_flow * 1.2, 1.1, 0.15 * sin(u_time * 0.21), ro, rd); }
vec3 shade(vec3 p, vec3 n, vec3 rd, float t) {
  float m = g_m, em = g_em;
  vec3 c = surf(m, p, n, rd, vec3(1.0, 0.72, 0.6) * (0.9 + 1.3 * u_lvl.w));
  return c + EMC * exp(-em * 3.5) * 0.25 * (0.4 + u_lvl.x);
}
vec3 fogc(vec3 rd) { return vec3(0.05, 0.004, 0.004); }

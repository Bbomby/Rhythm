// Chain hall: shrouded shapes, hooks and red lamps hanging over a flooded floor
#define STEPS 80
#define FAR 26.0
#define FOGD 0.007
#define EMC vec3(1.0, 0.07, 0.02)
//@lib
float map(vec3 p) {
  float fl = p.y + 1.5 + 0.015 * sin(p.x * 5.0 + u_time) * sin(p.z * 4.0 - u_time * 0.7);
  g_m = 6.0; g_em = 9.0;
  float d = fl;
  vec2 c = floor(p.xz / 2.0); vec2 l = p.xz - (c + 0.5) * 2.0;
  float h1 = hash(c), h2 = hash(c + 7.7);
  vec2 o = (vec2(h1, h2) - 0.5) * 0.7;
  vec3 q = vec3(l.x - o.x, p.y, l.y - o.y);
  float sw = 3.5 - p.y;
  q.x += sin(u_time * 0.8 + h1 * 40.0) * 0.03 * sw * (1.0 + 1.5 * u_sync.z);
  q.z += cos(u_time * 0.63 + h2 * 40.0) * 0.02 * sw;
  float yb = mix(-0.5, 0.9, h2);
  float kind = fract(h1 * 7.31);
  if (kind > 0.88) yb = -1.6;
  float ch = max(chain(q, 0.8), yb - q.y);
  if (ch < d) { d = ch; g_m = 5.0; }
  vec3 b = q - vec3(0.0, yb, 0.0);
  if (kind < 0.45) {
    float body = sdEll(b - vec3(0.0, -0.85, 0.0), vec3(0.24, 0.72, 0.2));
    body = smin(body, sdEll(b - vec3(0.0, -0.42, 0.0), vec3(0.33, 0.17, 0.2)), 0.12);
    body = smin(body, length(b - vec3(0.0, -0.13, 0.02)) - 0.14, 0.08);
    body -= 0.012 * abs(sin(b.y * 26.0 + atan(b.z, b.x) * 2.0));
    if (body < d) { d = body; g_m = 8.0; }
  } else if (kind < 0.7) {
    vec3 k = b - vec3(0.0, -0.2, 0.0);
    float hook = length(vec2(length(k.xy) - 0.16, k.z)) - 0.03;
    hook = max(hook, -max(k.y, -k.x));
    hook = min(hook, sdCap(b, vec3(0.0), vec3(0.0, -0.05, 0.0), 0.03));
    hook = min(hook, sdCap(k, vec3(0.16, 0.0, 0.0), vec3(0.19, 0.16, 0.0), 0.022));
    if (hook < d) { d = hook; g_m = 4.0; }
  } else if (kind < 0.88) {
    float bulb = length(b - vec3(0.0, -0.12, 0.0)) - 0.09;
    g_em = bulb;
    if (bulb < d) { d = bulb; g_m = 3.0; }
  }
  return min(d, 0.6);
}
void camera(vec2 uv, out vec3 ro, out vec3 rd) {
  float z = u_flow * 0.6;
  ro = vec3(0.25 * sin(z * 0.4), 0.05 * sin(u_time * 0.5), z);
  camLook(uv, ro, ro + vec3(0.3 * sin(u_time * 0.14), 0.12 * sin(u_time * 0.1), 1.0), 1.0, rd); g_lp = ro + vec3(0.0, 0.6, 0.6);
}
vec3 shade(vec3 p, vec3 n, vec3 rd, float t) {
  float m = g_m;
  return surf(m, p, n, rd, vec3(0.9, 0.8, 0.75) * (1.5 + 2.0 * u_lvl.w));
}
vec3 fogc(vec3 rd) { return vec3(0.03, 0.004, 0.005); }

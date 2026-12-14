// Shared library for the raymarched scenes. A scene supplies:
//   float map(vec3 p)                       distance; sets g_m (material id) and g_em (distance to emitters)
//   void camera(vec2 uv, out vec3 ro, out vec3 rd)
//   vec3 shade(vec3 p, vec3 n, vec3 rd, float t)
//   vec3 fogc(vec3 rd)                      fog / background colour
// and the constants STEPS, FAR, FOGD (fog density), EMC (emitter colour).
float g_m;
float g_em;
vec3 g_lp;
float map(vec3 p);

const vec3 BONE = vec3(0.74, 0.68, 0.56);
const vec3 FLESH = vec3(0.46, 0.10, 0.09);
const vec3 BLOOD = vec3(0.42, 0.012, 0.010);
const vec3 RUST = vec3(0.30, 0.13, 0.06);
const vec3 STEEL = vec3(0.20, 0.215, 0.235);
const vec3 TAR = vec3(0.035, 0.032, 0.036);

mat2 rot(float a) { float c = cos(a), s = sin(a); return mat2(c, -s, s, c); }
float smin(float a, float b, float k) { float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0); return mix(b, a, h) - k * h * (1.0 - h); }
float smax(float a, float b, float k) { return -smin(-a, -b, k); }
float sdTorus(vec3 p, vec2 t) { vec2 q = vec2(length(p.xz) - t.x, p.y); return length(q) - t.y; }
float sdCap(vec3 p, vec3 a, vec3 b, float r) { vec3 pa = p - a, ba = b - a; float h = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0); return length(pa - ba * h) - r; }
float sdBox(vec3 p, vec3 b) { vec3 q = abs(p) - b; return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0); }
float sdEll(vec3 p, vec3 r) { float k0 = length(p / r); float k1 = length(p / (r * r)); return k0 * (k0 - 1.0) / max(k1, 1e-4); }
float sdCyl(vec3 p, float r, float h) { vec2 d = abs(vec2(length(p.xz), p.y)) - vec2(r, h); return min(max(d.x, d.y), 0.0) + length(max(d, 0.0)); }
// chain link lying in the xy plane: le = half length of the straight part, r1 = bend radius, r2 = wire radius
float sdLink(vec3 p, float le, float r1, float r2) { vec3 q = vec3(p.x, max(abs(p.y) - le, 0.0), p.z); return length(vec2(length(q.xy) - r1, q.z)) - r2; }

float h31(vec3 p) { p = fract(p * 0.3183099 + 0.1); p *= 17.0; return fract(p.x * p.y * p.z * (p.x + p.y + p.z)); }
float n3(vec3 x) {
  vec3 i = floor(x), f = fract(x); f = f * f * (3.0 - 2.0 * f);
  return mix(mix(mix(h31(i), h31(i + vec3(1, 0, 0)), f.x), mix(h31(i + vec3(0, 1, 0)), h31(i + vec3(1, 1, 0)), f.x), f.y),
             mix(mix(h31(i + vec3(0, 0, 1)), h31(i + vec3(1, 0, 1)), f.x), mix(h31(i + vec3(0, 1, 1)), h31(i + vec3(1, 1, 1)), f.x), f.y), f.z);
}
float fbm3(vec3 p) { float a = 0.5, s = 0.0; for (int i = 0; i < 3; i++) { s += a * n3(p); p = p * 2.03 + 7.1; a *= 0.5; } return s; }
// sinew: thin branching ridges (0 on a vein, ~1 between them)
float veins(vec3 p) { float a = abs(n3(p) - 0.5), b = abs(n3(p * 2.1 + 3.7) - 0.5); return clamp(min(a, b * 1.4) * 6.0, 0.0, 1.0); }

float skull(vec3 p, float jaw) {
  vec3 q = vec3(abs(p.x), p.y, p.z);
  float d = sdEll(p - vec3(0.0, 0.14, -0.10), vec3(0.41, 0.42, 0.50));
  d = smin(d, sdEll(p - vec3(0.0, -0.20, 0.20), vec3(0.25, 0.25, 0.23)), 0.12);
  d = smin(d, sdEll(q - vec3(0.29, -0.11, 0.17), vec3(0.10, 0.065, 0.17)), 0.07);
  d = smin(d, sdEll(q - vec3(0.17, 0.13, 0.35), vec3(0.17, 0.055, 0.08)), 0.06);
  d = smax(d, -sdEll(q - vec3(0.17, -0.01 + 0.25 * (q.x - 0.17), 0.42), vec3(0.125, 0.105, 0.16)), 0.03);
  d = smax(d, -sdEll(q - vec3(0.028, -0.19, 0.44), vec3(0.042, 0.085, 0.10)), 0.025);
  d = smax(d, -(length(q - vec3(0.47, -0.17, 0.14)) - 0.19), 0.06);
  d = smax(d, -(length(q - vec3(0.20, -0.30, 0.36)) - 0.07), 0.05);
  float arc = 0.385 - p.x * p.x * 2.4;
  float tx = mod(p.x + 0.0275, 0.055) - 0.0275;
  float up = sdBox(vec3(tx, p.y + 0.445, p.z - arc), vec3(0.019, 0.05, 0.022)) - 0.008;
  d = min(d, max(up, abs(p.x) - 0.165));
  vec3 j = p - vec3(0.0, -0.22, -0.02); j.yz *= rot(jaw * 0.42);   vec3 jq = vec3(abs(j.x), j.y, j.z);
  float man = sdEll(j - vec3(0.0, -0.37, 0.16), vec3(0.21, 0.08, 0.235));
  man = smax(man, -sdEll(j - vec3(0.0, -0.32, 0.10), vec3(0.15, 0.10, 0.22)), 0.04);
  man = smin(man, sdCap(jq, vec3(0.20, -0.35, 0.06), vec3(0.27, -0.03, -0.02), 0.035), 0.05);
  float lo = sdBox(vec3(mod(j.x + 0.0275, 0.055) - 0.0275, j.y + 0.285, j.z - (arc - 0.035)), vec3(0.018, 0.045, 0.02)) - 0.008;
  man = min(man, max(lo, abs(j.x) - 0.15));
  return min(d, man);
}
// endless chain along y through the origin (link pitch 0.30 * s)
float chain(vec3 p, float s) {
  p /= s;
  vec3 a = vec3(p.x, mod(p.y, 0.6) - 0.3, p.z);
  vec3 b = vec3(p.z, mod(p.y + 0.3, 0.6) - 0.3, p.x);
  return min(sdLink(a, 0.10, 0.075, 0.024), sdLink(b, 0.10, 0.075, 0.024)) * s;
}
// ring of barbed wire around the y axis: twin twisted strands with n barbs
float wireRing(vec3 p, float R, float n) {
  float a = atan(p.z, p.x); float rr = length(p.xz) - R;
  vec2 s = vec2(rr, p.y) * rot(a * n * 2.0);
  float d = length(vec2(abs(s.x) - 0.014, s.y)) - 0.011;
  float sp = 6.2831853 / n; float al = (mod(a, sp) - 0.5 * sp) * R;
  vec3 b = vec3(al, rr, p.y);
  d = min(d, length(b) - 0.026);
  d = min(d, sdCap(b, vec3(-0.025, -0.07, -0.05), vec3(0.025, 0.07, 0.05), 0.008));
  d = min(d, sdCap(b, vec3(0.025, -0.07, 0.05), vec3(-0.025, 0.07, -0.05), 0.008));
  return d;
}

// winding path the tunnel scenes follow
vec2 path(float z) { return vec2(sin(z * 0.19) * 1.1 + sin(z * 0.071) * 0.7, cos(z * 0.153) * 0.8); }

// heartbeat-like pulse from the bass (never fully still, so quiet passages still breathe)
float pulse() { return 0.25 + 0.75 * u_lvl.x; }
void camPath(vec2 uv, float z, float fov, float roll, out vec3 ro, out vec3 rd) {
  ro = vec3(path(z), z);
  vec3 ta = vec3(path(z + 1.6), z + 1.6);
  vec3 f = normalize(ta - ro), r = normalize(cross(vec3(0.0, 1.0, 0.0), f)), u = cross(f, r);
  uv *= rot(roll);
  rd = normalize(f * fov + uv.x * r + uv.y * u);
  g_lp = ro + f * 0.9;
}
void camLook(vec2 uv, vec3 ro, vec3 ta, float fov, out vec3 rd) {
  vec3 f = normalize(ta - ro), r = normalize(cross(vec3(0.0, 1.0, 0.0), f)), u = cross(f, r);
  rd = normalize(f * fov + uv.x * r + uv.y * u);
}

vec3 nrm(vec3 p) {
  vec2 e = vec2(0.003, 0.0);
  return normalize(vec3(map(p + e.xyy) - map(p - e.xyy), map(p + e.yxy) - map(p - e.yxy), map(p + e.yyx) - map(p - e.yyx)));
}
float occ(vec3 p, vec3 n) {
  float a = 0.0, s = 1.0;
  for (int i = 1; i <= 4; i++) { float h = 0.07 * float(i); a += (h - map(p + n * h)) * s; s *= 0.62; }
  return clamp(1.0 - 2.0 * a, 0.0, 1.0);
}
// one key light, wet specular, rim in the accent colour; alb = albedo, wet = 0 dry .. 1 slick
vec3 lit(vec3 p, vec3 n, vec3 rd, vec3 alb, float wet, vec3 lp, vec3 lc) {
  vec3 l = lp - p; float ld = length(l); l /= ld;
  float att = 1.0 / (1.0 + 0.12 * ld * ld);
  float dif = max(dot(n, l), 0.0);
  float sp = pow(max(dot(reflect(rd, n), l), 0.0), mix(12.0, 60.0, wet)) * (0.15 + 0.85 * wet);
  float fr = pow(1.0 - max(dot(-rd, n), 0.0), 3.0);
  float o = occ(p, n);
  vec3 acc = mix(vec3(0.75, 0.05, 0.03), u_c1, 0.2);
  vec3 c = alb * (dif * att * lc + 0.06) * o;
  c += lc * sp * att * o;
  c += acc * fr * 0.22 * o;
  return c;
}
// materials: 1 flesh, 2 bone, 3 emitter, 4 steel, 5 rust, 6 blood, 7 tar/stone, 8 cloth
vec3 surf(float m, vec3 p, vec3 n, vec3 rd, vec3 lc) {
  if (m < 1.5) { float v = veins(p * 3.0); vec3 a = mix(vec3(0.15, 0.02, 0.05), FLESH, v); a = mix(a, vec3(0.6, 0.3, 0.26), fbm3(p * 1.7) * 0.5); return lit(p, n, rd, a, 0.9, g_lp, lc); }
  if (m < 2.5) { vec3 a = BONE * (0.5 + 0.55 * fbm3(p * 5.0)); a = mix(a, BLOOD, smoothstep(0.58, 0.78, n3(p * vec3(2.6, 1.1, 2.6))) * 0.75); return lit(p, n, rd, a, 0.2, g_lp, lc); }
  if (m < 3.5) return EMC * 2.5;
  if (m < 4.5) { vec3 a = STEEL * (0.6 + 0.6 * n3(p * 9.0)); a = mix(a, RUST, smoothstep(0.45, 0.7, fbm3(p * 3.0))); return lit(p, n, rd, a, 0.6, g_lp, lc); }
  if (m < 5.5) { vec3 a = RUST * (0.25 + 0.9 * fbm3(p * 4.0)); a = mix(a, STEEL * 0.5, smoothstep(0.5, 0.62, n3(p * 1.7))); return lit(p, n, rd, a, 0.15, g_lp, lc); }
  if (m < 6.5) return lit(p, n, rd, BLOOD * 0.3, 1.0, g_lp, lc);
  if (m < 7.5) { vec3 a = TAR * (0.6 + 1.2 * fbm3(p * 3.0)); return lit(p, n, rd, a, 0.35, g_lp, lc); }
  vec3 a = vec3(0.30, 0.27, 0.22) * (0.5 + 0.6 * fbm3(p * 6.0)); a = mix(a, BLOOD, smoothstep(0.5, 0.7, fbm3(p * 2.0 + 4.0)) * 0.8);
  return lit(p, n, rd, a, 0.05, g_lp, lc);
}

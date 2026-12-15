//! Layer mappings: mathematical re-mappings of where a layer is sampled, applied in the
//! mixer so they work on every layer kind (MilkDrop, classic, video). Each mapping is
//! driven by time, a beat envelope and bass / mids / treble, and has a 1..6 "detail".
//!
//! Also holds the shared Gray-Scott reaction-diffusion simulation used by mapping 15.

use glow::HasContext;

pub const MAP_NONE: i32 = 0;
pub const MAP_COUNT: i32 = 22;

/// UI names, index = mapping id (keep in sync with LayerSpec.FX_NAMES in the app).
pub const MAP_NAMES: [&str; 22] = [
    "Flat", "Mandala", "Kaleidoscope", "Polygon tunnel", "Infinite zoom", "Tunnel", "Sphere", "Warp", "Lens bend", "Wormhole",
    "Shapes", "Corridor", "Maze tiles", "Hex tiles", "Liquid", "Cells", "Ring tunnel", "Cube", "Sphere field", "Skull",
    "Rings", "Warp speed",
];

/// GLSL ES 3.00 mapping library. Needs `u_tex`, `u_rd`, `u_map`, `u_mp`, `u_ab` and `W`
/// declared by the including shader. Entry point: `vec3 mapped(vec2 uv)`.
pub const MAP_GLSL: &str = r#"
const float PI = 3.14159265;
vec2 mirror2(vec2 p) { return abs(fract(p * 0.5 + 0.5) * 2.0 - 1.0); }
// Sampling gradients are taken once at the top of mapped() (uniform control flow) and reused:
// several mappings sample inside per-pixel branches, where implicit derivatives are undefined.
vec2 g_dx, g_dy;
vec3 S(vec2 uv) { return textureGrad(u_tex, mirror2(uv), g_dx, g_dy).rgb; }
vec2 asp() { float a = u_mp.w; return a > 1.0 ? vec2(a, 1.0) : vec2(1.0, 1.0 / a); }
vec2 toC(vec2 uv) { return (uv * 2.0 - 1.0) * asp(); }
vec2 fromC(vec2 p) { return p / asp() * 0.5 + 0.5; }
mat2 rot(float a) { float s = sin(a), c = cos(a); return mat2(c, -s, s, c); }
vec2 cmul(vec2 a, vec2 b) { return vec2(a.x * b.x - a.y * b.y, a.x * b.y + a.y * b.x); }
vec2 cdiv(vec2 a, vec2 b) { float d = dot(b, b) + 1e-6; return vec2(a.x * b.x + a.y * b.y, a.y * b.x - a.x * b.y) / d; }
float h21(vec2 p) { p = fract(p * vec2(123.34, 456.21)); p += dot(p, p + 45.32); return fract(p.x * p.y); }
float vnoise(vec2 p) {
    vec2 i = floor(p), f = fract(p);
    f = f * f * (3.0 - 2.0 * f);
    return mix(mix(h21(i), h21(i + vec2(1.0, 0.0)), f.x), mix(h21(i + vec2(0.0, 1.0)), h21(i + vec2(1.0, 1.0)), f.x), f.y);
}
float fbm(vec2 p) { float s = 0.0, a = 0.5; for (int i = 0; i < 4; i++) { s += a * vnoise(p); p = p * 2.03 + 1.7; a *= 0.5; } return s; }
vec2 curl(vec2 p) {
    float e = 0.02;
    float n1 = fbm(p + vec2(0.0, e)), n2 = fbm(p - vec2(0.0, e));
    float n3 = fbm(p + vec2(e, 0.0)), n4 = fbm(p - vec2(e, 0.0));
    return vec2(n1 - n2, -(n3 - n4)) / (2.0 * e);
}
float sdShape(vec3 q, float d) {
    int k = int(d + 0.5) - (int(d + 0.5) / 3) * 3;
    if (k == 1) { vec3 b = abs(q) - vec3(0.5); return length(max(b, 0.0)) + min(max(b.x, max(b.y, b.z)), 0.0) - 0.08; }
    if (k == 2) { vec2 t = vec2(length(q.xz) - 0.6, q.y); return length(t) - 0.25; }
    return mix(length(q) - 0.7, (abs(q.x) + abs(q.y) + abs(q.z) - 0.95) * 0.577, 0.55);
}
float m_smin(float a, float b, float k) { float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0); return mix(b, a, h) - k * h * (1.0 - h); }
float m_smax(float a, float b, float k) { return -m_smin(-a, -b, k); }
float m_cap(vec3 p, vec3 a, vec3 b, float r) { vec3 pa = p - a, ba = b - a; float h = clamp(dot(pa, ba) / dot(ba, ba), 0.0, 1.0); return length(pa - ba * h) - r; }
float m_box(vec3 p, vec3 b) { vec3 q = abs(p) - b; return length(max(q, 0.0)) + min(max(q.x, max(q.y, q.z)), 0.0); }
float m_ell(vec3 p, vec3 r) { float k0 = length(p / r); float k1 = length(p / (r * r)); return k0 * (k0 - 1.0) / max(k1, 1e-4); }
// skull looking down +z, about 1.1 tall; jaw 0..1 opens the mandible (same model as the Catacomb scene)
float m_skull(vec3 p, float jaw) {
    vec3 q = vec3(abs(p.x), p.y, p.z);
    float d = m_ell(p - vec3(0.0, 0.14, -0.10), vec3(0.41, 0.42, 0.50));
    d = m_smin(d, m_ell(p - vec3(0.0, -0.20, 0.20), vec3(0.25, 0.25, 0.23)), 0.12);
    d = m_smin(d, m_ell(q - vec3(0.29, -0.11, 0.17), vec3(0.10, 0.065, 0.17)), 0.07);
    d = m_smin(d, m_ell(q - vec3(0.17, 0.13, 0.35), vec3(0.17, 0.055, 0.08)), 0.06);
    d = m_smax(d, -m_ell(q - vec3(0.17, -0.01 + 0.25 * (q.x - 0.17), 0.42), vec3(0.125, 0.105, 0.16)), 0.03);
    d = m_smax(d, -m_ell(q - vec3(0.028, -0.19, 0.44), vec3(0.042, 0.085, 0.10)), 0.025);
    d = m_smax(d, -(length(q - vec3(0.47, -0.17, 0.14)) - 0.19), 0.06);
    d = m_smax(d, -(length(q - vec3(0.20, -0.30, 0.36)) - 0.07), 0.05);
    float arc = 0.385 - p.x * p.x * 2.4;
    float tx = mod(p.x + 0.0275, 0.055) - 0.0275;
    float up = m_box(vec3(tx, p.y + 0.445, p.z - arc), vec3(0.019, 0.05, 0.022)) - 0.008;
    d = min(d, max(up, abs(p.x) - 0.165));
    vec3 j = p - vec3(0.0, -0.22, -0.02); j.yz *= rot(jaw * 0.42); vec3 jq = vec3(abs(j.x), j.y, j.z);
    float man = m_ell(j - vec3(0.0, -0.37, 0.16), vec3(0.21, 0.08, 0.235));
    man = m_smax(man, -m_ell(j - vec3(0.0, -0.32, 0.10), vec3(0.15, 0.10, 0.22)), 0.04);
    man = m_smin(man, m_cap(jq, vec3(0.20, -0.35, 0.06), vec3(0.27, -0.03, -0.02), 0.035), 0.05);
    float lo = m_box(vec3(mod(j.x + 0.0275, 0.055) - 0.0275, j.y + 0.285, j.z - (arc - 0.035)), vec3(0.018, 0.045, 0.02)) - 0.008;
    man = min(man, max(lo, abs(j.x) - 0.15));
    return min(d, man);
}
bool g_skull = false;
float g_jaw = 0.0;
float objD(vec3 q, float d) {
    if (g_skull) {
        vec3 s = (q + vec3(0.0, 0.10, 0.0)) * 0.55;
        // cheap bounding ball away from the surface; the full model only near it
        float b = length(s - vec3(0.0, -0.04, -0.04)) - 0.70;
        return (b > 0.08 ? b : m_skull(s, g_jaw)) / 0.55 * 0.8;
    }
    return sdShape(q, d);
}
float hexd(vec2 p) { p = abs(p); return max(dot(p, vec2(0.8660254, 0.5)), p.y); }

vec3 mapped(vec2 uv) {
    float d = u_mp.x, t = u_mp.y, beat = u_mp.z;
    float bass = u_ab.x, mid = u_ab.y, tre = u_ab.z;
    // the controls every mapping shares: depth zooms the picture it starts from, twist swirls it
    // further the further out it is (which is what turns a tunnel into a vortex)
    vec2 p = toC(uv) / u_mk.y;
    p = rot(u_mk.x * 2.5 * length(p)) * p;
    uv = fromC(p);
    int m = u_map;
    // mappings magnify detail roughly with their detail setting
    float mag = 1.0 + 0.5 * d;
    g_dx = dFdx(uv) * mag;
    g_dy = dFdy(uv) * mag;
    if (m == 1) { // fractal mirror: kaleidoscopic IFS
        p *= 1.2 - (bass * 0.3 + beat * 0.2);
        int n = int(d + 0.5);
        for (int i = 0; i < 6; i++) {
            if (i >= n) break;
            p = abs(p);
            p -= vec2(0.5 + sin(t * 0.5) * 0.1 + tre * 0.15);
            p *= rot(t * 0.2 + mid * 1.2 + float(i) * 0.4);
            p *= 1.35;
        }
        return S(p);
    }
    if (m == 2) { // kaleidoscope
        float n = 4.0 + 2.0 * d, seg = 2.0 * PI / n;
        float r = length(p) * (1.0 - 0.25 * bass - 0.1 * beat);
        float a = mod(atan(p.y, p.x) + t * 0.15 + mid * 0.5, seg);
        a = abs(a - seg * 0.5);
        return S(fromC(r * vec2(cos(a), sin(a))));
    }
    if (m == 3) { // polygon tunnel: detail = number of walls (3..8)
        float n = 2.0 + d, seg = 2.0 * PI / n;
        float a = atan(p.y, p.x) + t * 0.1 + mid * 0.3;
        float side = floor(a / seg), al = a - (side + 0.5) * seg;
        float r = max(length(p) * cos(al) / cos(seg * 0.5), 1e-3);
        float u = tan(al) / tan(seg * 0.5) * 0.5 + 0.5;
        vec3 c = S(vec2(u + side, 0.35 / r + t * 0.5 + beat * 0.25));
        // corners fall into shadow, the far end into black
        return c * clamp(r * 1.8, 0.0, 1.0) * (0.55 + 0.45 * cos(al / seg * PI));
    }
    if (m == 4) { // log-polar spiral (Droste-like infinite zoom)
        vec2 w = vec2(log(max(length(p), 1e-4)), atan(p.y, p.x));
        w = rot(0.35 + mid * 0.3) * w;
        return S(vec2(w.x * 0.6 - t * 0.25 - bass * 0.15, w.y * d / (2.0 * PI)));
    }
    if (m == 5) { // tunnel
        float r = max(length(p), 1e-3), a = atan(p.y, p.x);
        vec3 c = S(vec2(a / PI * 0.5 * d + t * 0.05 + mid * 0.1, 0.35 / r + t * 0.5 + beat * 0.25));
        return c * clamp(r * 1.8, 0.0, 1.0);
    }
    if (m == 6) { // sphere
        vec2 q = p / (0.85 + 0.12 * bass + 0.06 * beat);
        float r2 = dot(q, q);
        if (r2 > 1.0) return S(uv) * 0.15;
        float z = sqrt(1.0 - r2);
        vec3 n = vec3(q, z);
        n.xz = rot(t * 0.4 + mid * 0.6) * n.xz;
        n.yz = rot(0.35) * n.yz;
        vec2 sp = vec2(atan(n.x, n.z) / PI * 0.5 * d, asin(clamp(n.y, -1.0, 1.0)) / PI * d * 0.5 + 0.5);
        return S(sp) * (0.35 + 0.65 * z);
    }
    if (m == 7) { // domain warp
        vec2 q = vec2(fbm(p * 1.3 + t * 0.15), fbm(p * 1.3 + vec2(5.2, 1.3) - t * 0.15));
        return S(fromC(p + 0.375 * d * (1.0 + bass) * (q - 0.5)));
    }
    if (m == 8) { // chained Möbius transforms of the complex plane
        vec2 z = p * 1.2;
        int n = int(ceil(d * 0.5));
        for (int i = 0; i < 3; i++) {
            if (i >= n) break;
            vec2 b = 0.45 * vec2(sin(t * 0.31 + float(i) * 2.1), cos(t * 0.23 + float(i) * 1.3)) * (0.6 + 0.6 * bass);
            z = cdiv(z - b, vec2(1.0, 0.0) - cmul(vec2(b.x, -b.y), z));
            z = rot(t * 0.1 + mid * 0.4) * z;
        }
        return S(fromC(z * (0.8 + 0.2 * beat)));
    }
    if (m == 9) { // wormhole: a tunnel that snakes, twists with depth and has ribs running down it
        vec2 q = p;
        float z = 0.35 / max(length(q), 1e-3);
        for (int i = 0; i < 2; i++) {
            float zz = min(z, 6.0);
            q = p - 0.32 * smoothstep(0.0, 3.0, zz) * vec2(sin(zz * 0.8 + t * 0.5), cos(zz * 0.6 + t * 0.4));
            z = 0.35 / max(length(q), 1e-3);
        }
        float r = max(length(q), 1e-3);
        float a = atan(q.y, q.x) + z * 0.08 * d * sin(t * 0.2) + mid * 0.2;
        float rib = sin(z * 6.0 - t * 3.0);
        vec3 c = S(vec2(a / PI * ceil(d * 0.5), z * (1.0 + 0.04 * rib * (0.5 + bass)) + t * 0.5 + beat * 0.25));
        return c * clamp(r * 1.8, 0.0, 1.0) * (0.72 + 0.28 * rib);
    }
    if (m == 10 || m == 19) { // raymarched SDF with tri-planar projection (19: a skull)
        vec3 ro = vec3(0.0, 0.0, -2.6);
        vec3 rd = normalize(vec3(p * 0.8, 1.6));
        mat2 r1 = rot(t * 0.4 + mid * 0.5), r2 = rot(t * 0.27);
        g_skull = m == 19;
        if (g_skull) { // it faces the viewer and only sways; the jaw drops with the bass
            r1 = rot(PI + 0.55 * sin(t * 0.4) + 0.25 * (mid - 0.3));
            r2 = rot(0.12 + 0.2 * sin(t * 0.27));
            g_jaw = clamp(bass * 0.9 + beat * 0.5, 0.0, 1.0);
        }
        float sc = 1.0 + 0.15 * bass + 0.1 * beat;
        // bounding sphere: skip pixels that can't hit
        float bq = dot(ro, rd), bc = dot(ro, ro) - 1.3 * 1.3 * sc * sc;
        if (bq * bq - bc < 0.0) return S(fromC(p * 0.6)) * 0.12;
        float tt = max(-bq - sqrt(bq * bq - bc), 0.0);
        vec3 q = vec3(0.0);
        bool hit = false;
        for (int i = 0; i < 40; i++) {
            q = (ro + rd * tt) / sc;
            q.xz = r1 * q.xz;
            q.yz = r2 * q.yz;
            float dd = objD(q, d) * sc;
            if (dd < 0.003 || (g_skull && i > 27 && dd < 0.02)) { hit = true; break; }
            if (g_skull && i > 29) break;
            tt += dd;
            if (tt > 5.0) break;
        }
        if (!hit) return S(fromC(p * 0.6)) * 0.12;
        vec2 e = vec2(0.002, 0.0);
        // four-tap normal (two fewer distance evaluations than central differences)
        vec2 k = vec2(1.0, -1.0);
        vec3 n = normalize(k.xyy * objD(q + k.xyy * e.x, d) + k.yyx * objD(q + k.yyx * e.x, d) + k.yxy * objD(q + k.yxy * e.x, d) + k.xxx * objD(q + k.xxx * e.x, d));
        vec3 w = pow(abs(n), vec3(4.0));
        w /= (w.x + w.y + w.z);
        float tile = 0.5 + 0.25 * d;
        vec3 c = S(q.yz * tile + 0.5) * w.x + S(q.xz * tile + 0.5) * w.y + S(q.xy * tile + 0.5) * w.z;
        return c * (0.35 + 0.65 * max(dot(n, normalize(vec3(0.4, 0.7, -0.6))), 0.0));
    }
    if (m == 11) { // corridor: the layer as an endless floor and ceiling running to the horizon
        vec2 q = rot(0.15 * sin(t * 0.2) + mid * 0.1) * p;
        float y = abs(q.y) + 1e-3, z = 0.5 / y;
        vec2 w = vec2(q.x * z * (0.3 + 0.12 * d), z * 0.5 + t * 0.4 + beat * 0.2);
        return S(w + (q.y > 0.0 ? vec2(0.0) : vec2(1.0, 0.0))) * clamp(y * 2.5, 0.0, 1.0);
    }
    if (m == 12) { // truchet tiles
        vec2 q = p * (1.0 + d * 0.75);
        vec2 id = floor(q), f = fract(q) - 0.5;
        if (h21(id + floor(t * 0.5)) > 0.5) f.x = -f.x;
        vec2 c1 = f - vec2(0.5), c2 = f + vec2(0.5);
        vec2 c = length(c1) < length(c2) ? c1 : c2;
        float rr = length(c), w = 0.18 + 0.1 * bass;
        float mask = smoothstep(w, w - 0.04, abs(rr - 0.5));
        vec3 col = S(vec2(atan(c.y, c.x) / PI * 2.0 + t * 0.2 + (id.x + id.y) * 0.37, (rr - 0.5) / w * 0.5 + 0.5));
        return mix(S(uv) * 0.2, col, mask);
    }
    if (m == 13) { // hexagonal tiles
        vec2 q = p * (1.0 + d * 0.6);
        const vec2 s = vec2(1.0, 1.7320508);
        vec4 hc = floor(vec4(q, q - vec2(0.5, 1.0)) / s.xyxy) + 0.5;
        vec4 h = vec4(q - hc.xy * s, q - (hc.zw + 0.5) * s);
        vec4 hx = dot(h.xy, h.xy) < dot(h.zw, h.zw) ? vec4(h.xy, hc.xy) : vec4(h.zw, hc.zw + 0.5);
        float rnd = h21(hx.zw);
        vec2 local = rot(rnd * 6.283 + t * 0.6 * (rnd - 0.5) + mid) * hx.xy;
        vec3 col = S(local * (1.2 + 0.3 * beat) + 0.5 + hx.zw * 0.13);
        return col * smoothstep(0.5, 0.44, hexd(hx.xy));
    }
    if (m == 14) { // flow advection along a curl-noise field
        vec2 q = p;
        float k = 0.02 * (1.0 + 2.0 * bass);
        for (int i = 0; i < 6; i++) {
            if (float(i) >= d) break;
            q -= curl(q * 1.2 + vec2(t * 0.1, -t * 0.07)) * k;
        }
        return S(fromC(q));
    }
    if (m == 15) { // reaction-diffusion: the pattern masks and displaces the layer
        float e = 1.0 / 256.0;
        float b = texture(u_rd, uv).g;
        vec2 g = vec2(texture(u_rd, uv + vec2(e, 0.0)).g - texture(u_rd, uv - vec2(e, 0.0)).g, texture(u_rd, uv + vec2(0.0, e)).g - texture(u_rd, uv - vec2(0.0, e)).g);
        return S(uv + g * 0.15 * d) * (0.25 + 1.3 * smoothstep(0.12, 0.32, b));
    }
    if (m == 16) { // torus tunnel: flying round the inside of a ring
        float R = 2.0, rm = 0.72 + 0.08 * bass, th = t * 0.25;
        vec3 ro = vec3(R * cos(th), 0.0, R * sin(th));
        vec3 fw = vec3(-sin(th), 0.0, cos(th)), rt = vec3(cos(th), 0.0, sin(th));
        vec2 pp = rot(0.3 * sin(t * 0.17) + mid * 0.2) * p;
        vec3 rd = normalize(fw + rt * pp.x * 0.9 + vec3(0.0, pp.y * 0.9, 0.0));
        float tt = 0.0;
        vec3 q = ro;
        for (int i = 0; i < 28; i++) {
            q = ro + rd * tt;
            float dd = rm - length(vec2(length(q.xz) - R, q.y));
            if (dd < 0.004) break;
            tt += dd;
        }
        float mi = atan(q.y, length(q.xz) - R), ma = atan(q.z, q.x);
        vec3 c = S(vec2(mi / PI * floor(d + 0.5), ma / PI * 4.0));
        return c * exp(-tt * 0.28) * (1.0 + 0.5 * beat);
    }
    if (m == 17) { // cube: the layer on the faces of a tumbling box
        vec3 o = vec3(0.0, 0.0, -3.2), dr = normalize(vec3(p * 0.8, 1.6));
        mat2 r1 = rot(t * 0.4 + mid * 0.5), r2 = rot(t * 0.27);
        o.xz = r1 * o.xz; dr.xz = r1 * dr.xz;
        o.yz = r2 * o.yz; dr.yz = r2 * dr.yz;
        float sc = 0.82 * (1.0 + 0.15 * bass + 0.1 * beat);
        vec3 inv = 1.0 / (dr + vec3(1e-5));
        vec3 t0 = (-sc - o) * inv, t1 = (sc - o) * inv;
        vec3 tn3 = min(t0, t1), tf3 = max(t0, t1);
        float tn = max(tn3.x, max(tn3.y, tn3.z)), tf = min(tf3.x, min(tf3.y, tf3.z));
        if (tn > tf || tf < 0.0) return S(fromC(p * 0.6)) * 0.12;
        vec3 h = (o + dr * tn) / sc, an = abs(h);
        vec2 f = (an.x > an.y && an.x > an.z) ? h.yz : (an.y > an.z ? h.xz : h.xy);
        float face = (an.x > an.y && an.x > an.z) ? 0.62 : (an.y > an.z ? 1.0 : 0.8);
        float edge = smoothstep(1.0, 0.94, max(abs(f.x), abs(f.y)));
        return S(f * 0.5 * ceil(d * 0.5) + 0.5) * face * (0.35 + 0.65 * edge);
    }
    if (m == 18) { // sphere field: flying through an endless lattice of globes
        vec3 ro = vec3(1.0 + 0.3 * sin(t * 0.2), 1.0 + 0.3 * cos(t * 0.17), t * 1.2);
        vec3 rd = normalize(vec3(rot(t * 0.1) * p * 0.9, 1.4));
        float rad = 0.5 + 0.12 * bass + 0.06 * beat, tt = 0.0;
        vec3 q = vec3(0.0);
        bool hit = false;
        for (int i = 0; i < 28; i++) {
            q = mod(ro + rd * tt + 1.0, 2.0) - 1.0;
            float dd = length(q) - rad;
            if (dd < 0.004) { hit = true; break; }
            tt += min(dd, 0.9);
            if (tt > 12.0) break;
        }
        if (!hit) return S(uv) * 0.06;
        vec3 n = normalize(q);
        float lit = 0.3 + 0.7 * max(dot(n, normalize(vec3(0.4, 0.7, -0.6))), 0.0);
        n.xz = rot(t * 0.5 + mid) * n.xz;
        vec2 sp = vec2(atan(n.x, n.z) / PI * ceil(d * 0.5), asin(clamp(n.y, -1.0, 1.0)) / PI * ceil(d * 0.5) + 0.5);
        return S(sp) * lit * exp(-tt * 0.17);
    }
    if (m == 20) { // rings: one ring repeated down the tunnel, each showing a slice of the layer
        float r = max(length(p), 1e-3), a = atan(p.y, p.x);
        float k = (0.35 / r + t * 0.5 + beat * 0.25) * (1.0 + 0.5 * d), ring = fract(k);
        float w = 0.45 + 0.25 * bass;
        float band = smoothstep(0.0, 0.06, ring) * smoothstep(w + 0.06, w, ring);
        vec3 c = S(vec2(a / PI * 0.5 + floor(k) * 0.13 + t * 0.03, 0.5 + (ring - 0.25) * 0.6));
        return c * band * clamp(r * 1.8, 0.0, 1.0);
    }
    if (m == 21) { // warp speed: the layer drawn out into streaks that rush past
        float r = max(length(p), 1e-3), a = atan(p.y, p.x) / (2.0 * PI) + 0.5;
        float n = 24.0 * d, cell = floor(a * n), f = fract(a * n);
        float h1 = fract(sin(cell * 127.1) * 43758.5453), h2 = fract(sin(cell * 311.7) * 24634.63);
        float z = 0.25 / r + t * (0.6 + 1.2 * h1) + beat * 0.3 + h2;
        float len = 0.25 + 0.5 * h2 + 0.3 * bass;
        float streak = smoothstep(len, 0.0, fract(z)) * smoothstep(0.5, 0.15, abs(f - 0.5));
        vec3 c = S(vec2(h1, h2 + floor(z) * 0.37));
        return c * streak * (0.4 + 1.6 * streak) * clamp(r * 2.5, 0.0, 1.0);
    }
    return S(uv);
}
"#;

const RD_FS: &str = r#"#version 300 es
precision highp float;
in vec2 v_uv;
uniform sampler2D u_s;
uniform vec4 u_p;    // x feed, y kill, z seed strength, w init (1 = reset)
uniform vec2 u_seed; // seed position
out vec4 o;
float h(vec2 p) { p = fract(p * vec2(123.34, 456.21)); p += dot(p, p + 45.32); return fract(p.x * p.y); }
void main() {
    if (u_p.w > 0.5) {
        float b = step(0.985, h(floor(v_uv * 64.0)));
        o = vec4(1.0, b, 0.0, 1.0);
        return;
    }
    vec2 e = vec2(1.0 / 256.0);
    vec2 c = texture(u_s, v_uv).rg;
    vec2 lap = -c
        + 0.2 * (texture(u_s, v_uv + vec2(e.x, 0.0)).rg + texture(u_s, v_uv - vec2(e.x, 0.0)).rg + texture(u_s, v_uv + vec2(0.0, e.y)).rg + texture(u_s, v_uv - vec2(0.0, e.y)).rg)
        + 0.05 * (texture(u_s, v_uv + e).rg + texture(u_s, v_uv - e).rg + texture(u_s, v_uv + vec2(e.x, -e.y)).rg + texture(u_s, v_uv + vec2(-e.x, e.y)).rg);
    float a = c.r, b = c.g, abb = a * b * b;
    float na = a + (lap.r - abb + u_p.x * (1.0 - a));
    float nb = b + (0.5 * lap.g + abb - (u_p.y + u_p.x) * b);
    nb = max(nb, u_p.z * smoothstep(0.03, 0.0, length(v_uv - u_seed)));
    o = vec4(clamp(na, 0.0, 1.0), clamp(nb, 0.0, 1.0), 0.0, 1.0);
}
"#;

pub const RD_SIZE: i32 = 256;

/// Shared Gray-Scott simulation (ping-pong), stepped only while a layer uses it.
pub struct ReactionDiffusion {
    prog: glow::NativeProgram,
    tex: [glow::NativeTexture; 2],
    fbo: [glow::NativeFramebuffer; 2],
    cur: usize,
    l_s: Option<glow::NativeUniformLocation>,
    l_p: Option<glow::NativeUniformLocation>,
    l_seed: Option<glow::NativeUniformLocation>,
    needs_init: bool,
    seed_rng: u32,
    last_beat: f32,
}

impl ReactionDiffusion {
    /// # Safety
    /// GLES 3 context current. `vs` is the shared full-screen-quad vertex shader source.
    pub unsafe fn new(gl: &glow::Context, vs: &str) -> Result<ReactionDiffusion, String> {
        let compile = |kind: u32, src: &str| -> Result<glow::NativeShader, String> {
            let s = gl.create_shader(kind)?;
            gl.shader_source(s, src);
            gl.compile_shader(s);
            if !gl.get_shader_compile_status(s) {
                return Err(gl.get_shader_info_log(s));
            }
            Ok(s)
        };
        let v = compile(glow::VERTEX_SHADER, vs)?;
        let f = compile(glow::FRAGMENT_SHADER, RD_FS)?;
        let prog = gl.create_program()?;
        gl.attach_shader(prog, v);
        gl.attach_shader(prog, f);
        gl.link_program(prog);
        if !gl.get_program_link_status(prog) {
            return Err(gl.get_program_info_log(prog));
        }
        gl.delete_shader(v);
        gl.delete_shader(f);
        // Gray-Scott needs ~1e-3 precision: 8-bit targets would let the pattern die out,
        // so without half-float render targets the mapping is not offered (mixer falls back).
        let float_ok = gl.supported_extensions().iter().any(|e| e.contains("color_buffer_float") || e.contains("color_buffer_half_float"));
        if !float_ok {
            gl.delete_program(prog);
            return Err("needs half-float render targets (EXT_color_buffer_half_float)".into());
        }
        let mut tex = Vec::new();
        let mut fbo = Vec::new();
        for _ in 0..2 {
            let t = gl.create_texture()?;
            gl.bind_texture(glow::TEXTURE_2D, Some(t));
            gl.tex_image_2d(glow::TEXTURE_2D, 0, glow::RGBA16F as i32, RD_SIZE, RD_SIZE, 0, glow::RGBA, glow::HALF_FLOAT, glow::PixelUnpackData::Slice(None));
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MIN_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_MAG_FILTER, glow::LINEAR as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_S, glow::REPEAT as i32);
            gl.tex_parameter_i32(glow::TEXTURE_2D, glow::TEXTURE_WRAP_T, glow::REPEAT as i32);
            let f = gl.create_framebuffer()?;
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(f));
            gl.framebuffer_texture_2d(glow::FRAMEBUFFER, glow::COLOR_ATTACHMENT0, glow::TEXTURE_2D, Some(t), 0);
            tex.push(t);
            fbo.push(f);
        }
        Ok(ReactionDiffusion {
            l_s: gl.get_uniform_location(prog, "u_s"),
            l_p: gl.get_uniform_location(prog, "u_p"),
            l_seed: gl.get_uniform_location(prog, "u_seed"),
            prog,
            tex: [tex[0], tex[1]],
            fbo: [fbo[0], fbo[1]],
            cur: 0,
            needs_init: true,
            seed_rng: 0x9e37_79b9,
            last_beat: 0.0,
        })
    }

    pub fn texture(&self) -> glow::NativeTexture {
        self.tex[self.cur]
    }

    /// Advance the simulation. Bass nudges the feed rate; beats drop new seeds.
    /// # Safety
    /// GLES 3 context current; `vao` draws the full-screen quad.
    pub unsafe fn step(&mut self, gl: &glow::Context, vao: glow::NativeVertexArray, bass: f32, beat: f32, iterations: usize) {
        gl.use_program(Some(self.prog));
        gl.bind_vertex_array(Some(vao));
        gl.disable(glow::BLEND);
        gl.viewport(0, 0, RD_SIZE, RD_SIZE);
        gl.active_texture(glow::TEXTURE0);
        gl.uniform_1_i32(self.l_s.as_ref(), 0);
        let feed = 0.0367 + 0.006 * bass.clamp(0.0, 1.0);
        let kill = 0.0649;
        let seed_now = beat > 0.6 && self.last_beat <= 0.6;
        self.last_beat = beat;
        let mut seed = (0.5f32, 0.5f32);
        if seed_now {
            self.seed_rng ^= self.seed_rng << 13;
            self.seed_rng ^= self.seed_rng >> 17;
            self.seed_rng ^= self.seed_rng << 5;
            seed = ((self.seed_rng & 0xffff) as f32 / 65535.0, (self.seed_rng >> 16) as f32 / 65535.0);
        }
        for i in 0..iterations.max(1) {
            let src = self.cur;
            let dst = 1 - src;
            gl.bind_framebuffer(glow::FRAMEBUFFER, Some(self.fbo[dst]));
            gl.bind_texture(glow::TEXTURE_2D, Some(self.tex[src]));
            let init = if self.needs_init { 1.0 } else { 0.0 };
            let strength = if seed_now && i == 0 { 1.0 } else { 0.0 };
            gl.uniform_4_f32(self.l_p.as_ref(), feed, kill, strength, init);
            gl.uniform_2_f32(self.l_seed.as_ref(), seed.0, seed.1);
            gl.draw_arrays(glow::TRIANGLE_STRIP, 0, 4);
            self.needs_init = false;
            self.cur = dst;
        }
        gl.bind_vertex_array(None);
    }
}

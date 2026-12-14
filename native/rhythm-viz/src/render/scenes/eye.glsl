// Watcher: one enormous eye. It darts about, the pupil blows open on the bass
void main() {
  vec2 p = (v_uv - 0.5) * u_res / min(u_res.x, u_res.y) * 2.0;
  float ts = floor(u_time * 0.9), tf = fract(u_time * 0.9);
  vec2 g0 = (vec2(hash(vec2(ts, 1.0)), hash(vec2(ts, 2.0))) - 0.5) * vec2(0.5, 0.22);
  vec2 g1 = (vec2(hash(vec2(ts + 1.0, 1.0)), hash(vec2(ts + 1.0, 2.0))) - 0.5) * vec2(0.5, 0.22);
  vec2 g = mix(g0, g1, smoothstep(0.86, 0.94, tf));
  float blink = smoothstep(0.93, 0.97, fract(u_time * 0.23)) * (1.0 - smoothstep(0.97, 1.0, fract(u_time * 0.23)));
  float open = (0.8 + 0.25 * u_lvl.x) * (1.0 - blink);
  float k = max(1.0 - p.x * p.x / 0.86, 0.0);
  float up = 0.50 * pow(k, 0.75) * open, lo = -0.40 * pow(k, 0.9) * open;
  float inside = smoothstep(0.0, 0.012, up - p.y) * smoothstep(0.0, 0.012, p.y - lo);
  // sclera with veins creeping in from the corners
  float r = length(p - g * 0.25);
  float vn = abs(noise(p * 5.0 + 3.0) - 0.5) * abs(noise(p * 11.0) - 0.5);
  float vein = smoothstep(0.012, 0.0, vn) * smoothstep(0.25, 0.9, r) * (0.6 + 0.6 * u_lvl.y);
  vec3 c = mix(vec3(0.78, 0.72, 0.64), vec3(0.45, 0.16, 0.12), smoothstep(0.3, 1.05, r));
  c = mix(c, vec3(0.5, 0.02, 0.02), vein);
  // iris
  vec2 q = p - g; float ir = length(q), ia = atan(q.y, q.x);
  float pr = 0.09 + 0.15 * u_lvl.x + 0.05 * u_sync.z;
  float fib = noise(vec2(ia * 9.0, ir * 7.0)) * 0.6 + noise(vec2(ia * 31.0, ir * 3.0)) * 0.4;
  vec3 iris = mix(pal(fib) * 0.9, vec3(0.9, 0.75, 0.3), smoothstep(pr + 0.12, pr, ir) * 0.6) * (0.35 + 0.9 * fib);
  iris *= smoothstep(0.37, 0.30, ir) * 0.8 + 0.2;
  c = mix(c, iris, smoothstep(0.37, 0.355, ir));
  c *= smoothstep(pr - 0.012, pr + 0.012, ir);
  c += vec3(1.0) * smoothstep(0.05, 0.0, length(q - vec2(-0.12, 0.13))) * 0.8;
  c *= 0.55 + 0.45 * smoothstep(0.0, 0.2, up - p.y);
  // lids and socket
  float fold = noise(vec2(p.x * 3.0, p.y * 14.0 + noise(p * 4.0) * 3.0));
  vec3 skin = mix(vec3(0.10, 0.02, 0.02), vec3(0.30, 0.09, 0.07), fold) * (1.0 - 0.45 * length(p * vec2(0.8, 0.5)));
  skin *= 0.4 + 0.6 * smoothstep(0.0, 0.3, min(abs(p.y - up), abs(p.y - lo)));
  c = mix(skin, c, inside);
  // a tear of blood from the lower lid
  float tx = p.x - 0.18, ty = lo - p.y;
  float len = 0.25 + 0.5 * fract(u_flow * 0.07);
  float tear = smoothstep(0.022 + 0.014 * smoothstep(len - 0.08, len, ty), 0.0, abs(tx + 0.01 * sin(p.y * 9.0))) * step(0.0, ty) * step(ty, len);
  c = mix(c, vec3(0.5, 0.01, 0.01), tear * 0.9);
  o_color = vec4(c * (0.75 + 0.35 * u_lvl.w), 1.0);
}

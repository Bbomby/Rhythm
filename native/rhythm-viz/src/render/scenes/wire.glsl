// Razor line: strands of barbed wire strung across the frame, rattling on the kick
void main() {
  vec2 p = (v_uv - 0.5) * u_res / min(u_res.x, u_res.y) * 2.0;
  vec3 c = vec3(0.0);
  for (int i = 0; i < 6; i++) {
    float fi = float(i), h = hash(vec2(fi, 4.0));
    float ang = (h - 0.5) * 1.1;
    vec2 q = p * mat2(cos(ang), -sin(ang), sin(ang), cos(ang));
    q.y -= (fi - 2.5) * 0.42 + (hash(vec2(fi, 8.0)) - 0.5) * 0.3;
    q.y += 0.05 * q.x * q.x - 0.03 * u_sync.z * sin(q.x * 9.0 + u_time * 40.0 + fi);
    float depth = 0.45 + 0.55 * hash(vec2(fi, 6.0));
    float s = 0.5 / depth; q *= s;
    float tw = 0.022 * sin(q.x * 38.0);
    float d = min(abs(q.y - tw), abs(q.y + tw)) - 0.007;
    float bx = mod(q.x + h, 0.42) - 0.21;
    vec2 b = vec2(bx, q.y);
    d = min(d, length(b) - 0.03);
    d = min(d, abs(b.x * 0.8 - b.y * 0.6) - 0.006 + smoothstep(0.07, 0.11, length(b)));
    d = min(d, abs(b.x * 0.8 + b.y * 0.6) - 0.006 + smoothstep(0.07, 0.11, length(b)));
    float px = 2.5 * s / min(u_res.x, u_res.y);
    float a = smoothstep(px, -px, d);
    vec3 steel = mix(vec3(0.10, 0.10, 0.11), vec3(0.62, 0.60, 0.58), 0.5 + 0.5 * sin(q.x * 38.0 + 1.5)) * depth;
    steel = mix(steel, vec3(0.45, 0.02, 0.01), smoothstep(0.55, 0.8, noise(q * 6.0 + fi)) * 0.8);
    c = mix(c, steel * (0.7 + 0.6 * u_lvl.w), a);
    c += vec3(0.5, 0.02, 0.01) * exp(-max(d, 0.0) * 30.0) * 0.10 * u_lvl.x * depth;
  }
  o_color = vec4(c, 1.0);
}

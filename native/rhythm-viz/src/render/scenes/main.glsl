void main() {
  vec2 uv = (v_uv - 0.5) * u_res / min(u_res.x, u_res.y) * 2.0;
  vec3 ro, rd; camera(uv, ro, rd);
  float t = 0.06, glow = 0.0; bool hit = false;
  for (int i = 0; i < STEPS; i++) {
    vec3 p = ro + rd * t;
    float d = map(p);
    glow += exp(-max(g_em, 0.0) * 9.0) * 0.045;
    if (d < 0.0015 * t + 0.0008) { hit = true; break; }
    t += d * 0.85;
    if (t > FAR) break;
  }
  vec3 fc = fogc(rd);
  vec3 col = fc;
  if (hit) {
    vec3 p = ro + rd * t;
    vec3 n = nrm(p);
    map(p);
    col = shade(p, n, rd, t);
    col = mix(col, fc, 1.0 - exp(-t * t * FOGD));
  }
  col += EMC * glow * (0.5 + 1.2 * u_lvl.x);
  // filmic shoulder, vignette, grain
  col = col / (1.0 + col * 0.6);
  col = pow(col, vec3(0.86));
  float v = dot(uv, uv);
  col *= 1.0 - 0.16 * v;
  col += (hash(v_uv * u_res + fract(u_time) * 91.0) - 0.5) * 0.035;
  o_color = vec4(max(col, 0.0), 1.0);
}

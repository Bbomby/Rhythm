// Bleed: blood running down the glass; made to be keyed over other layers
void main() {
  vec2 uv = v_uv; float asp = u_res.x / u_res.y;
  float n = floor(26.0 * max(asp, 0.5));
  float ci = floor(uv.x * n), cx = fract(uv.x * n) - 0.5;
  float h = hash(vec2(ci, 3.0)), h2 = hash(vec2(ci, 9.0));
  float ph = fract(u_flow * (0.03 + 0.07 * h) + h2);
  float head = 1.05 - ph * 1.5;
  cx += (h2 - 0.5) * 0.5 + 0.08 * sin(uv.y * 14.0 + h * 30.0);
  float y = uv.y - head;
  float w = 0.16 + 0.10 * h + 0.12 * spec(fract(ci / n * 0.7));
  float trail = smoothstep(w * 0.55, w * 0.25, abs(cx)) * step(0.0, y);
  float drop = smoothstep(w * 1.25, w * 0.8, length(vec2(cx, y * n * 0.5 / max(asp, 0.5))));
  float pool = smoothstep(0.0, 0.02, uv.y - (0.965 - 0.02 * noise(vec2(uv.x * 30.0, u_time * 0.2)) - 0.03 * u_lvl.x));
  float m = max(max(trail * (0.55 + 0.45 * h), drop), pool) * step(0.2, h + 0.25 * u_lvl.w);
  vec3 c = mix(vec3(0.30, 0.0, 0.0), vec3(0.75, 0.03, 0.02), smoothstep(-0.2, 0.25, cx)) * m;
  c += vec3(1.0, 0.7, 0.6) * drop * smoothstep(0.12, 0.0, length(vec2(cx + 0.06, (y - 0.004) * n * 0.5))) * 0.6;
  o_color = vec4(c, 1.0);
}

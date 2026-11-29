// dot.frag 片段着色器
#ifdef GL_ES
precision highp float;
precision highp int;
#else
precision mediump float;
#endif

//=== 原有配置保持不变
#define gamma 1.20   // 保持原始值
#define shine 0.05
#define blend 0.55
#define ANTIALIAS 2.0

//=== Uniforms (新增点阵控制)
uniform sampler2D sampler0;
uniform vec2 u_texelDelta;
uniform float u_dot_size;  // 新增点阵尺寸

//=== 输入输出
in vec2 r_texcoord;
out vec4 o_color;

//=== 工具函数（完全不变）
float dist(vec2 coord, vec2 source) {
    vec2 delta = coord - source;
    return sqrt(dot(delta, delta));
}

float color_bloom(vec3 color) {
    const vec3 gray_coeff = vec3(0.30, 0.59, 0.11);
    float bright = dot(color, gray_coeff);
    return mix(1.0 + shine, 1.0 - shine, bright);
}

//=== 核心修改点（仅添加坐标缩放）
vec3 lookup(vec2 pixel_no, float offset_x, float offset_y, vec3 color) {
    float scale = max(u_dot_size, 2.0); // 安全阈值
    vec2 scaled_pos = fract(pixel_no / scale) * scale; // 控制点阵密度
    
    vec2 target = (vec2(offset_x, offset_y) + 0.5) * scale;
    float delta = dist(scaled_pos, target);
    
    // 保持原有抗锯齿计算
    float edge = fwidth(delta) * ANTIALIAS;
    float weight = smoothstep(0.5 - edge, 0.5 + edge, 1.0 - delta);
    
    return color * exp(-gamma * delta * color_bloom(color)); // 颜色计算不变
}

//=== 主函数（完全不变） 
void main() {
    // 原有采样逻辑保持不变
    vec2 dx = vec2(u_texelDelta.x, 0.0);
    vec2 dy = vec2(0.0, u_texelDelta.y);
    
    vec3 c00 = texture(sampler0, r_texcoord - dx - dy).rgb;
    vec3 c10 = texture(sampler0, r_texcoord - dy).rgb;
    vec3 c20 = texture(sampler0, r_texcoord + dx - dy).rgb;
    vec3 c01 = texture(sampler0, r_texcoord - dx).rgb;
    vec3 c11 = texture(sampler0, r_texcoord).rgb;
    vec3 c21 = texture(sampler0, r_texcoord + dx).rgb;
    vec3 c02 = texture(sampler0, r_texcoord - dx + dy).rgb;
    vec3 c12 = texture(sampler0, r_texcoord + dy).rgb;
    vec3 c22 = texture(sampler0, r_texcoord + dx + dy).rgb;

    vec2 pixel_no = r_texcoord / u_texelDelta;

    // 原有混合逻辑保持不变
    vec3 mid_color = lookup(pixel_no, 0.0, 0.0, c11);
    vec3 color = vec3(0.0);
    
    color += lookup(pixel_no, -1.0, -1.0, c00);
    color += lookup(pixel_no,  0.0, -1.0, c10);
    color += lookup(pixel_no,  1.0, -1.0, c20);
    color += lookup(pixel_no, -1.0,  0.0, c01);
    color += mid_color;
    color += lookup(pixel_no,  1.0,  0.0, c21);
    color += lookup(pixel_no, -1.0,  1.0, c02);
    color += lookup(pixel_no,  0.0,  1.0, c12);
    color += lookup(pixel_no,  1.0,  1.0, c22);

    o_color = vec4(mix(1.2 * mid_color, color, blend), 1.0);
}
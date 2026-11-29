// 整合后的 dot.frag 风格片段着色器
#ifdef GL_ES
precision highp float;
precision highp int;
#else
precision mediump float;
#endif

//=== Config
#define gamma 2.10   // 保持原始值
#define shine 0.05
#define blend 0.65
#define ANTIALIAS 1.75
//=== Uniforms
uniform sampler2D sampler0;
uniform vec2 u_texelDelta;
uniform float u_dot_size;  // 新增点阵控制

//=== 输入输出
in vec2 r_texcoord;
out vec4 o_color;

//=== 工具函数
float dist(vec2 coord, vec2 source) {
    vec2 delta = coord - source;
    return sqrt(dot(delta, delta));
}

float color_bloom(vec3 color) {
    const vec3 gray_coeff = vec3(0.30, 0.59, 0.11);
    float bright = dot(color, gray_coeff);
    return mix(1.0 + shine, 1.0 - shine, bright);
}

vec3 lookup(vec2 pixel_no, float offset_x, float offset_y, vec3 color) {
    // 仅修改坐标缩放部分（核心改动）
    float scale = max(u_dot_size, 1.0);  // 安全阈值
    vec2 scaled_coord = fract(pixel_no / scale) * scale;
    vec2 target_pos = (vec2(offset_x, offset_y) + 0.5) * scale;
    
    float delta = dist(scaled_coord, target_pos);
    float edge = fwidth(delta) * ANTIALIAS;
    float weight = smoothstep(0.5 - edge, 0.5 + edge, 1.0 - delta);
    
    return color * exp(-gamma * delta * color_bloom(color)); // 保持原始计算
}

//=== 主函数（完全保持不变） 
void main() {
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
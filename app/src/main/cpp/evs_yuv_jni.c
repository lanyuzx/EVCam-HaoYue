/*
 * Native YUYV (YUY2) -> NV12 / I420 conversion for EVCam.
 *
 * The EVS daemon sends 1280x800 YUYV frames. The old Java conversion was a
 * per-pixel loop and was the main CPU bottleneck at 4x10fps. This file does
 * the same work in C, with an NEON fast path on arm64.
 */

#include <jni.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define EVS_HAVE_NEON 1
#else
#define EVS_HAVE_NEON 0
#endif

/**
 * NEON 色彩转换开关。
 *
 * <p>NEON 版本的 YUYV 4:2:2 展开在实车上出现过偏色（黑白、偏绿），
 * 在完全验证之前关闭，统一走标量实现，保证颜色正确。
 * 补盲的实际瓶颈是 daemon 10fps，转换耗时不是限制项。
 */
#define EVS_YUV_USE_NEON 0

/**
 * Y + coeff * v / 4096，coeff 为 Q12 定点。
 * 用 32 位中间量，避免 vmulq_n_s16 把乘积截断成 16 位而溢出。
 */
#if EVS_HAVE_NEON
static inline int16x8_t neon_yuv_term(int16x8_t y, int16x8_t v, int16_t coeff) {
    int32x4_t lo = vmlal_n_s16(vmovl_s16(vget_low_s16(y)),
                               vget_low_s16(v), coeff);
    int32x4_t hi = vmlal_n_s16(vmovl_s16(vget_high_s16(y)),
                               vget_high_s16(v), coeff);
    return vcombine_s16(vqshrn_n_s32(lo, 12), vqshrn_n_s32(hi, 12));
}

/** G = Y - (0.344 U + 0.714 V)，Q12 系数 1409 / 2925。 */
static inline int16x8_t neon_yuv_g(int16x8_t y, int16x8_t u, int16x8_t v) {
    int32x4_t gl = vmull_n_s16(vget_low_s16(u), 1409);
    gl = vmlal_n_s16(gl, vget_low_s16(v), 2925);
    int32x4_t gh = vmull_n_s16(vget_high_s16(u), 1409);
    gh = vmlal_n_s16(gh, vget_high_s16(v), 2925);
    int16x8_t sub = vcombine_s16(vqshrn_n_s32(gl, 12), vqshrn_n_s32(gh, 12));
    return vsubq_s16(y, sub);
}
#endif

static int yuyv_to_planar_scalar(const uint8_t *src, int src_size, uint8_t *dst,
                                 int w, int h, int semi_planar) {
    if (src == NULL || dst == NULL || w <= 0 || h <= 0) return -1;
    if ((w & 1) != 0 || (h & 1) != 0) return -1;

    const int y_size = w * h;
    const int uv_size = y_size / 4;
    if (src_size < w * h * 2) return -1;

    uint8_t *y_plane = dst;
    uint8_t *u_plane = dst + y_size;
    uint8_t *v_plane = dst + y_size + uv_size;

    for (int y = 0; y < h; y += 2) {
        const uint8_t *r0 = src + (size_t) y * w * 2;
        const uint8_t *r1 = r0 + (size_t) w * 2;
        uint8_t *y0 = y_plane + (size_t) y * w;
        uint8_t *y1 = y0 + w;

        for (int x = 0; x < w; x += 2) {
            const int o = x * 2;
            y0[x] = r0[o];
            y0[x + 1] = r0[o + 2];
            y1[x] = r1[o];
            y1[x + 1] = r1[o + 2];

            const int uv = (y / 2) * (w / 2) + (x / 2);
            const uint8_t u = r0[o + 1];
            const uint8_t v = r0[o + 3];
            if (semi_planar) {
                dst[y_size + uv * 2] = u;
                dst[y_size + uv * 2 + 1] = v;
            } else {
                u_plane[uv] = u;
                v_plane[uv] = v;
            }
        }
    }
    return y_size + uv_size * 2;
}

#if EVS_HAVE_NEON
static int yuyv_to_planar_neon(const uint8_t *src, int src_size, uint8_t *dst,
                               int w, int h, int semi_planar) {
    if (src == NULL || dst == NULL || w <= 0 || h <= 0) return -1;
    if ((w & 1) != 0 || (h & 1) != 0) return -1;
    if (src_size < w * h * 2) return -1;

    const int y_size = w * h;
    const int uv_size = y_size / 4;
    uint8_t *y_plane = dst;
    uint8_t *u_plane = dst + y_size;
    uint8_t *v_plane = dst + y_size + uv_size;

    for (int y = 0; y < h; y += 2) {
        const uint8_t *r0 = src + (size_t) y * w * 2;
        const uint8_t *r1 = r0 + (size_t) w * 2;
        uint8_t *y0 = y_plane + (size_t) y * w;
        uint8_t *y1 = y0 + w;
        const int uv_row = (y / 2) * (w / 2);

        int x = 0;
        for (; x + 16 <= w; x += 16) {
            // 32 bytes YUYV -> 16 luma + 8 interleaved U/V pairs.
            uint8x16x2_t a = vld2q_u8(r0 + (size_t) x * 2);
            uint8x16x2_t b = vld2q_u8(r1 + (size_t) x * 2);

            vst1q_u8(y0 + x, a.val[0]);
            vst1q_u8(y1 + x, b.val[0]);

            if (semi_planar) {
                // a.val[1] = U0,V0,U1,V1,... exactly NV12 UV layout.
                vst1q_u8(dst + y_size + (size_t) (y / 2) * w + x, a.val[1]);
            } else {
                uint8x16_t u = vuzp1q_u8(a.val[1], a.val[1]);
                uint8x16_t v = vuzp2q_u8(a.val[1], a.val[1]);
                vst1_u8(u_plane + uv_row + (x / 2), vget_low_u8(u));
                vst1_u8(v_plane + uv_row + (x / 2), vget_low_u8(v));
            }
        }

        // Tail (w is usually 1280, so this normally does not run).
        for (; x < w; x += 2) {
            const int o = x * 2;
            y0[x] = r0[o];
            y0[x + 1] = r0[o + 2];
            y1[x] = r1[o];
            y1[x + 1] = r1[o + 2];

            const int uv = uv_row + (x / 2);
            const uint8_t u = r0[o + 1];
            const uint8_t v = r0[o + 3];
            if (semi_planar) {
                dst[y_size + uv * 2] = u;
                dst[y_size + uv * 2 + 1] = v;
            } else {
                u_plane[uv] = u;
                v_plane[uv] = v;
            }
        }
    }
    return y_size + uv_size * 2;
}
#endif

JNIEXPORT jint JNICALL
Java_com_kooo_evcam_EvsYuvNative_yuyvToNv12(JNIEnv *env, jclass clazz,
                                            jbyteArray src_arr, jint src_size,
                                            jbyteArray dst_arr, jint width,
                                            jint height, jboolean semi_planar) {
    (void) clazz;
    if (src_arr == NULL || dst_arr == NULL || width <= 0 || height <= 0) {
        return -1;
    }

    const jsize src_len = (*env)->GetArrayLength(env, src_arr);
    const jsize dst_len = (*env)->GetArrayLength(env, dst_arr);
    const int need_src = width * height * 2;
    const int need_dst = width * height * 3 / 2;
    if (src_len < need_src || dst_len < need_dst || src_size < need_src) {
        return -1;
    }

    uint8_t *src = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, src_arr, NULL);
    if (src == NULL) return -1;
    uint8_t *dst = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, dst_arr, NULL);
    if (dst == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, src_arr, src, JNI_ABORT);
        return -1;
    }

    int result;
#if EVS_HAVE_NEON
    result = yuyv_to_planar_neon(src, src_size, dst, width, height,
                                 semi_planar ? 1 : 0);
#else
    result = yuyv_to_planar_scalar(src, src_size, dst, width, height,
                                   semi_planar ? 1 : 0);
#endif

    (*env)->ReleasePrimitiveArrayCritical(env, dst_arr, dst, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, src_arr, src, JNI_ABORT);
    return result;
}

/*
 * YUYV -> ARGB preview conversion.
 *
 * The preview only needs 1/2 or 1/3 resolution, so we sample every `step`
 * pixels and write directly into an int[] used by Bitmap.setPixels().
 * Integer math avoids the old Java float loop and the per-pixel JNI calls.
 */
JNIEXPORT jint JNICALL
Java_com_kooo_evcam_EvsYuvNative_yuyvToArgb(JNIEnv *env, jclass clazz,
                                            jbyteArray src_arr, jint src_size,
                                            jintArray dst_arr, jint width,
                                            jint height, jint stride,
                                            jint step) {
    (void) clazz;
    if (src_arr == NULL || dst_arr == NULL || width <= 0 || height <= 0
            || stride <= 0 || step <= 0) {
        return -1;
    }

    const int out_w = width / step;
    const int out_h = height / step;
    if (out_w <= 0 || out_h <= 0) return -1;

    const jsize src_len = (*env)->GetArrayLength(env, src_arr);
    const jsize dst_len = (*env)->GetArrayLength(env, dst_arr);
    if (src_len < src_size || dst_len < out_w * out_h) return -1;

    uint8_t *src = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, src_arr, NULL);
    if (src == NULL) return -1;
    jint *dst = (jint *) (*env)->GetPrimitiveArrayCritical(env, dst_arr, NULL);
    if (dst == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, src_arr, src, JNI_ABORT);
        return -1;
    }

    int written = 0;
    for (int oy = 0; oy < out_h; oy++) {
        const int y = oy * step;
        const int row = y * stride;
        const int drow = oy * out_w;
        for (int ox = 0; ox < out_w; ox++) {
            const int o = row + ox * step * 2;
            if (o + 3 >= src_size) break;

            const int yy = src[o] & 0xff;
            const int u = (src[o + 1] & 0xff) - 128;
            const int v = (src[o + 3] & 0xff) - 128;

            int r = yy + ((91881 * v) >> 16);
            int g = yy - ((22554 * u + 46802 * v) >> 16);
            int b = yy + ((116130 * u) >> 16);

            if (r < 0) r = 0; else if (r > 255) r = 255;
            if (g < 0) g = 0; else if (g > 255) g = 255;
            if (b < 0) b = 0; else if (b > 255) b = 255;

            dst[drow + ox] = (jint) (0xff000000u | ((uint32_t) r << 16)
                    | ((uint32_t) g << 8) | (uint32_t) b);
            written++;
        }
    }

    (*env)->ReleasePrimitiveArrayCritical(env, dst_arr, dst, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, src_arr, src, JNI_ABORT);
    return written;
}

/*
 * YUYV -> RGB_565 preview conversion.
 *
 * Writes packed little-endian RGB565 directly, so Java can use
 * Bitmap.copyPixelsFromBuffer() and avoid an int[] + setPixels pass.
 */
JNIEXPORT jint JNICALL
Java_com_kooo_evcam_EvsYuvNative_yuyvToRgb565(JNIEnv *env, jclass clazz,
                                              jbyteArray src_arr, jint src_size,
                                              jbyteArray dst_arr, jint width,
                                              jint height, jint stride,
                                              jint step) {
    (void) clazz;
    if (src_arr == NULL || dst_arr == NULL || width <= 0 || height <= 0
            || stride <= 0 || step <= 0) {
        return -1;
    }

    const int out_w = width / step;
    const int out_h = height / step;
    if (out_w <= 0 || out_h <= 0) return -1;
    const int need_dst = out_w * out_h * 2;

    const jsize src_len = (*env)->GetArrayLength(env, src_arr);
    const jsize dst_len = (*env)->GetArrayLength(env, dst_arr);
    if (src_len < src_size || dst_len < need_dst) return -1;

    uint8_t *src = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, src_arr, NULL);
    if (src == NULL) return -1;
    uint8_t *dst = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, dst_arr, NULL);
    if (dst == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, src_arr, src, JNI_ABORT);
        return -1;
    }

    int written = 0;
    for (int oy = 0; oy < out_h; oy++) {
        const int y = oy * step;
        const int row = y * stride;
        const int drow = oy * out_w * 2;

        int ox = 0;
        // NEON 路径默认关闭：实测画面出现偏色（黑白/偏绿），
        // 说明 YUYV 4:2:2 的 UV 复用或定点系数仍有问题。
        // 先走标量实现保证颜色正确；性能由「只转换订阅机位 + 提高线程优先级」承担。
        if (EVS_YUV_USE_NEON && (step == 1 || step == 2)) {
            const int per = (step == 1) ? 8 : 4;
            for (; ox + per <= out_w; ox += per) {
                const int o = row + ox * step * 2;
                if (o + 16 > src_size) break;

                // vld2_u8 读 16 字节（8 像素 YUYV）：
                //   val[0] = Y0,Y1,Y2,...,Y7
                //   val[1] = U0,V0,U1,V1,U2,V2,U3,V3
                uint8x8x2_t d = vld2_u8(src + o);
                uint8x8_t yv = d.val[0];
                // 4 组 UV 拆开：U0..U3 / V0..V3（4:2:2，每 2 像素共用 1 组）
                uint8x8_t u4 = vuzp1_u8(d.val[1], d.val[1]);   // U0,U1,U2,U3, U0,U1,U2,U3
                uint8x8_t v4 = vuzp2_u8(d.val[1], d.val[1]);   // V0,V1,V2,V3, V0,V1,V2,V3
                // 把每组 UV 复制成 2 份：U0,U0,U1,U1,U2,U2,U3,U3
                uint8x8_t u8 = vzip1_u8(u4, u4);
                uint8x8_t v8 = vzip1_u8(v4, v4);
                if (step == 2) {
                    // 只保留偶数像素 Y0,Y2,Y4,Y6，对应 U0,U0,U1,U1 的前 4 个
                    yv = vuzp1_u8(yv, yv);
                }

                // 扩展到 16 位并减 128
                int16x8_t yy = vreinterpretq_s16_u16(vmovl_u8(yv));
                int16x8_t uu = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(u8)),
                                         vdupq_n_s16(128));
                int16x8_t vv = vsubq_s16(vreinterpretq_s16_u16(vmovl_u8(v8)),
                                         vdupq_n_s16(128));

                // R = Y + 1.402 V,  G = Y - 0.344 U - 0.714 V,  B = Y + 1.772 U
                // 系数写 Q12 定点，用 vmull_n_s16 得到 32 位再饱和收回，避免 16 位溢出。
                int16x8_t r = neon_yuv_term(yy, vv, 5743);
                int16x8_t g = neon_yuv_g(yy, uu, vv);
                int16x8_t b = neon_yuv_term(yy, uu, 7258);

                uint8x8_t r8 = vqmovun_s16(r);
                uint8x8_t g8 = vqmovun_s16(g);
                uint8x8_t b8 = vqmovun_s16(b);

                // RGB565: (r & 0xf8) << 8 | (g & 0xfc) << 3 | (b >> 3)
                uint16x8_t r16 = vshll_n_u8(vand_u8(r8, vdup_n_u8(0xf8)), 8);
                uint16x8_t g16 = vshll_n_u8(vand_u8(g8, vdup_n_u8(0xfc)), 3);
                uint16x8_t b16 = vmovl_u8(vshr_n_u8(b8, 3));
                uint16x8_t c = vorrq_u16(vorrq_u16(r16, g16), b16);

                if (step == 1) {
                    vst1q_u16((uint16_t *)(dst + drow + ox * 2), c);
                    written += 8;
                } else {
                    vst1_u16((uint16_t *)(dst + drow + ox * 2), vget_low_u16(c));
                    written += 4;
                }
            }
        }

        for (; ox < out_w; ox++) {
            const int o = row + ox * step * 2;
            if (o + 3 >= src_size) break;

            const int yy = src[o] & 0xff;
            const int u = (src[o + 1] & 0xff) - 128;
            const int v = (src[o + 3] & 0xff) - 128;

            int r = yy + ((91881 * v) >> 16);
            int g = yy - ((22554 * u + 46802 * v) >> 16);
            int b = yy + ((116130 * u) >> 16);
            if (r < 0) r = 0; else if (r > 255) r = 255;
            if (g < 0) g = 0; else if (g > 255) g = 255;
            if (b < 0) b = 0; else if (b > 255) b = 255;

            const uint16_t c = (uint16_t) (((r & 0xf8) << 8)
                    | ((g & 0xfc) << 3) | (b >> 3));
            dst[drow + ox * 2] = (uint8_t) (c & 0xff);
            dst[drow + ox * 2 + 1] = (uint8_t) (c >> 8);
            written++;
        }
    }

    (*env)->ReleasePrimitiveArrayCritical(env, dst_arr, dst, 0);
    (*env)->ReleasePrimitiveArrayCritical(env, src_arr, src, JNI_ABORT);
    return written;
}

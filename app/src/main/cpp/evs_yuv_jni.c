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

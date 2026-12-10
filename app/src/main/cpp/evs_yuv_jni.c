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

JNIEXPORT jint JNICALL
Java_com_kooo_evcam_EvsYuvNative_yuyvToNv12Direct(JNIEnv *env, jclass clazz,
                                                  jbyteArray src_arr,
                                                  jint src_size,
                                                  jobject dst_buf,
                                                  jint width, jint height,
                                                  jboolean semi_planar) {
    (void) clazz;
    if (src_arr == NULL || dst_buf == NULL || width <= 0 || height <= 0) {
        return -1;
    }
    const jsize src_len = (*env)->GetArrayLength(env, src_arr);
    const int need_src = width * height * 2;
    const int need_dst = width * height * 3 / 2;
    if (src_len < need_src || src_size < need_src) return -1;

    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, dst_buf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, dst_buf);
    if (dst == NULL || cap < need_dst) return -1;

    uint8_t *src = (uint8_t *) (*env)->GetPrimitiveArrayCritical(env, src_arr, NULL);
    if (src == NULL) return -1;
    int result;
#if EVS_HAVE_NEON
    result = yuyv_to_planar_neon(src, src_size, dst, width, height,
                                 semi_planar ? 1 : 0);
#else
    result = yuyv_to_planar_scalar(src, src_size, dst, width, height,
                                   semi_planar ? 1 : 0);
#endif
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

/*
 * 时间水印叠加：把 ARGB 贴图按 alpha 混合到 Y 平面。
 *
 * 只动 Y（亮度），U/V 不变：白字黑边与半透明黑底条都是中性灰，色度可忽略。
 * 区域很小（约 460x64），标量实现足够，无需 NEON。
 */
static int blend_argb_to_y(uint8_t *yplane, int width, int height,
                            const jint *src, int ow, int oh, int x, int y) {
    int written = 0;
    for (int row = 0; row < oh; row++) {
        uint8_t *d = yplane + (y + row) * width + x;
        const jint *s = src + row * ow;
        for (int col = 0; col < ow; col++) {
            const jint c = s[col];
            const int a = (c >> 24) & 0xff;
            if (a == 0) continue;
            const int r = (c >> 16) & 0xff;
            const int g = (c >> 8) & 0xff;
            const int b = c & 0xff;
            const int lum = (77 * r + 150 * g + 29 * b) >> 8;
            d[col] = (uint8_t) ((d[col] * (255 - a) + lum * a) / 255);
            written++;
        }
    }
    return written;
}

JNIEXPORT jint JNICALL
Java_com_kooo_evcam_EvsYuvNative_blendArgbToY(JNIEnv *env, jclass clazz,
                                              jbyteArray nv12_arr,
                                              jint width, jint height,
                                              jintArray argb_arr,
                                              jint ow, jint oh,
                                              jint x, jint y) {
    (void) clazz;
    if (nv12_arr == NULL || argb_arr == NULL) return -1;
    if (width <= 0 || height <= 0 || ow <= 0 || oh <= 0) return -1;
    if (x < 0 || y < 0 || x + ow > width || y + oh > height) return -1;

    const jsize nv_len = (*env)->GetArrayLength(env, nv12_arr);
    const jsize a_len = (*env)->GetArrayLength(env, argb_arr);
    if (nv_len < width * height || a_len < ow * oh) return -1;

    jbyte *dst = (jbyte *) (*env)->GetPrimitiveArrayCritical(env, nv12_arr, NULL);
    if (dst == NULL) return -1;
    jint *src = (jint *) (*env)->GetPrimitiveArrayCritical(env, argb_arr, NULL);
    if (src == NULL) {
        (*env)->ReleasePrimitiveArrayCritical(env, nv12_arr, dst, JNI_ABORT);
        return -1;
    }

    uint8_t *yplane = (uint8_t *) dst;
    int written = blend_argb_to_y(yplane, width, height, src, ow, oh, x, y);

    (*env)->ReleasePrimitiveArrayCritical(env, argb_arr, src, JNI_ABORT);
    (*env)->ReleasePrimitiveArrayCritical(env, nv12_arr, dst, 0);
    return written;
}

JNIEXPORT jint JNICALL
Java_com_kooo_evcam_EvsYuvNative_blendArgbToYDirect(JNIEnv *env, jclass clazz,
                                                    jobject nv12_buf,
                                                    jint width, jint height,
                                                    jintArray argb_arr,
                                                    jint ow, jint oh,
                                                    jint x, jint y) {
    (void) clazz;
    if (nv12_buf == NULL || argb_arr == NULL) return -1;
    if (width <= 0 || height <= 0 || ow <= 0 || oh <= 0) return -1;
    if (x < 0 || y < 0 || x + ow > width || y + oh > height) return -1;

    uint8_t *yplane = (uint8_t *) (*env)->GetDirectBufferAddress(env, nv12_buf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, nv12_buf);
    if (yplane == NULL || cap < width * height) return -1;
    const jsize a_len = (*env)->GetArrayLength(env, argb_arr);
    if (a_len < ow * oh) return -1;

    jint *src = (jint *) (*env)->GetPrimitiveArrayCritical(env, argb_arr, NULL);
    if (src == NULL) return -1;
    int written = blend_argb_to_y(yplane, width, height, src, ow, oh, x, y);
    (*env)->ReleasePrimitiveArrayCritical(env, argb_arr, src, JNI_ABORT);
    return written;
}

/*
 * 把 5120x800 的 YUYV 横幅按四路拆到四个 1280x800 目标数组。
 * Java 端逐行 MappedByteBuffer.get 会产生 3200 次/frame 的边界检查与调用；
 * 这里一次性 memcpy，减少 hook 路径的 CPU 和 JNI/GC 压力。
 */
JNIEXPORT jint JNICALL
Java_com_kooo_evcam_EvsYuvNative_splitBannerDirect(JNIEnv *env, jclass clazz,
                                                   jobject banner_buf,
                                                   jint banner_offset,
                                                   jobjectArray lanes,
                                                   jint lane_bytes,
                                                   jint banner_stride,
                                                   jint lane_row_bytes,
                                                   jint height) {
    (void) clazz;
    if (banner_buf == NULL || lanes == NULL) return -1;
    if (banner_offset < 0 || lane_bytes <= 0 || banner_stride <= 0
            || lane_row_bytes <= 0 || height <= 0) return -1;

    uint8_t *banner = (uint8_t *) (*env)->GetDirectBufferAddress(env, banner_buf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, banner_buf);
    if (banner == NULL || cap < (jlong) banner_offset
            + (jlong) banner_stride * height) return -1;

    jsize count = (*env)->GetArrayLength(env, lanes);
    if (count < 4) return -1;

    /*
     * 分阶段执行，避免在 GetPrimitiveArrayCritical 临界区内调用 JNI。
     * 旧实现边取 critical 边调 GetObjectArrayElement，违反 JNI 规范，
     * ART CheckJNI 会直接 abort（debug 包 shm 路径必崩，T05-F1）。
     */
    jbyteArray lane_refs[4] = {NULL, NULL, NULL, NULL};
    jbyte *dst[4] = {NULL, NULL, NULL, NULL};
    int ok = 1;

    /* 阶段 1：只做 JNI 查询与校验，不进入临界区。 */
    for (int cam = 0; cam < 4; cam++) {
        lane_refs[cam] = (jbyteArray) (*env)->GetObjectArrayElement(env, lanes, cam);
        if (lane_refs[cam] == NULL
                || (*env)->GetArrayLength(env, lane_refs[cam]) < lane_bytes) {
            ok = 0;
            break;
        }
    }

    /*
     * 阶段 2：取数组指针。GetByteArrayElements 允许在调用期间执行其他 JNI；
     * ART 的非移动堆通常直接返回原指针，不产生额外拷贝。
     */
    if (ok) {
        for (int cam = 0; cam < 4; cam++) {
            dst[cam] = (*env)->GetByteArrayElements(env, lane_refs[cam], NULL);
            if (dst[cam] == NULL) {
                ok = 0;
                break;
            }
        }
    }

    /* 阶段 3：纯内存拷贝，全程无 JNI 调用。 */
    if (ok) {
        const uint8_t *base = banner + banner_offset;
        for (int y = 0; y < height; y++) {
            const uint8_t *src = base + (size_t) y * banner_stride;
            for (int cam = 0; cam < 4; cam++) {
                memcpy(dst[cam] + (size_t) y * lane_row_bytes,
                       src + (size_t) cam * lane_row_bytes, lane_row_bytes);
            }
        }
    }

    /* 阶段 4：统一释放并清理本地引用。 */
    for (int cam = 0; cam < 4; cam++) {
        if (dst[cam] != NULL) {
            (*env)->ReleaseByteArrayElements(env, lane_refs[cam], dst[cam],
                                             ok ? 0 : JNI_ABORT);
        }
        if (lane_refs[cam] != NULL) {
            (*env)->DeleteLocalRef(env, lane_refs[cam]);
        }
    }
    return ok ? 0 : -1;
}

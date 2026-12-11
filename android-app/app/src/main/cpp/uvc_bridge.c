#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define LOG_TAG "MikroskopUVC"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* Parameter URB teruji 100% kompatibel dengan kernel xHCI/DWC3 Android OTG */
#define NUM_ISO_URBS 28
#define NUM_BULK_URBS 8
#define MAX_URBS 28
#define MAX_ISO_URB_BYTES 16384
#define MAX_BULK_URB_BYTES 16384

#define FMT_MJPEG 0
#define FMT_YUY2  1
#define FMT_NV12  2
#define FMT_UYVY  3

/* Standard ISO/IEC 10918-1 Annex K Huffman Table (420 bytes) for MJPEG frames without DHT */
static const uint8_t STD_MJPEG_DHT[420] = {
    0xFF, 0xC4, 0x01, 0xA2,
    0x00, 0x00, 0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
    0x01, 0x00, 0x03, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
    0x10, 0x00, 0x02, 0x01, 0x03, 0x03, 0x02, 0x04, 0x03, 0x05, 0x05, 0x04, 0x04, 0x00, 0x00, 0x01, 0x7D,
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xA1, 0x08, 0x23, 0x42, 0xB1, 0xC1, 0x15, 0x52, 0xD1, 0xF0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7,
    0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3, 0xC4, 0xC5,
    0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA, 0xE1, 0xE2,
    0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF1, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
    0xF9, 0xFA,
    0x11, 0x00, 0x02, 0x01, 0x02, 0x04, 0x04, 0x03, 0x04, 0x07, 0x05, 0x04, 0x04, 0x00, 0x01, 0x02, 0x77,
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xA1, 0xB1, 0xC1, 0x09, 0x23, 0x33, 0x52, 0xF0,
    0x15, 0x62, 0x72, 0xD1, 0x0A, 0x16, 0x24, 0x34, 0xE1, 0x25, 0xF1, 0x17, 0x18, 0x19, 0x1A, 0x26,
    0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5,
    0xA6, 0xA7, 0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3,
    0xC4, 0xC5, 0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA,
    0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
    0xF9, 0xFA
};

typedef struct {
    JavaVM *jvm;
    volatile int running;
    int stream_id;
    int fd;
    int vs_intf;
    int is_bulk;
    int format_type;
    int width;
    int height;
    int num_urbs;
    struct usbdevfs_urb *urbs[MAX_URBS];
    uint8_t *urb_bufs[MAX_URBS];

    /* Triple-buffer pointer swap */
    uint8_t *raw_frame;
    uint8_t *ready_frame;
    uint8_t *work_frame;
    size_t raw_cap;
    size_t ready_len;
    uint64_t ready_seq;
    pthread_mutex_t frame_mtx;
    pthread_cond_t frame_cond;
    int sync_inited;

    uint8_t *out_ptr;
    size_t out_cap;
    jobject out_buf_ref;
    jobject listener_ref;
    jmethodID mid_on_frame;
    jmethodID mid_on_disconnected;
    pthread_t thread;
    pthread_t deliver_thread;
    int thread_started;
    int deliver_started;
} UvcStreamCtx;

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;
static UvcStreamCtx *g_ctx = NULL;

static pthread_mutex_t g_sharpen_mtx = PTHREAD_MUTEX_INITIALIZER;
static uint8_t *g_sharpen_buf = NULL;
static size_t g_sharpen_cap = 0;

static inline uint8_t clamp_u8(int v) {
    if (v < 0) return 0;
    if (v > 255) return 255;
    return (uint8_t)v;
}

/*
 * Konversi YUY2/UYVY 4:2:2 ke RGBA dengan Interpolasi Chroma Horizontal Halus
 * agar tepi kaki IC logam bebas kotak-kotak warna kasar.
 */
static void convert_yuy2_to_rgba(const uint8_t *src, size_t src_len, uint8_t *dst, int width, int height, int is_uyvy) {
    if (width < 2 || height < 1 || src_len < 8) return;
    size_t total_pairs = (size_t)(width * height) / 2;
    size_t avail_pairs = src_len / 4;
    size_t pairs = avail_pairs < total_pairs ? avail_pairs : total_pairs;

    const uint8_t *s = src;
    uint8_t *d = dst;
    for (size_t i = 0; i < pairs; i++) {
        int y0, u0, y1, v0;
        if (is_uyvy) {
            u0 = (int)s[0] - 128;
            y0 = (int)s[1];
            v0 = (int)s[2] - 128;
            y1 = (int)s[3];
        } else {
            y0 = (int)s[0];
            u0 = (int)s[1] - 128;
            y1 = (int)s[2];
            v0 = (int)s[3] - 128;
        }

        int u1 = u0;
        int v1 = v0;
        if (i + 1 < pairs && ((i + 1) % (size_t)(width / 2)) != 0) {
            int un = is_uyvy ? ((int)s[4] - 128) : ((int)s[5] - 128);
            int vn = is_uyvy ? ((int)s[6] - 128) : ((int)s[7] - 128);
            u1 = (u0 + un) >> 1;
            v1 = (v0 + vn) >> 1;
        }
        s += 4;

        int r0 = (359 * v0) >> 8;
        int g0 = (88 * u0 + 183 * v0) >> 8;
        int b0 = (454 * u0) >> 8;

        d[0] = clamp_u8(y0 + r0);
        d[1] = clamp_u8(y0 - g0);
        d[2] = clamp_u8(y0 + b0);
        d[3] = 255;

        int r1 = (359 * v1) >> 8;
        int g1 = (88 * u1 + 183 * v1) >> 8;
        int b1 = (454 * u1) >> 8;

        d[4] = clamp_u8(y1 + r1);
        d[5] = clamp_u8(y1 - g1);
        d[6] = clamp_u8(y1 + b1);
        d[7] = 255;
        d += 8;
    }
}

static void convert_nv12_to_rgba(const uint8_t *src, size_t src_len, uint8_t *dst, int width, int height) {
    size_t y_size = (size_t)width * (size_t)height;
    if (src_len < y_size + y_size / 2) return;
    const uint8_t *y_plane = src;
    const uint8_t *uv_plane = src + y_size;

    for (int row = 0; row < height; row++) {
        const uint8_t *y_row = y_plane + row * width;
        const uint8_t *uv_row = uv_plane + (row / 2) * width;
        uint8_t *d_row = dst + (row * width) * 4;
        for (int col = 0; col < width; col += 2) {
            int y0 = (int)y_row[col];
            int y1 = (int)y_row[col + 1];
            int u  = (int)uv_row[col] - 128;
            int v  = (int)uv_row[col + 1] - 128;

            int r_uv = (359 * v) >> 8;
            int g_uv = (88 * u + 183 * v) >> 8;
            int b_uv = (454 * u) >> 8;

            d_row[0] = clamp_u8(y0 + r_uv);
            d_row[1] = clamp_u8(y0 - g_uv);
            d_row[2] = clamp_u8(y0 + b_uv);
            d_row[3] = 255;

            d_row[4] = clamp_u8(y1 + r_uv);
            d_row[5] = clamp_u8(y1 - g_uv);
            d_row[6] = clamp_u8(y1 + b_uv);
            d_row[7] = 255;
            d_row += 8;
        }
    }
}

static size_t prepare_mjpeg_frame(const uint8_t *src, size_t len, uint8_t *dst, size_t dst_cap) {
    if (len < 128) return 0;
    size_t soi = 0;
    int found_soi = 0;
    size_t search_lim = len < 256 ? len - 1 : 256;
    for (size_t i = 0; i < search_lim; i++) {
        if (src[i] == 0xFF && src[i + 1] == 0xD8) {
            soi = i;
            found_soi = 1;
            break;
        }
    }
    if (!found_soi) return 0;

    const uint8_t *jpg = src + soi;
    size_t jpg_len = len - soi;
    if (jpg_len < 64) return 0;

    int found_eoi = 0;
    size_t tail_scan = jpg_len > 2 ? (jpg_len - 2) : 0;
    for (size_t back = 2; back <= tail_scan; back++) {
        size_t pos = jpg_len - back;
        if (jpg[pos] == 0xFF && jpg[pos + 1] == 0xD9) {
            jpg_len = pos + 2;
            found_eoi = 1;
            break;
        }
    }
    if (!found_eoi) return 0;

    int has_dht = 0;
    size_t sos_pos = 0;
    int found_sos = 0;
    size_t idx = 2;
    while (idx + 3 < jpg_len) {
        if (jpg[idx] != 0xFF) {
            idx++;
            continue;
        }
        uint8_t marker = jpg[idx + 1];
        if (marker == 0xFF) {
            idx++;
            continue;
        }
        if (marker == 0xD8 || marker == 0x00 || (marker >= 0xD0 && marker <= 0xD7)) {
            idx += 2;
            continue;
        }
        if (marker == 0xD9) break;
        if (marker == 0xC4) {
            has_dht = 1;
        }
        if (marker == 0xDA) {
            sos_pos = idx;
            found_sos = 1;
            break;
        }
        size_t seg_len = ((size_t)jpg[idx + 2] << 8) | (size_t)jpg[idx + 3];
        if (seg_len < 2) break;
        idx += 2 + seg_len;
    }

    if (!found_sos) return 0;

    if (has_dht) {
        if (jpg_len > dst_cap) return 0;
        memcpy(dst, jpg, jpg_len);
        return jpg_len;
    } else {
        size_t total = jpg_len + sizeof(STD_MJPEG_DHT);
        if (total > dst_cap) return 0;
        memcpy(dst, jpg, sos_pos);
        memcpy(dst + sos_pos, STD_MJPEG_DHT, sizeof(STD_MJPEG_DHT));
        memcpy(dst + sos_pos + sizeof(STD_MJPEG_DHT), jpg + sos_pos, jpg_len - sos_pos);
        return total;
    }
}

/* Handoff frame valid (minimal 90% utuh dan TIDAK BOLEH melebihi ukuran 1 frame agar 2 frame tidak bertumpuk belang!) */
static void stage_completed_frame(UvcStreamCtx *ctx, size_t frame_len) {
    if (!ctx->running || frame_len == 0) return;

    if (ctx->format_type != FMT_MJPEG) {
        size_t expected = (ctx->format_type == FMT_NV12)
            ? ((size_t)ctx->width * (size_t)ctx->height * 3) / 2
            : ((size_t)ctx->width * (size_t)ctx->height * 2);
        if (frame_len < (expected * 90) / 100 || frame_len > expected) return;
        /* Pastikan kelipatan 4 byte (Y0 U Y1 V) */
        frame_len &= ~(size_t)3;
    } else if (frame_len < 128) {
        return;
    }

    pthread_mutex_lock(&ctx->frame_mtx);
    uint8_t *tmp = ctx->ready_frame;
    ctx->ready_frame = ctx->raw_frame;
    ctx->raw_frame = tmp;
    ctx->ready_len = frame_len;
    ctx->ready_seq++;
    pthread_cond_signal(&ctx->frame_cond);
    pthread_mutex_unlock(&ctx->frame_mtx);
}

static void *uvc_deliver_thread(void *arg) {
    UvcStreamCtx *ctx = (UvcStreamCtx *)arg;
    JNIEnv *env = NULL;
    if ((*ctx->jvm)->AttachCurrentThread(ctx->jvm, &env, NULL) != JNI_OK || env == NULL) {
        return NULL;
    }
    setpriority(PRIO_PROCESS, 0, -6);

    uint64_t seen_seq = 0;
    while (ctx->running) {
        size_t flen = 0;
        pthread_mutex_lock(&ctx->frame_mtx);
        while (ctx->running && ctx->ready_seq == seen_seq) {
            pthread_cond_wait(&ctx->frame_cond, &ctx->frame_mtx);
        }
        if (!ctx->running) {
            pthread_mutex_unlock(&ctx->frame_mtx);
            break;
        }
        uint8_t *tmp = ctx->work_frame;
        ctx->work_frame = ctx->ready_frame;
        ctx->ready_frame = tmp;
        flen = ctx->ready_len;
        seen_seq = ctx->ready_seq;
        pthread_mutex_unlock(&ctx->frame_mtx);

        if (flen == 0 || !ctx->running) continue;

        if (ctx->format_type == FMT_MJPEG) {
            size_t out_len = prepare_mjpeg_frame(ctx->work_frame, flen, ctx->out_ptr, ctx->out_cap);
            if (out_len > 0 && ctx->running) {
                (*env)->CallVoidMethod(
                    env, ctx->listener_ref, ctx->mid_on_frame,
                    (jint)ctx->stream_id, (jint)FMT_MJPEG, (jint)out_len
                );
                if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
            }
        } else {
            size_t rgba_bytes = (size_t)ctx->width * (size_t)ctx->height * 4;
            if (rgba_bytes <= ctx->out_cap) {
                if (ctx->format_type == FMT_NV12) {
                    convert_nv12_to_rgba(ctx->work_frame, flen, ctx->out_ptr, ctx->width, ctx->height);
                } else {
                    convert_yuy2_to_rgba(ctx->work_frame, flen, ctx->out_ptr, ctx->width, ctx->height,
                                         ctx->format_type == FMT_UYVY ? 1 : 0);
                }
                if (ctx->running) {
                    (*env)->CallVoidMethod(
                        env, ctx->listener_ref, ctx->mid_on_frame,
                        (jint)ctx->stream_id, (jint)ctx->format_type, (jint)rgba_bytes
                    );
                    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
                }
            }
        }
    }

    (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    return NULL;
}

/*
 * State machine perakit paket UVC presisi tinggi:
 * - frame_state: 0 = merakit normal, 1 = cacat/error (buang sampai FID baru/EOF), 2 = sudah di-stage tepat ukuran
 */
static void process_uvc_packet(
    UvcStreamCtx *ctx,
    const uint8_t *pkt,
    int actual_len,
    size_t *frame_len,
    int *last_fid,
    int *frame_state,
    size_t max_expected
) {
    if (actual_len < 2) return;
    uint8_t hdr_len = pkt[0];
    uint8_t hdr_info = pkt[1];

    /* Handle Bulk continuation chunks */
    if (ctx->is_bulk && *frame_len > 0 && (hdr_len < 2 || hdr_len > 12 || (hdr_info & 0x80) == 0)) {
        if (*frame_state == 0) {
            if (max_expected > 0 && *frame_len + (size_t)actual_len > max_expected) {
                *frame_state = 1;
            } else if (*frame_len + (size_t)actual_len <= ctx->raw_cap) {
                memcpy(ctx->raw_frame + *frame_len, pkt, (size_t)actual_len);
                *frame_len += (size_t)actual_len;
            } else {
                *frame_state = 1;
            }
        }
        int mjpeg_done = (ctx->format_type == FMT_MJPEG && *frame_len >= 4 &&
                          ctx->raw_frame[*frame_len - 2] == 0xFF &&
                          ctx->raw_frame[*frame_len - 1] == 0xD9);
        if (mjpeg_done || (max_expected > 0 && *frame_len == max_expected)) {
            if (*frame_state == 0) {
                stage_completed_frame(ctx, *frame_len);
                *frame_state = 2;
            }
            *frame_len = 0;
        }
        return;
    }

    if (hdr_len < 2 || hdr_len > actual_len || hdr_len > 16) {
        return;
    }

    int fid = hdr_info & 0x01;
    int eof = (hdr_info & 0x02) != 0;

    /* Pergantian FID menandakan awal frame baru */
    if (*last_fid != -1 && fid != *last_fid) {
        if (*frame_state == 0 && *frame_len > 0) {
            stage_completed_frame(ctx, *frame_len);
        }
        *frame_len = 0;
        *frame_state = 0;
    }
    *last_fid = fid;

    if (hdr_info & 0x40) { /* UVC_STREAM_ERR */
        *frame_state = 1;
        if (eof) {
            *frame_len = 0;
            *frame_state = 0;
            *last_fid = fid ^ 1;
        }
        return;
    }

    int payload_len = actual_len - (int)hdr_len;
    if (payload_len > 0 && *frame_state == 0) {
        if (max_expected > 0 && *frame_len + (size_t)payload_len > max_expected) {
            /* Overflow melebihi ukuran 1 frame (EOF sebelumnya hilang) -> buang agar 2 frame tidak bertumpuk! */
            *frame_state = 1;
        } else if (*frame_len + (size_t)payload_len <= ctx->raw_cap) {
            memcpy(ctx->raw_frame + *frame_len, pkt + hdr_len, (size_t)payload_len);
            *frame_len += (size_t)payload_len;
        } else {
            *frame_state = 1;
        }
    }

    if (*frame_state == 0 && max_expected > 0 && *frame_len == max_expected) {
        stage_completed_frame(ctx, *frame_len);
        *frame_len = 0;
        *frame_state = eof ? 0 : 2;
        if (eof) {
            *last_fid = fid ^ 1;
        }
        return;
    }

    if (eof) {
        if (*frame_state == 0 && *frame_len > 0) {
            stage_completed_frame(ctx, *frame_len);
        }
        *frame_len = 0;
        *frame_state = 0;
        *last_fid = fid ^ 1;
    }
}

static void *uvc_stream_thread(void *arg) {
    UvcStreamCtx *ctx = (UvcStreamCtx *)arg;
    JNIEnv *env = NULL;
    if ((*ctx->jvm)->AttachCurrentThread(ctx->jvm, &env, NULL) != JNI_OK || env == NULL) {
        return NULL;
    }
    /* Prioritas tinggi agar pembacaan paket Isochronous tidak terlambat oleh beban UI Android */
    setpriority(PRIO_PROCESS, 0, -14);

    size_t frame_len = 0;
    int last_fid = -1;
    int frame_state = 0;
    int err_streak = 0;
    int disconnected = 0;

    size_t max_expected = 0;
    if (ctx->format_type == FMT_YUY2 || ctx->format_type == FMT_UYVY) {
        max_expected = (size_t)ctx->width * (size_t)ctx->height * 2;
    } else if (ctx->format_type == FMT_NV12) {
        max_expected = ((size_t)ctx->width * (size_t)ctx->height * 3) / 2;
    }

    while (ctx->running) {
        struct usbdevfs_urb *urb = NULL;
        int rc = ioctl(ctx->fd, USBDEVFS_REAPURB, &urb);
        if (rc < 0) {
            if (errno == EINTR || errno == EAGAIN) continue;
            if (!ctx->running) break;
            err_streak++;
            if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF || err_streak > 450) {
                disconnected = 1;
                break;
            }
            usleep(1500);
            continue;
        }
        err_streak = 0;
        if (!ctx->running || urb == NULL) break;

        if (ctx->is_bulk) {
            if (urb->status == 0 && urb->actual_length > 0) {
                process_uvc_packet(ctx, (const uint8_t *)urb->buffer, urb->actual_length,
                                   &frame_len, &last_fid, &frame_state, max_expected);
            } else if (urb->status != 0 && frame_len > 0) {
                frame_state = 1;
            }
        } else {
            uint8_t *base = (uint8_t *)urb->buffer;
            int offset = 0;
            for (int i = 0; i < urb->number_of_packets; i++) {
                int pkt_stride = urb->iso_frame_desc[i].length;
                int act_len = urb->iso_frame_desc[i].actual_length;
                int status = urb->iso_frame_desc[i].status;
                if (status == 0 && act_len > 0) {
                    process_uvc_packet(ctx, base + offset, act_len,
                                       &frame_len, &last_fid, &frame_state, max_expected);
                }
                urb->iso_frame_desc[i].status = 0;
                urb->iso_frame_desc[i].actual_length = 0;
                offset += pkt_stride;
            }
        }

        if (ctx->running) {
            urb->status = 0;
            urb->actual_length = 0;
            urb->error_count = 0;
            if (ioctl(ctx->fd, USBDEVFS_SUBMITURB, urb) < 0) {
                if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF) {
                    disconnected = 1;
                    break;
                }
            }
        }
    }

    if (disconnected && ctx->running) {
        ctx->running = 0;
        pthread_mutex_lock(&ctx->frame_mtx);
        pthread_cond_broadcast(&ctx->frame_cond);
        pthread_mutex_unlock(&ctx->frame_mtx);
        (*env)->CallVoidMethod(env, ctx->listener_ref, ctx->mid_on_disconnected, (jint)ctx->stream_id);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }

    (*ctx->jvm)->DetachCurrentThread(ctx->jvm);
    return NULL;
}

static void cleanup_ctx(JNIEnv *env, UvcStreamCtx *ctx) {
    if (!ctx) return;
    ctx->running = 0;

    if (ctx->sync_inited) {
        pthread_mutex_lock(&ctx->frame_mtx);
        pthread_cond_broadcast(&ctx->frame_cond);
        pthread_mutex_unlock(&ctx->frame_mtx);
    }

    for (int i = 0; i < ctx->num_urbs; i++) {
        if (ctx->urbs[i]) {
            ioctl(ctx->fd, USBDEVFS_DISCARDURB, ctx->urbs[i]);
        }
    }

    if (ctx->thread_started) {
        pthread_join(ctx->thread, NULL);
        ctx->thread_started = 0;
    }
    if (ctx->deliver_started) {
        pthread_join(ctx->deliver_thread, NULL);
        ctx->deliver_started = 0;
    }

    for (int k = 0; k < MAX_URBS * 2; k++) {
        struct usbdevfs_urb *reaped = NULL;
        if (ioctl(ctx->fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) break;
    }

    if (!ctx->is_bulk && ctx->fd >= 0) {
        struct usbdevfs_setinterface si;
        si.interface = (unsigned int)ctx->vs_intf;
        si.altsetting = 0;
        ioctl(ctx->fd, USBDEVFS_SETINTERFACE, &si);
    }

    for (int i = 0; i < ctx->num_urbs; i++) {
        free(ctx->urbs[i]);
        free(ctx->urb_bufs[i]);
    }
    free(ctx->raw_frame);
    free(ctx->ready_frame);
    free(ctx->work_frame);

    if (ctx->sync_inited) {
        pthread_cond_destroy(&ctx->frame_cond);
        pthread_mutex_destroy(&ctx->frame_mtx);
        ctx->sync_inited = 0;
    }

    if (env) {
        if (ctx->listener_ref) (*env)->DeleteGlobalRef(env, ctx->listener_ref);
        if (ctx->out_buf_ref) (*env)->DeleteGlobalRef(env, ctx->out_buf_ref);
    }
    free(ctx);
}

JNIEXPORT jint JNICALL
Java_com_mikroskopcam_app_UvcNative_nativePrepareInterfaces(
    JNIEnv *env, jclass clazz, jint fd, jint vcIntf, jint vsIntf
) {
    (void)env; (void)clazz;
    int intfs[2] = { vcIntf, vsIntf };
    for (int i = 0; i < 2; i++) {
        if (intfs[i] < 0) continue;
        struct usbdevfs_ioctl cmd;
        cmd.ifno = intfs[i];
        cmd.ioctl_code = USBDEVFS_DISCONNECT;
        cmd.data = NULL;
        ioctl(fd, USBDEVFS_IOCTL, &cmd);

        unsigned int ifnum = (unsigned int)intfs[i];
        int rc = ioctl(fd, USBDEVFS_CLAIMINTERFACE, &ifnum);
        if (rc < 0 && intfs[i] == vsIntf) {
            return -errno;
        }
    }

    struct usbdevfs_setinterface si;
    si.interface = (unsigned int)vsIntf;
    si.altsetting = 0;
    ioctl(fd, USBDEVFS_SETINTERFACE, &si);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeReleaseInterfaces(
    JNIEnv *env, jclass clazz, jint fd, jint vcIntf, jint vsIntf
) {
    (void)env; (void)clazz;
    if (fd < 0) return;
    if (vsIntf >= 0) {
        struct usbdevfs_setinterface si = { (unsigned int)vsIntf, 0 };
        ioctl(fd, USBDEVFS_SETINTERFACE, &si);
        unsigned int ifnum = (unsigned int)vsIntf;
        ioctl(fd, USBDEVFS_RELEASEINTERFACE, &ifnum);
    }
    if (vcIntf >= 0 && vcIntf != vsIntf) {
        unsigned int ifnum = (unsigned int)vcIntf;
        ioctl(fd, USBDEVFS_RELEASEINTERFACE, &ifnum);
    }
}

JNIEXPORT jint JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeControlTransfer(
    JNIEnv *env, jclass clazz, jint fd, jint reqType, jint req,
    jint value, jint index, jbyteArray buf, jint len, jint timeoutMs
) {
    (void)clazz;
    uint8_t tmp[128];
    if (len < 0 || len > (int)sizeof(tmp)) return -EINVAL;
    memset(tmp, 0, sizeof(tmp));

    if (buf != NULL && len > 0 && (reqType & 0x80) == 0) {
        (*env)->GetByteArrayRegion(env, buf, 0, len, (jbyte *)tmp);
    }

    struct usbdevfs_ctrltransfer ctrl;
    ctrl.bRequestType = (uint8_t)(reqType & 0xFF);
    ctrl.bRequest = (uint8_t)(req & 0xFF);
    ctrl.wValue = (uint16_t)(value & 0xFFFF);
    ctrl.wIndex = (uint16_t)(index & 0xFFFF);
    ctrl.wLength = (uint16_t)len;
    ctrl.timeout = (unsigned int)timeoutMs;
    ctrl.data = len > 0 ? tmp : NULL;

    int rc = ioctl(fd, USBDEVFS_CONTROL, &ctrl);
    if (rc < 0) {
        return -errno;
    }

    if (buf != NULL && rc > 0 && (reqType & 0x80) != 0) {
        int copy_len = rc < len ? rc : len;
        (*env)->SetByteArrayRegion(env, buf, 0, copy_len, (const jbyte *)tmp);
    }
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeStartStream(
    JNIEnv *env, jclass clazz,
    jint streamId, jint fd, jint vsIntf, jint altSetting, jint epAddr, jint maxPacketSize,
    jboolean isBulk, jint formatType, jint width, jint height,
    jobject outBuffer, jobject listener
) {
    (void)clazz;
    pthread_mutex_lock(&g_lock);
    if (g_ctx != NULL) {
        cleanup_ctx(env, g_ctx);
        g_ctx = NULL;
    }

    uint8_t *out_ptr = (uint8_t *)(*env)->GetDirectBufferAddress(env, outBuffer);
    jlong out_cap = (*env)->GetDirectBufferCapacity(env, outBuffer);
    if (out_ptr == NULL || out_cap <= 0) {
        pthread_mutex_unlock(&g_lock);
        return -EINVAL;
    }

    if (!isBulk) {
        struct usbdevfs_setinterface si;
        si.interface = (unsigned int)vsIntf;
        si.altsetting = (unsigned int)altSetting;
        if (ioctl(fd, USBDEVFS_SETINTERFACE, &si) < 0) {
            int err = -errno;
            pthread_mutex_unlock(&g_lock);
            return err;
        }
    }

    UvcStreamCtx *ctx = (UvcStreamCtx *)calloc(1, sizeof(UvcStreamCtx));
    if (!ctx) {
        pthread_mutex_unlock(&g_lock);
        return -ENOMEM;
    }

    pthread_mutex_init(&ctx->frame_mtx, NULL);
    pthread_cond_init(&ctx->frame_cond, NULL);
    ctx->sync_inited = 1;

    (*env)->GetJavaVM(env, &ctx->jvm);
    ctx->stream_id = (int)streamId;
    ctx->fd = fd;
    ctx->vs_intf = vsIntf;
    ctx->is_bulk = isBulk ? 1 : 0;
    ctx->format_type = formatType;
    ctx->width = width;
    ctx->height = height;
    ctx->out_ptr = out_ptr;
    ctx->out_cap = (size_t)out_cap;
    ctx->raw_cap = (size_t)width * (size_t)height * 3 + 65536;
    ctx->raw_frame = (uint8_t *)malloc(ctx->raw_cap);
    ctx->ready_frame = (uint8_t *)malloc(ctx->raw_cap);
    ctx->work_frame = (uint8_t *)malloc(ctx->raw_cap);
    if (!ctx->raw_frame || !ctx->ready_frame || !ctx->work_frame) {
        cleanup_ctx(env, ctx);
        pthread_mutex_unlock(&g_lock);
        return -ENOMEM;
    }

    jclass cls = (*env)->GetObjectClass(env, listener);
    ctx->mid_on_frame = (*env)->GetMethodID(env, cls, "onNativeFrame", "(III)V");
    ctx->mid_on_disconnected = (*env)->GetMethodID(env, cls, "onNativeDisconnected", "(I)V");
    ctx->listener_ref = (*env)->NewGlobalRef(env, listener);
    ctx->out_buf_ref = (*env)->NewGlobalRef(env, outBuffer);

    int pkt_size = maxPacketSize > 0 ? maxPacketSize : 1024;
    if (pkt_size > 3072) pkt_size = 3072;
    int pkts_per_urb = MAX_ISO_URB_BYTES / pkt_size;
    if (pkts_per_urb < 2) pkts_per_urb = 2;
    if (pkts_per_urb > 32) pkts_per_urb = 32;

    ctx->num_urbs = ctx->is_bulk ? NUM_BULK_URBS : NUM_ISO_URBS;
    int submitted_ok = 0;
    int last_err = -EIO;

    for (int i = 0; i < ctx->num_urbs; i++) {
        size_t urb_struct_sz = sizeof(struct usbdevfs_urb) +
            (ctx->is_bulk ? 0 : (size_t)pkts_per_urb * sizeof(struct usbdevfs_iso_packet_desc));
        size_t buf_sz = ctx->is_bulk ? MAX_BULK_URB_BYTES : (size_t)(pkts_per_urb * pkt_size);

        struct usbdevfs_urb *urb = (struct usbdevfs_urb *)calloc(1, urb_struct_sz);
        uint8_t *ubuf = (uint8_t *)calloc(1, buf_sz);
        ctx->urbs[i] = urb;
        ctx->urb_bufs[i] = ubuf;
        if (!urb || !ubuf) {
            cleanup_ctx(env, ctx);
            pthread_mutex_unlock(&g_lock);
            return -ENOMEM;
        }

        urb->type = ctx->is_bulk ? USBDEVFS_URB_TYPE_BULK : USBDEVFS_URB_TYPE_ISO;
        urb->endpoint = (unsigned char)(epAddr & 0xFF);
        urb->buffer = ubuf;
        urb->buffer_length = (int)buf_sz;
        urb->usercontext = (void *)(intptr_t)i;

        if (!ctx->is_bulk) {
            urb->flags = USBDEVFS_URB_ISO_ASAP;
            urb->number_of_packets = pkts_per_urb;
            for (int p = 0; p < pkts_per_urb; p++) {
                urb->iso_frame_desc[p].length = pkt_size;
            }
        }

        if (ioctl(fd, USBDEVFS_SUBMITURB, urb) == 0) {
            submitted_ok++;
        } else {
            last_err = -errno;
            if (submitted_ok == 0) break;
        }
    }

    if (submitted_ok == 0) {
        LOGE("Initial SUBMITURB failed: %d", last_err);
        cleanup_ctx(env, ctx);
        pthread_mutex_unlock(&g_lock);
        return last_err;
    }

    ctx->running = 1;
    if (pthread_create(&ctx->deliver_thread, NULL, uvc_deliver_thread, ctx) != 0) {
        cleanup_ctx(env, ctx);
        pthread_mutex_unlock(&g_lock);
        return -EAGAIN;
    }
    ctx->deliver_started = 1;

    if (pthread_create(&ctx->thread, NULL, uvc_stream_thread, ctx) != 0) {
        cleanup_ctx(env, ctx);
        pthread_mutex_unlock(&g_lock);
        return -EAGAIN;
    }
    ctx->thread_started = 1;
    g_ctx = ctx;
    pthread_mutex_unlock(&g_lock);
    LOGI("UVC stream #%d started: %dx%d fmt=%d alt=%d ep=0x%02X pkt=%d pkts/urb=%d urbs=%d",
         (int)streamId, width, height, formatType, altSetting, epAddr, pkt_size, pkts_per_urb, submitted_ok);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeStopStream(JNIEnv *env, jclass clazz) {
    (void)clazz;
    pthread_mutex_lock(&g_lock);
    if (g_ctx != NULL) {
        cleanup_ctx(env, g_ctx);
        g_ctx = NULL;
    }
    pthread_mutex_unlock(&g_lock);
}

JNIEXPORT void JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeSharpenBitmap(
    JNIEnv *env, jclass clazz, jobject bitmap, jint strength
) {
    (void)clazz;
    if (bitmap == NULL || strength <= 0) return;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    if (info.width < 8 || info.height < 8) return;

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == NULL) {
        return;
    }

    int gain = (int)strength;
    if (gain > 100) gain = 100;
    int k = (gain * 185) / 100;
    size_t stride = info.stride;
    size_t row_bytes = (size_t)info.width * 4;
    size_t need_cap = row_bytes * 2;

    pthread_mutex_lock(&g_sharpen_mtx);
    if (g_sharpen_cap < need_cap) {
        uint8_t *nb = (uint8_t *)realloc(g_sharpen_buf, need_cap);
        if (nb != NULL) {
            g_sharpen_buf = nb;
            g_sharpen_cap = need_cap;
        }
    }

    if (g_sharpen_buf != NULL && g_sharpen_cap >= need_cap) {
        uint8_t *base = (uint8_t *)pixels;
        uint8_t *prev = g_sharpen_buf;
        uint8_t *curr = g_sharpen_buf + row_bytes;

        memcpy(prev, base, row_bytes);
        int w_lim = (int)info.width - 1;
        int h_lim = (int)info.height - 1;

        for (int y = 1; y < h_lim; y++) {
            uint8_t *dst_row = base + (size_t)y * stride;
            const uint8_t *next_row = base + (size_t)(y + 1) * stride;
            memcpy(curr, dst_row, row_bytes);

            for (int x = 1; x < w_lim; x++) {
                int idx = x * 4;
                int c_r = curr[idx];
                int c_g = curr[idx + 1];
                int c_b = curr[idx + 2];

                int lap_g = (c_g << 2) - prev[idx + 1] - next_row[idx + 1] - curr[idx - 3] - curr[idx + 5];
                int abs_lap = lap_g < 0 ? -lap_g : lap_g;

                /* Ambang coring >= 28 agar bintik noise sensor CMOS lawas tidak ikut ditebalkan */
                if (abs_lap > 28) {
                    int boost = (lap_g * k) >> 8;
                    if (boost > 38) boost = 38;
                    if (boost < -38) boost = -38;
                    dst_row[idx]     = clamp_u8(c_r + boost);
                    dst_row[idx + 1] = clamp_u8(c_g + boost);
                    dst_row[idx + 2] = clamp_u8(c_b + boost);
                }
            }

            uint8_t *swap = prev;
            prev = curr;
            curr = swap;
        }
    }
    pthread_mutex_unlock(&g_sharpen_mtx);
    AndroidBitmap_unlockPixels(env, bitmap);
}

/* ============================================================================
 * 1. KALIBRASI WARNA OPTIK MATA (Anti-Merah Radial + Proteksi Perak + De-Haze)
 *    Menetralkan lens-shading merah bawaan sensor laptop (mis. ThinkPad Helix)
 *    tanpa membuat kaleng perak / timah putih berubah kebiruan (cyan).
 * ============================================================================ */
JNIEXPORT void JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeCalibrateOpticalBitmap(
    JNIEnv *env, jclass clazz, jobject bitmap,
    jint antiRedPercent, jint saturationPercent, jint dehazeLevel
) {
    (void)clazz;
    if (bitmap == NULL) return;
    int ar = (int)antiRedPercent;
    int sat = (int)saturationPercent;
    int dh = (int)dehazeLevel;
    if (ar < 0) ar = 0;
    if (ar > 100) ar = 100;
    if (sat < 0) sat = 0;
    if (sat > 220) sat = 220;
    if (dh < 0) dh = 0;
    if (dh > 40) dh = 40;

    if (ar == 0 && sat == 100 && dh == 0) return;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    int w = (int)info.width;
    int h = (int)info.height;
    if (w < 8 || h < 8 || w > 4096 || h > 4096) return;

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == NULL) {
        return;
    }

    uint16_t hl_lut[256];
    uint8_t dehaze_lut[256];
    int rcut_lut[257];
    int bcut_lut[257];
    int dx2_lut[4096];

    for (int v = 0; v < 256; v++) {
        if (v >= 246) {
            hl_lut[v] = 0;
        } else if (v <= 192) {
            hl_lut[v] = 256;
        } else {
            hl_lut[v] = (uint16_t)(((246 - v) * 256) / 54);
        }

        if (dh > 0) {
            if (v <= dh) {
                dehaze_lut[v] = 0;
            } else {
                int dv = ((v - dh) * 255) / (255 - dh);
                dehaze_lut[v] = clamp_u8(dv);
            }
        } else {
            dehaze_lut[v] = (uint8_t)v;
        }
    }

    for (int r2 = 0; r2 <= 256; r2++) {
        /* Tengah dipotong ~17% merah, tepi/sudut dipotong ~37% merah sesuai profil radial lens-shading */
        rcut_lut[r2] = ((44 + ((r2 * 52) >> 8)) * ar) / 100;
        bcut_lut[r2] = ((10 + ((r2 * 24) >> 8)) * ar) / 100;
    }

    int cx = w >> 1;
    int cy = h >> 1;
    int cxs = cx >> 3;
    int cys = cy >> 3;
    int max_r2_s = cxs * cxs + cys * cys;
    if (max_r2_s < 1) max_r2_s = 1;

    for (int x = 0; x < w; x++) {
        int dxs = (x - cx) >> 3;
        dx2_lut[x] = (dxs * dxs * 256) / max_r2_s;
    }

    int sat_256 = (sat * 256) / 100;
    int g_boost_base = (10 * ar * 256) / 100;
    uint8_t *base = (uint8_t *)pixels;
    size_t stride = info.stride;

    for (int y = 0; y < h; y++) {
        int dys = (y - cy) >> 3;
        int dy2_256 = (dys * dys * 256) / max_r2_s;
        uint8_t *row = base + (size_t)y * stride;

        for (int x = 0; x < w; x++) {
            int idx = x << 2;
            int r = row[idx];
            int g = row[idx + 1];
            int b = row[idx + 2];

            int mn = r < g ? r : g;
            if (b < mn) mn = b;
            int hl = (int)hl_lut[mn];

            int r2 = dx2_lut[x] + dy2_256;
            if (r2 > 256) r2 = 256;

            int rcut = (rcut_lut[r2] * hl) >> 8;
            int bcut = (bcut_lut[r2] * hl) >> 8;
            int gadd = (g_boost_base * hl) >> 16;

            int r1 = dehaze_lut[(r * (256 - rcut)) >> 8];
            int g_tmp = g + ((g * gadd) >> 8);
            if (g_tmp > 255) g_tmp = 255;
            int g1 = dehaze_lut[g_tmp];
            int b1 = dehaze_lut[(b * (256 - bcut)) >> 8];

            int luma = (54 * r1 + 183 * g1 + 19 * b1) >> 8;
            row[idx]     = clamp_u8(luma + (((r1 - luma) * sat_256) >> 8));
            row[idx + 1] = clamp_u8(luma + (((g1 - luma) * sat_256) >> 8));
            row[idx + 2] = clamp_u8(luma + (((b1 - luma) * sat_256) >> 8));
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);
}

/* ============================================================================
 * 2. MODE DETEKSI MBR (Thermal-Style Micro Phase-Change & First-Hotspot Lock)
 *    Mendeteksi perubahan mikro pencairan gondorukem (rosin) / penguapan tiner
 *    / didihan flux saat ditembak MBR, meredam goyangan global papan PCB,
 *    menampilkan peta panas Ironbow, dan mengunci koordinat titik awal pertama.
 * ============================================================================ */
#define MBR_GW 160
#define MBR_GH 120
#define MBR_CELLS (MBR_GW * MBR_GH)

static pthread_mutex_t g_mbr_mtx = PTHREAD_MUTEX_INITIALIZER;
static int g_mbr_pal_ready = 0;
static uint8_t g_iron_r[256];
static uint8_t g_iron_g[256];
static uint8_t g_iron_b[256];

static int g_mbr_inited = 0;
static int g_mbr_last_w = 0;
static int g_mbr_last_h = 0;
static int g_mbr_stable_frames = 0;
static int g_mbr_locked = 0;
static float g_mbr_lock_x = 0.5f;
static float g_mbr_lock_y = 0.5f;

static uint16_t g_mbr_base_luma[MBR_CELLS];
static uint16_t g_mbr_base_chroma[MBR_CELLS];
static uint16_t g_mbr_cur_luma[MBR_CELLS];
static uint16_t g_mbr_cur_chroma[MBR_CELLS];
static uint8_t g_mbr_diff[MBR_CELLS];
static uint8_t g_mbr_heat[MBR_CELLS];
static uint8_t g_mbr_smooth[MBR_CELLS];

static void init_ironbow_palette_locked(void) {
    if (g_mbr_pal_ready) return;
    for (int t = 0; t < 256; t++) {
        int r, g, b;
        if (t < 64) {
            r = t * 3;
            g = 0;
            b = 28 + (t << 1);
        } else if (t < 128) {
            int k = t - 64;
            r = 192 + (k * 63) / 63;
            g = (k * 56) / 63;
            b = 156 - (k * 146) / 63;
        } else if (t < 192) {
            int k = t - 128;
            r = 255;
            g = 56 + (k * 144) / 63;
            b = 0;
        } else {
            int k = t - 192;
            r = 255;
            g = 200 + (k * 55) / 63;
            b = (k * 240) / 63;
        }
        g_iron_r[t] = clamp_u8(r);
        g_iron_g[t] = clamp_u8(g);
        g_iron_b[t] = clamp_u8(b);
    }
    g_mbr_pal_ready = 1;
}

JNIEXPORT void JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeProcessMbrThermal(
    JNIEnv *env, jclass clazz, jobject bitmap,
    jboolean resetBaseline, jint sensitivityPercent, jfloatArray outInfo
) {
    (void)clazz;
    if (bitmap == NULL) return;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;
    int w = (int)info.width;
    int h = (int)info.height;
    if (w < 64 || h < 64 || w > 4096 || h > 4096) return;

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == NULL) {
        return;
    }

    int sens = (int)sensitivityPercent;
    if (sens < 10) sens = 10;
    if (sens > 100) sens = 100;

    uint8_t *base = (uint8_t *)pixels;
    size_t stride = info.stride;

    pthread_mutex_lock(&g_mbr_mtx);
    init_ironbow_palette_locked();

    /* Tahap 1: Sampling 4x4 titik per sel (hasil langsung skala 8.4 fixed-point 0..4080 tanpa pembagian) */
    for (int gy = 0; gy < MBR_GH; gy++) {
        int y0 = (gy * h) / MBR_GH;
        int y1 = ((gy + 1) * h) / MBR_GH;
        int dy = (y1 - y0) >> 2;
        if (dy < 1) dy = 1;

        for (int gx = 0; gx < MBR_GW; gx++) {
            int x0 = (gx * w) / MBR_GW;
            int x1 = ((gx + 1) * w) / MBR_GW;
            int dx = (x1 - x0) >> 2;
            if (dx < 1) dx = 1;

            int sum_l = 0;
            int sum_c = 0;
            for (int sy = 0; sy < 4; sy++) {
                int py = y0 + sy * dy;
                if (py >= h) py = h - 1;
                const uint8_t *row = base + (size_t)py * stride;
                for (int sx = 0; sx < 4; sx++) {
                    int px = x0 + sx * dx;
                    if (px >= w) px = w - 1;
                    int idx = px << 2;
                    int r = row[idx];
                    int g = row[idx + 1];
                    int b = row[idx + 2];
                    int l = (77 * r + 150 * g + 29 * b) >> 8;
                    int rg = r - g; if (rg < 0) rg = -rg;
                    int gb = g - b; if (gb < 0) gb = -gb;
                    int ch = rg + gb;
                    if (ch > 255) ch = 255;
                    sum_l += l;
                    sum_c += ch;
                }
            }
            int ci = gy * MBR_GW + gx;
            g_mbr_cur_luma[ci] = (uint16_t)sum_l;
            g_mbr_cur_chroma[ci] = (uint16_t)sum_c;
        }
    }

    if (!g_mbr_inited || resetBaseline || w != g_mbr_last_w || h != g_mbr_last_h) {
        memcpy(g_mbr_base_luma, g_mbr_cur_luma, sizeof(g_mbr_base_luma));
        memcpy(g_mbr_base_chroma, g_mbr_cur_chroma, sizeof(g_mbr_base_chroma));
        memset(g_mbr_heat, 0, sizeof(g_mbr_heat));
        memset(g_mbr_smooth, 0, sizeof(g_mbr_smooth));
        g_mbr_inited = 1;
        g_mbr_last_w = w;
        g_mbr_last_h = h;
        g_mbr_stable_frames = 0;
        g_mbr_locked = 0;
    } else {
        int moved_cells = 0;
        int sum_diff = 0;
        for (int i = 0; i < MBR_CELLS; i++) {
            int dl = (int)g_mbr_cur_luma[i] - (int)g_mbr_base_luma[i];
            if (dl < 0) dl = -dl;
            int dc = (int)g_mbr_cur_chroma[i] - (int)g_mbr_base_chroma[i];
            if (dc < 0) dc = -dc;
            int d = (dl + ((dc * 3) >> 2)) >> 4;
            if (d > 255) d = 255;
            g_mbr_diff[i] = (uint8_t)d;
            sum_diff += d;
            if (d > 14) moved_cells++;
        }

        int mean_diff = sum_diff / MBR_CELLS;

        /* Jika > 16% seluruh layar bergerak serentak = papan PCB digeser tangan / fokus berubah -> redam false alarm! */
        if (moved_cells > (MBR_CELLS / 6)) {
            for (int i = 0; i < MBR_CELLS; i++) {
                g_mbr_base_luma[i] = (uint16_t)(((int)g_mbr_base_luma[i] + (int)g_mbr_cur_luma[i]) >> 1);
                g_mbr_base_chroma[i] = (uint16_t)(((int)g_mbr_base_chroma[i] + (int)g_mbr_cur_chroma[i]) >> 1);
                g_mbr_heat[i] = (uint8_t)(((int)g_mbr_heat[i] * 130) >> 8);
            }
            g_mbr_stable_frames = 0;
        } else {
            g_mbr_stable_frames++;
            int thresh = 22 - (sens * 13) / 100;
            if (thresh < 7) thresh = 7;
            int neighbor_gate = mean_diff + ((thresh * 3) >> 2);
            int gain = 175 + sens * 2;

            for (int gy = 1; gy < MBR_GH - 1; gy++) {
                int row_off = gy * MBR_GW;
                for (int gx = 1; gx < MBR_GW - 1; gx++) {
                    int ci = row_off + gx;
                    int d = (int)g_mbr_diff[ci];
                    int excess = d - mean_diff - thresh;
                    int pulse = 0;

                    if (excess > 0) {
                        int nb_hits = 0;
                        if (g_mbr_diff[ci - 1] >= neighbor_gate) nb_hits++;
                        if (g_mbr_diff[ci + 1] >= neighbor_gate) nb_hits++;
                        if (g_mbr_diff[ci - MBR_GW] >= neighbor_gate) nb_hits++;
                        if (g_mbr_diff[ci + MBR_GW] >= neighbor_gate) nb_hits++;
                        if (g_mbr_diff[ci - MBR_GW - 1] >= neighbor_gate) nb_hits++;
                        if (g_mbr_diff[ci - MBR_GW + 1] >= neighbor_gate) nb_hits++;
                        if (g_mbr_diff[ci + MBR_GW - 1] >= neighbor_gate) nb_hits++;
                        if (g_mbr_diff[ci + MBR_GW + 1] >= neighbor_gate) nb_hits++;

                        if (nb_hits >= 1) {
                            pulse = (excess * gain) >> 5;
                            if (pulse > 255) pulse = 255;
                        }
                    }

                    int decayed = ((int)g_mbr_heat[ci] * 238) >> 8;
                    int nh = pulse > decayed ? pulse : decayed;
                    g_mbr_heat[ci] = (uint8_t)nh;

                    /* Adaptasi perlahan hanya pada sel tenang agar bercak gondorukem cair tetap terbaca jelas */
                    if (nh < 12) {
                        int bl = (int)g_mbr_base_luma[ci];
                        int cl = (int)g_mbr_cur_luma[ci];
                        if (cl > bl + 2) g_mbr_base_luma[ci] = (uint16_t)(bl + 2);
                        else if (cl < bl - 2) g_mbr_base_luma[ci] = (uint16_t)(bl - 2);

                        int bc = (int)g_mbr_base_chroma[ci];
                        int cc = (int)g_mbr_cur_chroma[ci];
                        if (cc > bc + 2) g_mbr_base_chroma[ci] = (uint16_t)(bc + 2);
                        else if (cc < bc - 2) g_mbr_base_chroma[ci] = (uint16_t)(bc - 2);
                    }
                }
            }
        }

        /* Tahap 2: Penghalusan spasial 3x3 & deteksi sentroid titik panas pertama */
        int peak_val = 0;
        int peak_gx = MBR_GW / 2;
        int peak_gy = MBR_GH / 2;
        int hot_cells = 0;

        memset(g_mbr_smooth, 0, MBR_GW);
        memset(g_mbr_smooth + (MBR_GH - 1) * MBR_GW, 0, MBR_GW);
        for (int gy = 1; gy < MBR_GH - 1; gy++) {
            int ro = gy * MBR_GW;
            g_mbr_smooth[ro] = 0;
            g_mbr_smooth[ro + MBR_GW - 1] = 0;
            for (int gx = 1; gx < MBR_GW - 1; gx++) {
                int ci = ro + gx;
                int s = ((int)g_mbr_heat[ci] << 2) +
                        (((int)g_mbr_heat[ci - 1] + (int)g_mbr_heat[ci + 1] +
                          (int)g_mbr_heat[ci - MBR_GW] + (int)g_mbr_heat[ci + MBR_GW]) << 1) +
                        (int)g_mbr_heat[ci - MBR_GW - 1] + (int)g_mbr_heat[ci - MBR_GW + 1] +
                        (int)g_mbr_heat[ci + MBR_GW - 1] + (int)g_mbr_heat[ci + MBR_GW + 1];
                int sv = s >> 4;
                g_mbr_smooth[ci] = (uint8_t)sv;
                if (sv >= 75) hot_cells++;
                if (sv > peak_val) {
                    peak_val = sv;
                    peak_gx = gx;
                    peak_gy = gy;
                }
            }
        }

        float live_x = ((float)peak_gx + 0.5f) / (float)MBR_GW;
        float live_y = ((float)peak_gy + 0.5f) / (float)MBR_GH;

        if (peak_val >= 85) {
            int x_min = peak_gx - 10; if (x_min < 1) x_min = 1;
            int x_max = peak_gx + 10; if (x_max > MBR_GW - 2) x_max = MBR_GW - 2;
            int y_min = peak_gy - 10; if (y_min < 1) y_min = 1;
            int y_max = peak_gy + 10; if (y_max > MBR_GH - 2) y_max = MBR_GH - 2;
            long w_sum = 0;
            long wx_sum = 0;
            long wy_sum = 0;
            int gate = (peak_val * 6) / 10;
            for (int gy = y_min; gy <= y_max; gy++) {
                for (int gx = x_min; gx <= x_max; gx++) {
                    int sv = (int)g_mbr_smooth[gy * MBR_GW + gx];
                    if (sv >= gate) {
                        w_sum += sv;
                        wx_sum += (long)sv * gx;
                        wy_sum += (long)sv * gy;
                    }
                }
            }
            if (w_sum > 0) {
                live_x = (((float)wx_sum / (float)w_sum) + 0.5f) / (float)MBR_GW;
                live_y = (((float)wy_sum / (float)w_sum) + 0.5f) / (float)MBR_GH;
            }

            if (!g_mbr_locked && g_mbr_stable_frames >= 6 &&
                peak_val >= 125 && hot_cells >= 2 && hot_cells <= (MBR_CELLS / 9)) {
                g_mbr_locked = 1;
                g_mbr_lock_x = live_x;
                g_mbr_lock_y = live_y;
            }
        }

        if (outInfo != NULL && (*env)->GetArrayLength(env, outInfo) >= 6) {
            jfloat res[6];
            res[0] = g_mbr_locked ? 1.0f : 0.0f;
            res[1] = g_mbr_lock_x;
            res[2] = g_mbr_lock_y;
            res[3] = (peak_val >= 85 && hot_cells <= (MBR_CELLS / 8)) ? 1.0f : 0.0f;
            res[4] = live_x;
            res[5] = live_y;
            (*env)->SetFloatArrayRegion(env, outInfo, 0, 6, res);
        }
    }

    if ((resetBaseline || g_mbr_stable_frames == 0) && outInfo != NULL && (*env)->GetArrayLength(env, outInfo) >= 6) {
        jfloat res[6];
        res[0] = g_mbr_locked ? 1.0f : 0.0f;
        res[1] = g_mbr_lock_x;
        res[2] = g_mbr_lock_y;
        res[3] = 0.0f;
        res[4] = 0.5f;
        res[5] = 0.5f;
        (*env)->SetFloatArrayRegion(env, outInfo, 0, 6, res);
    }

    /* Tahap 3: Render visual Thermal Ironbow berlatar biru gelap tajam di atas Bitmap */
    uint16_t gx0_lut[4096];
    uint16_t gx1_lut[4096];
    uint16_t fx_lut[4096];
    for (int x = 0; x < w; x++) {
        int pos256 = (x * (MBR_GW - 1) * 256) / (w > 1 ? (w - 1) : 1);
        int g0 = pos256 >> 8;
        int g1 = g0 + 1;
        if (g1 >= MBR_GW) g1 = MBR_GW - 1;
        gx0_lut[x] = (uint16_t)g0;
        gx1_lut[x] = (uint16_t)g1;
        fx_lut[x] = (uint16_t)(pos256 & 0xFF);
    }

    for (int y = 0; y < h; y++) {
        int ypos256 = (y * (MBR_GH - 1) * 256) / (h > 1 ? (h - 1) : 1);
        int gy0 = ypos256 >> 8;
        int gy1 = gy0 + 1;
        if (gy1 >= MBR_GH) gy1 = MBR_GH - 1;
        int fy = ypos256 & 0xFF;
        int ify = 256 - fy;

        const uint8_t *srow0 = g_mbr_smooth + gy0 * MBR_GW;
        const uint8_t *srow1 = g_mbr_smooth + gy1 * MBR_GW;
        uint8_t *row = base + (size_t)y * stride;

        for (int x = 0; x < w; x++) {
            int idx = x << 2;
            int r = row[idx];
            int g = row[idx + 1];
            int b = row[idx + 2];

            int luma = (77 * r + 150 * g + 29 * b) >> 8;
            /* Kontras tepi komponen PCB dalam visi thermal biru-gelap */
            int bg_r = (luma * 44) >> 8;
            int bg_g = (luma * 78) >> 8;
            int bg_b = 24 + ((luma * 148) >> 8);

            int g0 = gx0_lut[x];
            int g1 = gx1_lut[x];
            int fx = fx_lut[x];
            int ifx = 256 - fx;

            int top_h = (int)srow0[g0] * ifx + (int)srow0[g1] * fx;
            int bot_h = (int)srow1[g0] * ifx + (int)srow1[g1] * fx;
            int hv = (top_h * ify + bot_h * fy) >> 16;

            if (hv <= 14) {
                row[idx]     = (uint8_t)bg_r;
                row[idx + 1] = (uint8_t)bg_g;
                row[idx + 2] = (uint8_t)bg_b;
            } else {
                if (hv > 255) hv = 255;
                int alpha = (hv - 14) * 3;
                if (alpha > 245) alpha = 245;
                int ialpha = 256 - alpha;
                int tr = g_iron_r[hv];
                int tg = g_iron_g[hv];
                int tb = g_iron_b[hv];
                row[idx]     = clamp_u8((bg_r * ialpha + tr * alpha) >> 8);
                row[idx + 1] = clamp_u8((bg_g * ialpha + tg * alpha) >> 8);
                row[idx + 2] = clamp_u8((bg_b * ialpha + tb * alpha) >> 8);
            }
        }
    }

    pthread_mutex_unlock(&g_mbr_mtx);
    AndroidBitmap_unlockPixels(env, bitmap);
}

/* ============================================================================
 * 3. KONVERSI RGBA BITMAP -> BIDANG YUV_420_888 MEDIACODEC HARDWARE ENCODER
 *    Kompatibel penuh dengan seluruh layout I420 / NV12 / NV21 & padding sliceHeight
 *    pada MediaTek (Helio G80 SM-A325F), Qualcomm, Exynos, dan Unisoc (API 21..36).
 * ============================================================================ */
JNIEXPORT jint JNICALL
Java_com_mikroskopcam_app_UvcNative_nativeBitmapToYuv420Planes(
    JNIEnv *env, jclass clazz,
    jobject bitmap,
    jobject yBuf, jint yRowStride,
    jobject uBuf, jobject vBuf, jint uvRowStride, jint uvPixelStride,
    jint width, jint height, jboolean mirrorX
) {
    (void)clazz;
    if (bitmap == NULL || yBuf == NULL || uBuf == NULL || vBuf == NULL) return -1;
    if (width < 16 || height < 16) return -1;

    uint8_t *y_ptr = (uint8_t *)(*env)->GetDirectBufferAddress(env, yBuf);
    uint8_t *u_ptr = (uint8_t *)(*env)->GetDirectBufferAddress(env, uBuf);
    uint8_t *v_ptr = (uint8_t *)(*env)->GetDirectBufferAddress(env, vBuf);
    jlong y_cap = (*env)->GetDirectBufferCapacity(env, yBuf);
    jlong u_cap = (*env)->GetDirectBufferCapacity(env, uBuf);
    jlong v_cap = (*env)->GetDirectBufferCapacity(env, vBuf);
    if (!y_ptr || !u_ptr || !v_ptr || y_cap <= 0 || u_cap <= 0 || v_cap <= 0) return -2;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return -3;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return -4;

    void *pixels = NULL;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == NULL) {
        return -5;
    }

    int w = (int)width;
    int h = (int)height;
    if ((int)info.width < w) w = (int)info.width;
    if ((int)info.height < h) h = (int)info.height;
    w &= ~1;
    h &= ~1;

    const uint8_t *src_base = (const uint8_t *)pixels;
    size_t src_stride = info.stride;
    int mir = mirrorX ? 1 : 0;
    int ys = (int)yRowStride;
    int uvs = (int)uvRowStride;
    int uvp = (int)uvPixelStride;
    if (uvp < 1) uvp = 1;

    size_t max_y_off = 0;
    size_t max_u_off = 0;
    size_t max_v_off = 0;

    for (int y = 0; y < h; y += 2) {
        const uint8_t *srow0 = src_base + (size_t)y * src_stride;
        const uint8_t *srow1 = src_base + (size_t)(y + 1) * src_stride;
        size_t y_row0_off = (size_t)y * (size_t)ys;
        size_t y_row1_off = (size_t)(y + 1) * (size_t)ys;
        size_t uv_row_off = (size_t)(y >> 1) * (size_t)uvs;

        for (int x = 0; x < w; x += 2) {
            int sx0 = mir ? (w - 1 - x) : x;
            int sx1 = mir ? (w - 2 - x) : (x + 1);
            int i00 = sx0 << 2;
            int i01 = sx1 << 2;

            int r00 = srow0[i00], g00 = srow0[i00 + 1], b00 = srow0[i00 + 2];
            int r01 = srow0[i01], g01 = srow0[i01 + 1], b01 = srow0[i01 + 2];
            int r10 = srow1[i00], g10 = srow1[i00 + 1], b10 = srow1[i00 + 2];
            int r11 = srow1[i01], g11 = srow1[i01 + 1], b11 = srow1[i01 + 2];

            int y00 = ((66 * r00 + 129 * g00 + 25 * b00 + 128) >> 8) + 16;
            int y01 = ((66 * r01 + 129 * g01 + 25 * b01 + 128) >> 8) + 16;
            int y10 = ((66 * r10 + 129 * g10 + 25 * b10 + 128) >> 8) + 16;
            int y11 = ((66 * r11 + 129 * g11 + 25 * b11 + 128) >> 8) + 16;

            if (y_row0_off + (size_t)(x + 1) < (size_t)y_cap) {
                y_ptr[y_row0_off + (size_t)x]     = clamp_u8(y00);
                y_ptr[y_row0_off + (size_t)x + 1] = clamp_u8(y01);
            }
            if (y_row1_off + (size_t)(x + 1) < (size_t)y_cap) {
                y_ptr[y_row1_off + (size_t)x]     = clamp_u8(y10);
                y_ptr[y_row1_off + (size_t)x + 1] = clamp_u8(y11);
                max_y_off = y_row1_off + (size_t)x + 2;
            }

            int ra = (r00 + r01 + r10 + r11 + 2) >> 2;
            int ga = (g00 + g01 + g10 + g11 + 2) >> 2;
            int ba = (b00 + b01 + b10 + b11 + 2) >> 2;

            int u_val = ((-38 * ra - 74 * ga + 112 * ba + 128) >> 8) + 128;
            int v_val = ((112 * ra - 94 * ga - 18 * ba + 128) >> 8) + 128;

            size_t uv_off = uv_row_off + (size_t)(x >> 1) * (size_t)uvp;
            if (uv_off < (size_t)u_cap) {
                u_ptr[uv_off] = clamp_u8(u_val);
                if (uv_off + 1 > max_u_off) max_u_off = uv_off + 1;
            }
            if (uv_off < (size_t)v_cap) {
                v_ptr[uv_off] = clamp_u8(v_val);
                if (uv_off + 1 > max_v_off) max_v_off = uv_off + 1;
            }
        }
    }

    AndroidBitmap_unlockPixels(env, bitmap);

    uintptr_t base_addr = (uintptr_t)y_ptr;
    uintptr_t end_y = (uintptr_t)(y_ptr + max_y_off);
    uintptr_t end_u = (uintptr_t)(u_ptr + max_u_off);
    uintptr_t end_v = (uintptr_t)(v_ptr + max_v_off);
    uintptr_t max_end = end_y;
    if (end_u > max_end) max_end = end_u;
    if (end_v > max_end) max_end = end_v;

    jint std_bytes = (jint)((w * h * 3) / 2);
    if (max_end > base_addr && (max_end - base_addr) <= (uintptr_t)(w * h * 4)) {
        jint span = (jint)(max_end - base_addr);
        return span >= std_bytes ? span : std_bytes;
    }
    return std_bytes;
}

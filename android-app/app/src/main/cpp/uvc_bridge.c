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

/* 24 URBs x 32 microframes (98KB) = 96ms kernel DMA cushion agar YUY2 HD bebas drop paket di Android OTG */
#define NUM_ISO_URBS 24
#define NUM_BULK_URBS 8
#define MAX_URBS 24
#define MAX_ISO_URB_BYTES 98304
#define MAX_BULK_URB_BYTES 32768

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
    size_t expected = (size_t)width * (size_t)height * 2;
    if (src_len < expected || width < 2 || height < 1) return;

    int pairs_per_row = width / 2;
    for (int row = 0; row < height; row++) {
        const uint8_t *s = src + (size_t)row * (size_t)width * 2;
        uint8_t *d = dst + (size_t)row * (size_t)width * 4;

        for (int p = 0; p < pairs_per_row; p++) {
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
            if (p + 1 < pairs_per_row) {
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
    size_t tail_scan = jpg_len > 64 ? 64 : jpg_len - 2;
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

/* Handoff hanya frame 100% utuh dan presisi ukuran byte-nya */
static void stage_completed_frame(UvcStreamCtx *ctx, size_t frame_len) {
    if (!ctx->running || frame_len == 0) return;

    if (ctx->format_type != FMT_MJPEG) {
        size_t expected = (ctx->format_type == FMT_NV12)
            ? ((size_t)ctx->width * (size_t)ctx->height * 3) / 2
            : ((size_t)ctx->width * (size_t)ctx->height * 2);
        /* WAJIB sama persis (== expected) agar penggabungan 2 frame cacat (pink/hijau) mustahil lolos! */
        if (frame_len != expected) return;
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
            if (ctx->format_type == FMT_MJPEG || *frame_len == max_expected) {
                stage_completed_frame(ctx, *frame_len);
            }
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
            /* Overflow melebihi ukuran 1 frame (EOF sebelumnya hilang) -> tolak agar tidak belang! */
            *frame_state = 1;
        } else if (*frame_len + (size_t)payload_len <= ctx->raw_cap) {
            memcpy(ctx->raw_frame + *frame_len, pkt + hdr_len, (size_t)payload_len);
            *frame_len += (size_t)payload_len;
        } else {
            *frame_state = 1;
        }
    }

    /* Jika frame uncompressed sudah genap 100% ukuran byte-nya, segera kirim ke render */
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
            if (ctx->format_type == FMT_MJPEG || *frame_len == max_expected) {
                stage_completed_frame(ctx, *frame_len);
            }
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
            if (errno == ENODEV || errno == ESHUTDOWN || errno == EBADF || err_streak > 80) {
                disconnected = 1;
                break;
            }
            usleep(1200);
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
                if (status != 0) {
                    /* Tangkap SEMUA microframe error termasuk saat act_len == 0 agar Y/U/V tidak pernah geser! */
                    if (frame_len > 0 && frame_state == 0) {
                        frame_state = 1;
                    }
                } else if (act_len > 0) {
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
    if (pkts_per_urb < 8) pkts_per_urb = 8;
    if (pkts_per_urb > 64) pkts_per_urb = 64;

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

                if (abs_lap > 18) {
                    int boost = (lap_g * k) >> 8;
                    if (boost > 52) boost = 52;
                    if (boost < -52) boost = -52;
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

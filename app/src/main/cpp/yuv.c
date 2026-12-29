// Frame conversion for the virtual camera feed.
//
// Three entry points, all plain C over generic buffer layouts:
//   nativeImageToI420  YUV_420_888 -> compact I420 at source size
//   nativePushI420     I420 -> device frame, rotated + letterboxed
//   nativePushRgba     RGBA_8888 -> device frame, rotated + letterboxed
//
// Rotation, mirror and aspect-preserving letterboxing happen in one pass, so no
// consumer ever sees a sideways, stretched or uninitialised frame.

#include <jni.h>
#include <stdint.h>
#include <string.h>

static inline uint8_t clamp8(int v) {
    return (uint8_t) (v < 0 ? 0 : (v > 255 ? 255 : v));
}

static inline int clampi(int v, int lo, int hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static inline float lerp(float a, float b, float t) { return a + (b - a) * t; }

/* --- source --------------------------------------------------------------- */

typedef struct {
    const uint8_t *y;
    const uint8_t *u;
    const uint8_t *v;
    int w, h;
    int yRow, yPix, uRow, uPix, vRow, vPix;
} Src;

static inline float src_y(const Src *s, float x, float y) {
    x = x < 0.f ? 0.f : (x > s->w - 1.f ? s->w - 1.f : x);
    y = y < 0.f ? 0.f : (y > s->h - 1.f ? s->h - 1.f : y);
    int x0 = (int) x, y0 = (int) y;
    int x1 = clampi(x0 + 1, 0, s->w - 1), y1 = clampi(y0 + 1, 0, s->h - 1);
    float tx = x - (float) x0, ty = y - (float) y0;
    const uint8_t *r0 = s->y + (size_t) y0 * s->yRow;
    const uint8_t *r1 = s->y + (size_t) y1 * s->yRow;
    float a = r0[(size_t) x0 * s->yPix], b = r0[(size_t) x1 * s->yPix];
    float c = r1[(size_t) x0 * s->yPix], d = r1[(size_t) x1 * s->yPix];
    return lerp(lerp(a, b, tx), lerp(c, d, tx), ty);
}

/* Chroma may be tightly packed (I420) or fully planar (YUV_420_888). */
static inline float sample_chroma(const uint8_t *base, int rowStride, int pixelStride,
                                  int cw, int ch, float x, float y) {
    x = x < 0.f ? 0.f : (x > cw - 1.f ? cw - 1.f : x);
    y = y < 0.f ? 0.f : (y > ch - 1.f ? ch - 1.f : y);
    int x0 = (int) x, y0 = (int) y;
    int x1 = clampi(x0 + 1, 0, cw - 1), y1 = clampi(y0 + 1, 0, ch - 1);
    float tx = x - (float) x0, ty = y - (float) y0;
    const uint8_t *r0 = base + (size_t) y0 * rowStride;
    const uint8_t *r1 = base + (size_t) y1 * rowStride;
    float a = r0[(size_t) x0 * pixelStride], b = r0[(size_t) x1 * pixelStride];
    float c = r1[(size_t) x0 * pixelStride], d = r1[(size_t) x1 * pixelStride];
    return lerp(lerp(a, b, tx), lerp(c, d, tx), ty);
}

static inline float src_u(const Src *s, float x, float y) {
    return sample_chroma(s->u, s->uRow, s->uPix, s->w / 2, s->h / 2, x * 0.5f, y * 0.5f);
}

static inline float src_v(const Src *s, float x, float y) {
    return sample_chroma(s->v, s->vRow, s->vPix, s->w / 2, s->h / 2, x * 0.5f, y * 0.5f);
}

/* --- destination geometry ------------------------------------------------- */

typedef struct {
    int dstW, dstH;
    uint8_t *out;
    int rotW, rotH;
    float ox, oy;
    float ax, ay;   /* destination pixels per source pixel, per axis */
    float scale;    /* uniform scale, kept for callers that still want it */
    int rot, mirror;
} Geom;

/*
 * scaleMode: 0 = fit (letterbox, whole frame visible)
 *            1 = fill (cover, crop the overflow)
 *            2 = stretch (ignore aspect ratio)
 * zoom: percent, 100 = no zoom. panX/panY: -100..100 across the slack.
 */
static void geom_init(Geom *g, int srcW, int srcH, int dstW, int dstH,
                      int rot, int mirror, int zoom, int panX, int panY,
                      int scaleMode) {
    g->dstW = dstW; g->dstH = dstH;
    g->rot = ((rot % 360) + 360) % 360;
    g->mirror = mirror != 0;
    if (g->rot == 90 || g->rot == 270) { g->rotW = srcH; g->rotH = srcW; }
    else { g->rotW = srcW; g->rotH = srcH; }

    float sx = (float) dstW / (float) g->rotW;
    float sy = (float) dstH / (float) g->rotH;

    if (scaleMode == 2) {
        // Stretch: independent axes. No slack, so no letterbox and no pan.
        g->ax = sx; g->ay = sy;
        g->ox = 0.f; g->oy = 0.f;
        g->scale = sx;
        return;
    }

    float s = (scaleMode == 1) ? (sx > sy ? sx : sy) : (sx < sy ? sx : sy);
    if (zoom > 0) s *= (float) zoom / 100.f;

    g->ax = s; g->ay = s;
    g->scale = s;

    // Slack in destination pixels. Negative when filling; pan still applies so a
    // user can choose which part gets cropped.
    float slackX = (float) dstW - (float) g->rotW * s;
    float slackY = (float) dstH - (float) g->rotH * s;
    g->ox = slackX * 0.5f + slackX * 0.5f * ((float) panX / 100.f);
    g->oy = slackY * 0.5f + slackY * 0.5f * ((float) panY / 100.f);
}

/* Destination pixel -> source coords. 0 means "inside the letterbox bar". */
static int geom_map(const Geom *g, int dx, int dy, int srcW, int srcH,
                    float *sx, float *sy) {
    float rx = ((float) dx + 0.5f - g->ox) / g->ax;
    float ry = ((float) dy + 0.5f - g->oy) / g->ay;
    if (rx < 0.f || ry < 0.f || rx >= g->rotW || ry >= g->rotH) return 0;
    if (g->mirror) rx = (float) g->rotW - 1.f - rx;

    switch (g->rot) {
        case 90:  *sx = ry;                        *sy = (float) (srcH - 1) - rx; break;
        case 180: *sx = (float) (srcW - 1) - rx;   *sy = (float) (srcH - 1) - ry; break;
        case 270: *sx = (float) (srcW - 1) - ry;   *sy = rx; break;
        default:  *sx = rx;                        *sy = ry; break;
    }
    return 1;
}

static inline void store(const Geom *g, int x, int y, float Y, float U, float V) {
    size_t luma = (size_t) g->dstW * g->dstH;
    g->out[(size_t) y * g->dstW + x] = clamp8((int) (Y + 0.5f));
    // Only the top-left sample of each 2x2 block writes chroma; the other three
    // land on the same position, so averaging costs 4x for no visible gain.
    if ((x | y) & 1) return;
    size_t ci = (size_t) (y >> 1) * (g->dstW / 2) + (size_t) (x >> 1);
    g->out[luma + ci] = clamp8((int) (U + 0.5f));
    g->out[luma + luma / 4 + ci] = clamp8((int) (V + 0.5f));
}

/* --- JNI ------------------------------------------------------------------ */

JNIEXPORT jint JNICALL
Java_com_vcampro_feed_Yuv_nativeImageToI420(JNIEnv *env, jclass cls,
                                            jobject yBuf, jint yRow, jint yPix,
                                            jobject uBuf, jint uRow, jint uPix,
                                            jobject vBuf, jint vRow, jint vPix,
                                            jint w, jint h, jobject dstBuf, jint dstCap) {
    const uint8_t *y = (const uint8_t *) (*env)->GetDirectBufferAddress(env, yBuf);
    const uint8_t *u = (const uint8_t *) (*env)->GetDirectBufferAddress(env, uBuf);
    const uint8_t *v = (const uint8_t *) (*env)->GetDirectBufferAddress(env, vBuf);
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstBuf);
    if (!y || !u || !v || !dst) return -1;
    if (w <= 0 || h <= 0) return -6;
    if (dstCap < w * h * 3 / 2) return -2;

    int cw = w / 2, ch = h / 2;
    uint8_t *dy = dst;
    uint8_t *du = dst + (size_t) w * h;
    uint8_t *dv = du + (size_t) cw * ch;

    for (int j = 0; j < h; j++) {
        const uint8_t *row = y + (size_t) j * yRow;
        uint8_t *o = dy + (size_t) j * w;
        for (int i = 0; i < w; i++) o[i] = row[(size_t) i * yPix];
    }
    // pixelStride 2 means interleaved UV; step accordingly.
    int step = uPix >= 2 ? 2 : 1;
    for (int j = 0; j < ch; j++) {
        const uint8_t *ru = u + (size_t) j * uRow;
        const uint8_t *rv = v + (size_t) j * vRow;
        uint8_t *ou = du + (size_t) j * cw;
        uint8_t *ov = dv + (size_t) j * cw;
        for (int i = 0; i < cw; i++) {
            ou[i] = ru[(size_t) i * step];
            ov[i] = rv[(size_t) i * step];
        }
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_vcampro_feed_Yuv_nativePushI420(JNIEnv *env, jclass cls,
                                         jobject srcBuf, jint srcCap,
                                         jint srcW, jint srcH,
                                         jint dstW, jint dstH,
                                         jint rot, jboolean mirror,
                                         jint zoom, jint panX, jint panY,
                                         jint scaleMode,
                                         jobject dstBuf, jint dstCap) {
    uint8_t *src = (uint8_t *) (*env)->GetDirectBufferAddress(env, srcBuf);
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstBuf);
    if (!src || !dst) return -1;
    if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return -6;
    if (srcCap < srcW * srcH * 3 / 2) return -2;
    if (dstCap < dstW * dstH * 3 / 2) return -3;

    Geom g;
    geom_init(&g, srcW, srcH, dstW, dstH, rot, mirror, zoom, panX, panY, scaleMode);

    // Fast path: same size, no rotate, no mirror, no zoom, no pan — one memcpy
    // instead of a full bilinear resample at 30 fps.
    if (!g.mirror && g.rot == 0 && srcW == dstW && srcH == dstH &&
        zoom <= 100 && panX == 0 && panY == 0 && scaleMode != 2) {
        size_t ySize = (size_t) srcW * srcH;
        memcpy(dst, src, ySize + ySize / 2);
        return 0;
    }

    int cw = srcW / 2, ch = srcH / 2;
    Src s = {
        .y = src,
        .u = src + (size_t) srcW * srcH,
        .v = src + (size_t) srcW * srcH + (size_t) cw * ch,
        .w = srcW, .h = srcH,
        .yRow = srcW, .yPix = 1, .uRow = cw, .uPix = 1, .vRow = cw, .vPix = 1
    };

    for (int dy = 0; dy < dstH; dy++) {
        for (int dx = 0; dx < dstW; dx++) {
            float sx, sy;
            if (!geom_map(&g, dx, dy, srcW, srcH, &sx, &sy)) {
                store(&g, dx, dy, 16.f, 128.f, 128.f);
                continue;
            }
            store(&g, dx, dy, src_y(&s, sx, sy), src_u(&s, sx, sy), src_v(&s, sx, sy));
        }
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_vcampro_feed_Yuv_nativePushRgba(JNIEnv *env, jclass cls,
                                         jobject srcBuf, jint srcCap,
                                         jint rowStride, jint pixelStride,
                                         jint srcW, jint srcH,
                                         jint dstW, jint dstH,
                                         jint rot, jboolean mirror,
                                         jobject dstBuf, jint dstCap) {
    uint8_t *src = (uint8_t *) (*env)->GetDirectBufferAddress(env, srcBuf);
    uint8_t *dst = (uint8_t *) (*env)->GetDirectBufferAddress(env, dstBuf);
    if (!src || !dst) return -1;
    if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return -6;
    // The whole padded plane is read, so the capacity check must cover it.
    if (srcCap < (jint) ((size_t) rowStride * (size_t) srcH)) return -5;
    if (dstCap < dstW * dstH * 3 / 2) return -3;

    Geom g;
    geom_init(&g, srcW, srcH, dstW, dstH, rot, mirror, 100, 0, 0, 0);

    for (int dy = 0; dy < dstH; dy++) {
        for (int dx = 0; dx < dstW; dx++) {
            float sx, sy;
            if (!geom_map(&g, dx, dy, srcW, srcH, &sx, &sy)) {
                store(&g, dx, dy, 16.f, 128.f, 128.f);
                continue;
            }
            int x0 = clampi((int) sx, 0, srcW - 1);
            int y0 = clampi((int) sy, 0, srcH - 1);
            const uint8_t *p = src + (size_t) y0 * rowStride + (size_t) x0 * pixelStride;
            int r = p[0], gg = p[1], b = p[2];
            float Y = ((66 * r + 129 * gg + 25 * b + 128) >> 8) + 16;
            float U = ((-38 * r - 74 * gg + 112 * b + 128) >> 8) + 128;
            float V = ((112 * r - 94 * gg - 18 * b + 128) >> 8) + 128;
            store(&g, dx, dy, Y, U, V);
        }
    }
    return 0;
}

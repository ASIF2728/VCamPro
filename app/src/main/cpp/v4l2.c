// V4L2 output helper for v4l2loopback.
//
// Plain generic V4L2 ioctls — no vendor camera HAL and no chipset-specific code,
// which is what lets one build serve every rooted phone.

#include <jni.h>
#include <android/log.h>
#include <fcntl.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>
#include <errno.h>
#include <sys/ioctl.h>
#include <linux/videodev2.h>

#define TAG "VCamV4l2"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

/*
 * Opens and configures the loopback device.
 *
 * Returns a fd, or a negative error code. `outDims` (length 2) receives the size
 * the DRIVER actually accepted — writing frames at the requested size when the
 * driver picked another one is what produces stretched or torn output.
 */
JNIEXPORT jint JNICALL
Java_com_vcampro_feed_V4l2Sink_nativeOpen(JNIEnv *env, jobject thiz,
                                         jstring path, jint width, jint height,
                                         jintArray outDims) {
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!p) return -1;

    int fd = open(p, O_RDWR);
    if (fd < 0) {
        LOGW("open %s failed: %s", p, strerror(errno));
        (*env)->ReleaseStringUTFChars(env, path, p);
        return -1;
    }
    (*env)->ReleaseStringUTFChars(env, path, p);

    struct v4l2_capability cap;
    memset(&cap, 0, sizeof(cap));
    if (ioctl(fd, VIDIOC_QUERYCAP, &cap) < 0) {
        LOGW("VIDIOC_QUERYCAP failed: %s", strerror(errno));
        close(fd);
        return -2;
    }
    LOGI("device: %s / %s", (char *) cap.driver, (char *) cap.card);

    // Chroma subsampling needs even dimensions.
    width &= ~1;
    height &= ~1;

    struct v4l2_format fmt;
    memset(&fmt, 0, sizeof(fmt));
    fmt.type = V4L2_BUF_TYPE_VIDEO_OUTPUT;
    fmt.fmt.pix.width = (unsigned int) width;
    fmt.fmt.pix.height = (unsigned int) height;
    fmt.fmt.pix.pixelformat = V4L2_PIX_FMT_YUV420;
    fmt.fmt.pix.field = V4L2_FIELD_NONE;
    fmt.fmt.pix.bytesperline = (unsigned int) width;
    fmt.fmt.pix.sizeimage = (unsigned int) (width * height * 3 / 2);
    // BT.601 limited range — what every camera preview expects. Wrong settings
    // here are what make a feed look washed out.
    fmt.fmt.pix.colorspace = V4L2_COLORSPACE_SRGB;
    fmt.fmt.pix.ycbcr_enc = V4L2_YCBCR_ENC_601;
    fmt.fmt.pix.quantization = V4L2_QUANTIZATION_LIM_RANGE;

    if (ioctl(fd, VIDIOC_S_FMT, &fmt) < 0) {
        LOGW("VIDIOC_S_FMT failed: %s", strerror(errno));
        close(fd);
        return -3;
    }
    if (fmt.fmt.pix.pixelformat != V4L2_PIX_FMT_YUV420) {
        LOGW("pixel format rejected (driver chose 0x%08x)", fmt.fmt.pix.pixelformat);
        close(fd);
        return -4;
    }

    if (outDims != NULL) {
        jint dims[2] = { (jint) fmt.fmt.pix.width, (jint) fmt.fmt.pix.height };
        (*env)->SetIntArrayRegion(env, outDims, 0, 2, dims);
    }
    LOGI("format set: %ux%u", fmt.fmt.pix.width, fmt.fmt.pix.height);
    return fd;
}

/* Writes one full frame from a direct ByteBuffer — no copy into the JVM heap. */
JNIEXPORT jint JNICALL
Java_com_vcampro_feed_V4l2Sink_nativeWrite(JNIEnv *env, jobject thiz,
                                          jint fd, jobject frame) {
    if (fd < 0 || frame == NULL) return -1;
    const uint8_t *base = (const uint8_t *) (*env)->GetDirectBufferAddress(env, frame);
    jlong cap = (*env)->GetDirectBufferCapacity(env, frame);
    if (!base || cap <= 0) return -1;

    size_t len = (size_t) cap;
    size_t written = 0;
    while (written < len) {
        ssize_t n = write(fd, base + written, len - written);
        if (n < 0) {
            if (errno == EINTR) continue;
            // A full queue is not a failure: drop this frame rather than block
            // the feed thread and stall every consumer.
            break;
        }
        written += (size_t) n;
    }
    return (jint) written;
}

JNIEXPORT void JNICALL
Java_com_vcampro_feed_V4l2Sink_nativeClose(JNIEnv *env, jobject thiz, jint fd) {
    if (fd >= 0) close(fd);
}

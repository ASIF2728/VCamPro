# VCam Pro

রুটেড ফোনের জন্য ভার্চুয়াল ক্যামেরা। Android 10 (API 29) – Android 16 (API 36)।

## কেন চিপসেট-নিরপেক্ষ

কোনো vendor camera HAL (Qualcomm camx / MediaTek / Exynos) স্পর্শ করা হয় না।
Android-এর নিজের external camera provider একটি সাধারণ V4L2 device
(`/dev/video42`) থেকে ক্যামেরা হিসেবে পড়ে:

```
ভিডিও / ছবি / স্ক্রিন ─> MediaCodec / ImageReader ─> rotate + mirror + letterbox
                                                        │
                                                        ▼
                                              v4l2loopback (/dev/video42)
                                                        │
                                                        ▼
                                          CameraService → Camera2 / Camera1
                                                        │
                                                        ▼
                                              সব অ্যাপ
```

`v4l2loopback` একটি কার্নেল মডিউল — চিপ নয়, **কার্নেল** অনুযায়ী বিল্ড হয়।

## ফিচার

- ভিডিও ফাইল ফিড (লুপ, MediaCodec স্ট্রাইড-সচেতন ডিকোড)
- ছবি ফিড
- স্ক্রিন ক্যাপচার ফিড (MediaProjection)
- **জুম ১০০–৪০০%**, **প্যান** (উপর/নিচ/বাম/ডান), **রেশিও** Fit / Fill / Stretch
- মিরর, ঘোরানো (0/90/180/270), **Pause**
- **প্লেলিস্ট**: Prev / Next / Delete current
- **লাইভ প্রিভিউ** — ফিডে কী যাচ্ছে সেটাই স্ক্রিনে দেখা যায়
- ফ্লোটিং প্যানেল: সব কন্ট্রোল + কলাপ্স (কলাপ্স করলেও খোলার বাটন থাকে)
- নিরপেক্ষ ফ্রেম আগে, সোর্স আটকালে শেষ ভালো ফ্রেম
- `<` ডিভাইস স্টেটাস লাইভ দেখায় (মডিউল আছে? খুলছে?)

## বিল্ড

GitHub Actions নিজেই বিল্ড করে (JDK + NDK ওখানে আছে):

```
.github/workflows/build.yml   →  Actions → VCam Pro APK → Artifacts
```

ট্যাগ দিলে APK সরাসরি Release-এ যায়:

```
git tag v1.0 && git push origin v1.0
```

## ম্যাজিস্ক মডিউল

1. `magisk/` ফোল্ডারে এই ফোনের কার্নেলের জন্য বানানো `v4l2loopback.ko` রাখুন
   (`uname -r` মিলতে হবে, নইলে `insmod` ব্যর্থ হবে)।
2. ফোল্ডারটি zip করে Magisk অ্যাপ → Modules → Install।
3. রিবুট। তারপর অ্যাপে `<` স্টেটাস লাইনে `✓ /dev/video42 ready` দেখতে হবে।

`v4l2loopback.ko` না থাকলে অ্যাপ চলবে কিন্তু ফিড কিছু করবে না — এটা কোডের
সীমা নয়, কার্নেল মডিউলের শর্ত।

## যাচাই

```bash
adb shell ls -l /dev/video42
adb shell dumpsys media.camera | grep -i vcam
adb logcat -s VCamFeed VCamV4l2
```

## সীমাবদ্ধতা

- ভার্চুয়ালটি **আলাদা ক্যামেরা** হিসেবে আসে — সিস্টেম ক্যামেরা অ্যাপে আসল
  ক্যামেরা "বদলে" যায় না; অ্যাপে ক্যামেরা বাছার সুযোগ থাকতে হবে।
- Android 12+ এর ক্যামেরা ইন্ডিকেটর OS-এর আচরণ, ফাঁকি দেওয়া হয় না।
- KYC/ব্যাংকিং ভেরিফিকেশনে ব্যবহার প্রতারণা — করবেন না।

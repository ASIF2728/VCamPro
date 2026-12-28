#!/system/bin/sh
# One-time setup: create the GitHub repo and push VCam Pro.
# Usage:  sh setup.sh
set -e
cd "$(dirname "$0")"

git init -b main
git add -A
git commit -m "VCam Pro: root virtual camera (video/image/screen feed via v4l2loopback)

- Native I420 conversion with rotation, mirror and letterboxing
- V4L2 sink writing to /dev/video42 (no vendor camera HAL, chipset-agnostic)
- MediaCodec video, still image and MediaProjection screen sources
- Floating control panel plus a setup screen with live device status
- Magisk module creating the loopback device, with SELinux rules
- CI builds debug + release APKs, attaches them to tagged releases

Co-Authored-By: Claude <noreply@anthropic.com>"

# Create the repo on GitHub and push in one step.
gh repo create VCamPro --public --source=. --remote=origin --push

echo ""
echo "Done."
echo "Builds:  https://github.com/ASIF2728/VCamPro/actions"
echo "APK:     Actions -> 'Build VCam Pro APK' -> Artifacts -> VCamPro-apk"
echo ""
echo "For a GitHub Release with the APK attached:"
echo "  git tag v1.0 && git push origin v1.0"

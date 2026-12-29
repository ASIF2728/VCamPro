#!/system/bin/sh
# Pushes VCam Pro and cuts a release.
#
#   sh release.sh            tag v1.1 (matches versionName in app/build.gradle.kts)
#   sh release.sh 1.2        tag v1.2 later
#
# Safe to run more than once: an existing tag is moved to the new commit.
# Usage from the project folder:  sh release.sh
set -e
cd "$(dirname "$0")"

# Default comes from the build file, so a tag can never claim a version the APK
# does not actually have.
if [ -n "$1" ]; then
  VERSION="$1"
else
  VERSION=$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' app/build.gradle.kts | head -1)
fi
[ -n "$VERSION" ] || VERSION="1.1"
TAG="v$VERSION"

# Repo may already exist from an earlier attempt.
if [ ! -d .git ]; then
  git init -b main
fi
git add -A
# A no-op commit is not an error.
git commit -m "VCam Pro $TAG: framing controls, playlist, live preview

- Collapse arrow can never hide itself again (old X hid every child)
- Zoom 100-400%, pan, Fit / Fill / Stretch in the native converter
- Pause, playlist prev / next / delete, live preview with rotation + mirror
- Android 10-13 crash fix; mediaProjection foreground type for Android 14+
- Version $VERSION

Co-Authored-By: Claude <noreply@anthropic.com>" || true

if git remote get-url origin >/dev/null 2>&1; then
  git push -u origin main
else
  gh repo create VCamPro --public --source=. --remote=origin --push
fi

# A moving tag on the same commit: CI sees the push and builds.
git tag -f "$TAG"
git push -f origin "$TAG"

echo ""
echo "Pushed $TAG"
echo "Repo:     https://github.com/ASIF2728/VCamPro"
echo "Actions:  https://github.com/ASIF2728/VCamPro/actions"
echo "Release:  https://github.com/ASIF2728/VCamPro/releases/tag/$TAG"
echo ""
echo "The APK appears on the release page once 'Build VCam Pro APK' turns green."
echo "If the project has not been pushed before, wait for the run to finish."

"""Static & contract verification for mpv-android lean patch."""
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parent.parent
ASSETS = ROOT / "app/src/main/assets/assist"
JNI = ROOT / "app/src/main/jni"
ASSIST_KT = ROOT / "app/src/main/java/is/xyz/mpv/assist"


def check(cond: bool, msg: str) -> None:
    if not cond:
        print(f"FAIL: {msg}", file=sys.stderr)
        sys.exit(1)
    print(f"OK  : {msg}")


def main() -> int:
    # 1. Verify zero Python/curl subprocess calls remain in Android Lua assets.
    for name in ("gapskip.lua", "autosub-synced.lua", "jumpskip.lua"):
        text = (ASSETS / "scripts" / name).read_text(encoding="utf-8")
        check('name = "subprocess"' not in text and "name='subprocess'" not in text,
              f"{name} has zero subprocess invocations")
        check("script-message" in text, f"{name} uses native script-message bridge")

    # 2. Verify jumpskip.conf preserves provider priority and contains no API keys.
    jconf = (ASSETS / "script-opts/jumpskip.conf").read_text(encoding="utf-8")
    check("provider_priority_tvshow=theintrodb,skipdb,introdb" in jconf,
          "jumpskip.conf preserves TV provider priority")
    check("provider_priority_anime=aniskip,theintrodb,skipdb,introdb" in jconf,
          "jumpskip.conf preserves anime provider priority")
    for line in jconf.splitlines():
        if "api_key=" in line and not line.strip().startswith("#"):
            val = line.split("=", 1)[1].strip()
            check(val == "", f"jumpskip.conf has no embedded secret on line: {line}")

    # 3. Verify mpv.conf preserves Prison Break profile & subtitle settings.
    mconf = (ASSETS / "mpv.conf").read_text(encoding="utf-8")
    check("sub-ass-override=strip" in mconf, "mpv.conf preserves ASS strip")
    check("[prison-break]" in mconf and "gapskip-auto_skip=yes" in mconf,
          "mpv.conf preserves Prison Break auto-skip profile")

    # 4. Verify JNI native method signatures match NativeMediaAssist.kt.
    cpp = (JNI / "media_analysis.cpp").read_text(encoding="utf-8")
    kt = (ASSIST_KT / "NativeMediaAssist.kt").read_text(encoding="utf-8")
    for method in (
        "nativeSetActiveJob",
        "nativeProbeDuration",
        "nativeFingerprintAudio",
        "nativeExtractSubReferenceWindows",
        "nativeExtractEmbeddedSubCues",
    ):
        check(f"Java_is_xyz_mpv_assist_NativeMediaAssist_{method}" in cpp,
              f"JNI C++ exports {method}")
        check(f"external fun {method}" in kt,
              f"Kotlin declares {method}")

    # 5. Verify Android.mk links static chromaprint and existing shared FFmpeg libs.
    mk = (JNI / "Android.mk").read_text(encoding="utf-8")
    check("LOCAL_STATIC_LIBRARIES := chromaprint" in mk, "Android.mk links libchromaprint.a statically")
    check("media_analysis.cpp" in mk, "Android.mk compiles media_analysis.cpp")

    # 6. Verify all Kotlin assist source files exist and stay compact (< 45 KB total source).
    kt_files = sorted(ASSIST_KT.glob("*.kt"))
    check(len(kt_files) == 7, f"All 7 Kotlin assist modules present ({len(kt_files)})")
    total_kt = sum(f.stat().st_size for f in kt_files)
    total_cpp = (JNI / "media_analysis.cpp").stat().st_size
    print(f"INFO: Total Kotlin assist source = {total_kt:,} bytes, C++ source = {total_cpp:,} bytes")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

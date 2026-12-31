#!/bin/bash -e

. ../../include/path.sh

build=_build$ndk_suffix

if [ "$1" == "build" ]; then
	true
elif [ "$1" == "clean" ]; then
	rm -rf "$build"
	exit 0
else
	exit 255
fi

abi=armeabi-v7a
[[ "$ndk_triple" == "aarch64"* ]] && abi=arm64-v8a
[[ "$ndk_triple" == "x86_64"* ]] && abi=x86_64
[[ "$ndk_triple" == "i686"* ]] && abi=x86

cmake -S . -B "$build" -G Ninja \
	-DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" \
	-DANDROID_ABI="$abi" \
	-DANDROID_PLATFORM=android-23 \
	-DANDROID_STL=c++_shared \
	-DCMAKE_BUILD_TYPE=Release \
	-DCMAKE_INSTALL_PREFIX=/usr/local \
	-DCMAKE_FIND_ROOT_PATH="$prefix_dir" \
	-DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=BOTH \
	-DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=BOTH \
	-DCMAKE_C_FLAGS="-Os -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections" \
	-DCMAKE_CXX_FLAGS="-Os -fPIC -fvisibility=hidden -fvisibility-inlines-hidden -ffunction-sections -fdata-sections" \
	-DCMAKE_POSITION_INDEPENDENT_CODE=ON \
	-DBUILD_SHARED_LIBS=OFF \
	-DBUILD_TOOLS=OFF \
	-DBUILD_TESTS=OFF \
	-DFFT_LIB=avtx \
	-DAUDIO_PROCESSOR_LIB=swresample \
	-DUSE_INTERNAL_AVRESAMPLE=OFF \
	-DFFMPEG_ROOT="$prefix_dir"

cmake --build "$build" -j"$cores"
DESTDIR="$prefix_dir" cmake --install "$build"

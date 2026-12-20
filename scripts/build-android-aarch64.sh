#!/bin/sh
export ANDROID_NDK_HOME=$PWD/android-ndk-r31-beta1/
export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
./waf configure -T release --build-game=tf_port --prefix=srceng-mod-launcher/android --android=aarch64,host,23 --target=../aarch64 --enable-opus --togles --disable-warns &&
./waf install --strip

if [ -e "srceng-mod-launcher/android/lib/arm64-v8a/README.md" ]; then
	rm srceng-mod-launcher/android/lib/arm64-v8a/README.md
fi

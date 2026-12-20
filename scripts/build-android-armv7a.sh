#!/bin/sh
git submodule init && git submodule update
wget https://dl.google.com/android/repository/android-ndk-r31-beta1-linux-x86_64.zip -o /dev/null
unzip android-ndk-r31-beta1-linux-x86_64.zip
export ANDROID_NDK_HOME=$PWD/android-ndk-r31-beta1/
export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
./waf configure -T release --build-game=tf_port --prefix=srceng-mod-launcher/android --android=armeabi-v7a,host,23 --target=../armeabi-v7a --32bits --enable-opus --togles --disable-warns &&
./waf install --strip

if [ -e "srceng-mod-launcher/android/lib/armeabi-v7a/README.md" ]; then
	rm srceng-mod-launcher/android/lib/armeabi-v7a/README.md
fi


#!/bin/bash

source buildScript/init/env_ndk.sh

DEPS=$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin

export ANDROID_ARM_CC=$DEPS/armv7a-linux-androideabi21-clang
export ANDROID_ARM64_CC=$DEPS/aarch64-linux-android21-clang
export ANDROID_X86_CC=$DEPS/i686-linux-android21-clang
export ANDROID_X86_64_CC=$DEPS/x86_64-linux-android21-clang

LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
# Package the PIE alongside the core so Android installs it in nativeLibraryDir.
LOCAL_MODULE := thronetun
LOCAL_SRC_FILES := root_tun.c
LOCAL_CFLAGS := -Wall -Wextra -Werror
include $(BUILD_EXECUTABLE)

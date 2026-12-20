# JNI: camera HardwareBuffer -> EGLImage -> GL texture (Camera2 high-speed path),
# and thread CPU affinity (pipeline workers on the fast cores).
cmake_minimum_required(VERSION 3.22)
project(isabet_hwbuffer C)
add_library(isabet_hwbuffer SHARED hwbuffer_gl.c cpu_affinity.c)
target_link_libraries(isabet_hwbuffer EGL GLESv2 android log)

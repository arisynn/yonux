cmake_minimum_required(VERSION 3.22.1)
project(yonux_native LANGUAGES C CXX)

set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")

# Real bylaws/libadrenotools (custom Turnip/Adreno Bionic Vulkan loader without root)
add_subdirectory(third_party/libadrenotools)

# Pure C PTY forkpty/openpty bridge
add_library(yonux_pty SHARED pty/pty_jni.c)
target_link_libraries(yonux_pty log)

# X11 Lorie / DRI3 AHardwareBuffer + sync_file fence bridge (loaded strictly inside :x11 process)
add_library(yonux_xlorie SHARED xlorie/xlorie_jni.cpp)
target_link_libraries(yonux_xlorie android log)

# Host Vulkan / VirGL proxy & hardware capability prober linked with real libadrenotools
add_library(yonux_vkproxy SHARED vkproxy/vkproxy_host_jni.cpp)
target_include_directories(yonux_vkproxy PRIVATE third_party/libadrenotools/include)
target_link_libraries(yonux_vkproxy adrenotools dl log)

# Android Dynamic Performance Framework (ADPF) wrapper with same-PID thread group guard
add_library(yonux_adpf SHARED perf/adpf_jni.cpp)
target_link_libraries(yonux_adpf dl log)

cmake_minimum_required(VERSION 3.22.1)
project(lh_inject)

# Root 注入器：以 LD_PRELOAD 方式进入目标进程，在 JNI_OnLoad 里加载我们的运行时 dex 并启动注入。
add_library(lh_inject SHARED lh_inject.c)

target_link_libraries(lh_inject log android)

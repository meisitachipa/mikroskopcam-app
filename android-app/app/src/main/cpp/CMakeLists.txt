cmake_minimum_required(VERSION 3.22.1)
project("mikroskop_uvc" C)

add_library(mikroskop_uvc SHARED
    uvc_bridge.c
)

# Android 15 & Android 16 (API 35-36) 16KB memory page size alignment
target_link_options(mikroskop_uvc PRIVATE "-Wl,-z,max-page-size=16384")

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

target_link_libraries(mikroskop_uvc
    ${log-lib}
    ${jnigraphics-lib}
)

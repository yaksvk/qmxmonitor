cmake_minimum_required(VERSION 3.22.1)

project("qmxmonitor")

add_library(
        qmx_audio
        SHARED
        qmx_audio.cpp
)

find_library(
        log-lib
        log
)

find_library(
        aaudio-lib
        aaudio
)

target_link_libraries(
        qmx_audio
        ${log-lib}
        ${aaudio-lib}
)

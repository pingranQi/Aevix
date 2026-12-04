cmake_minimum_required(VERSION 3.10)

project(zygisk)

# Prevent the NDK toolchain from re-enabling host-side C++ module scanning in nested projects.
set(CMAKE_CXX_SCAN_FOR_MODULES OFF CACHE BOOL "" FORCE)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_subdirectory(${AEVIX_ROOT}/native native)

add_library(${PROJECT_NAME} SHARED module.cpp ipc_bridge.cpp framework_trace.cpp)
target_include_directories(${PROJECT_NAME} PUBLIC include)

target_link_libraries(${PROJECT_NAME} native log)

# Only the entry points are exported. Everything else -- lsplant, dobby, the xz and dex readers --
# stays out of .dynsym, which is 206 KB of mangled C++ names today and buys nothing: nothing
# outside this library looks any of it up. The two Zygisk entry points carry their own
# visibility("default") attribute.
set_target_properties(${PROJECT_NAME} PROPERTIES
        CXX_VISIBILITY_PRESET hidden
        C_VISIBILITY_PRESET hidden
        VISIBILITY_INLINES_HIDDEN ON)
# The static libraries linked in -- lsplant, dobby, xz, phmap -- were compiled without that
# preset, so their symbols still arrive as default visibility and land in .dynsym anyway. A
# version script is what actually decides: the Java_* entry points that JNI looks up by name stay
# exported (they live in the :native archive, so --exclude-libs,ALL would have hidden them and
# every external fun would have failed to link), and everything else goes local.
target_link_options(${PROJECT_NAME} PRIVATE
        "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exported.map")

if (DEFINED DEBUG_SYMBOLS_PATH)
    message(STATUS "Debug symbols will be placed at ${DEBUG_SYMBOLS_PATH}")
    add_custom_command(TARGET ${PROJECT_NAME} POST_BUILD
            COMMAND ${CMAKE_COMMAND} -E make_directory ${DEBUG_SYMBOLS_PATH}/${ANDROID_ABI}
            COMMAND ${CMAKE_OBJCOPY} --only-keep-debug $<TARGET_FILE:${PROJECT_NAME}>
            ${DEBUG_SYMBOLS_PATH}/${ANDROID_ABI}/${PROJECT_NAME}.debug
            COMMAND ${CMAKE_STRIP} --strip-all $<TARGET_FILE:${PROJECT_NAME}>
            COMMAND ${CMAKE_OBJCOPY} --add-gnu-debuglink ${DEBUG_SYMBOLS_PATH}/${ANDROID_ABI}/${PROJECT_NAME}.debug
            $<TARGET_FILE:${PROJECT_NAME}>)
endif()

# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html

# Sets the minimum version of CMake required to build the native library.

cmake_minimum_required(VERSION 3.13)

# Determine native crash backend
# ANDROID_NDK_MAJOR not defined until ndk 17+
# https://github.com/android/ndk/issues/596
if (ANDROID_ABI STREQUAL "x86")
    message("Native crash reporting not supported for x86 emulator")
elseif (ANDROID_ABI STREQUAL "x86_64" AND (NOT ANDROID_NDK_MAJOR OR ANDROID_NDK_MAJOR LESS 17))
    message("Breakpad not supported for x86_64 emulator")
elseif (NOT ANDROID_NDK_MAJOR)
    set(BACKEND "BREAKPAD_BACKEND")
elseif (ANDROID_NDK_MAJOR LESS 17)
    set(BACKEND "BREAKPAD_BACKEND")
elseif (ANDROID_NATIVE_API_LEVEL LESS 21)
    set(BACKEND "CRASHPAD_BACKEND")
    # 64 bit architectures will always have min API level 21
    # https://stackoverflow.com/a/56467008
    if (NOT ANDROID_ABI STREQUAL "armeabi-v7a")
        set(CLIENT_SIDE_UNWINDING TRUE)
    endif ()
else ()
    set(BACKEND "CRASHPAD_BACKEND")
    set(CLIENT_SIDE_UNWINDING TRUE)
endif ()

cmake_policy(SET CMP0077 NEW)
set(ANDROID_SSL_MODE "OPENSSL")

# Sources
list(APPEND SOURCES backtrace-native.cpp)
list(APPEND SOURCES backends/backend.cpp)
list(APPEND SOURCES client-side-unwinding.cpp)
if (BACKEND STREQUAL "CRASHPAD_BACKEND")
    list(APPEND SOURCES backends/crashpad-backend.cpp)
elseif (BACKEND STREQUAL "BREAKPAD_BACKEND")
    list(APPEND SOURCES backends/breakpad-backend.cpp)
else ()
    message("No native debugging backend selected")
endif ()

add_library(# Sets the name of the library.
        backtrace-native

        # Sets the library as a shared library.
        SHARED

        # Provides a relative path to your source file(s).
        ${SOURCES})

target_compile_features(backtrace-native PRIVATE cxx_std_17)

# Keep source lines for the SDK-owned JNI entry points in the pre-strip output.
# Release optimization stays selected by Gradle: publishing uses the matching FULL symbol companion.
# This does not add debug data to imported dependencies.
target_compile_options(backtrace-native PRIVATE -g)

# Android 15 & later: make every LOAD segment 16 KB-aligned so the .so files
# can work on kernels that use 16 KB pages. Has zero impact on 4 KB devices.
if (ANDROID_ABI STREQUAL "arm64-v8a" OR ANDROID_ABI STREQUAL "x86_64")
    target_link_options(backtrace-native PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,-z,common-page-size=16384)
endif()

if (BACKEND STREQUAL "CRASHPAD_BACKEND")
    target_compile_definitions(backtrace-native PRIVATE -DCRASHPAD_BACKEND)

elseif (BACKEND STREQUAL "BREAKPAD_BACKEND")
    target_compile_definitions(backtrace-native PRIVATE -DBREAKPAD_BACKEND)

    # Breakpad Libraries
    add_library(breakpad_client STATIC IMPORTED)
    set_property(TARGET breakpad_client PROPERTY IMPORTED_LOCATION ${PROJECT_SOURCE_DIR}/breakpad-builds/${ANDROID_ABI}/libbreakpad_client.a)

    # Curl Libraries
    add_library(curl SHARED IMPORTED)
    set_property(TARGET curl PROPERTY IMPORTED_LOCATION ${PROJECT_SOURCE_DIR}/curl-builds/${ANDROID_ABI}/libcurl.so)

    # Breakpad Headers
    include_directories(${PROJECT_SOURCE_DIR}/breakpad-builds/${ANDROID_ABI} ${PROJECT_SOURCE_DIR}/breakpad-builds/${ANDROID_ABI}/src ${PROJECT_SOURCE_DIR}/breakpad-builds/${ANDROID_ABI}/src/common/android/include)
else ()
    message("No native debugging backend selected")
endif ()

# Includes
include_directories(${PROJECT_SOURCE_DIR}/include)

if (CLIENT_SIDE_UNWINDING)
    target_compile_definitions(backtrace-native PRIVATE -DCLIENT_SIDE_UNWINDING)

    # Bun Libraries
    set(LIBUNWINDSTACK_ENABLED TRUE)

    # libbun's libunwind backend is unused - client-side-unwinding.cpp only ever
    # requests BUN_BACKEND_LIBUNWINDSTACK. Keep it off explicitly: NDK r29+ ships a
    # bare LLVM <libunwind.h> that makes libbun auto-enable a backend which then
    # fails to compile (it needs the ptrace nongnu API no NDK provides).
    set(LIBUNWIND_ENABLED FALSE)

    add_subdirectory(libbun)
endif ()

# Searches for a specified prebuilt library and stores the path as a
# variable. Because CMake includes system libraries in the search path by
# default, you only need to specify the name of the public NDK library
# you want to add. CMake verifies that the library exists before
# completing its build.

find_library( # Sets the name of the path variable.
        log-lib

        # Specifies the name of the NDK library that
        # you want CMake to locate.
        log
)

find_library(
        dl-lib
        dl
)

# Specifies libraries CMake should link to your target library. You
# can link multiple libraries, such as libraries you define in this
# build script, prebuilt third-party libraries, or system libraries.

list(APPEND LIBS backtrace-native)
list(APPEND LIBS ${log-lib})
list(APPEND LIBS ${dl-lib})

if (BACKEND STREQUAL "CRASHPAD_BACKEND")
    # Pass 16 KB linker flags to Crashpad’s handler so libcrashpad_handler.so loads on 16 KB kernels.
    set(CRASHPAD_GN_ARGS_FILE
        "${CMAKE_CURRENT_SOURCE_DIR}/build_args/args_android.gn")

    set(CRASHPAD_HANDLER_GENERATE_STATIC_LIB true)
    add_subdirectory(crashpad)
    target_link_libraries(backtrace-native client)
    target_link_libraries(backtrace-native handlerlib)

elseif (BACKEND STREQUAL "BREAKPAD_BACKEND")
    list(APPEND LIBS breakpad_client)
    list(APPEND LIBS curl)
else ()
    message("No native debugging backend selected")
endif ()

if (CLIENT_SIDE_UNWINDING)
    list(APPEND LIBS bun)
endif ()

target_link_libraries(${LIBS})



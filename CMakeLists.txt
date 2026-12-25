cmake_minimum_required(VERSION 3.25)
project(SwitchGamesRecomp C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# A separate Android host for the retained NieR app. This branch intentionally returns before
# the legacy recompiler/runtime/NCE target setup below; the default non-Android build is unchanged.
option(NX_HOST_NATIVE "Build the Android host and embedded packer for NieR" OFF)
if(NX_HOST_NATIVE AND ANDROID)
    if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
        message(FATAL_ERROR "NX_HOST_NATIVE supports Android arm64-v8a only")
    endif()

    set(NX_HOST_ROOT "${CMAKE_SOURCE_DIR}/vendor/peanuts-native")
    if(NOT EXISTS "${NX_HOST_ROOT}/app/host/CMakeLists.txt")
        message(FATAL_ERROR "native source tree not found at ${NX_HOST_ROOT}")
    endif()
    set(NX_HOST_STAGE_DIR "${CMAKE_BINARY_DIR}/host-stage/stage" CACHE PATH
        "Output stage from vendor/peanuts-native/packer/android/build.sh")
    set(NX_HOST_PYTHON_INCLUDE "${CMAKE_BINARY_DIR}/host-stage/py/prefix/include/python3.14" CACHE PATH
        "CPython 3.14 headers produced by the upstream Android build script")
    if(NOT EXISTS "${NX_HOST_STAGE_DIR}/lib/libpython3.14.so")
        message(FATAL_ERROR "Missing staged CPython library: run packer/android/build.sh all into the stage first")
    endif()
    if(NOT EXISTS "${NX_HOST_PYTHON_INCLUDE}/Python.h")
        message(FATAL_ERROR "Missing staged CPython headers at ${NX_HOST_PYTHON_INCLUDE}")
    endif()

    # The vendored host's CMake API is GAME=<title ID>, target nxhost. Avoid enabling optional
    # ZeroFG unless its actual source directory is available in this checkout.
    set(NX_GAMES "010056B015FE8000,0100B8E016F76000" CACHE STRING "game profiles" FORCE)
    if(NOT EXISTS "${NX_HOST_ROOT}/third_party/zerofg/CMakeLists.txt")
        set(NX_ZEROFG OFF CACHE BOOL "ZeroFG frame generation (not vendored)" FORCE)
    endif()
    add_subdirectory("${NX_HOST_ROOT}/app/host" "${CMAKE_BINARY_DIR}/native-host")

    # One bridge and host pair per release; GameActivity loads the pair matching the extracted game.
    string(REPLACE "," ";" NX_TITLES "${NX_GAMES}")
    foreach(title ${NX_TITLES})
        add_library(nier_${title} SHARED games/nier/android/nier_activity_bridge.cpp)
        target_include_directories(nier_${title} PRIVATE
            "${NX_HOST_ROOT}/engine/host/android" "${NX_HOST_ROOT}/engine/gfx/vk_android")
        target_link_libraries(nier_${title} PRIVATE nxhost_${title} android log)
        target_compile_options(nier_${title} PRIVATE -O2 -fvisibility=hidden -fno-semantic-interposition)
        target_link_options(nier_${title} PRIVATE -Wl,-z,max-page-size=16384)
    endforeach()

    # Keep the Java Importer API and existing NSP/XCI parser, but route it through the no-shader
    # adapter: ShaderPack consumes the imported ExeFS/RomFS directly.
    set(NX_IMPORTER_DIR "${CMAKE_SOURCE_DIR}/android/wonder/importer")
    add_library(nierimport SHARED games/nier/android/nier_import_nx_jni.cpp
        "${NX_IMPORTER_DIR}/nximport.cpp" "${NX_IMPORTER_DIR}/nxcrypto.cpp")
    target_include_directories(nierimport PRIVATE "${NX_IMPORTER_DIR}")
    target_compile_options(nierimport PRIVATE -O2 -fvisibility=hidden -march=armv8-a+crypto)
    target_link_libraries(nierimport PRIVATE android log dl)
    target_link_options(nierimport PRIVATE -Wl,-z,max-page-size=16384)

    # dm_pack.c is the upstream CPython runner; the compatibility source exports this app's
    # ShaderPack JNI class while forwarding to dm_pack_init/run/interrupt unchanged.
    add_library(nxpack SHARED "${NX_HOST_ROOT}/packer/android/dm_pack.c"
        games/nier/android/pack_jni.cpp)
    target_include_directories(nxpack PRIVATE "${NX_HOST_ROOT}/packer/android" "${NX_HOST_PYTHON_INCLUDE}")
    target_link_libraries(nxpack PRIVATE "${NX_HOST_STAGE_DIR}/lib/libpython3.14.so" android log dl)
    target_compile_options(nxpack PRIVATE -O2 -fvisibility=hidden)
    target_link_options(nxpack PRIVATE -Wl,-z,max-page-size=16384)

    message(STATUS "NX_HOST_NATIVE: building ${NX_GAMES} with the host and packer")
    return()
endif()

# The game this build is for: games/<NX_GAME>/ holds what only that game needs (game.cpp: nx/game.h), the shared
# runtime is the rest. One build directory per game.
set(NX_GAME "nier" CACHE STRING "Game to build (a folder under games/)")
set(NX_GAME_DIR "${CMAKE_SOURCE_DIR}/games/${NX_GAME}")
if(NOT EXISTS "${NX_GAME_DIR}/game.cpp")
    message(FATAL_ERROR "games/${NX_GAME}/game.cpp not found")
endif()

# Generated code of the game (python -m recomp <nso> <gen dir>/<module> --name <module> --base ...). Never committed.
# Hades keeps the layout from before there were other games (private/gen); the others use private/<game>/gen.
if(NX_GAME STREQUAL "hades")
    set(NX_GEN_DEFAULT "${CMAKE_SOURCE_DIR}/private/gen")
else()
    set(NX_GEN_DEFAULT "${CMAKE_SOURCE_DIR}/private/${NX_GAME}/gen")
endif()
set(NX_GEN_DIR "${NX_GEN_DEFAULT}" CACHE PATH "Recompiled module sources")

if(CMAKE_CXX_COMPILER_ID MATCHES "Clang")
    add_compile_options(-Wno-unused-label -Wno-unused-value -Wno-parentheses-equality -Wno-unused-variable
                        -Wno-unused-but-set-variable -Wno-constant-logical-operand -Wno-unused-function)
endif()
if(MSVC)
    add_compile_options(/arch:AVX2)
endif()
if(WIN32)
    add_compile_definitions(NOMINMAX WIN32_LEAN_AND_MEAN)
endif()

# The public build: no log file and no file-triggered diagnostics (runtime/src/platform.h kDiagnostics).
option(NX_RELEASE "Public build: no nx.log file, no file-triggered diagnostics" OFF)
option(NX_DIAGNOSTICS "Unified low-overhead diagnostics (video, buffers, render lock, audio) for Test Shoo" OFF)
# Native execution (runtime/src/nce): the game's own AArch64 code from the player's exefs runs on the host CPU, so the
# build holds no game code at all (Android and other AArch64 hosts). Without it, the recompiled modules are linked in.
option(NX_NCE "Run the game's own code from the player's exefs natively (AArch64 hosts): no recompiled code" OFF)
if(NX_NCE)
    if(NOT (ANDROID OR CMAKE_SYSTEM_PROCESSOR MATCHES "aarch64|arm64|ARM64"))
        message(FATAL_ERROR "NX_NCE needs an AArch64 host (Android arm64-v8a)")
    endif()
    set(NX_GAME_LIBS "")
else()
    set(NX_GAME_LIBS game_main game_sdk)
endif()

# Without the generated code (a checkout with no game data) there is nothing to build.
file(GLOB NX_GEN_PROBE "${NX_GEN_DIR}/main/*.cpp")
if(NOT NX_GEN_PROBE AND NOT NX_NCE)
    message(WARNING "No generated code in ${NX_GEN_DIR}/main: nothing to build")
    return()
endif()

if(NOT NX_NCE)
foreach(mod main sdk)
    file(GLOB src CONFIGURE_DEPENDS "${NX_GEN_DIR}/${mod}/*.cpp")
    add_library(game_${mod} STATIC ${src})
    target_include_directories(game_${mod} PRIVATE runtime/include "${NX_GEN_DIR}/${mod}")
    if(ANDROID)
        # Hidden visibility: calls between recompiled functions are direct, not through the PLT.
        # armv8-a+crypto: cpu.h's AES/SHA paths need __ARM_FEATURE_AES/SHA2 (the NDK default armv8-a has neither).
        # Not armv8.2-a: Cortex-A53/A73 phones (Snapdragon 685) are ARMv8.0 and its LSE atomics were SIGILL; the
        # compiler's outline atomics still use LSE where the CPU has it.
        if(ANDROID_ABI STREQUAL "x86_64")  # the emulator on a PC: no FMA contraction, as the Linux build
            target_compile_options(game_${mod} PRIVATE -O2 -fPIC -fvisibility=hidden -fno-semantic-interposition
                                   -march=x86-64-v2 -ffp-contract=off)
        else()
            target_compile_options(game_${mod} PRIVATE -O3 -fPIC -fvisibility=hidden -fno-semantic-interposition
                                   -march=armv8-a+crypto)
        endif()
    elseif(APPLE)
        target_compile_options(game_${mod} PRIVATE -O2 -fvisibility=hidden)
    elseif(UNIX)
        # Linux x86-64: AVX2/FMA/BMI as the Windows build (/arch:AVX2); no FMA contraction, so a guest fmul + fadd
        # rounds twice, as on the Switch.
        target_compile_options(game_${mod} PRIVATE -O2 -fvisibility=hidden -march=x86-64-v3 -ffp-contract=off)
    endif()
endforeach()
endif()

set(NX_RUNTIME_SOURCES
    runtime/src/main.cpp
    runtime/src/sampler.cpp
    runtime/src/loader.cpp
    runtime/src/memory.cpp
    runtime/src/kernel.cpp
    runtime/src/kernel_watch.cpp
    runtime/src/ipc.cpp
    runtime/src/svc_am.cpp
    runtime/src/svc_set.cpp
    runtime/src/svc_misc.cpp
    runtime/src/svc_time.cpp
    runtime/src/svc_process.cpp
    runtime/src/hle_fs.cpp
    runtime/src/svc_account.cpp
    runtime/src/users.cpp
    runtime/src/hle_ro.cpp
    runtime/src/hle_vi.cpp
    runtime/src/hle_hid.cpp
    runtime/src/hle_net.cpp
    runtime/src/hle_audio.cpp
    runtime/src/hle_pl.cpp
    runtime/src/hle_fiber.cpp
    runtime/src/hle_movie.cpp
    runtime/src/diagnostics.cpp
    runtime/src/hle_opus.cpp
    runtime/src/input_script.cpp
    runtime/src/touch_layout.cpp
    runtime/src/live_settings.cpp
    runtime/src/perf_hint.cpp
    runtime/src/frame_stats.cpp
    runtime/src/write_watch.cpp
    runtime/src/nvn/nvn_caps.cpp
    runtime/src/nvn/nvn_renderpass.cpp
    runtime/src/nvn/nvn_gpu_busy.cpp
    runtime/src/nvn/nvn_gpu_probe.cpp
    runtime/src/nvn/nvn_janitor.cpp
    runtime/src/nvn/nvn_trace.cpp
    runtime/src/nvn/nvn_device.cpp
    runtime/src/nvn/nvn_objects.cpp
    runtime/src/nvn/nvn_incarnation.cpp
    runtime/src/nvn/nvn_texture_layout.cpp
    runtime/src/nvn/nvn_program.cpp
    runtime/src/nvn/nvn_queue.cpp
    runtime/src/nvn/nvn_cmd.cpp
    runtime/src/nvn/nvn_state.cpp
    runtime/src/nvn/nvn_format.cpp
    runtime/src/nvn/nvn_enums.cpp
    runtime/src/nvn/nvn_sampler.cpp
    runtime/src/nvn/nvn_diag.cpp
    runtime/src/nvn/nvn_bcn_layer.cpp
    runtime/src/nvn/nvn_sampler_objects.cpp
    runtime/src/nvn/nvn_draw_state.cpp
    runtime/src/nvn/nvn_occlusion.cpp
    runtime/src/nvn/nvn_raster.cpp
    runtime/src/nvn/nvn_worker.cpp
    runtime/src/nvn/nvn_shaders.cpp
    runtime/src/nvn/nvn_spirv_reflect.cpp
    runtime/src/nvn/nvn_tiling.cpp
    runtime/src/nvn/nvn_vk.cpp
    runtime/src/nvn/nvn_gpu_pick.cpp
    runtime/src/nvn/nvn_image.cpp
    runtime/src/nvn/nvn_frames.cpp
    runtime/src/nvn/nvn_dedup.cpp
    runtime/src/nvn/nvn_buffer_cache.cpp
    runtime/src/nvn/nvn_written.cpp
    runtime/src/nvn/nvn_replay.cpp
    runtime/src/nvn/nvn_debug.cpp
    runtime/src/nvn/nvn_binds.cpp
    runtime/src/nvn/nvn_copy.cpp
    runtime/src/nvn/nvn_pipeline.cpp
    runtime/src/nvn/nvn_dummy.cpp
    runtime/src/nvn/nvn_pipeline_cache.cpp
    runtime/src/nvn/nvn_upload.cpp
    runtime/src/nvn/nvn_astc.cpp
    runtime/src/nvn/nvn_spirv_patch.cpp
    runtime/src/nvn/nvn_spirv_clip.cpp
    runtime/src/nvn/nvn_ultrawide.cpp
    runtime/src/nvn/nvn_present.cpp
    runtime/src/nvn/nvn_pipeline_cache.cpp
    runtime/src/nvn/nvn_bc.cpp
    runtime/src/nvn/nvn_draw.cpp
    runtime/src/nvn/nvn_sets.cpp
    runtime/src/nvn/nvn_clears.cpp
    runtime/src/nvn/nvn_mask_clear.cpp
    runtime/src/nvn/nvn_draw_trace.cpp
    runtime/src/vk_bridge.cpp
    runtime/src/vk_swapchain.cpp
    runtime/src/vk_gen.cpp
    runtime/src/vk_present.cpp
)
file(GLOB NX_GAME_SOURCES CONFIGURE_DEPENDS "${NX_GAME_DIR}/*.cpp")
list(APPEND NX_RUNTIME_SOURCES ${NX_GAME_SOURCES})
# The game read in place from the player's NSP/XCI (runtime/src/game_image.cpp): the importer's NCA/RomFS reader.
set(NX_IMPORTER_DIR "${CMAKE_SOURCE_DIR}/android/wonder/importer")
list(APPEND NX_RUNTIME_SOURCES runtime/src/game_image.cpp "${NX_IMPORTER_DIR}/nximport.cpp" "${NX_IMPORTER_DIR}/nxcrypto.cpp")
if(WIN32)  # its POSIX calls, on Windows (only these two files see the shim)
    set_source_files_properties("${NX_IMPORTER_DIR}/nximport.cpp" "${NX_IMPORTER_DIR}/nxcrypto.cpp" PROPERTIES
        INCLUDE_DIRECTORIES "${CMAKE_SOURCE_DIR}/games/nier/tools/win_compat"
        COMPILE_DEFINITIONS "_CRT_NONSTDC_NO_WARNINGS")
endif()
if(NX_NCE)
    list(APPEND NX_RUNTIME_SOURCES runtime/src/nce/nce.cpp runtime/src/nce/nso.cpp)
endif()

# Vulkan headers (the same registry version tools/gen_vk.py generated from). The loader comes with the GPU driver.
if(DEFINED ENV{VULKAN_SDK})
    set(NX_VULKAN_SDK "$ENV{VULKAN_SDK}" CACHE PATH "Vulkan SDK")
else()
    set(NX_VULKAN_SDK "C:/VulkanSDK/1.4.357.0" CACHE PATH "Vulkan SDK")
endif()

if(ANDROID)
    # NativeActivity app: lib<game>.so, entry android_main (android_native_app_glue).
    set(GLUE "${ANDROID_NDK}/sources/android/native_app_glue")
    add_library(${NX_GAME} SHARED ${NX_RUNTIME_SOURCES} runtime/src/platform_android.cpp
        runtime/src/platform_android_input.cpp runtime/src/platform_android_audio.cpp runtime/src/memguard_android.cpp
        "${GLUE}/android_native_app_glue.c")
    target_include_directories(${NX_GAME} PRIVATE runtime/include runtime/src "${NX_IMPORTER_DIR}" "${NX_GAME_DIR}" "${NX_VULKAN_SDK}/Include" "${GLUE}")
    # Our ANativeActivity_onCreate (platform_android.cpp) runs first, on the UI thread, then calls the glue's.
    set_source_files_properties("${GLUE}/android_native_app_glue.c" PROPERTIES
        COMPILE_DEFINITIONS "ANativeActivity_onCreate=glue_ANativeActivity_onCreate")
    target_link_libraries(${NX_GAME} PRIVATE ${NX_GAME_LIBS} android log aaudio mediandk)
    if(ANDROID_ABI STREQUAL "x86_64")
        target_compile_options(${NX_GAME} PRIVATE -fvisibility=hidden -fno-semantic-interposition -march=x86-64-v2 -ffp-contract=off)
    else()
        target_compile_options(${NX_GAME} PRIVATE -fvisibility=hidden -fno-semantic-interposition -march=armv8-a+crypto)
        # Custom GPU drivers (Turnip): libadrenotools opens a driver .so the user imported, in place of the system Vulkan
        # driver (platform_android.cpp). Its hook libraries (libhook_impl.so and the three *_hook.so) are packed in the
        # APK next to lib<game>.so (android/build_apk.ps1) and found through the app's nativeLibraryDir.
        set(BUILD_SHARED_LIBS OFF)
        set(CMAKE_POSITION_INDEPENDENT_CODE ON)
        add_subdirectory(third_party/libadrenotools adrenotools EXCLUDE_FROM_ALL)
        target_link_libraries(${NX_GAME} PRIVATE adrenotools)
        add_dependencies(${NX_GAME} hook_impl main_hook file_redirect_hook gsl_alloc_hook)
        target_compile_definitions(${NX_GAME} PRIVATE NX_CUSTOM_DRIVER=1)
    endif()
    # The glue's ANativeActivity_onCreate must be exported. 16 KB page alignment: Android 15+ devices with 16 KB pages.
    target_link_options(${NX_GAME} PRIVATE -u ANativeActivity_onCreate -Wl,-z,max-page-size=16384)
elseif(APPLE)
    # macOS: SDL3 (window, input, audio) and the Vulkan loader + MoltenVK from Homebrew
    # (brew install sdl3 vulkan-headers vulkan-loader molten-vk).
    find_package(SDL3 REQUIRED CONFIG)
    find_path(NX_VULKAN_INCLUDE vulkan/vulkan.h HINTS /opt/homebrew/include /usr/local/include)
    add_executable(${NX_GAME} ${NX_RUNTIME_SOURCES} runtime/src/platform_mac.cpp runtime/src/memguard_mac.cpp)
    target_include_directories(${NX_GAME} PRIVATE runtime/include runtime/src "${NX_IMPORTER_DIR}" "${NX_GAME_DIR}" "${NX_VULKAN_INCLUDE}")
    target_link_libraries(${NX_GAME} PRIVATE ${NX_GAME_LIBS} SDL3::SDL3)
    target_compile_options(${NX_GAME} PRIVATE -fvisibility=hidden)
    # The executable loads near 0x1_0000_0000, below the guest ranges (0x40_0000_0000 and up). The game runs on its
    # own thread with a 64 MiB stack (platform_mac.cpp), so the main thread's stack size does not matter.
elseif(UNIX)
    # Linux: SDL3 (window, input, audio) and the system Vulkan loader, as on macOS. SDL3 from the distribution or a
    # local build (-DCMAKE_PREFIX_PATH=<its install prefix>).
    find_package(SDL3 REQUIRED CONFIG)
    find_package(Threads REQUIRED)
    find_path(NX_VULKAN_INCLUDE vulkan/vulkan.h HINTS "${NX_VULKAN_SDK}/include" /usr/include /usr/local/include)
    add_executable(${NX_GAME} ${NX_RUNTIME_SOURCES} runtime/src/platform_linux.cpp runtime/src/memguard_linux.cpp)
    target_include_directories(${NX_GAME} PRIVATE runtime/include runtime/src "${NX_IMPORTER_DIR}" "${NX_GAME_DIR}" "${NX_VULKAN_INCLUDE}")
    target_link_libraries(${NX_GAME} PRIVATE ${NX_GAME_LIBS} SDL3::SDL3 Threads::Threads ${CMAKE_DL_LIBS})
    target_compile_options(${NX_GAME} PRIVATE -fvisibility=hidden -march=x86-64-v3 -ffp-contract=off)
    # The executable (PIE) loads near 0x55_5555_0000_0000, far above the guest ranges (0x40_0000_0000 and up). The
    # game runs on its own thread with a 64 MiB stack (platform_linux.cpp).
else()
    add_executable(${NX_GAME} ${NX_RUNTIME_SOURCES} runtime/src/platform_win.cpp runtime/src/memguard_win.cpp)
    target_include_directories(${NX_GAME} PRIVATE runtime/include runtime/src "${NX_IMPORTER_DIR}" "${NX_GAME_DIR}" "${NX_VULKAN_SDK}/Include")
    target_link_libraries(${NX_GAME} PRIVATE ${NX_GAME_LIBS} xinput xaudio2 ole32 psapi)
    # The runtime uses the portable C library (getenv, fopen, ...) on every host: no "_s" variants.
    target_compile_definitions(${NX_GAME} PRIVATE _CRT_SECURE_NO_WARNINGS _SILENCE_CXX20_U8PATH_DEPRECATION_WARNING)
    if(MSVC)
        # Keep host allocations low so the guest ranges (0x40_0000_0000..0x70_0000_0000) are always free; a big
        # main-thread stack (recompiled calls nest deeply); a link map for tools/symbolize.py.
        target_link_options(${NX_GAME} PRIVATE /STACK:67108864 /HIGHENTROPYVA:NO /MAP)
    endif()
endif()

# NieR's import on the phone (games/nier/import, ImportActivity): the base game and update 1.0.3 written to the data
# folder by the importer and the shaders extracted; the translation is libspirvharness.so built from this branch
# (games/nier/tools/build_harness_android.sh: NieR's translator, host subgroups of 128).
if(ANDROID AND NX_GAME STREQUAL "nier")
    add_library(nierimport SHARED games/nier/import/nier_import_jni.cpp games/nier/import/nier_shaders.cpp
        "${NX_IMPORTER_DIR}/nximport.cpp" "${NX_IMPORTER_DIR}/nxcrypto.cpp")
    target_include_directories(nierimport PRIVATE "${NX_IMPORTER_DIR}" games/nier/import)
    target_compile_options(nierimport PRIVATE -O2 -fvisibility=hidden -march=armv8-a+crypto)
    target_link_libraries(nierimport PRIVATE log dl)
    target_link_options(nierimport PRIVATE -Wl,-z,max-page-size=16384)
endif()

# NX_RELEASE: the runtime and the game's glue only (the recompiled game code does not change with it).
if(NX_RELEASE)
    target_compile_definitions(${NX_GAME} PRIVATE NX_RELEASE)
endif()
if(NX_NCE)
    target_compile_definitions(${NX_GAME} PRIVATE NX_NCE=1)
endif()
if(NX_DIAGNOSTICS)
    target_compile_definitions(${NX_GAME} PRIVATE NX_DIAGNOSTICS=1)
    message(STATUS "NX_DIAGNOSTICS: unified diagnostics enabled")
endif()

# libopus (BSD) for hwopus (runtime/src/hle_opus.cpp), when its source is in private/third_party (P4AU's voices and
# music). Without it the decoder gives silence.
set(NX_OPUS_DIR "${CMAKE_SOURCE_DIR}/private/third_party/opus-1.5.2")
if(EXISTS "${NX_OPUS_DIR}/CMakeLists.txt")
    set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
    set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
    set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
    set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
    set(OPUS_DISABLE_INTRINSICS ON CACHE BOOL "" FORCE)
    add_subdirectory("${NX_OPUS_DIR}" "${CMAKE_BINARY_DIR}/opus" EXCLUDE_FROM_ALL)
    target_link_libraries(${NX_GAME} PRIVATE opus)
    target_compile_definitions(${NX_GAME} PRIVATE NX_HAVE_OPUS)
endif()

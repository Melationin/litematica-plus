cmake_minimum_required(VERSION 3.24)
project(litematica_thumbnail LANGUAGES C CXX)
if(NOT MINGW OR NOT CMAKE_SIZEOF_VOID_P EQUAL 8)
    message(FATAL_ERROR "Use x64 MinGW-w64")
endif()

set(TUFF_VIEWER "" CACHE PATH "TuffViewer checkout")
set(src "${TUFF_VIEWER}/src")
find_path(GLM_INCLUDE glm/glm.hpp HINTS "$ENV{VULKAN_SDK}/Include" REQUIRED)

include(FetchContent)
set(BUILD_SHARED_LIBS OFF)
set(BUILD_TESTING OFF)
# MinGW CRC folding loads assume 16-byte alignment, not guaranteed by this build.
set(WITH_PCLMULQDQ OFF CACHE BOOL "" FORCE)
set(WITH_VPCLMULQDQ OFF CACHE BOOL "" FORCE)
set(ZLIB_COMPAT OFF)
set(ZLIB_ALIASES OFF)
FetchContent_Declare(zlib_ng
    URL "${TUFF_VIEWER}/third_party/zlib-ng-2.3.3.tar.gz"
    URL_HASH SHA256=f9c65aa9c852eb8255b636fd9f07ce1c406f061ec19a2e7d508b318ca0c907d1)
FetchContent_MakeAvailable(zlib_ng)

add_library(litematica_thumbnail SHARED thumbnail.cpp packed.cpp
    ${src}/api.cpp ${src}/assets.cpp ${src}/model_baker.cpp ${src}/schematic_loader.cpp
    ${src}/streaming_litematic.cpp ${src}/entity_mesher.cpp ${src}/cpu_snapshot.cpp)
set_target_properties(litematica_thumbnail PROPERTIES PREFIX "" CXX_EXTENSIONS OFF)
target_compile_features(litematica_thumbnail PRIVATE cxx_std_20)
target_include_directories(litematica_thumbnail PRIVATE "${src}" "${TUFF_VIEWER}/include" "${GLM_INCLUDE}")
target_compile_definitions(litematica_thumbnail PRIVATE UNICODE _UNICODE NOMINMAX WIN32_LEAN_AND_MEAN TUFF_USE_ZLIB_NG TUFF_NO_OIDN)
target_compile_options(litematica_thumbnail PRIVATE -ffp-contract=off -ffunction-sections -fdata-sections)
target_link_options(litematica_thumbnail PRIVATE -static -static-libgcc -static-libstdc++ -Wl,--gc-sections -s)
target_link_libraries(litematica_thumbnail PRIVATE zlib-ng::zlibstatic ole32 windowscodecs psapi gdi32)

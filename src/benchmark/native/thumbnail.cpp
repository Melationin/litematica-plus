// Adapted from TuffViewer src/thumbnail.cpp, Copyright (c) 2026 Melationin (MIT).
#include <windows.h>
#include <chrono>
#include <cmath>
#include <numbers>
#include <fstream>
#include <zlib-ng.h>
#include <algorithm>
#include <cstring>
#include <stdexcept>
#include "cpu_snapshot.hpp"
#include "model_baker.hpp"
#include "viewer_camera.hpp"

namespace {
constexpr int size = 256;
using Clock = std::chrono::steady_clock;
double ms(Clock::time_point t) { return std::chrono::duration<double,std::milli>(Clock::now()-t).count(); }


void render(const wchar_t* file, const wchar_t* jar, uint8_t* output, double* data) {
    unsigned threads = unsigned(data[4]);
    auto start = Clock::now();
    using namespace tuff::vkc;
    dda::RenderOptions options;
    options.schematicPath = file;
    options.clientJarPath = jar;
    // The streaming loader accounts for a fixed 192 MiB plus one region's
    // packed data and the sparse result. Leave headroom for the running game.
    MEMORYSTATUSEX memory{};
    memory.dwLength = sizeof(memory);
    if (!GlobalMemoryStatusEx(&memory) || memory.ullAvailPhys < (1ull << 30))
        throw std::runtime_error("Insufficient system memory for a thumbnail");
    options.memoryLimitMB = std::min<size_t>(1024, memory.ullAvailPhys >> 22);

    auto baker = std::make_unique<ModelBaker>();
    if (!baker->init(options.clientJarPath, {}) || !baker->jar().isOpen())
        throw std::runtime_error("Cannot open Minecraft assets");
    dda::Scene scene;
    dda::RenderResult stats;
    std::string error;
    if (!dda::loadScene(options, scene, stats, error, false, baker.get(), threads == 1 ? 1 : threads - 1))
        throw std::runtime_error(error);

    for (size_t i = 0; i < scene.assets.blockInfos.size(); ++i) {
        if (!baker->blockNameOf(uint16_t(i)).ends_with("_sign")) continue;
        auto& block = scene.assets.blockInfos[i];
        block = (block.meta & kBlockFlagWaterlogged) ?
            scene.assets.blockInfos[size_t(RenderBlockId::Water)] : BlockRenderInfo{};
    }
    baker.reset();

    viewer::Camera camera;
    HeadlessSnapshotConfig cfg;
    cfg.overrideSky = true;
    cfg.backgroundRgba = 0;
    std::array<uint8_t, 16 * 16 * 4> light;
    light.fill(255);
    CpuSnapshotStats timing;
    std::vector<uint8_t> pixels;
    auto snapshot = [&](const auto& view, int width, int height) {
        cfg.width = width;
        cfg.height = height;
        if (!runCpuRaymarchSnapshots(scene.assets, scene.world, light, cfg, {view}, timing, error, threads, &pixels))
            throw std::runtime_error(error);
        return pixels.data();
    };
    cfg.ssaa = 1;
    // Exact projected region extents supplied by the Java benchmark.
    double a=data[0], b=data[1], s=sin(40*std::numbers::pi/180), c=cos(40*std::numbers::pi/180);
    double h=sqrt(.75), t=data[3];
    camera.pose = {a*c+b*.5*s+t*s*h, -b*h+t*.5, -a*s+b*.5*c+t*c*h,
                   float(-130*std::numbers::pi/180), float(-30*std::numbers::pi/180)};
    auto view = camera.view(scene.bounds);
    view.orthographic = true;
    view.orthoHalfHeight = float(data[2]);
    view.renderDistanceBlocks *= 2;
    data[5] = ms(start);
    data[6] = stats.loadMs;
    data[7] = stats.packMs;
    auto before = Clock::now();
    snapshot(view, size, size);
    data[8] = ms(before);
    if (pixels.size() != size * size * 4) throw std::runtime_error("Unexpected image size");
    std::memcpy(output, pixels.data(), pixels.size());
}
}

// Java owns the buffers. Nothing in the scene or baker survives this call.
extern "C" __declspec(dllexport) int render_aligned(const wchar_t* file, const wchar_t* jar,
        uint8_t* output, int capacity, char* error, int errorSize, double* data) noexcept {
    if (!file || !jar || !output || capacity != size * size * 4 || !error || errorSize <= 0) return -1;
    try {
        if (data[4] == 0) {
            std::ifstream stream(std::filesystem::path(file), std::ios::binary);
            std::array<unsigned char,65536> in, out;
            zng_stream z{};
            if (zng_inflateInit2(&z,31)!=Z_OK) throw std::runtime_error("inflate init");
            int status = Z_OK;
            while (status == Z_OK) {
                if (!z.avail_in) {
                    stream.read((char*)in.data(), in.size());
                    z.next_in=in.data(); z.avail_in=unsigned(stream.gcount());
                }
                z.next_out=out.data(); z.avail_out=unsigned(out.size());
                status=zng_inflate(&z,Z_NO_FLUSH);
            }
            data[9] = double(z.total_out);
            zng_inflateEnd(&z);
            if (status != Z_STREAM_END) throw std::runtime_error("inflate error");
        } else render(file, jar, output, data);
        return 0;
    } catch (const std::exception& e) {
        std::snprintf(error, errorSize, "%s", e.what());
    } catch (...) {
        std::snprintf(error, errorSize, "Unknown native rendering error");
    }
    return 1;
}

// TuffViewer's api.cpp also defines a standalone GPU export command. The
// thumbnail library links only the CPU renderer. Reject that unused mode.
namespace tuff::vkc {
bool runHeadlessRaymarchSnapshots(const AssetPack&, RaymarchWorldData&,
        const std::array<uint8_t, 16 * 16 * 4>&, const HeadlessSnapshotConfig&,
        const std::vector<SnapshotView>&, HeadlessSnapshotStats&, std::string& error) {
    error = "Standalone GPU export is unavailable in the CPU thumbnail library";
    return false;
}
}

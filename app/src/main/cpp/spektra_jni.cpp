#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include "spektralab/spk_engine.h"
#include "io/raw_decoder.hpp"
#include "white_balance.hpp"
#include "json.hpp"
#include <libraw/libraw.h>

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <filesystem>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <unordered_map>
#include <vector>

#define LOG_TAG "K1SpektraJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_engine_mutex;
spk_engine* g_engine = nullptr;
std::string g_last_error;

struct StaticSurroundCal {
    float gain = 1.0f;
    float gamma = 1.0f;
    bool active() const { return std::abs(gain - 1.0f) > 0.002f || std::abs(gamma - 1.0f) > 0.002f; }
};

/**
 * Deterministic, content-independent Viewing-Surround Adaptation (Dark-Room Projection -> Phone OLED):
 *   0 = Raw Optical Density (strictly identity)
 *   1 = Direct Film Scan    (gamma 0.95, gain 1.02)
 *   2 = Enlarger Print      (gamma 0.90, gain 1.04)
 *   3 = Slide / Cinema 2383 (gamma 0.84, gain 1.06)
 * Executes the EXACT same pixel formula across Preview, Share, HD Inspect, Batch, and 36.4MP Export.
 */
inline StaticSurroundCal make_static_surround_cal(int surroundMode) {
    switch (surroundMode) {
        case 1: return StaticSurroundCal{1.02f, 0.95f};
        case 2: return StaticSurroundCal{1.04f, 0.90f};
        case 3: return StaticSurroundCal{1.06f, 0.84f};
        default: return StaticSurroundCal{1.00f, 1.00f};
    }
}

struct SessionHolder {
    spk_session* session = nullptr;
    uint32_t width = 0;
    uint32_t height = 0;
    bool is_raw = false;
    bool is_half_size = false;
    std::string camera_model;
};

std::unordered_map<jlong, std::unique_ptr<SessionHolder>> g_sessions;
jlong g_next_session_id = 1;

jlong register_session_locked(std::unique_ptr<SessionHolder> holder) {
    const jlong id = g_next_session_id++;
    g_sessions.emplace(id, std::move(holder));
    return id;
}

SessionHolder* find_session_locked(jlong handle) {
    const auto it = g_sessions.find(handle);
    return (it != g_sessions.end()) ? it->second.get() : nullptr;
}

struct ScopedBitmapLock {
    JNIEnv* env = nullptr;
    jobject bmp = nullptr;
    void* pixels = nullptr;
    AndroidBitmapInfo info{};
    bool locked = false;

    bool lock(JNIEnv* e, jobject b) {
        env = e;
        bmp = b;
        if (!env || !bmp) return false;
        if (AndroidBitmap_getInfo(env, bmp, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return false;
        if (AndroidBitmap_lockPixels(env, bmp, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return false;
        locked = true;
        return true;
    }

    void unlock() {
        if (locked && env && bmp) {
            AndroidBitmap_unlockPixels(env, bmp);
            locked = false;
            pixels = nullptr;
        }
    }

    ~ScopedBitmapLock() { unlock(); }
};

void throw_java_oom(JNIEnv* env, const char* msg) {
    if (!env || env->ExceptionCheck()) return;
    jclass oomCls = env->FindClass("java/lang/OutOfMemoryError");
    if (oomCls) {
        env->ThrowNew(oomCls, msg);
        env->DeleteLocalRef(oomCls);
    }
}

struct LeakDeltaOverlay {
    std::vector<float> rgb; // calW * calH * 3 signed delta veil
    uint32_t w = 0;
    uint32_t h = 0;
    bool active() const { return !rgb.empty() && w >= 2 && h >= 2; }
};

std::string jstring_to_utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* chars = env->GetStringUTFChars(s, nullptr);
    if (!chars) return {};
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

jobject create_argb8888_bitmap(JNIEnv* env, uint32_t w, uint32_t h) {
    jclass bmpCls = env->FindClass("android/graphics/Bitmap");
    jclass cfgCls = env->FindClass("android/graphics/Bitmap$Config");
    if (!bmpCls || !cfgCls) {
        if (bmpCls) env->DeleteLocalRef(bmpCls);
        if (cfgCls) env->DeleteLocalRef(cfgCls);
        return nullptr;
    }
    jfieldID argbField = env->GetStaticFieldID(cfgCls, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
    jmethodID createMid = env->GetStaticMethodID(
        bmpCls, "createBitmap",
        "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;"
    );
    jobject outBmp = nullptr;
    if (argbField && createMid) {
        jobject argbCfg = env->GetStaticObjectField(cfgCls, argbField);
        if (argbCfg) {
            outBmp = env->CallStaticObjectMethod(bmpCls, createMid, static_cast<jint>(w), static_cast<jint>(h), argbCfg);
            env->DeleteLocalRef(argbCfg);
        }
    }
    env->DeleteLocalRef(cfgCls);
    env->DeleteLocalRef(bmpCls);
    return outBmp;
}

inline uint8_t linear_to_srgb8(float v) {
    const float c = std::clamp(v, 0.0f, 1.0f);
    const float s = (c <= 0.0031308f) ? (12.92f * c) : (1.055f * std::pow(c, 1.0f / 2.4f) - 0.055f);
    const int q = static_cast<int>(s * 255.0f + 0.5f);
    return static_cast<uint8_t>(std::clamp(q, 0, 255));
}

// C1-smooth monotonic highlight shoulder hitting 1.0 exactly at x == maxGain (pure white stays 255, never dulled to 243!)
inline float soft_shoulder_f(float x, float maxGain) {
    if (x <= 0.90f) return x;
    if (maxGain <= 1.0001f) return std::min(x, 1.0f);
    const float maxOver = maxGain - 0.90f;
    const float over = std::clamp(x - 0.90f, 0.0f, maxOver);
    const float u = over / maxOver;
    return std::clamp(0.90f + over + (0.10f - maxOver) * u * u, 0.0f, 1.0f);
}

inline float eval_surround_luma(float l, const StaticSurroundCal& cal) {
    if (l <= 1e-6f) return 0.0f;
    const float base = (std::abs(cal.gamma - 1.0f) > 0.002f) ? std::pow(std::clamp(l, 0.0f, 1.0f), cal.gamma) : l;
    return std::clamp(soft_shoulder_f(base * cal.gain, cal.gain), 0.0f, 1.0f);
}

void compute_hist_p50_p80(const std::array<uint64_t, 256>& hist, uint64_t total, float& outP50, float& outP80) {
    if (total == 0) { outP50 = 0.45f; outP80 = 0.72f; return; }
    const uint64_t t50 = (total * 50ULL) / 100ULL;
    const uint64_t t80 = (total * 80ULL) / 100ULL;
    uint64_t acc = 0;
    bool got50 = false;
    outP50 = 0.45f;
    outP80 = 0.72f;
    for (int i = 0; i < 256; ++i) {
        acc += hist[static_cast<size_t>(i)];
        if (!got50 && acc >= t50) {
            outP50 = static_cast<float>(i) / 255.0f;
            got50 = true;
        }
        if (acc >= t80) {
            outP80 = static_cast<float>(i) / 255.0f;
            return;
        }
    }
}

// Unified BT.709 integer luminance weights: (54*R + 183*G + 19*B) >> 8
void compute_rgba16_p50_p80_bt709(
    const uint16_t* rgba16, uint32_t w, uint32_t h, uint32_t stridePx, float& outP50, float& outP80
) {
    std::array<uint64_t, 256> hist{};
    uint64_t total = 0;
    const uint64_t nPixels = static_cast<uint64_t>(w) * static_cast<uint64_t>(h);
    const uint32_t stepY = (nPixels > 1500000ULL) ? std::max(1u, h / 512u) : 1u;
    const uint32_t stepX = (nPixels > 1500000ULL) ? std::max(1u, w / 512u) : 1u;
    for (uint32_t y = 0; y < h; y += stepY) {
        const uint16_t* row = rgba16 + static_cast<size_t>(y) * stridePx * 4u;
        for (uint32_t x = 0; x < w; x += stepX) {
            const uint32_t r8 = row[4u * x] >> 8;
            const uint32_t g8 = row[4u * x + 1] >> 8;
            const uint32_t b8 = row[4u * x + 2] >> 8;
            const uint32_t lum = (54u * r8 + 183u * g8 + 19u * b8) >> 8;
            hist[std::min(255u, lum)]++;
            total++;
        }
    }
    compute_hist_p50_p80(hist, total, outP50, outP80);
}

inline void write_rgba16_row_to_argb8888(
    const uint16_t* srcRow,
    uint8_t* dstRow,
    uint32_t width,
    const StaticSurroundCal& cal,
    const LeakDeltaOverlay* leak = nullptr,
    uint32_t globalY = 0,
    uint32_t fullH = 1
) {
    const bool hasLeak = (leak != nullptr && leak->active());
    if (!cal.active() && !hasLeak) {
        for (uint32_t x = 0; x < width; ++x) {
            dstRow[4u * x]     = static_cast<uint8_t>((static_cast<uint32_t>(srcRow[4u * x])     * 255u + 32767u) / 65535u);
            dstRow[4u * x + 1] = static_cast<uint8_t>((static_cast<uint32_t>(srcRow[4u * x + 1]) * 255u + 32767u) / 65535u);
            dstRow[4u * x + 2] = static_cast<uint8_t>((static_cast<uint32_t>(srcRow[4u * x + 2]) * 255u + 32767u) / 65535u);
            dstRow[4u * x + 3] = 255u;
        }
        return;
    }

    float fy = 0.0f;
    uint32_t ly0 = 0, ly1 = 0;
    float wy = 0.0f;
    uint32_t lw = 1;
    if (hasLeak) {
        lw = leak->w;
        const uint32_t lh = leak->h;
        fy = (fullH > 1u) ? (static_cast<float>(globalY) * static_cast<float>(lh - 1u) / static_cast<float>(fullH - 1u)) : 0.0f;
        ly0 = std::min(lh - 1u, static_cast<uint32_t>(fy));
        ly1 = std::min(lh - 1u, ly0 + 1u);
        wy = fy - static_cast<float>(ly0);
    }

    constexpr float inv65535 = 1.0f / 65535.0f;
    const float xScale = (hasLeak && width > 1u)
        ? (static_cast<float>(lw - 1u) / static_cast<float>(width - 1u))
        : 0.0f;

    for (uint32_t x = 0; x < width; ++x) {
        float r = static_cast<float>(srcRow[4u * x])     * inv65535;
        float g = static_cast<float>(srcRow[4u * x + 1]) * inv65535;
        float b = static_cast<float>(srcRow[4u * x + 2]) * inv65535;

        if (hasLeak) {
            const float fx = static_cast<float>(x) * xScale;
            const uint32_t lx0 = std::min(lw - 1u, static_cast<uint32_t>(fx));
            const uint32_t lx1 = std::min(lw - 1u, lx0 + 1u);
            const float wx = fx - static_cast<float>(lx0);
            const size_t i00 = (static_cast<size_t>(ly0) * lw + lx0) * 3u;
            const size_t i10 = (static_cast<size_t>(ly0) * lw + lx1) * 3u;
            const size_t i01 = (static_cast<size_t>(ly1) * lw + lx0) * 3u;
            const size_t i11 = (static_cast<size_t>(ly1) * lw + lx1) * 3u;
            const float w00 = (1.0f - wx) * (1.0f - wy);
            const float w10 = wx * (1.0f - wy);
            const float w01 = (1.0f - wx) * wy;
            const float w11 = wx * wy;
            const float dr = leak->rgb[i00] * w00 + leak->rgb[i10] * w10 + leak->rgb[i01] * w01 + leak->rgb[i11] * w11;
            const float dg = leak->rgb[i00 + 1] * w00 + leak->rgb[i10 + 1] * w10 + leak->rgb[i01 + 1] * w01 + leak->rgb[i11 + 1] * w11;
            const float db = leak->rgb[i00 + 2] * w00 + leak->rgb[i10 + 2] * w10 + leak->rgb[i01 + 2] * w01 + leak->rgb[i11 + 2] * w11;
            r = std::clamp(r + dr, 0.0f, 1.0f);
            g = std::clamp(g + dg, 0.0f, 1.0f);
            b = std::clamp(b + db, 0.0f, 1.0f);
        }

        float ro = r, go = g, bo = b;
        if (cal.active()) {
            // Unified BT.709 luminance with hue-preserving highlight roll-off
            const float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
            if (lum > 1e-5f) {
                const float targetL = eval_surround_luma(lum, cal);
                const float scale = targetL / lum;
                ro = r * scale;
                go = g * scale;
                bo = b * scale;
                const float maxC = std::max(ro, std::max(go, bo));
                if (maxC > 1.0f) {
                    const float denom = std::max(1e-5f, maxC - targetL);
                    const float blend = std::clamp((1.0f - targetL) / denom, 0.0f, 1.0f);
                    ro = targetL + (ro - targetL) * blend;
                    go = targetL + (go - targetL) * blend;
                    bo = targetL + (bo - targetL) * blend;
                }
            }
        }
        dstRow[4u * x]     = static_cast<uint8_t>(std::clamp(static_cast<int>(ro * 255.0f + 0.5f), 0, 255));
        dstRow[4u * x + 1] = static_cast<uint8_t>(std::clamp(static_cast<int>(go * 255.0f + 0.5f), 0, 255));
        dstRow[4u * x + 2] = static_cast<uint8_t>(std::clamp(static_cast<int>(bo * 255.0f + 0.5f), 0, 255));
        dstRow[4u * x + 3] = 255u;
    }
}

spk::Json build_open_params_obj(const std::string& base_json, bool is_linear_prophoto) {
    spk::Json obj = spk::Json::object();
    if (!base_json.empty()) {
        std::string parse_err;
        spk::Json parsed;
        if (spk::Json::parse(base_json, parsed, parse_err) && parsed.is_object()) {
            obj = std::move(parsed);
        }
    }
    if (is_linear_prophoto) {
        obj.set("input_color_space", spk::Json(std::string("ProPhoto RGB")));
        obj.set("input_cctf_decoding", spk::Json(false));
    } else {
        obj.set("input_color_space", spk::Json(std::string("sRGB")));
        obj.set("input_cctf_decoding", spk::Json(true));
    }
    obj.set("output_color_space", spk::Json(std::string("sRGB")));
    obj.set("output_cctf_encoding", spk::Json(true));
    obj.set("extended_dynamic_range", spk::Json(false));
    obj.set("striped", spk::Json(false));
    // CRITICAL: Match SpektraLab product defaults (`print_exposure_compensation = false`) so
    // `exposure_compensation_ev` actually moves finished print brightness AND multi-band export
    // matches `auto_exposure = true` preview with 0.00 EV error (fixes JPG >6.5MP overexposure!).
    obj.set("product_defaults", spk::Json(true));
    return obj;
}

std::string merge_open_params(const std::string& base_json, bool is_linear_prophoto) {
    return build_open_params_obj(base_json, is_linear_prophoto).dump();
}

bool decode_raw_fast_half_size(
    const std::string& pathStr,
    bool useCustomWb,
    double tempKelvin,
    double tint,
    std::vector<float>& outRgb,
    uint32_t& outW,
    uint32_t& outH,
    std::string& outModel,
    std::string& error
) {
    auto raw = std::make_unique<LibRaw>(LIBRAW_OPTIONS_NO_DATAERR_CALLBACK);
    auto& p = raw->imgdata.params;
    p.half_size = 1;
    p.user_qual = 0;
    p.four_color_rgb = 0;
    p.output_color = 4;
    p.output_bps = 16;
    p.gamm[0] = p.gamm[1] = 1.0;
    p.no_auto_bright = 1;
    p.no_auto_scale = 0;
    p.adjust_maximum_thr = 0.0f;
    p.bright = 1.0f;
    p.use_camera_wb = 1;
    p.use_auto_wb = 0;
    // use_camera_matrix = 3: ALWAYS use DNG embedded ColorMatrix even when use_camera_wb = 0 (custom RAW WB / 85B)!
    p.use_camera_matrix = 3;
    // Strictly match upstream spk::io::decode_raw_compatible (p.highlight = 0 -> dmin WB scaling)
    p.highlight = 0;

    int st = raw->open_file(pathStr.c_str());
    if (st != LIBRAW_SUCCESS) { error = std::string("RAW open: ") + LibRaw::strerror(st); return false; }

    if (useCustomWb) {
        std::array<float, 4> mul{};
        std::string wbErr;
        if (spkhost::multipliers_for(*raw, tempKelvin, tint, mul, wbErr)) {
            for (int c = 0; c < 4; ++c) p.user_mul[c] = mul[c];
            p.use_camera_wb = 0;
        }
    }

    st = raw->unpack();
    if (st != LIBRAW_SUCCESS) { error = std::string("RAW unpack: ") + LibRaw::strerror(st); return false; }
    st = raw->dcraw_process();
    if (st != LIBRAW_SUCCESS) { error = std::string("RAW process: ") + LibRaw::strerror(st); return false; }

    int imgSt = LIBRAW_SUCCESS;
    using ImagePtr = std::unique_ptr<libraw_processed_image_t, decltype(&LibRaw::dcraw_clear_mem)>;
    ImagePtr img(raw->dcraw_make_mem_image(&imgSt), &LibRaw::dcraw_clear_mem);
    if (imgSt != LIBRAW_SUCCESS || !img || img->bits != 16 || img->colors != 3 || img->width == 0 || img->height == 0) {
        error = "RAW half-size output invalid";
        return false;
    }

    outW = img->width;
    outH = img->height;
    outModel = raw->imgdata.idata.model;
    const size_t samples = static_cast<size_t>(outW) * static_cast<size_t>(outH) * 3u;
    outRgb.resize(samples);
    constexpr float inv65535 = 1.0f / 65535.0f;
    for (size_t i = 0; i < samples; ++i) {
        uint16_t v = 0;
        std::memcpy(&v, img->data + i * sizeof(uint16_t), sizeof(uint16_t));
        outRgb[i] = static_cast<float>(v) * inv65535;
    }
    return true;
}

bool compute_raw_wb_multipliers(
    const std::string& pathStr,
    double tempKelvin,
    double tint,
    std::array<float, 4>& outMul,
    std::string& error
) {
    auto raw = std::make_unique<LibRaw>(LIBRAW_OPTIONS_NO_DATAERR_CALLBACK);
    int st = raw->open_file(pathStr.c_str());
    if (st != LIBRAW_SUCCESS) { error = std::string("WB open: ") + LibRaw::strerror(st); return false; }
    return spkhost::multipliers_for(*raw, tempKelvin, tint, outMul, error);
}

void downsample_rgb(
    const float* src, uint32_t srcW, uint32_t srcH, uint32_t maxLongEdge,
    std::vector<float>& dst, uint32_t& dstW, uint32_t& dstH
) {
    const uint32_t longest = std::max(srcW, srcH);
    if (longest <= maxLongEdge) {
        dstW = srcW; dstH = srcH;
        dst.assign(src, src + static_cast<size_t>(srcW) * static_cast<size_t>(srcH) * 3u);
        return;
    }
    const double scale = static_cast<double>(maxLongEdge) / static_cast<double>(longest);
    dstW = std::max(16u, static_cast<uint32_t>(std::lround(srcW * scale)));
    dstH = std::max(16u, static_cast<uint32_t>(std::lround(srcH * scale)));
    dst.resize(static_cast<size_t>(dstW) * static_cast<size_t>(dstH) * 3u);

    if (srcW >= dstW * 2u || srcH >= dstH * 2u) {
        // Exact box/area average: 100% pixel coverage (zero aliasing on 36.4MP -> 1024px metering proxy!)
        for (uint32_t y = 0; y < dstH; ++y) {
            const uint32_t sy0 = static_cast<uint32_t>((static_cast<uint64_t>(y) * srcH) / dstH);
            const uint32_t sy1 = std::min(srcH, std::max(sy0 + 1u, static_cast<uint32_t>((static_cast<uint64_t>(y + 1u) * srcH) / dstH)));
            float* dRow = dst.data() + static_cast<size_t>(y) * dstW * 3u;
            for (uint32_t x = 0; x < dstW; ++x) {
                const uint32_t sx0 = static_cast<uint32_t>((static_cast<uint64_t>(x) * srcW) / dstW);
                const uint32_t sx1 = std::min(srcW, std::max(sx0 + 1u, static_cast<uint32_t>((static_cast<uint64_t>(x + 1u) * srcW) / dstW)));
                double accR = 0.0, accG = 0.0, accB = 0.0;
                const uint32_t cnt = (sy1 - sy0) * (sx1 - sx0);
                for (uint32_t sy = sy0; sy < sy1; ++sy) {
                    const float* sRow = src + static_cast<size_t>(sy) * srcW * 3u;
                    for (uint32_t sx = sx0; sx < sx1; ++sx) {
                        accR += sRow[3u * sx];
                        accG += sRow[3u * sx + 1];
                        accB += sRow[3u * sx + 2];
                    }
                }
                const float invCnt = 1.0f / static_cast<float>(std::max(1u, cnt));
                dRow[3u * x]     = static_cast<float>(accR) * invCnt;
                dRow[3u * x + 1] = static_cast<float>(accG) * invCnt;
                dRow[3u * x + 2] = static_cast<float>(accB) * invCnt;
            }
        }
    } else {
        // Center-aligned bilinear interpolation (eliminates nearest-neighbor aliasing on 2400/2560/2800px RAW!)
        const float scaleX = static_cast<float>(srcW) / static_cast<float>(dstW);
        const float scaleY = static_cast<float>(srcH) / static_cast<float>(dstH);
        for (uint32_t y = 0; y < dstH; ++y) {
            const float fy = std::clamp((static_cast<float>(y) + 0.5f) * scaleY - 0.5f, 0.0f, static_cast<float>(srcH - 1u));
            const uint32_t sy0 = static_cast<uint32_t>(fy);
            const uint32_t sy1 = std::min(srcH - 1u, sy0 + 1u);
            const float wy = fy - static_cast<float>(sy0);
            const float* sRow0 = src + static_cast<size_t>(sy0) * srcW * 3u;
            const float* sRow1 = src + static_cast<size_t>(sy1) * srcW * 3u;
            float* dRow = dst.data() + static_cast<size_t>(y) * dstW * 3u;
            for (uint32_t x = 0; x < dstW; ++x) {
                const float fx = std::clamp((static_cast<float>(x) + 0.5f) * scaleX - 0.5f, 0.0f, static_cast<float>(srcW - 1u));
                const uint32_t sx0 = static_cast<uint32_t>(fx);
                const uint32_t sx1 = std::min(srcW - 1u, sx0 + 1u);
                const float wx = fx - static_cast<float>(sx0);
                const float w00 = (1.0f - wx) * (1.0f - wy);
                const float w10 = wx * (1.0f - wy);
                const float w01 = (1.0f - wx) * wy;
                const float w11 = wx * wy;
                dRow[3u * x]     = sRow0[3u * sx0]     * w00 + sRow0[3u * sx1]     * w10 + sRow1[3u * sx0]     * w01 + sRow1[3u * sx1]     * w11;
                dRow[3u * x + 1] = sRow0[3u * sx0 + 1] * w00 + sRow0[3u * sx1 + 1] * w10 + sRow1[3u * sx0 + 1] * w01 + sRow1[3u * sx1 + 1] * w11;
                dRow[3u * x + 2] = sRow0[3u * sx0 + 2] * w00 + sRow0[3u * sx1 + 2] * w10 + sRow1[3u * sx0 + 2] * w01 + sRow1[3u * sx1 + 2] * w11;
            }
        }
    }
}

void smooth_leak_overlay_3x3(LeakDeltaOverlay& leak) {
    if (!leak.active()) return;
    const uint32_t w = leak.w;
    const uint32_t h = leak.h;
    std::vector<float> tmp(leak.rgb.size(), 0.0f);
    for (uint32_t y = 0; y < h; ++y) {
        const size_t row = static_cast<size_t>(y) * w;
        for (uint32_t x = 0; x < w; ++x) {
            const uint32_t xm = (x > 0u) ? (x - 1u) : 0u;
            const uint32_t xp = std::min(w - 1u, x + 1u);
            for (size_t c = 0; c < 3u; ++c) {
                tmp[(row + x) * 3u + c] = 0.25f * leak.rgb[(row + xm) * 3u + c]
                    + 0.50f * leak.rgb[(row + x) * 3u + c]
                    + 0.25f * leak.rgb[(row + xp) * 3u + c];
            }
        }
    }
    for (uint32_t y = 0; y < h; ++y) {
        const uint32_t ym = (y > 0u) ? (y - 1u) : 0u;
        const uint32_t yp = std::min(h - 1u, y + 1u);
        for (uint32_t x = 0; x < w; ++x) {
            for (size_t c = 0; c < 3u; ++c) {
                leak.rgb[(static_cast<size_t>(y) * w + x) * 3u + c] =
                    0.25f * tmp[(static_cast<size_t>(ym) * w + x) * 3u + c]
                    + 0.50f * tmp[(static_cast<size_t>(y) * w + x) * 3u + c]
                    + 0.25f * tmp[(static_cast<size_t>(yp) * w + x) * 3u + c];
            }
        }
    }
}

/**
 * Prepares deterministic multi-band parameters ONLY for > 5.5MP tiled exports:
 * 1. If `auto_exposure == true`: locks a single global `exposure_compensation_ev` (preserving push/pull EV offset!)
 *    matching whole-frame `auto_exposure = true` on a 1024px proxy so bands join seamlessly with exact preview parity.
 * 2. If `leak_kind != "off"`: captures the smooth full-frame light-leak delta on the 1024px proxy so 36.4MP exports
 *    retain 100% WYSIWYG physical light leaks with zero horizontal band seams!
 */
void prepare_multiband_export(
    const std::vector<float>& calRgb,
    uint32_t calW,
    uint32_t calH,
    spk::Json& baseParams,
    LeakDeltaOverlay& outLeak
) {
    if (!baseParams.has("grain_seed")) {
        baseParams.set("grain_seed", spk::Json(double(1337)));
    }
    const bool needAutoExp = baseParams.at("auto_exposure").as_bool(false);
    const std::string leakDump = baseParams.has("leak_kind") ? baseParams.at("leak_kind").dump() : "\"off\"";
    const bool hasLightLeak = (leakDump.find("off") == std::string::npos && leakDump != "\"\"" && leakDump != "null");
    const double initialUserEv = baseParams.at("exposure_compensation_ev").as_double(0.0);

    spk_image calImg{};
    calImg.data = calRgb.data();
    calImg.width = calW;
    calImg.height = calH;
    calImg.channels = 3;

    auto renderProxyRgba16 = [&](const spk::Json& paramsObj, std::vector<uint16_t>& outPixels, uint32_t& oW, uint32_t& oH) -> bool {
        char* openRep = nullptr;
        const std::string jStr = paramsObj.dump();
        spk_session* s = spk_open(g_engine, &calImg, jStr.c_str(), &openRep);
        if (openRep) spk_string_free(openRep);
        if (!s) return false;
        spk_result res{};
        bool ok = false;
        if (spk_render(s, "full", &res) == SPK_OK && res.rgba16 && res.width > 0 && res.height > 0) {
            oW = res.width;
            oH = res.height;
            const uint32_t stridePx = res.row_stride_px >= oW ? res.row_stride_px : oW;
            outPixels.resize(static_cast<size_t>(oW) * static_cast<size_t>(oH) * 4u);
            for (uint32_t y = 0; y < oH; ++y) {
                std::memcpy(
                    outPixels.data() + static_cast<size_t>(y) * oW * 4u,
                    res.rgba16 + static_cast<size_t>(y) * stridePx * 4u,
                    static_cast<size_t>(oW) * 4u * sizeof(uint16_t)
                );
            }
            ok = true;
        }
        spk_result_free(&res);
        spk_session_release(s);
        spk_trim_pool(g_engine, 0);
        return ok;
    };

    if (needAutoExp) {
        spk::Json autoRefParams = baseParams;
        autoRefParams.set("glare_active", spk::Json(false));
        autoRefParams.set("leak_kind", spk::Json(std::string("off")));
        autoRefParams.set("grain_active", spk::Json(false));

        char* openRep = nullptr;
        const std::string initJson = autoRefParams.dump();
        spk_session* solveSess = spk_open(g_engine, &calImg, initJson.c_str(), &openRep);
        if (openRep) spk_string_free(openRep);
        double curEv = initialUserEv;
        bool solvedOk = false;
        if (solveSess) {
            char* solveReply = nullptr;
            if (spk_solve(solveSess, "exposure", &solveReply) == SPK_OK && solveReply) {
                spk::Json parsed;
                std::string perr;
                if (spk::Json::parse(solveReply, parsed, perr) && parsed.is_object()) {
                    const spk::Json& sp = parsed.has("solved_params") ? parsed.at("solved_params") : parsed;
                    if (sp.at("exposure_compensation_ev").is_number()) {
                        // With `product_defaults = true` (`print_exposure_compensation = false`),
                        // `node_auto_exposure(solvedEv)` + `node_upsample_expose(initialUserEv)` is
                        // mathematically identical to `auto_exposure = false` with `solvedEv + initialUserEv`!
                        const double solvedEv = sp.at("exposure_compensation_ev").as_double(0.0);
                        curEv = std::clamp(solvedEv + initialUserEv, -8.0, 8.0);
                        solvedOk = true;
                    }
                }
            }
            if (solveReply) spk_string_free(solveReply);
            spk_session_release(solveSess);
            spk_trim_pool(g_engine, 0);
        }

        baseParams.set("auto_exposure", spk::Json(false));
        baseParams.set("exposure_compensation_ev", spk::Json(curEv));

        // Fallback iterative convergence ONLY if spk_solve("exposure") failed to produce a numeric EV
        if (!solvedOk) {
            std::vector<uint16_t> autoRefPx;
            uint32_t rw = 0, rh = 0;
            float targetAutoP50 = -1.0f;
            float targetAutoP80 = -1.0f;
            if (renderProxyRgba16(autoRefParams, autoRefPx, rw, rh)) {
                compute_rgba16_p50_p80_bt709(autoRefPx.data(), rw, rh, rw, targetAutoP50, targetAutoP80);
            }
            if (targetAutoP50 >= 0.0f && targetAutoP80 >= 0.005f) {
                const float targetAnchor = (targetAutoP50 < 0.06f)
                    ? targetAutoP80
                    : ((targetAutoP80 > 0.88f) ? targetAutoP50 : (0.65f * targetAutoP50 + 0.35f * targetAutoP80));
                spk::Json testParams = baseParams;
                testParams.set("glare_active", spk::Json(false));
                testParams.set("leak_kind", spk::Json(std::string("off")));
                testParams.set("grain_active", spk::Json(false));
                for (int iter = 0; iter < 5; ++iter) {
                    std::vector<uint16_t> testPx;
                    uint32_t tw = 0, th = 0;
                    if (!renderProxyRgba16(testParams, testPx, tw, th)) break;
                    float testP50 = 0.45f, testP80 = 0.72f;
                    compute_rgba16_p50_p80_bt709(testPx.data(), tw, th, tw, testP50, testP80);
                    const float testAnchor = (targetAutoP50 < 0.06f)
                        ? testP80
                        : ((targetAutoP80 > 0.88f) ? testP50 : (0.65f * testP50 + 0.35f * testP80));
                    if (std::abs(testAnchor - targetAnchor) < 0.005f) break;
                    const double deltaEv = std::clamp(
                        1.1 * std::log2(double(std::max(0.005f, targetAnchor)) / double(std::max(0.005f, testAnchor))),
                        -2.0, 2.0
                    );
                    curEv = std::clamp(curEv + deltaEv, -8.0, 8.0);
                    baseParams.set("exposure_compensation_ev", spk::Json(curEv));
                    testParams.set("exposure_compensation_ev", spk::Json(curEv));
                }
            }
        }
    }

    if (hasLightLeak) {
        spk::Json withLeakParams = baseParams;
        withLeakParams.set("glare_active", spk::Json(false));
        withLeakParams.set("grain_active", spk::Json(false));
        spk::Json noLeakParams = withLeakParams;
        noLeakParams.set("leak_kind", spk::Json(std::string("off")));

        std::vector<uint16_t> pxWith, pxWithout;
        uint32_t w1 = 0, h1 = 0, w2 = 0, h2 = 0;
        if (renderProxyRgba16(withLeakParams, pxWith, w1, h1) &&
            renderProxyRgba16(noLeakParams, pxWithout, w2, h2) &&
            w1 == w2 && h1 == h2 && w1 >= 2 && h1 >= 2) {
            outLeak.w = w1;
            outLeak.h = h1;
            outLeak.rgb.resize(static_cast<size_t>(w1) * static_cast<size_t>(h1) * 3u);
            constexpr float inv65535 = 1.0f / 65535.0f;
            const size_t nPx = static_cast<size_t>(w1) * static_cast<size_t>(h1);
            for (size_t i = 0; i < nPx; ++i) {
                // Signed delta preserves negative DIR/print color shifts (no washed-out positive-only clip!)
                outLeak.rgb[3u * i]     = (static_cast<float>(pxWith[4u * i])     - static_cast<float>(pxWithout[4u * i]))     * inv65535;
                outLeak.rgb[3u * i + 1] = (static_cast<float>(pxWith[4u * i + 1]) - static_cast<float>(pxWithout[4u * i + 1])) * inv65535;
                outLeak.rgb[3u * i + 2] = (static_cast<float>(pxWith[4u * i + 2]) - static_cast<float>(pxWithout[4u * i + 2])) * inv65535;
            }
            smooth_leak_overlay_3x3(outLeak);
        }
    }

    baseParams.set("glare_active", spk::Json(false));
    baseParams.set("leak_kind", spk::Json(std::string("off")));
}

jobject render_full_rgb_tiled(
    JNIEnv* env,
    const float* fullRgb,
    uint32_t W,
    uint32_t H,
    bool isLinearProphoto,
    const std::string& paramsIn,
    int surroundMode
) {
    if (!g_engine || !fullRgb || W == 0 || H == 0) {
        g_last_error = "暗房引擎或输入图像无效";
        return nullptr;
    }

    const StaticSurroundCal cal = make_static_surround_cal(surroundMode);
    spk::Json baseParams = build_open_params_obj(paramsIn, isLinearProphoto);
    const uint64_t totalPixels = static_cast<uint64_t>(W) * static_cast<uint64_t>(H);
    constexpr uint64_t kMaxBandPixels = 6500000ULL;

    if (totalPixels <= kMaxBandPixels) {
        spk_image img{};
        img.data = fullRgb; img.width = W; img.height = H; img.channels = 3;

        char* openReply = nullptr;
        const std::string openJson = baseParams.dump();
        spk_session* sess = spk_open(g_engine, &img, openJson.c_str(), &openReply);
        if (openReply) spk_string_free(openReply);
        if (!sess) {
            const char* e = spk_last_error(g_engine);
            g_last_error = (e && *e) ? e : "spk_open failed";
            return nullptr;
        }

        spk_result res{};
        const spk_status st = spk_render(sess, "full", &res);
        if (st != SPK_OK || !res.rgba16 || res.width != W || res.height != H) {
            const char* e = spk_last_error(g_engine);
            g_last_error = (e && *e) ? e : "spk_render(full) failed";
            spk_result_free(&res); spk_session_release(sess); spk_trim_pool(g_engine, 0);
            return nullptr;
        }

        jobject outBmp = create_argb8888_bitmap(env, W, H);
        ScopedBitmapLock dstLock;
        if (!outBmp || !dstLock.lock(env, outBmp)) {
            g_last_error = "无法分配或写入输出 Bitmap";
            spk_result_free(&res); spk_session_release(sess); spk_trim_pool(g_engine, 0);
            return nullptr;
        }

        const uint32_t stridePx = res.row_stride_px >= W ? res.row_stride_px : W;
        auto* dstBase = static_cast<uint8_t*>(dstLock.pixels);
        for (uint32_t y = 0; y < H; ++y) {
            const uint16_t* srcRow = res.rgba16 + static_cast<size_t>(y) * stridePx * 4u;
            uint8_t* dstRow = dstBase + static_cast<size_t>(y) * dstLock.info.stride;
            write_rgba16_row_to_argb8888(srcRow, dstRow, W, cal);
        }
        dstLock.unlock();
        spk_result_free(&res); spk_session_release(sess); spk_trim_pool(g_engine, 0);
        return outBmp;
    }

    std::vector<float> calRgb;
    uint32_t calW = 0, calH = 0;
    downsample_rgb(fullRgb, W, H, 1024u, calRgb, calW, calH);
    LeakDeltaOverlay leakOverlay{};
    prepare_multiband_export(calRgb, calW, calH, baseParams, leakOverlay);
    calRgb.clear();
    calRgb.shrink_to_fit();

    const double baseFormatMm = baseParams.at("film_format_mm").as_double(36.0);
    const int64_t baseGrainSeed = baseParams.has("grain_seed")
        ? static_cast<int64_t>(baseParams.at("grain_seed").as_double(1337.0))
        : 1337LL;
    const uint32_t fullLongEdge = std::max(W, H);

    jobject outBmp = create_argb8888_bitmap(env, W, H);
    if (!outBmp) { g_last_error = "无法分配全分辨率输出 Bitmap（内存不足）"; return nullptr; }
    ScopedBitmapLock dstLock;
    if (!dstLock.lock(env, outBmp)) {
        g_last_error = "无法锁定全分辨率输出 Bitmap";
        return nullptr;
    }

    const uint32_t halo = (W > 9000u) ? 96u : 192u;
    const uint32_t maxBandH = std::max(256u, static_cast<uint32_t>(kMaxBandPixels / std::max(1u, W)));
    const uint32_t coreH = (maxBandH > 2u * halo + 64u) ? (maxBandH - 2u * halo) : std::max(128u, maxBandH / 2u);

    LOGI("Tiled full-res Spektra export %ux%u: coreH=%u, halo=%u, surround=%d", W, H, coreH, halo, surroundMode);

    auto* dstBase = static_cast<uint8_t*>(dstLock.pixels);
    const LeakDeltaOverlay* leakPtr = leakOverlay.active() ? &leakOverlay : nullptr;
    bool allOk = true;
    int64_t bandIdx = 0;

    for (uint32_t y0 = 0; y0 < H; y0 += coreH) {
        const uint32_t y1 = std::min(H, y0 + coreH);
        const uint32_t srcY0 = (y0 > halo) ? (y0 - halo) : 0u;
        const uint32_t srcY1 = std::min(H, y1 + halo);
        const uint32_t bandH = srcY1 - srcY0;

        const uint32_t bandLongEdge = std::max(W, bandH);
        const double scaledFormatMm = std::clamp(
            baseFormatMm * (double(bandLongEdge) / double(fullLongEdge)),
            3.0, 300.0
        );
        const int64_t bandSeed = std::max<int64_t>(1LL, (baseGrainSeed + bandIdx * 7919LL) % 2147483647LL);
        ++bandIdx;
        spk::Json bandParams = baseParams;
        bandParams.set("film_format_mm", spk::Json(scaledFormatMm));
        bandParams.set("grain_seed", spk::Json(static_cast<double>(bandSeed)));

        spk_image bandImg{};
        bandImg.data = fullRgb + static_cast<size_t>(srcY0) * W * 3u;
        bandImg.width = W; bandImg.height = bandH; bandImg.channels = 3;

        char* openReply = nullptr;
        const std::string bandJson = bandParams.dump();
        spk_session* bandSess = spk_open(g_engine, &bandImg, bandJson.c_str(), &openReply);
        if (openReply) spk_string_free(openReply);
        if (!bandSess) {
            const char* e = spk_last_error(g_engine);
            g_last_error = (e && *e) ? e : "分块暗房会话打开失败";
            allOk = false;
            break;
        }

        spk_result res{};
        const spk_status st = spk_render(bandSess, "full", &res);
        if (st != SPK_OK || !res.rgba16 || res.width != W || res.height != bandH) {
            const char* e = spk_last_error(g_engine);
            g_last_error = (e && *e) ? e : "分块暗房渲染失败";
            spk_result_free(&res); spk_session_release(bandSess); spk_trim_pool(g_engine, 0);
            allOk = false;
            break;
        }

        const uint32_t stridePx = res.row_stride_px >= W ? res.row_stride_px : W;
        const uint32_t localStart = y0 - srcY0;
        const uint32_t copyRows = y1 - y0;

        for (uint32_t r = 0; r < copyRows; ++r) {
            const uint16_t* srcRow = res.rgba16 + static_cast<size_t>(localStart + r) * stridePx * 4u;
            uint8_t* dstRow = dstBase + static_cast<size_t>(y0 + r) * dstLock.info.stride;
            write_rgba16_row_to_argb8888(srcRow, dstRow, W, cal, leakPtr, y0 + r, H);
        }

        spk_result_free(&res);
        spk_session_release(bandSess);
        spk_trim_pool(g_engine, 0);
    }

    dstLock.unlock();
    return allOk ? outBmp : nullptr;
}

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeInitEngine(
    JNIEnv* env, jobject /*thiz*/, jstring jResourcesDir
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    if (g_engine) {
        const char* caps = spk_capabilities(g_engine);
        return env->NewStringUTF((std::string("OK|") + (caps ? caps : "{}")).c_str());
    }
    const std::string resDir = jstring_to_utf8(env, jResourcesDir);
    g_engine = spk_engine_create(resDir.c_str(), nullptr);
    if (!g_engine) {
        const char* err = spk_last_error(nullptr);
        g_last_error = (err && *err) ? err : "spk_engine_create failed (no Vulkan compute device)";
        return env->NewStringUTF((std::string("ERR|") + g_last_error).c_str());
    }
    const char* caps = spk_capabilities(g_engine);
    return env->NewStringUTF((std::string("OK|") + (caps ? caps : "{}")).c_str());
}

JNIEXPORT jstring JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeGetLastError(
    JNIEnv* env, jobject /*thiz*/
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    if (!g_last_error.empty()) return env->NewStringUTF(g_last_error.c_str());
    const char* engErr = g_engine ? spk_last_error(g_engine) : spk_last_error(nullptr);
    return env->NewStringUTF(engErr ? engErr : "");
}

JNIEXPORT jstring JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeReadRawAsShotWb(
    JNIEnv* env, jobject /*thiz*/, jstring jFilePath
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    const std::string pathStr = jstring_to_utf8(env, jFilePath);
    auto raw = std::make_unique<LibRaw>(LIBRAW_OPTIONS_NO_DATAERR_CALLBACK);
    int st = raw->open_file(pathStr.c_str());
    if (st != LIBRAW_SUCCESS) return env->NewStringUTF("ERR|open failed");
    double kelvin = 5500.0, tint = 0.0;
    if (!spkhost::as_shot_temperature_tint(*raw, kelvin, tint)) return env->NewStringUTF("OK|5500|0");
    char buf[96];
    std::snprintf(buf, sizeof(buf), "OK|%.0f|%.1f", std::clamp(kelvin, 2200.0, 12000.0), std::clamp(tint, -100.0, 100.0));
    return env->NewStringUTF(buf);
}

JNIEXPORT jlong JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeOpenRawFile(
    JNIEnv* env, jobject /*thiz*/,
    jstring jFilePath,
    jboolean useHeadroom,
    jboolean halfSize,
    jboolean useCustomWb,
    jdouble tempKelvin,
    jdouble tint,
    jstring jParamsJson
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    if (!g_engine) { g_last_error = "SpektraLab 引擎尚未初始化"; return 0L; }

    const std::string pathStr = jstring_to_utf8(env, jFilePath);
    const std::string paramsIn = jstring_to_utf8(env, jParamsJson);

    try {
        std::vector<float> rgb;
        uint32_t decW = 0, decH = 0;
        std::string modelName, err;
        bool ok = false;

        if (halfSize == JNI_TRUE) {
            ok = decode_raw_fast_half_size(
                pathStr, useCustomWb == JNI_TRUE, tempKelvin, tint,
                rgb, decW, decH, modelName, err
            );
        } else {
            spk::io::DecodedRaw decoded;
            if (useCustomWb == JNI_TRUE) {
                std::array<float, 4> userMul{};
                std::string wbErr;
                if (compute_raw_wb_multipliers(pathStr, tempKelvin, tint, userMul, wbErr)) {
                    ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), &userMul, decoded, err);
                } else {
                    ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), decoded, err);
                }
            } else if (useHeadroom == JNI_TRUE) {
                ok = spk::io::decode_raw_headroom(std::filesystem::path(pathStr), decoded, err);
                if (!ok) { err.clear(); ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), decoded, err); }
            } else {
                ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), decoded, err);
            }
            if (ok) {
                decW = decoded.width; decH = decoded.height; modelName = decoded.metadata.model;
                rgb = std::move(decoded.rgb);
            }
        }

        if (!ok || decW == 0 || decH == 0 || rgb.empty()) {
            g_last_error = "LibRaw 解码失败: " + err;
            return 0L;
        }

        std::vector<float> sessionRgb;
        const float* uploadPtr = rgb.data();
        uint32_t uploadW = decW, uploadH = decH;
        if (halfSize == JNI_TRUE && std::max(decW, decH) > 1800u) {
            downsample_rgb(rgb.data(), decW, decH, 1800u, sessionRgb, uploadW, uploadH);
            uploadPtr = sessionRgb.data();
        }

        const std::string mergedJson = merge_open_params(paramsIn, true);
        spk_image img{};
        img.data = uploadPtr; img.width = uploadW; img.height = uploadH; img.channels = 3;

        char* reply = nullptr;
        spk_session* sess = spk_open(g_engine, &img, mergedJson.c_str(), &reply);
        if (reply) spk_string_free(reply);
        if (!sess) {
            const char* e = spk_last_error(g_engine);
            g_last_error = (e && *e) ? e : "spk_open RAW session failed";
            return 0L;
        }

        auto holder = std::make_unique<SessionHolder>();
        holder->session = sess;
        holder->width = uploadW;
        holder->height = uploadH;
        holder->is_raw = true;
        holder->is_half_size = (halfSize == JNI_TRUE);
        holder->camera_model = modelName;
        return register_session_locked(std::move(holder));
    } catch (const std::bad_alloc&) {
        g_last_error = "打开 RAW 会话时内存不足";
        return 0L;
    }
}

JNIEXPORT jlong JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeOpenBitmap(
    JNIEnv* env, jobject /*thiz*/, jobject jBitmap, jstring jParamsJson
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    if (!g_engine || !jBitmap) { g_last_error = "SpektraLab 引擎或位图为空"; return 0L; }

    try {
        ScopedBitmapLock srcLock;
        if (!srcLock.lock(env, jBitmap) ||
            srcLock.info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
            srcLock.info.width == 0 || srcLock.info.height == 0) {
            g_last_error = "Bitmap 格式必须为 ARGB_8888";
            return 0L;
        }

        const uint32_t w = srcLock.info.width;
        const uint32_t h = srcLock.info.height;
        std::vector<float> rgb(static_cast<size_t>(w) * static_cast<size_t>(h) * 3u);
        constexpr float inv255 = 1.0f / 255.0f;
        const auto* srcBase = static_cast<const uint8_t*>(srcLock.pixels);
        for (uint32_t y = 0; y < h; ++y) {
            const uint8_t* row = srcBase + static_cast<size_t>(y) * srcLock.info.stride;
            float* dst = rgb.data() + static_cast<size_t>(y) * w * 3u;
            for (uint32_t x = 0; x < w; ++x) {
                dst[3u * x]     = static_cast<float>(row[4u * x])     * inv255;
                dst[3u * x + 1] = static_cast<float>(row[4u * x + 1]) * inv255;
                dst[3u * x + 2] = static_cast<float>(row[4u * x + 2]) * inv255;
            }
        }
        srcLock.unlock();

        const std::string paramsIn = jstring_to_utf8(env, jParamsJson);
        const std::string mergedJson = merge_open_params(paramsIn, false);
        spk_image img{};
        img.data = rgb.data(); img.width = w; img.height = h; img.channels = 3;

        char* reply = nullptr;
        spk_session* sess = spk_open(g_engine, &img, mergedJson.c_str(), &reply);
        if (reply) spk_string_free(reply);
        if (!sess) {
            const char* e = spk_last_error(g_engine);
            g_last_error = (e && *e) ? e : "spk_open Bitmap session failed";
            return 0L;
        }

        auto holder = std::make_unique<SessionHolder>();
        holder->session = sess;
        holder->width = w;
        holder->height = h;
        holder->is_raw = false;
        return register_session_locked(std::move(holder));
    } catch (const std::bad_alloc&) {
        g_last_error = "打开预览位图会话时内存不足";
        return 0L;
    }
}

JNIEXPORT jobject JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeRenderBitmapFullTiled(
    JNIEnv* env, jobject /*thiz*/, jobject jBitmap, jstring jParamsJson, jint surroundMode
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    if (!g_engine || !jBitmap) { g_last_error = "SpektraLab 引擎或位图为空"; return nullptr; }

    try {
        ScopedBitmapLock srcLock;
        if (!srcLock.lock(env, jBitmap) ||
            srcLock.info.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
            srcLock.info.width == 0 || srcLock.info.height == 0) {
            g_last_error = "Bitmap 格式必须为 ARGB_8888";
            return nullptr;
        }

        const uint32_t W = srcLock.info.width;
        const uint32_t H = srcLock.info.height;
        const uint32_t srcStride = srcLock.info.stride;
        const uint64_t totalPixels = static_cast<uint64_t>(W) * static_cast<uint64_t>(H);
        constexpr uint64_t kMaxBandPixels = 6500000ULL;
        const std::string paramsIn = jstring_to_utf8(env, jParamsJson);

        constexpr float inv255 = 1.0f / 255.0f;
        const auto* srcBase = static_cast<const uint8_t*>(srcLock.pixels);

        if (totalPixels <= kMaxBandPixels) {
            std::vector<float> rgb(static_cast<size_t>(W) * static_cast<size_t>(H) * 3u);
            for (uint32_t y = 0; y < H; ++y) {
                const uint8_t* row = srcBase + static_cast<size_t>(y) * srcStride;
                float* dst = rgb.data() + static_cast<size_t>(y) * W * 3u;
                for (uint32_t x = 0; x < W; ++x) {
                    dst[3u * x]     = static_cast<float>(row[4u * x])     * inv255;
                    dst[3u * x + 1] = static_cast<float>(row[4u * x + 1]) * inv255;
                    dst[3u * x + 2] = static_cast<float>(row[4u * x + 2]) * inv255;
                }
            }
            srcLock.unlock();
            return render_full_rgb_tiled(env, rgb.data(), W, H, false, paramsIn, surroundMode);
        }

        const StaticSurroundCal cal = make_static_surround_cal(surroundMode);
        spk::Json baseParams = build_open_params_obj(paramsIn, false);
        const uint32_t longest = std::max(W, H);
        const double sc = (longest > 1024u) ? (1024.0 / double(longest)) : 1.0;
        const uint32_t calW = std::max(16u, static_cast<uint32_t>(std::lround(W * sc)));
        const uint32_t calH = std::max(16u, static_cast<uint32_t>(std::lround(H * sc)));
        std::vector<float> calRgb(static_cast<size_t>(calW) * static_cast<size_t>(calH) * 3u);
        // Exact box/area-average calibration proxy (100% pixel coverage, zero metering aliasing!)
        for (uint32_t y = 0; y < calH; ++y) {
            const uint32_t sy0 = static_cast<uint32_t>((uint64_t(y) * H) / calH);
            const uint32_t sy1 = std::min(H, std::max(sy0 + 1u, static_cast<uint32_t>((uint64_t(y + 1u) * H) / calH)));
            float* dRow = calRgb.data() + static_cast<size_t>(y) * calW * 3u;
            for (uint32_t x = 0; x < calW; ++x) {
                const uint32_t sx0 = static_cast<uint32_t>((uint64_t(x) * W) / calW);
                const uint32_t sx1 = std::min(W, std::max(sx0 + 1u, static_cast<uint32_t>((uint64_t(x + 1u) * W) / calW)));
                uint64_t accR = 0, accG = 0, accB = 0;
                const uint32_t cnt = (sy1 - sy0) * (sx1 - sx0);
                for (uint32_t sy = sy0; sy < sy1; ++sy) {
                    const uint8_t* sRow = srcBase + static_cast<size_t>(sy) * srcStride;
                    for (uint32_t sx = sx0; sx < sx1; ++sx) {
                        accR += sRow[4u * sx];
                        accG += sRow[4u * sx + 1];
                        accB += sRow[4u * sx + 2];
                    }
                }
                const float invScale = inv255 / static_cast<float>(std::max(1u, cnt));
                dRow[3u * x]     = static_cast<float>(accR) * invScale;
                dRow[3u * x + 1] = static_cast<float>(accG) * invScale;
                dRow[3u * x + 2] = static_cast<float>(accB) * invScale;
            }
        }
        LeakDeltaOverlay leakOverlay{};
        prepare_multiband_export(calRgb, calW, calH, baseParams, leakOverlay);
        calRgb.clear();
        calRgb.shrink_to_fit();

        const double baseFormatMm = baseParams.at("film_format_mm").as_double(36.0);
        const int64_t baseGrainSeed = baseParams.has("grain_seed")
            ? static_cast<int64_t>(baseParams.at("grain_seed").as_double(1337.0))
            : 1337LL;
        const uint32_t fullLongEdge = std::max(W, H);

        jobject outBmp = create_argb8888_bitmap(env, W, H);
        if (!outBmp) {
            g_last_error = "无法分配全分辨率输出 Bitmap（内存不足）";
            return nullptr;
        }
        ScopedBitmapLock dstLock;
        if (!dstLock.lock(env, outBmp)) {
            g_last_error = "无法锁定全分辨率输出 Bitmap";
            return nullptr;
        }

        const uint32_t halo = (W > 9000u) ? 96u : 192u;
        const uint32_t maxBandH = std::max(256u, static_cast<uint32_t>(kMaxBandPixels / std::max(1u, W)));
        const uint32_t coreH = (maxBandH > 2u * halo + 64u) ? (maxBandH - 2u * halo) : std::max(128u, maxBandH / 2u);
        auto* dstBase = static_cast<uint8_t*>(dstLock.pixels);
        const LeakDeltaOverlay* leakPtr = leakOverlay.active() ? &leakOverlay : nullptr;
        std::vector<float> bandRgb;
        bool allOk = true;
        int64_t bandIdx = 0;

        for (uint32_t y0 = 0; y0 < H; y0 += coreH) {
            const uint32_t y1 = std::min(H, y0 + coreH);
            const uint32_t srcY0 = (y0 > halo) ? (y0 - halo) : 0u;
            const uint32_t srcY1 = std::min(H, y1 + halo);
            const uint32_t bandH = srcY1 - srcY0;

            bandRgb.resize(static_cast<size_t>(W) * static_cast<size_t>(bandH) * 3u);
            for (uint32_t r = 0; r < bandH; ++r) {
                const uint8_t* sRow = srcBase + static_cast<size_t>(srcY0 + r) * srcStride;
                float* dRow = bandRgb.data() + static_cast<size_t>(r) * W * 3u;
                for (uint32_t x = 0; x < W; ++x) {
                    dRow[3u * x]     = static_cast<float>(sRow[4u * x])     * inv255;
                    dRow[3u * x + 1] = static_cast<float>(sRow[4u * x + 1]) * inv255;
                    dRow[3u * x + 2] = static_cast<float>(sRow[4u * x + 2]) * inv255;
                }
            }

            const uint32_t bandLongEdge = std::max(W, bandH);
            const double scaledFormatMm = std::clamp(baseFormatMm * (double(bandLongEdge) / double(fullLongEdge)), 3.0, 300.0);
            const int64_t bandSeed = std::max<int64_t>(1LL, (baseGrainSeed + bandIdx * 7919LL) % 2147483647LL);
            ++bandIdx;
            spk::Json bandParams = baseParams;
            bandParams.set("film_format_mm", spk::Json(scaledFormatMm));
            bandParams.set("grain_seed", spk::Json(static_cast<double>(bandSeed)));

            spk_image bandImg{};
            bandImg.data = bandRgb.data(); bandImg.width = W; bandImg.height = bandH; bandImg.channels = 3;

            char* openReply = nullptr;
            const std::string bandJson = bandParams.dump();
            spk_session* bandSess = spk_open(g_engine, &bandImg, bandJson.c_str(), &openReply);
            if (openReply) spk_string_free(openReply);
            if (!bandSess) {
                const char* e = spk_last_error(g_engine);
                g_last_error = (e && *e) ? e : "分块暗房会话打开失败";
                allOk = false;
                break;
            }

            spk_result res{};
            const spk_status st = spk_render(bandSess, "full", &res);
            if (st != SPK_OK || !res.rgba16 || res.width != W || res.height != bandH) {
                const char* e = spk_last_error(g_engine);
                g_last_error = (e && *e) ? e : "分块暗房渲染失败";
                spk_result_free(&res); spk_session_release(bandSess); spk_trim_pool(g_engine, 0);
                allOk = false;
                break;
            }

            const uint32_t stridePx = res.row_stride_px >= W ? res.row_stride_px : W;
            const uint32_t localStart = y0 - srcY0;
            const uint32_t copyRows = y1 - y0;
            for (uint32_t r = 0; r < copyRows; ++r) {
                const uint16_t* sRow = res.rgba16 + static_cast<size_t>(localStart + r) * stridePx * 4u;
                uint8_t* dRow = dstBase + static_cast<size_t>(y0 + r) * dstLock.info.stride;
                write_rgba16_row_to_argb8888(sRow, dRow, W, cal, leakPtr, y0 + r, H);
            }

            spk_result_free(&res);
            spk_session_release(bandSess);
            spk_trim_pool(g_engine, 0);
        }

        dstLock.unlock();
        srcLock.unlock();
        return allOk ? outBmp : nullptr;
    } catch (const std::bad_alloc&) {
        g_last_error = "全分辨率位图暗房渲染内存不足";
        throw_java_oom(env, "Native heap exhausted during tiled bitmap render");
        return nullptr;
    }
}

JNIEXPORT jobject JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeRenderRawFullTiled(
    JNIEnv* env, jobject /*thiz*/,
    jstring jFilePath,
    jboolean useHeadroom,
    jboolean useCustomWb,
    jdouble tempKelvin,
    jdouble tint,
    jint maxLongEdge,
    jstring jParamsJson,
    jint surroundMode
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    if (!g_engine) { g_last_error = "SpektraLab 引擎尚未初始化"; return nullptr; }

    const std::string pathStr = jstring_to_utf8(env, jFilePath);
    const std::string paramsIn = jstring_to_utf8(env, jParamsJson);

    try {
        std::vector<float> rgb;
        uint32_t srcW = 0, srcH = 0;
        std::string err;
        bool ok = false;

        if (maxLongEdge > 0 && maxLongEdge <= 3200) {
            std::string modelName;
            ok = decode_raw_fast_half_size(
                pathStr, useCustomWb == JNI_TRUE, tempKelvin, tint,
                rgb, srcW, srcH, modelName, err
            );
        } else {
            spk::io::DecodedRaw decoded;
            if (useCustomWb == JNI_TRUE) {
                std::array<float, 4> userMul{};
                std::string wbErr;
                if (compute_raw_wb_multipliers(pathStr, tempKelvin, tint, userMul, wbErr)) {
                    ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), &userMul, decoded, err);
                } else {
                    ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), decoded, err);
                }
            } else if (useHeadroom == JNI_TRUE) {
                ok = spk::io::decode_raw_headroom(std::filesystem::path(pathStr), decoded, err);
                if (!ok) { err.clear(); ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), decoded, err); }
            } else {
                ok = spk::io::decode_raw_compatible(std::filesystem::path(pathStr), decoded, err);
            }
            if (ok) {
                srcW = decoded.width;
                srcH = decoded.height;
                rgb = std::move(decoded.rgb);
            }
        }

        if (!ok || srcW == 0 || srcH == 0 || rgb.empty()) {
            g_last_error = "LibRaw 14-bit 解码失败: " + err;
            return nullptr;
        }

        std::vector<float> scaledRgb;
        const float* renderPtr = rgb.data();
        uint32_t renderW = srcW, renderH = srcH;
        if (maxLongEdge > 0 && std::max(srcW, srcH) > static_cast<uint32_t>(maxLongEdge)) {
            downsample_rgb(rgb.data(), srcW, srcH, static_cast<uint32_t>(maxLongEdge), scaledRgb, renderW, renderH);
            renderPtr = scaledRgb.data();
            rgb.clear();
            rgb.shrink_to_fit();
        }

        return render_full_rgb_tiled(env, renderPtr, renderW, renderH, true, paramsIn, surroundMode);
    } catch (const std::bad_alloc&) {
        g_last_error = "14-bit RAW 全分辨率解码内存不足";
        throw_java_oom(env, "Native heap exhausted during 14-bit RAW render");
        return nullptr;
    }
}

JNIEXPORT jstring JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeSetParams(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jParamsJson
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    SessionHolder* holder = find_session_locked(handle);
    if (!holder || !holder->session) { g_last_error = "无效的暗房会话"; return env->NewStringUTF("ERR|invalid session"); }
    const std::string json = jstring_to_utf8(env, jParamsJson);
    char* reply = nullptr;
    const spk_status st = spk_set_params(holder->session, json.c_str(), &reply);
    std::string out = reply ? reply : "{}";
    if (reply) spk_string_free(reply);
    if (st != SPK_OK) {
        const char* e = spk_last_error(g_engine);
        g_last_error = (e && *e) ? e : "spk_set_params failed";
        return env->NewStringUTF((std::string("ERR|") + g_last_error).c_str());
    }
    return env->NewStringUTF((std::string("OK|") + out).c_str());
}

JNIEXPORT jstring JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeSolve(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jTarget
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    SessionHolder* holder = find_session_locked(handle);
    if (!holder || !holder->session) { g_last_error = "无效的暗房会话"; return env->NewStringUTF("ERR|invalid session"); }
    const std::string target = jstring_to_utf8(env, jTarget);
    char* reply = nullptr;
    const spk_status st = spk_solve(holder->session, target.c_str(), &reply);
    std::string out = reply ? reply : "{}";
    if (reply) spk_string_free(reply);
    if (st != SPK_OK) {
        const char* e = spk_last_error(g_engine);
        g_last_error = (e && *e) ? e : "spk_solve failed";
        return env->NewStringUTF((std::string("ERR|") + g_last_error).c_str());
    }
    return env->NewStringUTF((std::string("OK|") + out).c_str());
}

JNIEXPORT jstring JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeSceneLatitude(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jRequestJson
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    SessionHolder* holder = find_session_locked(handle);
    if (!holder || !holder->session) { g_last_error = "无效的暗房会话"; return env->NewStringUTF("ERR|invalid session"); }
    const std::string reqStr = jstring_to_utf8(env, jRequestJson);
    const char* reqPtr = reqStr.empty() ? nullptr : reqStr.c_str();
    char* reply = nullptr;
    const spk_status st = spk_scene_latitude(holder->session, reqPtr, &reply);
    std::string out = reply ? reply : "{}";
    if (reply) spk_string_free(reply);
    if (st != SPK_OK) {
        const char* e = spk_last_error(g_engine);
        g_last_error = (e && *e) ? e : "spk_scene_latitude failed";
        return env->NewStringUTF((std::string("ERR|") + g_last_error).c_str());
    }
    return env->NewStringUTF((std::string("OK|") + out).c_str());
}

JNIEXPORT jobject JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeRenderToBitmap(
    JNIEnv* env, jobject /*thiz*/, jlong handle, jstring jTier, jboolean reprintOnly, jint surroundMode
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    SessionHolder* holder = find_session_locked(handle);
    if (!holder || !holder->session) { g_last_error = "无效的暗房会话"; return nullptr; }

    try {
        const std::string tier = jstring_to_utf8(env, jTier);
        spk_result res{};
        const spk_status st = (reprintOnly == JNI_TRUE)
            ? spk_reprint(holder->session, tier.c_str(), &res)
            : spk_render(holder->session, tier.c_str(), &res);

        if (st != SPK_OK || !res.rgba16 || res.width == 0 || res.height == 0) {
            const char* e = spk_last_error(g_engine);
            g_last_error = (e && *e) ? e : "spk_render failed";
            spk_result_free(&res);
            return nullptr;
        }

        jobject outBmp = create_argb8888_bitmap(env, res.width, res.height);
        ScopedBitmapLock dstLock;
        if (!outBmp || !dstLock.lock(env, outBmp)) {
            g_last_error = "无法分配或写入输出 Bitmap";
            spk_result_free(&res);
            return nullptr;
        }

        const uint32_t stridePx = res.row_stride_px >= res.width ? res.row_stride_px : res.width;
        const StaticSurroundCal cal = make_static_surround_cal(surroundMode);
        auto* dstBase = static_cast<uint8_t*>(dstLock.pixels);
        for (uint32_t y = 0; y < res.height; ++y) {
            const uint16_t* srcRow = res.rgba16 + static_cast<size_t>(y) * stridePx * 4u;
            uint8_t* dstRow = dstBase + static_cast<size_t>(y) * dstLock.info.stride;
            write_rgba16_row_to_argb8888(srcRow, dstRow, res.width, cal);
        }

        dstLock.unlock();
        spk_result_free(&res);
        return outBmp;
    } catch (const std::bad_alloc&) {
        g_last_error = "预览渲染内存不足";
        return nullptr;
    }
}

JNIEXPORT void JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeCloseSession(
    JNIEnv* /*env*/, jobject /*thiz*/, jlong handle
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    const auto it = g_sessions.find(handle);
    if (it == g_sessions.end()) return;
    if (it->second && it->second->session) spk_session_release(it->second->session);
    g_sessions.erase(it);
    if (g_engine) spk_trim_pool(g_engine, 32u * 1024u * 1024u);
}

JNIEXPORT jobject JNICALL
Java_com_pentax_k1sync_spektra_SpektraNativeBridge_nativeDecodeRawPreview(
    JNIEnv* env, jobject /*thiz*/, jstring jFilePath, jint maxLongEdge
) {
    std::lock_guard<std::mutex> lock(g_engine_mutex);
    g_last_error.clear();
    const std::string pathStr = jstring_to_utf8(env, jFilePath);

    try {
        std::vector<float> rgb;
        uint32_t srcW = 0, srcH = 0;
        std::string modelName, err;
        if (!decode_raw_fast_half_size(pathStr, false, 5500.0, 0.0, rgb, srcW, srcH, modelName, err) ||
            srcW == 0 || srcH == 0 || rgb.empty()) {
            g_last_error = "LibRaw 预览解码失败: " + err;
            return nullptr;
        }

        std::vector<float> scaled;
        const float* srcPtr = rgb.data();
        uint32_t outW = srcW, outH = srcH;
        if (maxLongEdge > 0 && std::max(srcW, srcH) > static_cast<uint32_t>(maxLongEdge)) {
            downsample_rgb(rgb.data(), srcW, srcH, static_cast<uint32_t>(maxLongEdge), scaled, outW, outH);
            srcPtr = scaled.data();
            rgb.clear();
            rgb.shrink_to_fit();
        }

        jobject bmp = create_argb8888_bitmap(env, outW, outH);
        ScopedBitmapLock dstLock;
        if (!bmp || !dstLock.lock(env, bmp)) return nullptr;

        constexpr float M[9] = {
             2.0341930f, -0.7274200f, -0.3067660f,
            -0.2288270f,  1.2317500f, -0.0029220f,
            -0.0085650f, -0.1532730f,  1.1618390f
        };

        auto* dstBase = static_cast<uint8_t*>(dstLock.pixels);
        for (uint32_t y = 0; y < outH; ++y) {
            const float* srcRow = srcPtr + static_cast<size_t>(y) * outW * 3u;
            uint8_t* dstRow = dstBase + static_cast<size_t>(y) * dstLock.info.stride;
            for (uint32_t x = 0; x < outW; ++x) {
                const float* src = srcRow + static_cast<size_t>(x) * 3u;
                const float r = M[0] * src[0] + M[1] * src[1] + M[2] * src[2];
                const float g = M[3] * src[0] + M[4] * src[1] + M[5] * src[2];
                const float b = M[6] * src[0] + M[7] * src[1] + M[8] * src[2];
                dstRow[4u * x]     = linear_to_srgb8(r);
                dstRow[4u * x + 1] = linear_to_srgb8(g);
                dstRow[4u * x + 2] = linear_to_srgb8(b);
                dstRow[4u * x + 3] = 255u;
            }
        }

        dstLock.unlock();
        return bmp;
    } catch (const std::bad_alloc&) {
        g_last_error = "RAW 预览解码内存不足";
        return nullptr;
    }
}

}  // extern "C"

/*
 * selftest.cpp - In-image self-test and cursor-state harness for
 * omdroid-text-focus-cursor (runs without a live Hyprland compositor).
 *
 * Modes:
 *   --buffer-test                    Exercise SHM mapping bounds and cleanup without themes.
 *   --self-test                      Exercise record writer, Xcursor theme loader,
 *                                    zero-collision scan across Adwaita, and the
 *                                    full cursor/focus state machine.
 *   --probe-plugin <so> <abi_hash>   dlopen(RTLD_LAZY) the compiled plugin .so,
 *                                    verify pluginAPIVersion() == "0.2",
 *                                    __hyprland_api_get_client_hash() == <abi_hash>,
 *                                    and pluginInit/pluginExit symbols exist.
 *   --write-sample <dir>             Write sample "1 0 0\n" and "0\n" records
 *                                    using the sensor's exact writer for
 *                                    byte-for-byte hexdump comparison.
 *
 * SPDX-License-Identifier: MIT
 */

#include "cursor_focus_core.hpp"
#include "cursor_buffer_access.hpp"

#include <cerrno>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dirent.h>
#include <dlfcn.h>
#include <fcntl.h>
#include <limits.h>
#include <limits>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
#include <tuple>
#include <vector>

using namespace omdroid::cursor_focus;

namespace {

int test_cursor_buffer_access() {
    // Model CWLSHMBuffer: shm() exposes stride, beginDataPtr() exposes length.
    struct Buffer {
        struct Attributes { bool success = true; int64_t stride = 96; } attrs;
        std::vector<uint8_t> pixels = std::vector<uint8_t>(24 * 24 * 4, 0xff);
        size_t length = pixels.size();
        uint32_t format = 0;
        bool null_pixels = false;
        int begin_count = 0, end_count = 0;
        Attributes shm() { return attrs; }
        auto beginDataPtr(uint32_t) {
            ++begin_count;
            return std::tuple{null_pixels ? nullptr : pixels.data(), format, length};
        }
        void endDataPtr() { ++end_count; }
    } buffer;

    int failures = 0;
    auto check = [&](bool ok, const char* label) {
        if (!ok) {
            std::fprintf(stderr, "cursor buffer: %s\n", label);
            ++failures;
        }
    };
    auto accepted = [&](const char* label, uint32_t w, uint32_t h,
                        const std::vector<uint8_t>& tight) {
        bool expected_transparent = false;
        const auto expected = hash_argb8888_buffer(w, h, w * 4u, tight.data(),
                                                   &expected_transparent);
        const int begins = buffer.begin_count, ends = buffer.end_count;
        int calls = 0;
        visit_shm_cursor_pixels(buffer, w, h,
                                [&](const uint8_t* pixels, uint32_t format, size_t stride) {
            ++calls;
            bool transparent = false;
            check(pixels == buffer.pixels.data() && format == buffer.format &&
                      stride == static_cast<size_t>(buffer.attrs.stride), label);
            check(hash_argb8888_buffer(w, h, stride, pixels, &transparent) == expected &&
                      transparent == expected_transparent, label);
        });
        check(calls == 1 && buffer.begin_count == begins + 1 && buffer.end_count == ends + 1,
              label);
    };

    // Reproduced layout: 24x24, 96 bytes per row, 2304 mapped bytes. Using length as
    // stride makes this actual hash read beyond the allocation under ASan.
    for (size_t i = 0; i < buffer.pixels.size(); ++i)
        buffer.pixels[i] = static_cast<uint8_t>(i * 37u);
    accepted("24x24 mapping", 24, 24, buffer.pixels);

    // Uneven stride also exercises unaligned rows. Give padding different bytes
    // from the pixels and map only through the last pixel, without final padding.
    const std::vector<uint8_t> tight(buffer.pixels.begin(), buffer.pixels.begin() + 4 * 3 * 4);
    buffer.attrs.stride = 23;
    buffer.pixels.assign(2 * 23 + 16, 0xa5);
    buffer.length = buffer.pixels.size();
    for (size_t y = 0; y < 3; ++y)
        std::memcpy(buffer.pixels.data() + y * 23, tight.data() + y * 16, 16);
    buffer.format = 0x34325241u; // DRM_FORMAT_ARGB8888, forwarded unchanged.
    accepted("padded rows without final padding", 4, 3, tight);

    auto rejected = [&](const char* label, bool maps, uint32_t w = 4, uint32_t h = 3) {
        const int begins = buffer.begin_count, ends = buffer.end_count;
        int calls = 0;
        visit_shm_cursor_pixels(buffer, w, h,
                                [&](const uint8_t*, uint32_t, size_t) { ++calls; });
        check(calls == 0 && buffer.begin_count == begins + int(maps) &&
                  buffer.end_count == ends + int(maps), label);
    };
    --buffer.length;
    rejected("truncated final pixel", true);
    buffer.length = 15;
    rejected("truncated first row", true);
    buffer.length = 0;
    rejected("empty mapping", true);
    buffer.length = buffer.pixels.size();
    buffer.null_pixels = true;
    rejected("null mapping", true);
    buffer.null_pixels = false;
    buffer.attrs.stride = std::numeric_limits<int64_t>::max();
    rejected("overflowing stride times height", true);
    buffer.attrs.stride = 15;
    rejected("stride shorter than row", false);
    buffer.attrs.stride = 0;
    rejected("zero stride", false);
    buffer.attrs.stride = -1;
    rejected("negative stride", false);
    buffer.attrs.stride = 23;
    buffer.attrs.success = false;
    rejected("failed SHM attributes", false);
    buffer.attrs.success = true;
    rejected("zero width", false, 0, 3);
    rejected("zero height", false, 4, 0);
    rejected("oversized width", false, kMaxCursorEdge + 1, 3);
    rejected("oversized height", false, 4, kMaxCursorEdge + 1);

    const int begins = buffer.begin_count, ends = buffer.end_count;
    try {
        visit_shm_cursor_pixels(buffer, 4, 3,
                                [](const uint8_t*, uint32_t, size_t) { throw 1; });
        check(false, "consumer exception was swallowed");
    } catch (int) {
        check(buffer.begin_count == begins + 1 && buffer.end_count == ends + 1,
              "consumer exception left mapping open");
    }

    buffer.pixels.assign(16, 0);
    buffer.length = buffer.pixels.size();
    accepted("single transparent row without padding", 4, 1, buffer.pixels);
    buffer.attrs.stride = kMaxCursorEdge * 4u;
    buffer.pixels.assign(kMaxCursorEdge * kMaxCursorEdge * 4u, 0xff);
    buffer.length = buffer.pixels.size();
    accepted("maximum cursor dimensions", kMaxCursorEdge, kMaxCursorEdge, buffer.pixels);

    std::printf("cursor buffer bounds: %s\n", failures ? "FAIL" : "PASS");
    return failures;
}

bool read_record(const std::string& path, std::string* out) {
    char buf[64];
    int  fd = open(path.c_str(), O_RDONLY | O_CLOEXEC);
    if (fd < 0)
        return false;
    ssize_t n = read(fd, buf, sizeof buf);
    close(fd);
    if (n < 0)
        return false;
    out->assign(buf, static_cast<size_t>(n));
    return true;
}

int test_record_writer(const std::string& dir) {
    int         failures = 0;
    std::string path     = dir + "/omdroid-text-focus-cursor";
    std::string content;
    struct stat before {}, after {};

    if (record_write(path.c_str(), "1 0 0\n") != 1) {
        std::fprintf(stderr, "self-test: first write did not create the record\n");
        failures++;
    }
    if (record_write(path.c_str(), "1 0 0\n") != 0) {
        std::fprintf(stderr, "self-test: identical content was rewritten\n");
        failures++;
    }
    if (stat(path.c_str(), &before) != 0) {
        std::fprintf(stderr, "self-test: stat after write: %s\n", std::strerror(errno));
        failures++;
    }
    if (record_write(path.c_str(), "1 0 0\n") != 0) {
        std::fprintf(stderr, "self-test: identical content was rewritten (repeat 2)\n");
        failures++;
    }
    if (stat(path.c_str(), &after) != 0) {
        std::fprintf(stderr, "self-test: stat after repeat: %s\n", std::strerror(errno));
        failures++;
    } else if (before.st_ino != after.st_ino || before.st_mtim.tv_sec != after.st_mtim.tv_sec ||
               before.st_mtim.tv_nsec != after.st_mtim.tv_nsec) {
        std::fprintf(stderr, "self-test: identical repeat replaced the file\n");
        failures++;
    }

    if (!read_record(path, &content) || content != "1 0 0\n") {
        std::fprintf(stderr, "self-test: record content is not \"1 0 0\\n\"\n");
        failures++;
    }

    if (record_write(path.c_str(), "0\n") != 1) {
        std::fprintf(stderr, "self-test: deactivate record was not written\n");
        failures++;
    }
    if (stat(path.c_str(), &after) != 0) {
        std::fprintf(stderr, "self-test: stat after deactivate: %s\n", std::strerror(errno));
        failures++;
    } else if (after.st_ino == before.st_ino) {
        std::fprintf(stderr, "self-test: record was edited in place, not renamed\n");
        failures++;
    }
    if (record_write(path.c_str(), "0\n") != 0) {
        std::fprintf(stderr, "self-test: identical deactivate record was rewritten\n");
        failures++;
    }
    if (!read_record(path, &content) || content != "0\n") {
        std::fprintf(stderr, "self-test: deactivate content is not \"0\\n\"\n");
        failures++;
    }

    char tmppath[PATH_MAX];
    if (std::snprintf(tmppath, sizeof tmppath, "%s.tmp.%ld", path.c_str(),
                      static_cast<long>(getpid())) < static_cast<int>(sizeof tmppath) &&
        access(tmppath, F_OK) == 0) {
        std::fprintf(stderr, "self-test: temporary file left behind: %s\n", tmppath);
        failures++;
    }

    unlink(path.c_str());
    return failures;
}

int test_theme_hashes_and_harness(const std::string& dir) {
    int failures = 0;

    /* 1. Env switches and path resolution. */
    if (!is_disabled_by_env("0") || is_disabled_by_env("1") || is_disabled_by_env(nullptr) ||
        is_disabled_by_env("")) {
        std::fprintf(stderr, "self-test: env disable switch failed\n");
        failures++;
    }
    if (resolve_state_path(nullptr, "/run/user/1000") != "/run/user/1000/omdroid-text-focus-cursor" ||
        resolve_state_path("/tmp/custom", "/run/user/1000") != "/tmp/custom" ||
        !resolve_state_path(nullptr, nullptr).empty()) {
        std::fprintf(stderr, "self-test: state path resolution failed\n");
        failures++;
    }

    /* 2. Cursor name classifier. */
    for (const char* yes : {"text", "TEXT", "vertical-text", "xterm", "ibeam", "i-beam",
                            "text_cursor", "caret", "028006030e0e7ebffc7f7070c0600140"}) {
        if (classify_cursor_name(yes) != CursorClass::Text) {
            std::fprintf(stderr, "self-test: cursor name \"%s\" should classify as Text\n", yes);
            failures++;
        }
    }
    for (const char* no : {"default", "left_ptr", "pointer", "hand2", "wait", "ns-resize"}) {
        if (classify_cursor_name(no) != CursorClass::NonText) {
            std::fprintf(stderr, "self-test: cursor name \"%s\" should classify as NonText\n", no);
            failures++;
        }
    }
    if (classify_cursor_name("") != CursorClass::Unknown) {
        std::fprintf(stderr, "self-test: empty cursor name should classify as Unknown\n");
        failures++;
    }

    /* 3. Load the image's Adwaita cursor theme and verify zero collisions across all cursors. */
    CursorFocusTracker tracker;
    size_t             loaded = tracker.hashes().load_default_themes();
    if (loaded < 12) {
        std::fprintf(stderr, "self-test: expected >= 12 Adwaita text cursor hashes, got %zu\n",
                     loaded);
        failures++;
    }

    uint32_t             text_w = 0, text_h = 0, def_w = 0, def_h = 0;
    std::vector<uint8_t> text_pix, def_pix;
    if (!CursorHashTable::read_first_xcursor_image("/usr/share/icons/Adwaita/cursors/text", &text_w,
                                                   &text_h, &text_pix)) {
        std::fprintf(stderr, "self-test: failed to read Adwaita text cursor\n");
        failures++;
    }
    if (!CursorHashTable::read_first_xcursor_image("/usr/share/icons/Adwaita/cursors/default",
                                                   &def_w, &def_h, &def_pix)) {
        std::fprintf(stderr, "self-test: failed to read Adwaita default cursor\n");
        failures++;
    }

    /* Also verify padded row stride produces the exact same hash match. */
    if (!text_pix.empty()) {
        size_t               padded_stride = static_cast<size_t>(text_w) * 4u + 16u;
        std::vector<uint8_t> padded(padded_stride * text_h, 0xA5);
        for (uint32_t y = 0; y < text_h; y++) {
            std::memcpy(padded.data() + y * padded_stride,
                        text_pix.data() + static_cast<size_t>(y) * text_w * 4u, text_w * 4u);
        }
        if (tracker.hashes().classify_buffer(text_w, text_h, padded_stride, padded.data()) !=
            CursorClass::Text) {
            std::fprintf(stderr, "self-test: padded-stride Adwaita text cursor did not match\n");
            failures++;
        }
    }

    /* Scan every non-text cursor file in Adwaita to guarantee zero false positives. */
    DIR* dp = opendir("/usr/share/icons/Adwaita/cursors");
    if (!dp) {
        std::fprintf(stderr, "self-test: cannot open /usr/share/icons/Adwaita/cursors\n");
        failures++;
    } else {
        struct dirent* ent = nullptr;
        while ((ent = readdir(dp)) != nullptr) {
            std::string name = ent->d_name;
            if (name == "." || name == ".." || name == "text" || name == "vertical-text" ||
                name == "xterm") {
                continue;
            }
            std::string full = "/usr/share/icons/Adwaita/cursors/" + name;
            struct stat st {};
            if (lstat(full.c_str(), &st) != 0 || S_ISLNK(st.st_mode))
                continue;
            uint32_t             cw = 0, ch = 0;
            std::vector<uint8_t> cpix;
            if (CursorHashTable::read_first_xcursor_image(full, &cw, &ch, &cpix)) {
                CursorClass c = tracker.hashes().classify_buffer(cw, ch, cw * 4u, cpix.data());
                if (c == CursorClass::Text) {
                    std::fprintf(stderr, "self-test: false positive on Adwaita cursor \"%s\"\n",
                                 name.c_str());
                    failures++;
                }
            }
        }
        closedir(dp);
    }

    /* 4. Full state-machine harness feeding cursor states and asserting exact record bytes. */
    std::string state_path = dir + "/harness-state";
    std::string rec;
    auto        expect_rec = [&](const char* want, const char* step) {
        if (!read_record(state_path, &rec) || rec != want) {
            std::fprintf(stderr, "self-test harness [%s]: got \"%s\", want \"%s\"\n", step,
                         rec.c_str(), want);
            failures++;
        }
    };

    const void* client_wl   = reinterpret_cast<const void*>(0x1001);
    const void* client_xw   = reinterpret_cast<const void*>(0x2002);
    const void* client_bg   = reinterpret_cast<const void*>(0x3003);

    if (!tracker.start(state_path)) {
        std::fprintf(stderr, "self-test harness: start failed\n");
        return failures + 1;
    }
    expect_rec("0\n", "initial start");

    /* Wayland wp_cursor_shape_v1: TEXT -> 1 0 0, DEFAULT -> 0, VERTICAL_TEXT -> 1 0 0. */
    tracker.on_shape(kWpShapeText, client_wl, client_wl, client_wl);
    expect_rec("1 0 0\n", "wl shape TEXT");

    /* Unfocused background client cannot overwrite focused state. */
    tracker.on_shape(kWpShapeDefault, client_bg, client_wl, client_wl);
    expect_rec("1 0 0\n", "bg client ignored");

    tracker.on_shape(kWpShapeDefault, client_wl, client_wl, client_wl);
    expect_rec("0\n", "wl shape DEFAULT");

    tracker.on_shape(kWpShapeVerticalText, client_wl, client_wl, client_wl);
    expect_rec("1 0 0\n", "wl shape VERTICAL_TEXT");

    /* Focus switch to XWayland client drops previous Wayland text state. */
    tracker.on_keyboard_focus_changed(client_xw, client_xw, true);
    expect_rec("0\n", "focus switch to xwayland");

    /* XWayland SHM cursor matching Adwaita text -> 1 0 0. */
    tracker.on_surface_buffer(text_w, text_h, text_w * 4u, text_pix.data(), client_xw, true,
                              client_xw, client_xw);
    expect_rec("1 0 0\n", "xwayland SHM text cursor");

    /* Typing hides cursor (NULL surface or all-transparent buffer): must HOLD 1 0 0. */
    tracker.on_surface_cleared(client_xw);
    expect_rec("1 0 0\n", "cursor cleared while typing holds state");

    std::vector<uint8_t> blank_pix(24u * 24u * 4u, 0);
    tracker.on_surface_buffer(24, 24, 24u * 4u, blank_pix.data(), client_xw, true, client_xw,
                              client_xw);
    expect_rec("1 0 0\n", "transparent cursor while typing holds state");

    /* XFixes empty cursor name (e.g. Chromium unnamed cursor) must NOT clobber SHM match. */
    tracker.on_xfixes_cursor_name("", client_xw, client_xw, client_xw);
    expect_rec("1 0 0\n", "xfixes empty name preserves state");

    /* XWayland SHM default arrow -> 0. */
    tracker.on_surface_buffer(def_w, def_h, def_w * 4u, def_pix.data(), client_xw, true, client_xw,
                              client_xw);
    expect_rec("0\n", "xwayland SHM default cursor");

    /* XFixes named custom cursor ("xterm") on non-theme pixels -> 1 0 0. */
    tracker.on_xfixes_cursor_name("xterm", client_xw, client_xw, client_xw);
    expect_rec("1 0 0\n", "xfixes xterm name");

    /* Non-theme custom SHM pixels while XFixes says "xterm" stays 1 0 0. */
    std::vector<uint8_t> custom_pix(16u * 16u * 4u, 0xff);
    tracker.on_surface_buffer(16, 16, 16u * 4u, custom_pix.data(), client_xw, true, client_xw,
                              client_xw);
    expect_rec("1 0 0\n", "custom SHM backed by xfixes xterm");

    /* XFixes reports "left_ptr" -> 0. */
    tracker.on_xfixes_cursor_name("left_ptr", client_xw, client_xw, client_xw);
    expect_rec("0\n", "xfixes left_ptr");

    /* Tap-into-unfocused-window race: setCursor arrives BEFORE keyboardFocus moves. */
    tracker.on_keyboard_focus_changed(client_wl, client_wl, false);
    expect_rec("0\n", "focus on wl");
    tracker.on_surface_buffer(text_w, text_h, text_w * 4u, text_pix.data(), client_xw, true,
                              client_wl, client_xw);
    expect_rec("0\n", "unfocused xwayland setCursor cached, not raised yet");
    tracker.on_keyboard_focus_changed(client_xw, client_xw, true);
    expect_rec("1 0 0\n", "focus moves to xwayland -> cached text cursor promoted");

    /* Stop / unload must leave 0\n. */
    tracker.stop();
    expect_rec("0\n", "stop writes 0");

    unlink(state_path.c_str());
    return failures;
}

/*
 * When Hyprland dlopen()s a plugin, Hyprland's own startup has already
 * constructed the inline header globals (Log::logger, Colors::*,
 * NColorManagement::*, etc.) and set their Itanium ABI guard variables to 1.
 * Exporting those guard variables as 1 from this standalone probe binary
 * (-rdynamic) lets dlopen(RTLD_LAZY) load the real compiled plugin .so and
 * execute pluginAPIVersion(), __hyprland_api_get_client_hash(), pluginInit()
 * (with OMDROID_TEXT_FOCUS_CURSOR=0) and pluginExit() without a live
 * compositor.
 */
extern "C" {
__attribute__((visibility("default"))) uint64_t _ZGVN3Log6loggerE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors10LIGHT_BLUEE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors3REDE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors4BLUEE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors4LIMEE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors5BLACKE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors5GREENE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors5WHITEE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors6ORANGEE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors6PURPLEE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors6YELLOWE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Colors7MAGENTAE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN16NColorManagement23SCRGB_IMAGE_DESCRIPTIONE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN16NColorManagement24BT2100_IMAGE_DESCRIPTIONE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN16NColorManagement24LINEAR_IMAGE_DESCRIPTIONE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN16NColorManagement27LINEAR_NN_IMAGE_DESCRIPTIONE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN16NColorManagement29DEFAULT_HDR_IMAGE_DESCRIPTIONE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN16NColorManagement30DEFAULT_SRGB_IMAGE_DESCRIPTIONE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN16NColorManagement33DEFAULT_GAMMA22_IMAGE_DESCRIPTIONE = 1;
__attribute__((visibility("default"))) uint64_t _ZGV9HYPRATOMSB5cxx11 = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN6Config26CFontWeightConfigValueData7WEIGHTSB5cxx11E = 1;
__attribute__((visibility("default"))) uint64_t _ZGV11g_pXWayland = 1;
__attribute__((visibility("default"))) uint64_t _ZGV13g_pCompositor = 1;
__attribute__((visibility("default"))) uint64_t _ZGV14g_pSeatManager = 1;
__attribute__((visibility("default"))) uint64_t _ZGV15g_pInputManager = 1;
__attribute__((visibility("default"))) uint64_t _ZGV17g_pKeybindManager = 1;
__attribute__((visibility("default"))) uint64_t _ZGV18g_pXWaylandManager = 1;
__attribute__((visibility("default"))) uint64_t _ZGV21g_pFunctionHookSystem = 1;
__attribute__((visibility("default"))) uint64_t _ZGV21g_pSessionLockManager = 1;
__attribute__((visibility("default"))) uint64_t _ZGV23g_pDecorationPositioner = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN10NProtocols10compositorE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN10NProtocols11cursorShapeE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN10NProtocols3shmE = 1;
__attribute__((visibility("default"))) uint64_t _ZGVN10NProtocols4syncE = 1;
}

struct ProbePluginDescription {
    std::string name;
    std::string description;
    std::string author;
    std::string version;
};

int probe_plugin(const char* so_path, const char* expected_abi) {
    /*
     * RTLD_LAZY lets us inspect the plugin's exported metadata functions and
     * exercise its hard-disable path without a live Hyprland compositor.
     */
    void* dl = dlopen(so_path, RTLD_LAZY | RTLD_LOCAL);
    if (!dl) {
        std::fprintf(stderr, "probe-plugin: dlopen(%s) failed: %s\n", so_path, dlerror());
        return 1;
    }

    using ApiVerFn  = std::string (*)();
    using AbiHashFn = const char* (*)();
    using InitFn    = ProbePluginDescription (*)(void*);
    using ExitFn    = void (*)();

    auto* api_ver  = reinterpret_cast<ApiVerFn>(dlsym(dl, "pluginAPIVersion"));
    auto* abi_hash = reinterpret_cast<AbiHashFn>(dlsym(dl, "__hyprland_api_get_client_hash"));
    auto* init_fn  = reinterpret_cast<InitFn>(dlsym(dl, "pluginInit"));
    auto* exit_fn  = reinterpret_cast<ExitFn>(dlsym(dl, "pluginExit"));

    int failures = 0;
    if (!api_ver) {
        std::fprintf(stderr, "probe-plugin: missing pluginAPIVersion\n");
        failures++;
    } else {
        std::string v = api_ver();
        if (v != "0.2") {
            std::fprintf(stderr, "probe-plugin: pluginAPIVersion = \"%s\", want \"0.2\"\n",
                         v.c_str());
            failures++;
        }
    }

    const char* got_abi = nullptr;
    if (!abi_hash) {
        std::fprintf(stderr, "probe-plugin: missing __hyprland_api_get_client_hash\n");
        failures++;
    } else {
        got_abi = abi_hash();
        if (!got_abi || std::strcmp(got_abi, expected_abi) != 0) {
            std::fprintf(stderr,
                         "probe-plugin: ABI hash mismatch\n  got:  %s\n  want: %s\n",
                         got_abi ? got_abi : "(null)", expected_abi);
            failures++;
        }
    }

    if (!init_fn) {
        std::fprintf(stderr, "probe-plugin: missing pluginInit\n");
        failures++;
    } else {
        setenv("OMDROID_TEXT_FOCUS_CURSOR", "0", 1);
        ProbePluginDescription desc = init_fn(nullptr);
        if (desc.name != "omdroid-text-focus-cursor") {
            std::fprintf(stderr, "probe-plugin: pluginInit returned unexpected name \"%s\"\n",
                         desc.name.c_str());
            failures++;
        }
    }

    if (!exit_fn) {
        std::fprintf(stderr, "probe-plugin: missing pluginExit\n");
        failures++;
    } else {
        exit_fn();
    }

    if (failures == 0) {
        std::printf("probe-plugin: PASS (api=0.2, abi=%s, disable-switch-init+exit=OK)\n",
                    got_abi ? got_abi : "");
    }

    dlclose(dl);
    return failures ? 1 : 0;
}

int write_sample(const char* dir) {
    std::string active_path   = std::string(dir) + "/cursor-active";
    std::string inactive_path = std::string(dir) + "/cursor-inactive";
    if (record_write(active_path.c_str(), "1 0 0\n") < 0 ||
        record_write(inactive_path.c_str(), "0\n") < 0) {
        std::fprintf(stderr, "write-sample: failed: %s\n", std::strerror(errno));
        return 1;
    }
    return 0;
}

} // namespace

int main(int argc, char** argv) {
    if (argc == 2 && std::strcmp(argv[1], "--buffer-test") == 0)
        return test_cursor_buffer_access() ? 1 : 0;
    if (argc == 4 && std::strcmp(argv[1], "--probe-plugin") == 0)
        return probe_plugin(argv[2], argv[3]);
    if (argc == 3 && std::strcmp(argv[1], "--write-sample") == 0)
        return write_sample(argv[2]);
    if (argc != 2 || std::strcmp(argv[1], "--self-test") != 0) {
        std::fprintf(stderr,
                     "usage: %s --self-test | --buffer-test | --probe-plugin <so> <abi_hash> | --write-sample <dir>\n",
                     argv[0]);
        return 1;
    }

    const char* tmpdir = std::getenv("TMPDIR");
    if (!tmpdir || !*tmpdir)
        tmpdir = "/tmp";
    char dir[PATH_MAX];
    if (std::snprintf(dir, sizeof dir, "%s/omdroid-text-focus-cursor-selftest.XXXXXX", tmpdir) >=
        static_cast<int>(sizeof dir)) {
        std::fprintf(stderr, "self-test: temp path too long\n");
        return 1;
    }
    if (!mkdtemp(dir)) {
        std::fprintf(stderr, "self-test: mkdtemp: %s\n", std::strerror(errno));
        return 1;
    }

    int failures = 0;
    failures += test_cursor_buffer_access();
    failures += test_record_writer(dir);
    failures += test_theme_hashes_and_harness(dir);
    rmdir(dir);

    if (failures) {
        std::fprintf(stderr, "self-test: FAIL (%d)\n", failures);
        return 1;
    }
    std::printf("self-test: PASS (record writer: create, idempotent repeat, atomic replace, "
                "deactivate, no temp file left; theme hashes: Adwaita 12 text sizes, 0 false "
                "positives; harness: wp_cursor_shape_v1, XWayland SHM + XFixes, typing-hide hold, "
                "tap-focus promotion, env disable, stop->0)\n");
    return 0;
}

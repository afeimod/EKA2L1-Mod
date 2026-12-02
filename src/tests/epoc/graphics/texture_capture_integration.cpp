// Copyright (c) 2026 EKA2L1 Team.
// SPDX-License-Identifier: GPL-2.0-or-later

#include <catch2/catch.hpp>
#include <common/fileutils.h>
#include <config/app_settings.h>
#include <config/config.h>
#include <dispatch/libraries/gles1/def.h>
#include <kernel/kernel.h>
#include <kernel/process.h>
#include <kernel/scheduler.h>
#include <kernel/thread.h>
#include <mem/mem.h>
#include <system/epoc.h>

#include <cstdint>
#include <memory>
#include <vector>

namespace {
    using eka2l1::host_path;
    using eka2l1::common::dir_entry;

    std::vector<host_path> children(const host_path &directory) {
        std::vector<host_path> result;
        auto iterator = eka2l1::common::make_directory_iterator(directory, "");
        if (!iterator || !iterator->is_valid()) {
            return result;
        }
        dir_entry entry{};
        while (iterator->next_entry(entry) == 0) {
            if (entry.name != "." && entry.name != "..") {
                result.push_back(directory / entry.name);
            }
        }
        return result;
    }
}

TEST_CASE("GLES texture capture exports complete null-allocated tiles per cubemap face", "[graphics][texture_pack][gles][integration]") {
    const host_path root("texture_pack_capture_state_fixture");
    eka2l1::common::delete_folder(root);
    eka2l1::common::create_directories(root);

    eka2l1::config::state conf;
    conf.cpu_backend = "dyncom";
    conf.cpu_load_save = false;
    conf.storage = root / "storage";
    eka2l1::config::app_settings settings(&conf);
    eka2l1::config::app_setting setting;
    setting.texture_dump = true;
    setting.texture_pack_path = (root / "packs").utf8();
    constexpr std::uint32_t app_uid = 0x13572468;
    REQUIRE(settings.add_or_replace_setting(app_uid, setting));

    // The kernel keeps this memory system; declare it first so it outlives `sys`.
    auto memory = std::make_unique<eka2l1::memory_system>(nullptr, &conf,
        eka2l1::mem::mem_model_type::multiple, false);

    eka2l1::system_create_components components;
    components.conf_ = &conf;
    components.settings_ = &settings;
    eka2l1::system sys(components);
    sys.startup();
    auto *kernel = sys.get_kernel_system();
    REQUIRE(kernel != nullptr);
    auto *timing = kernel->get_ntimer();
    REQUIRE(timing != nullptr);
    timing->stop();

    kernel->install_memory(memory.get());
    auto *process = kernel->create<eka2l1::kernel::process>(memory.get(), "texture capture test",
        eka2l1::guest_path{}, u"");
    REQUIRE(process != nullptr);
    process->set_uid_type({ 0, 0, app_uid });
    auto *thread = kernel->create<eka2l1::kernel::thread>(memory.get(), timing, process,
        eka2l1::kernel::access_type::local_access, "texture capture test", 0, 0x1000,
        0, 0, true, eka2l1::ptr<void>(0), eka2l1::ptr<void>(0), eka2l1::kernel::priority_real_time);
    REQUIRE(thread != nullptr);
    thread->resume();
    kernel->get_thread_scheduler()->reschedule();
    REQUIRE(kernel->crr_process() == process);

    using namespace eka2l1::dispatch;
    egl_context_es1 context;
    gles_driver_texture texture(context);
    REQUIRE(texture.try_bind(GL_TEXTURE_CUBE_MAP_EMU) == 0);
    texture.define_image(GL_TEXTURE_CUBE_MAP_POSITIVE_X_EMU, 0, { 2, 2 }, GL_RGBA_EMU);
    texture.define_image(GL_TEXTURE_CUBE_MAP_NEGATIVE_X_EMU, 0, { 2, 2 }, GL_RGBA_EMU);
    texture.define_image(GL_TEXTURE_CUBE_MAP_POSITIVE_Y_EMU, 0, { 2, 2 }, GL_RGBA_EMU);
    constexpr auto type = GL_UNSIGNED_BYTE_EMU;
    const auto allocate = [&](std::uint32_t face) {
        return texture.capture_texture_pack(&sys, face, 0, GL_RGBA_EMU, type, nullptr, 0, 1);
    };
    const auto subimage = [&](std::uint32_t face, int x, int y, int width, int height,
        const std::vector<std::uint8_t> &rgba) {
        return texture.capture_texture_pack(&sys, face, 0, GL_RGBA_EMU, type,
            rgba.data(), rgba.size(), 1, true, x, y, width, height);
    };

    REQUIRE_FALSE(allocate(GL_TEXTURE_CUBE_MAP_POSITIVE_X_EMU));
    REQUIRE_FALSE(allocate(GL_TEXTURE_CUBE_MAP_NEGATIVE_X_EMU));
    const std::vector<std::uint8_t> left_half{ 1, 2, 3, 255, 4, 5, 6, 255 };
    REQUIRE_FALSE(subimage(GL_TEXTURE_CUBE_MAP_POSITIVE_X_EMU, 0, 0, 1, 2, left_half));
    // Rewriting the same area is idempotent for coverage and still incomplete.
    REQUIRE_FALSE(subimage(GL_TEXTURE_CUBE_MAP_POSITIVE_X_EMU, 0, 0, 1, 1,
        { 7, 8, 9, 255 }));
    const host_path dump_dir = root / "packs" / "13572468" / "dump";
    CHECK(children(dump_dir).empty());

    // A full write to -X completes only -X; the pending +X tile must not leak across faces.
    const std::vector<std::uint8_t> full_negative_x(16, 17);
    REQUIRE_FALSE(subimage(GL_TEXTURE_CUBE_MAP_NEGATIVE_X_EMU, 0, 0, 2, 2, full_negative_x));
    auto dumps = children(dump_dir);
    REQUIRE(dumps.size() == 1);
    CHECK(dumps.front().filename().find("gles_cube_nx") == 0);

    // A partial write on a face without a preceding null allocation is not exportable.
    REQUIRE_FALSE(subimage(GL_TEXTURE_CUBE_MAP_POSITIVE_Y_EMU, 0, 0, 1, 2, left_half));
    CHECK(children(dump_dir).size() == 1);

    const std::vector<std::uint8_t> right_half{ 10, 11, 12, 255, 13, 14, 15, 255 };
    REQUIRE_FALSE(subimage(GL_TEXTURE_CUBE_MAP_POSITIVE_X_EMU, 1, 0, 1, 2, right_half));
    dumps = children(dump_dir);
    REQUIRE(dumps.size() == 2);
    bool saw_positive_x = false;
    bool saw_negative_x = false;
    for (const auto &path : dumps) {
        saw_positive_x |= path.filename().find("gles_cube_px") == 0;
        saw_negative_x |= path.filename().find("gles_cube_nx") == 0;
    }
    CHECK(saw_positive_x);
    CHECK(saw_negative_x);
    eka2l1::common::delete_folder(root);
}

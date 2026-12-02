/*
 * Copyright (c) 2020 EKA2L1 Team
 *
 * This file is part of EKA2L1 project.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

#include <common/path_types.h>
#include <jni.h>
#include <string>
#include <filesystem>
#include <vector>
#include <array>
#include <algorithm>
#include <cstdint>
#include <utility>
#include <limits>
#include <optional>

#include <android/state.h>
#include <android/input_dialog.h>
#include <android/thread.h>
#include <common/android/storage.h>
#include <common/fileutils.h>
#include <common/path.h>
#include <config/config.h>
#include <drivers/audio/audio.h>
#include <drivers/camera/backend/android/emulator_camera_jni_public.h>
#include <drivers/camera/camera_collection.h>
#include <drivers/camera/backend/android/camera_collection_android.h>
#include <drivers/graphics/graphics.h>
#include <drivers/graphics/texture_pack.h>
#include <drivers/location/backend/android/location_android.h>
#include <services/fbs/texture_resources.h>

#include <common/android/jniutils.h>

#if EKA2L1_ARCH(ARM)
#include <cpu/12l1r/tests/test_entry.h>
#endif

#define CATCH_CONFIG_RUNNER
#define CATCH_CONFIG_ANDROID_LOGWRITE

#include <catch2/catch.hpp>

ANativeWindow *s_surf;
std::unique_ptr<eka2l1::android::emulator> state;
bool inited = false;

static std::unique_lock<std::recursive_mutex> lock_debug_control() {
    return std::unique_lock<std::recursive_mutex>(state->debug_mutex);
}

static bool close_session() {
    if (!state || !state->symsys) return false;
    std::lock_guard<std::recursive_mutex> guard(state->debug_mutex);
    // Invalidate exit callbacks before destroying the guest processes.
    ++state->session_generation;
    if (state->debug_backend) state->debug_backend->reset_session();
    // Server teardown waits for queued GL work; a paused graphics thread must
    // be able to drain that work even though the Android surface is detached.
    eka2l1::android::prepare_control_reset(*state);
    return state->symsys->reset();
}

enum class texture_scan_status : std::int64_t {
    ok = 0,
    no_app = 1,
    no_package = 2,
    no_recognized_files = 3,
    cancelled = 4,
    budget_exhausted = 5,
    error = 6,
    invalid_args = 7,
    unsupported_resources = 8
};

static void clear_jni_exception(JNIEnv *env) {
    if (env && env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

static bool read_atomic_cancelled(JNIEnv *env, jobject cancelled, jmethodID get_method,
    bool &jni_error) {
    if (jni_error) {
        return true;
    }
    if (!cancelled || !get_method) {
        return false;
    }
    const jboolean result = env->CallBooleanMethod(cancelled, get_method);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        jni_error = true;
        return true;
    }
    return result == JNI_TRUE;
}

static jlongArray make_texture_scan_result(JNIEnv *env, const std::array<std::int64_t, 25> &values) {
    jlongArray result = env->NewLongArray(static_cast<jsize>(values.size()));
    if (!result || env->ExceptionCheck()) {
        clear_jni_exception(env);
        return nullptr;
    }
    env->SetLongArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
    if (env->ExceptionCheck()) {
        clear_jni_exception(env);
        env->DeleteLocalRef(result);
        return nullptr;
    }
    return result;
}

static std::array<std::int64_t, 25> empty_texture_scan_result(texture_scan_status status) {
    std::array<std::int64_t, 25> result{};
    result[0] = static_cast<std::int64_t>(status);
    return result;
}

static void debug_java_call(const char *method, const char *signature, jlong uid = 0) {
    JNIEnv *env = eka2l1::common::jni::environment();
    jclass clazz = eka2l1::common::jni::find_class("com/github/eka2l1/emu/Emulator");
    jmethodID id = env->GetStaticMethodID(clazz, method, signature);
    if (signature[1] == 'J') env->CallStaticVoidMethod(clazz, id, uid);
    else env->CallStaticVoidMethod(clazz, id);
    env->DeleteLocalRef(clazz);
}

static void start_debug_control(int port) {
    if (port <= 0 || port > 65535) return;
    using namespace eka2l1;
    control::native_frontend frontend;
    frontend.platform = "android";
    frontend.documents = host_path{std::filesystem::current_path().string()};
    frontend.log = host_path{(std::filesystem::current_path() / "EKA2L1.log").string()};
    frontend.get_system = [] { return state->symsys.get(); };
    frontend.frames = [] { return state->debug_frames.load(); };
    frontend.can_capture = [] { return s_surf && !state->should_graphics_pause.load(); };
    frontend.launch = [](std::uint32_t uid) { debug_java_call("debugLaunchApp", "(J)V", uid); return true; };
    frontend.close = [] {
        close_session();
        debug_java_call("debugCloseApp", "()V");
    };
    frontend.boot = [](int index) { debug_java_call("debugCloseApp", "()V"); return android::control_boot_device(*state,index); };
    frontend.pause = [](bool paused) {
        state->should_emu_pause = paused;
        if (!paused) state->pause_sema.notify();
    };
    frontend.changed = [](control::native_change) { debug_java_call("debugContentChanged", "()V"); };
    if (state->sensor_driver) {
        state->sensor_driver->set_acceleration_override(nullptr);
        frontend.acceleration = [](const double *values) { state->sensor_driver->set_acceleration_override(values); };
    }
    state->debug_backend = std::make_shared<control::native_backend>(std::move(frontend));
    state->debug_service = std::make_unique<control::service>([](auto req, auto done) {
        std::lock_guard<std::recursive_mutex> guard(state->debug_mutex);
        done(state->debug_backend->handle(req));
    });
    state->debug_server = std::make_unique<control::server>();
    std::string error;
    if (!state->debug_server->start(port, [](auto req, auto done) { state->debug_service->handle(std::move(req),std::move(done)); },error)) {
        LOG_ERROR(FRONTEND_CMDLINE,"Unable to start debug control: {}",error);
    } else {
        LOG_INFO(FRONTEND_CMDLINE,"Debug control on 127.0.0.1:{}",port);
    }
}

extern "C" jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    eka2l1::common::jni::virtual_machine = vm;

#if EKA2L1_ARCH(ARM)
    eka2l1::arm::r12l1::register_all_tests();
#endif

    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_setDirectory(
    JNIEnv *env,
    jclass clazz,
    jstring path) {
    const char *cstr = env->GetStringUTFChars(path, nullptr);
    eka2l1::host_path cpath{std::string(cstr)};
    env->ReleaseStringUTFChars(path, cstr);

    const auto executable_directory = eka2l1::file_directory(cpath);
    eka2l1::common::set_current_directory(eka2l1::host_path{executable_directory});
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_startNative(
    JNIEnv *env,
    jclass clazz, jint debug_port) {
    eka2l1::common::jni::init_classloader();
    eka2l1::common::android::register_storage_callbacks(env);
    eka2l1::drivers::android::register_camera_callbacks(env);

    state = std::make_unique<eka2l1::android::emulator>();
    state->debug_control_enabled = debug_port > 0 && debug_port <= 65535;
    const bool ready = emulator_entry(*state);
    start_debug_control(debug_port);
    return ready || (debug_port > 0 && debug_port <= 65535);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getApps(
    JNIEnv *env,
    jclass clazz) {
    auto control_guard = lock_debug_control();
    std::vector<std::string> info = state->launcher->get_apps();
    jobjectArray japps = env->NewObjectArray(static_cast<jsize>(info.size()),
        env->FindClass("java/lang/String"),
        nullptr);
    for (jsize i = 0; i < info.size(); ++i)
        env->SetObjectArrayElement(japps, i, env->NewStringUTF(info[i].c_str()));
    return japps;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_github_eka2l1_emu_Emulator_extractInstalledTextures(
    JNIEnv *env, jclass, jint uid, jstring root, jobject cancelled) {
    std::array<std::int64_t, 25> invalid = empty_texture_scan_result(texture_scan_status::invalid_args);
    if (!env) {
        return nullptr;
    }
    if (uid == 0 || !root || !cancelled || !state) {
        return make_texture_scan_result(env, invalid);
    }

    jclass cancelled_class = env->GetObjectClass(cancelled);
    if (!cancelled_class || env->ExceptionCheck()) {
        clear_jni_exception(env);
        return make_texture_scan_result(env, invalid);
    }
    jmethodID get_method = env->GetMethodID(cancelled_class, "get", "()Z");
    if (!get_method || env->ExceptionCheck()) {
        clear_jni_exception(env);
        env->DeleteLocalRef(cancelled_class);
        return make_texture_scan_result(env, invalid);
    }

    const char *root_chars = env->GetStringUTFChars(root, nullptr);
    if (!root_chars || env->ExceptionCheck()) {
        clear_jni_exception(env);
        env->DeleteLocalRef(cancelled_class);
        return make_texture_scan_result(env, invalid);
    }
    std::string root_path;
    try {
        root_path.assign(root_chars);
    } catch (...) {
        env->ReleaseStringUTFChars(root, root_chars);
        env->DeleteLocalRef(cancelled_class);
        return make_texture_scan_result(env,
            empty_texture_scan_result(texture_scan_status::error));
    }
    env->ReleaseStringUTFChars(root, root_chars);
    if (root_path.empty()) {
        env->DeleteLocalRef(cancelled_class);
        return make_texture_scan_result(env, invalid);
    }

    bool jni_error = false;
    if (read_atomic_cancelled(env, cancelled, get_method, jni_error)) {
        env->DeleteLocalRef(cancelled_class);
        std::array<std::int64_t, 25> result = empty_texture_scan_result(
            jni_error ? texture_scan_status::error : texture_scan_status::cancelled);
        result[15] = jni_error ? 0 : 1;
        return make_texture_scan_result(env, result);
    }

    try {
        eka2l1::android::installed_texture_snapshot snapshot;
        std::uint64_t generation = 0;
        std::uint32_t device = 0;
        {
            std::lock_guard<std::recursive_mutex> guard(state->debug_mutex);
            if (!state->symsys || !state->launcher) {
                env->DeleteLocalRef(cancelled_class);
                return make_texture_scan_result(env,
                    empty_texture_scan_result(texture_scan_status::error));
            }
            generation = state->session_generation.load();
            device = state->launcher->get_current_device();
            snapshot = state->launcher->snapshot_installed_texture_files(static_cast<std::uint32_t>(uid));
        }

        if (!snapshot.application_found) {
            env->DeleteLocalRef(cancelled_class);
            return make_texture_scan_result(env,
                empty_texture_scan_result(texture_scan_status::no_app));
        }

        bool session_changed = false;
        bool cancellation_requested = false;
        // N-Gage cards may have no SIS package manifest. In that case the
        // package resolver provides only a trusted single-game scope derived
        // from this app's APA executable path. Keep enumeration bounded and
        // confined to those copied roots; never widen to system/apps itself.
        bool directory_budget_exhausted = false;
        if (!snapshot.scoped_directories.empty()) {
            constexpr std::size_t max_fallback_files = 4096;
            constexpr std::size_t max_fallback_directories = 1024;
            constexpr std::size_t max_directory_entries = 512;
            constexpr std::size_t max_fallback_depth = 8;
            std::vector<std::pair<eka2l1::guest_path, std::size_t>> pending;
            for (const auto &directory : snapshot.scoped_directories) {
                pending.emplace_back(directory, 0);
            }
            std::size_t visited_directories = 0;
            while (!pending.empty() && snapshot.files.size() < max_fallback_files
                   && visited_directories < max_fallback_directories) {
                if (read_atomic_cancelled(env, cancelled, get_method, jni_error)) {
                    cancellation_requested = !jni_error;
                    break;
                }
                auto current = std::move(pending.back());
                pending.pop_back();

                std::lock_guard<std::recursive_mutex> guard(state->debug_mutex);
                if (!state->symsys || !state->launcher
                    || state->session_generation.load() != generation
                    || state->launcher->get_current_device() != device) {
                    session_changed = true;
                    break;
                }
                eka2l1::io_system *io = state->symsys->get_io_system();
                if (!io) {
                    continue;
                }
                auto directory = io->open_dir(current.first);
                if (!directory) {
                    continue;
                }
                ++visited_directories;
                std::size_t entries = 0;
                while (entries < max_directory_entries && snapshot.files.size() < max_fallback_files) {
                    auto entry = directory->get_next_entry();
                    if (!entry) {
                        break;
                    }
                    ++entries;
                    if (entry->type == eka2l1::io_component_type::dir) {
                        if (current.second < max_fallback_depth
                            && visited_directories + pending.size() < max_fallback_directories) {
                            pending.emplace_back(entry->full_path, current.second + 1);
                        } else {
                            directory_budget_exhausted = true;
                        }
                    } else if (entry->type == eka2l1::io_component_type::file) {
                        snapshot.files.push_back(entry->full_path);
                    }
                }
                if (entries == max_directory_entries || snapshot.files.size() == max_fallback_files) {
                    directory_budget_exhausted = true;
                }
            }
            if (!pending.empty()) {
                directory_budget_exhausted = true;
            }
            std::sort(snapshot.files.begin(), snapshot.files.end());
            snapshot.files.erase(std::unique(snapshot.files.begin(), snapshot.files.end()), snapshot.files.end());
        }

        eka2l1::drivers::texture_pack_options options;
        options.dump = true;
        options.replace = false;
        options.root = root_path;

        auto plan = eka2l1::make_texture_resource_offline_scan_plan(
            static_cast<std::uint32_t>(uid), snapshot.application_resolved,
            std::move(snapshot.files), snapshot.palette_256 ? &*snapshot.palette_256 : nullptr,
            snapshot.package_resolved, snapshot.registry_path_fallback, snapshot.directory_fallback);

        auto cancelled_check = [&]() {
            if (session_changed) {
                return true;
            }
            if (read_atomic_cancelled(env, cancelled, get_method, jni_error)) {
                cancellation_requested = !jni_error;
                return true;
            }
            std::lock_guard<std::recursive_mutex> guard(state->debug_mutex);
            if (!state->symsys || !state->launcher
                || state->session_generation.load() != generation
                || state->launcher->get_current_device() != device) {
                session_changed = true;
                return true;
            }
            return false;
        };

        std::size_t input_limited_files = 0;
        auto read_file = [&](const eka2l1::guest_path &path, std::size_t max_bytes,
                             std::vector<std::uint8_t> &out) {
            out.clear();
            if (cancelled_check() || max_bytes == 0) {
                return false;
            }
            std::lock_guard<std::recursive_mutex> guard(state->debug_mutex);
            if (!state->symsys || !state->launcher
                || state->session_generation.load() != generation
                || state->launcher->get_current_device() != device) {
                session_changed = true;
                return false;
            }
            eka2l1::io_system *io = state->symsys->get_io_system();
            if (!io) {
                return false;
            }
            eka2l1::symfile file = io->open_file(path, READ_MODE | BIN_MODE);
            if (!file || !file->valid()) {
                return false;
            }
            const std::uint64_t size = file->size();
            if (size > max_bytes) {
                ++input_limited_files;
                return false;
            }
            if (size > std::numeric_limits<std::uint32_t>::max()) {
                return false;
            }
            out.resize(static_cast<std::size_t>(size));
            constexpr std::uint32_t read_chunk_bytes = 64 * 1024;
            for (std::uint64_t offset = 0; offset < size;) {
                // Poll cancellation while holding the emulator lock, so the VFS
                // session/device identity cannot change between bounded chunks.
                if (read_atomic_cancelled(env, cancelled, get_method, jni_error)) {
                    cancellation_requested = !jni_error;
                    out.clear();
                    return false;
                }
                if (!state->symsys || !state->launcher
                    || state->session_generation.load() != generation
                    || state->launcher->get_current_device() != device) {
                    session_changed = true;
                    out.clear();
                    return false;
                }
                const auto chunk_size = static_cast<std::uint32_t>(
                    std::min<std::uint64_t>(size - offset, read_chunk_bytes));
                if (file->read_file(offset, out.data() + static_cast<std::size_t>(offset),
                        chunk_size, 1) != chunk_size) {
                    out.clear();
                    return false;
                }
                offset += chunk_size;
            }
            return true;
        };

        auto scan = eka2l1::scan_offline_texture_resource_files(
            plan, read_file, options, {}, cancelled_check);
        // Validate once more after the last decode/write, which runs outside the state lock.
        cancelled_check();
        scan.files_limited += input_limited_files;
        scan.read_errors -= std::min(scan.read_errors, input_limited_files);
        scan.budget_exhausted = scan.budget_exhausted || directory_budget_exhausted
            || input_limited_files != 0;
        scan.cancelled = cancellation_requested;

        std::array<std::int64_t, 25> result{};
        result[1] = scan.application_resolved ? 1 : 0;
        result[2] = static_cast<std::int64_t>(scan.files_planned);
        result[3] = static_cast<std::int64_t>(scan.files_considered);
        result[4] = static_cast<std::int64_t>(scan.files_read);
        result[5] = static_cast<std::int64_t>(scan.read_errors);
        result[6] = static_cast<std::int64_t>(scan.unrecognized_files);
        result[7] = static_cast<std::int64_t>(scan.candidates);
        result[8] = static_cast<std::int64_t>(scan.images_found);
        result[9] = static_cast<std::int64_t>(scan.outputs_verified);
        result[10] = static_cast<std::int64_t>(scan.write_errors);
        result[11] = static_cast<std::int64_t>(scan.images_skipped);
        result[12] = static_cast<std::int64_t>(scan.input_bytes);
        result[13] = static_cast<std::int64_t>(scan.rgba_bytes);
        result[14] = scan.budget_exhausted ? 1 : 0;
        result[15] = scan.cancelled ? 1 : 0;
        result[16] = static_cast<std::int64_t>(scan.unsupported_files);
        result[17] = static_cast<std::int64_t>(scan.rejected_signatures);
        result[18] = static_cast<std::int64_t>(scan.archives_opened);
        result[19] = static_cast<std::int64_t>(scan.archive_entries);
        result[20] = static_cast<std::int64_t>(scan.compressed_streams);
        result[21] = static_cast<std::int64_t>(scan.encrypted_entries);
        result[22] = static_cast<std::int64_t>(scan.archive_errors);
        result[23] = static_cast<std::int64_t>(scan.files_limited);
        result[24] = static_cast<std::int64_t>(scan.expanded_bytes);

        texture_scan_status status = texture_scan_status::ok;
        if (jni_error || session_changed) {
            status = texture_scan_status::error;
        } else if (scan.cancelled) {
            status = texture_scan_status::cancelled;
        } else if (scan.budget_exhausted) {
            status = texture_scan_status::budget_exhausted;
        } else if (scan.write_errors != 0 || scan.outputs_verified < scan.images_found
                   || scan.read_errors != 0) {
            status = texture_scan_status::error;
        } else if (!scan.package_resolved && scan.files_planned == 0) {
            status = texture_scan_status::no_package;
        } else if (scan.unsupported_files != 0) {
            status = texture_scan_status::unsupported_resources;
        } else if (scan.images_found == 0 && scan.files_read != 0
                   && scan.unrecognized_files == scan.files_read && scan.candidates == 0) {
            status = texture_scan_status::no_recognized_files;
        } else if (scan.images_found == 0 && scan.files_planned != 0) {
            status = texture_scan_status::error;
        }
        result[0] = static_cast<std::int64_t>(status);
        env->DeleteLocalRef(cancelled_class);
        return make_texture_scan_result(env, result);
    } catch (...) {
        clear_jni_exception(env);
        env->DeleteLocalRef(cancelled_class);
        return make_texture_scan_result(env,
            empty_texture_scan_result(texture_scan_status::error));
    }
}

static void redraw_screens_immediately() {
    state->graphics_driver->wait_for(&state->present_status);

    eka2l1::drivers::graphics_command_builder builder;
    state->launcher->draw(builder, state->winserv ? state->winserv->get_screens() : nullptr,
                          state->window->window_fb_size().x,
                          state->window->window_fb_size().y);

    state->present_status = -100;
    builder.present(&state->present_status);

    eka2l1::drivers::command_list retrieved = builder.retrieve_command_list();
    state->graphics_driver->submit_command_list(retrieved);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_launchApp(JNIEnv *env, jclass clazz, jint uid) {
    auto control_guard = lock_debug_control();
    const auto generation = ++state->session_generation;
    auto exited = [generation](eka2l1::kernel::process *) {
        if (generation == state->session_generation.load()) debug_java_call("exitInstance", "()V");
    };
    if (state->debug_backend) {
        state->debug_backend->launch_app(uid, exited);
    } else state->launcher->launch_app(uid, exited);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_surfaceChanged(JNIEnv *env, jclass clazz, jobject surface,
    jint width, jint height) {
    auto control_guard = lock_debug_control();
    s_surf = ANativeWindow_fromSurface(env, surface);
    state->window->surface_changed(s_surf, width, height);
    if (!inited) {
        init_threads(*state);
        inited = true;
    } else {
        start_threads(*state);
    }
}

extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_surfaceRedrawNeeded(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    if (!s_surf) return;
    redraw_screens_immediately();
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_surfaceDestroyed(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    pause_threads(*state);
    ANativeWindow_release(s_surf);
    s_surf = nullptr;
    state->window->surface_changed(s_surf, 0, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_pressKey(JNIEnv *env, jclass clazz, jint key,
    jint keyState) {
    auto control_guard = lock_debug_control();
    press_key(*state, key, keyState);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_touchScreen(JNIEnv *env, jclass clazz, jint x, jint y,
    jint z, jint action, jint pointer_id) {
    auto control_guard = lock_debug_control();
    touch_screen(*state, x, y, z, action, pointer_id);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_github_eka2l1_emu_Emulator_installApp(JNIEnv *env, jclass clazz, jstring path) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(path, nullptr);
    eka2l1::host_path cpath{std::string(cstr)};
    env->ReleaseStringUTFChars(path, cstr);

    return state->launcher->install_app(cpath);
}

static jobjectArray retrieve_jni_string_array_from_vector(JNIEnv *env, const std::vector<std::string> &strings) {
    jobjectArray jdevices = env->NewObjectArray(static_cast<jsize>(strings.size()),
                                                env->FindClass("java/lang/String"),
                                                nullptr);
    for (jsize i = 0; i < strings.size(); ++i)
        env->SetObjectArrayElement(jdevices, i, env->NewStringUTF(strings[i].c_str()));
    return jdevices;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getDevices(
    JNIEnv *env,
    jclass clazz) {
    auto control_guard = lock_debug_control();
    return retrieve_jni_string_array_from_vector(env, state->launcher->get_devices());
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getDeviceFirmwareCodes(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    return retrieve_jni_string_array_from_vector(env, state->launcher->get_device_firwmare_codes());
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_setCurrentDevice(JNIEnv *env, jclass clazz, jint id, jboolean is_temp) {
    auto control_guard = lock_debug_control();
    state->launcher->set_current_device(id, is_temp);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_setDeviceName(JNIEnv *env, jclass clazz, jint id, jstring new_name) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(new_name, nullptr);
    state->launcher->set_device_name(id, cstr);
    env->ReleaseStringUTFChars(new_name, cstr);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_deleteDevice(JNIEnv *env, jclass clazz, jint id) {
    auto control_guard = lock_debug_control();
    return state->launcher->delete_device(id);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_rescanDevices(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    state->launcher->rescan_devices();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_github_eka2l1_emu_Emulator_getCurrentDevice(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    return state->launcher->get_current_device();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_isTouchScreenDevice(JNIEnv *env, jclass clazz, jstring firmware_code) {
    auto control_guard = lock_debug_control();
    std::string code;
    if (firmware_code) {
        const char *cstr = env->GetStringUTFChars(firmware_code, nullptr);
        code = cstr;
        env->ReleaseStringUTFChars(firmware_code, cstr);
    }
    return state->launcher->is_touch_screen_device(code);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_github_eka2l1_emu_Emulator_installDevice(JNIEnv *env, jclass clazz, jstring rpkg_path,
    jstring rom_path, jboolean install_rpkg, jboolean isolate_drives) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(rpkg_path, nullptr);
    eka2l1::host_path crpkg_path{std::string(cstr)};
    env->ReleaseStringUTFChars(rpkg_path, cstr);
    cstr = env->GetStringUTFChars(rom_path, nullptr);
    eka2l1::host_path crom_path{std::string(cstr)};
    env->ReleaseStringUTFChars(rom_path, cstr);

    return state->launcher->install_device(crpkg_path, crom_path, install_rpkg, isolate_drives);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_doesRomNeedRPKG(JNIEnv *env, jclass clazz, jstring rom_path) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(rom_path, nullptr);
    const bool result = state->launcher->does_rom_need_rpkg(eka2l1::host_path(cstr));

    env->ReleaseStringUTFChars(rom_path, cstr);
    return result;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getPackages(
    JNIEnv *env,
    jclass clazz) {
    auto control_guard = lock_debug_control();
    std::vector<std::string> info = state->launcher->get_packages();
    jobjectArray jpackages = env->NewObjectArray(static_cast<jsize>(info.size()),
        env->FindClass("java/lang/String"),
        nullptr);
    for (jsize i = 0; i < info.size(); ++i)
        env->SetObjectArrayElement(jpackages, i, env->NewStringUTF(info[i].c_str()));
    return jpackages;
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_uninstallPackage(JNIEnv *env, jclass clazz, jint uid, jint ext_index) {
    auto control_guard = lock_debug_control();
    state->launcher->uninstall_package(uid, ext_index);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_mountSdCard(JNIEnv *env, jclass clazz, jstring path) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(path, nullptr);
    eka2l1::host_path cpath{std::string(cstr)};
    env->ReleaseStringUTFChars(path, cstr);

    state->launcher->mount_sd_card(cpath);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_loadConfig(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    state->launcher->load_config();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_validHostMapping(JNIEnv *env, jclass clazz, jstring hostname, jstring target) {
    if (!hostname || !target) {
        return JNI_FALSE;
    }
    const char *name = env->GetStringUTFChars(hostname, nullptr);
    if (!name) {
        return JNI_FALSE;
    }
    const std::string name_copy(name);
    env->ReleaseStringUTFChars(hostname, name);
    const char *address = env->GetStringUTFChars(target, nullptr);
    if (!address) {
        return JNI_FALSE;
    }
    const bool valid = eka2l1::config::valid_host_pattern(name_copy) && eka2l1::config::valid_host_target(address);
    env->ReleaseStringUTFChars(target, address);
    return valid;
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_setLanguage(JNIEnv *env, jclass clazz, jint language_id) {
    auto control_guard = lock_debug_control();
    state->launcher->set_language(language_id);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_setRtosLevel(JNIEnv *env, jclass clazz, jint level) {
    auto control_guard = lock_debug_control();
    state->launcher->set_rtos_level(level);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_updateAppSetting(JNIEnv *env, jclass clazz, jint uid) {
    auto control_guard = lock_debug_control();
    state->launcher->update_app_setting(uid);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_github_eka2l1_emu_Emulator_getDefaultTexturePackPath(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    eka2l1::host_path current_dir;
    eka2l1::common::get_current_directory(current_dir);
    const eka2l1::host_path root = state->conf.storage.join("textures").absolute(current_dir);
    return env->NewStringUTF(root.utf8().c_str());
}

extern "C" JNIEXPORT jintArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getScreenModeSizes(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    std::vector<eka2l1::vec2> sizes = state->launcher->get_screen_mode_sizes();
    std::vector<jint> flat;
    for (const eka2l1::vec2 &size : sizes) {
        flat.push_back(size.x);
        flat.push_back(size.y);
    }
    jintArray result = env->NewIntArray(static_cast<jsize>(flat.size()));
    env->SetIntArrayRegion(result, 0, static_cast<jsize>(flat.size()), flat.data());
    return result;
}

extern "C" JNIEXPORT jobject JNICALL
Java_com_github_eka2l1_emu_Emulator_getAppIcon(JNIEnv *env, jclass clazz, jlong uid) {
    auto control_guard = lock_debug_control();
    return state->launcher->get_app_icon(env, uid);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getLanguageIds(
    JNIEnv *env,
    jclass clazz) {
    auto control_guard = lock_debug_control();
    std::vector<std::string> language_ids = state->launcher->get_language_ids();
    jobjectArray jlanguage_ids = env->NewObjectArray(static_cast<jsize>(language_ids.size()),
        env->FindClass("java/lang/String"),
        nullptr);
    for (jsize i = 0; i < language_ids.size(); ++i)
        env->SetObjectArrayElement(jlanguage_ids, i, env->NewStringUTF(language_ids[i].c_str()));
    return jlanguage_ids;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getLanguageNames(
    JNIEnv *env,
    jclass clazz) {
    auto control_guard = lock_debug_control();
    std::vector<std::string> language_names = state->launcher->get_language_names();
    jobjectArray jlanguage_names = env->NewObjectArray(static_cast<jsize>(language_names.size()),
        env->FindClass("java/lang/String"),
        nullptr);
    for (jsize i = 0; i < language_names.size(); ++i)
        env->SetObjectArrayElement(jlanguage_names, i, env->NewStringUTF(language_names[i].c_str()));
    return jlanguage_names;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_setScreenParams(JNIEnv *env, jclass clazz,
                                                    jint background_color, jint scale_ratio,
                                                    jint scale_type, jint gravity,
                                                    jstring bg_img_path, jfloat bg_img_opacity,
                                                    jboolean bg_img_keep_aspect) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(bg_img_path, nullptr);
    eka2l1::host_path cpath{std::string(cstr)};
    env->ReleaseStringUTFChars(bg_img_path, cstr);

    state->launcher->set_screen_params(background_color, scale_ratio, scale_type, gravity, cpath, bg_img_opacity, bg_img_keep_aspect);
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_runTest(JNIEnv *env, jclass clazz, jstring test_name) {
    const char *test_name_c = env->GetStringUTFChars(test_name, nullptr);

    const char *arguments[] = {
            "fake.exe",
            test_name_c
    };

    const int argument_count = 2;

    bool result = (Catch::Session().run(argument_count, arguments) == 0);
    env->ReleaseStringUTFChars(test_name, test_name_c);

    return result;
}

extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_submitInput(JNIEnv *env, jclass clazz, jstring text) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(text, nullptr);
    std::string ctext = std::string(cstr);
    state->launcher->on_finished_text_input(ctext, false);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_EmulatorCamera_onCaptureImageDelivered(JNIEnv *env, jclass clazz,
                                                                  jint index, jbyteArray raw_data,
                                                                  jint error_code) {
    eka2l1::drivers::camera::collection_android *collection = reinterpret_cast
            <eka2l1::drivers::camera::collection_android *>(eka2l1::drivers::camera::get_collection());

    if (collection) {
        if (!raw_data) {
            collection->handle_image_capture_delivered(index, nullptr, 0, error_code);
            return;
        }

        jboolean is_data_copy = false;
        jsize data_size = env->GetArrayLength(raw_data);
        jbyte *data = env->GetByteArrayElements(raw_data, &is_data_copy);
        collection->handle_image_capture_delivered(index, data, static_cast<int>(data_size), error_code);
        env->ReleaseByteArrayElements(raw_data, data, 0);
    }
}
extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_EmulatorCamera_onFrameViewfinderDelivered(JNIEnv *env, jclass clazz,
                                                                     jint index,
                                                                     jbyteArray raw_data,
                                                                     jint error_code) {
    eka2l1::drivers::camera::collection_android *collection = reinterpret_cast
            <eka2l1::drivers::camera::collection_android *>(eka2l1::drivers::camera::get_collection());

    if (collection) {
        if (!raw_data) {
            collection->handle_frame_viewfinder_delivered(index, nullptr, 0, error_code);
            return;
        }

        jboolean is_data_copy = false;
        jsize data_size = env->GetArrayLength(raw_data);
        jbyte *data = env->GetByteArrayElements(raw_data, &is_data_copy);
        collection->handle_frame_viewfinder_delivered(index, data, static_cast<int>(data_size), error_code);
        env->ReleaseByteArrayElements(raw_data, data, 0);
    }
}
extern "C"
JNIEXPORT jint JNICALL
Java_com_github_eka2l1_emu_EmulatorCamera_guestFrameRotation(JNIEnv *env, jclass clazz) {
    return eka2l1::drivers::camera::frame_rotation();
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_EmulatorCamera_doesCameraAllowNewFrame(JNIEnv *env, jclass clazz,
                                                                  jint index) {
    eka2l1::drivers::camera::collection_android *collection = reinterpret_cast
            <eka2l1::drivers::camera::collection_android *>(eka2l1::drivers::camera::get_collection());

    return collection->reserved_wants_new_frame(index);
}

extern "C"
JNIEXPORT jint JNICALL
Java_com_github_eka2l1_emu_Emulator_installNGageGame(JNIEnv *env, jclass clazz, jstring path) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(path, nullptr);
    eka2l1::host_path cpath{std::string(cstr)};
    env->ReleaseStringUTFChars(path, cstr);

    return state->launcher->install_ngage_game(cpath);
}
extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_submitQuestionDialogResponse(JNIEnv *env, jclass clazz,
                                                                 jlong id, jint value) {
    auto control_guard = lock_debug_control();
    state->launcher->on_question_dialog_finished(static_cast<std::uint64_t>(id), value);
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getSuccessInstalledLicenseGames(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    return retrieve_jni_string_array_from_vector(env, state->launcher->get_success_installed_license_games());
}

extern "C"
JNIEXPORT jobjectArray JNICALL
Java_com_github_eka2l1_emu_Emulator_getFailedInstalledLicenseGames(JNIEnv *env, jclass clazz) {
    auto control_guard = lock_debug_control();
    return retrieve_jni_string_array_from_vector(env, state->launcher->get_failed_installed_license_games());
}

extern "C"
JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_installNG2Licenses(JNIEnv *env, jclass clazz, jstring content) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(content, nullptr);
    std::string content_cpp = std::string(cstr);
    env->ReleaseStringUTFChars(content, cstr);

    return state->launcher->install_ng2_game_licenses(content_cpp);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_setCurrentMMCID(JNIEnv *env, jclass clazz, jstring new_mmcid) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(new_mmcid, nullptr);
    std::string mmc_id_str = std::string(cstr);
    env->ReleaseStringUTFChars(new_mmcid, cstr);

    state->launcher->set_current_mmc_id(mmc_id_str);
}
extern "C"
JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_saveScreenshotTo(JNIEnv *env, jclass clazz, jstring file_path) {
    auto control_guard = lock_debug_control();
    const char *cstr = env->GetStringUTFChars(file_path, nullptr);
    eka2l1::host_path file_path_std{std::string(cstr)};
    env->ReleaseStringUTFChars(file_path, cstr);

    return state->launcher->save_screenshot_to(file_path_std);
}

extern "C"
JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_EmulatorLocation_onLocationChanged(JNIEnv *env, jclass clazz,
                                                              jdouble latitude, jdouble longitude,
                                                              jfloat altitude,
                                                              jfloat horizontal_accuracy,
                                                              jfloat vertical_accuracy,
                                                              jfloat speed, jfloat speed_accuracy,
                                                              jfloat course, jfloat course_accuracy) {
    eka2l1::drivers::location_fix fix;
    fix.latitude_ = latitude;
    fix.longitude_ = longitude;
    fix.altitude_ = altitude;
    fix.horizontal_accuracy_ = horizontal_accuracy;
    fix.vertical_accuracy_ = vertical_accuracy;
    fix.speed_ = speed;
    fix.speed_accuracy_ = speed_accuracy;
    fix.course_ = course;
    fix.course_accuracy_ = course_accuracy;

    eka2l1::drivers::android::deliver_host_location(fix);
}

extern "C" JNIEXPORT void JNICALL
Java_com_github_eka2l1_emu_Emulator_debugCloseNative(JNIEnv *, jclass) {
    close_session();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_github_eka2l1_emu_Emulator_closeSessionNative(JNIEnv *, jclass) {
    return close_session();
}

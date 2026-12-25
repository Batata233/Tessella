#include "tessella/guest_sysroot.h"

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <vector>

#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

#include <android/log.h>

#include "tessella/log.h"

#include "guest_boot.h"
#include "guest_net.h"
#include "guest_props.h"
#include "shim_libandroid.h"
#include "shim_libart.h"
#include "shim_libdvm.h"
#include "shim_libegl.h"
#include "shim_libglesv1.h"
#include "shim_libglesv2.h"
#include "shim_libglesv3.h"
#include "shim_libjnigraphics.h"
#include "shim_libmediandk.h"
#include "shim_libcamera2ndk.h"
#include "shim_libvulkan.h"
#include "shim_liblog.h"
#include "shim_libopensles.h"
#include "shim_libtsec_wrapper.h"
#include "sysroot_libc.h"
#include "sysroot_libcxx.h"
#include "sysroot_libcutils.h"
#include "sysroot_libdl.h"
#include "sysroot_libm.h"
#include "sysroot_linker.h"
#include "sysroot_libstdcpp.h"
#include "sysroot_libz.h"

namespace tessella {
namespace {

struct Image {
    const char* relative_path;  // inside the sysroot directory
    const char* guest_path;     // the path the guest uses
    const unsigned char* data;
    std::uint32_t size;
};

// Order matters only for diagnostics; the linker opens its dependencies itself.
// The last entries are not AOSP binaries: they are the platform shims the build
// generates from the NDK's API-24 stubs, exporting the Android API as traps into
// the HLE registry (see tools/gen_platform_shims.py).
const Image kImages[] = {
    {"tessella_boot", "/system/bin/tessella_boot", guest_boot::kBootImage, guest_boot::kBootSize},
    {"linker", "/system/bin/linker", sysroot_linker::kLinkerImage, sysroot_linker::kLinkerSize},
    {"libc.so", "/system/lib/libc.so", sysroot_libc::kLibcImage, sysroot_libc::kLibcSize},
    {"libm.so", "/system/lib/libm.so", sysroot_libm::kLibmImage, sysroot_libm::kLibmSize},
    {"libdl.so", "/system/lib/libdl.so", sysroot_libdl::kLibdlImage, sysroot_libdl::kLibdlSize},
    {"libstdc++.so", "/system/lib/libstdc++.so", sysroot_libstdcpp::kLibstdcppImage,
     sysroot_libstdcpp::kLibstdcppSize},
    {"libz.so", "/system/lib/libz.so", sysroot_libz::kLibzImage, sysroot_libz::kLibzSize},
    // Real AOSP libraries, not shims: a launcher that lists libcutils.so in
    // DT_NEEDED without importing anything from it still has to find the file,
    // or the linker aborts the whole library (Capcom's libbio4af.so does this).
    // libcutils links against libc++, so the C++ runtime ships with it.
    {"libc++.so", "/system/lib/libc++.so", sysroot_libcxx::kLibcxxImage,
     sysroot_libcxx::kLibcxxSize},
    {"libcutils.so", "/system/lib/libcutils.so", sysroot_libcutils::kLibcutilsImage,
     sysroot_libcutils::kLibcutilsSize},
    {"libEGL.so", "/system/lib/libEGL.so", shims::kEglImage, shims::kEglSize},
    {"libGLESv1_CM.so", "/system/lib/libGLESv1_CM.so", shims::kGlesv1Image, shims::kGlesv1Size},
    {"libGLESv2.so", "/system/lib/libGLESv2.so", shims::kGlesv2Image, shims::kGlesv2Size},
    // A device carries libGLESv3.so as its own name; an engine may list it in
    // DT_NEEDED without ever naming v2, and the linker does not follow an alias.
    {"libGLESv3.so", "/system/lib/libGLESv3.so", shims::kGlesv3Image, shims::kGlesv3Size},
    {"libandroid.so", "/system/lib/libandroid.so", shims::kAndroidImage, shims::kAndroidSize},
    {"libjnigraphics.so", "/system/lib/libjnigraphics.so", shims::kJnigraphicsImage,
     shims::kJnigraphicsSize},
    {"liblog.so", "/system/lib/liblog.so", shims::kLogImage, shims::kLogSize},
    {"libOpenSLES.so", "/system/lib/libOpenSLES.so", shims::kOpenslesImage, shims::kOpenslesSize},
    // Media and camera answer through the same traps. Nothing behind them
    // decodes or captures yet: the HLE reports each call as unavailable, the
    // way a device without the codec or the camera would.
    {"libmediandk.so", "/system/lib/libmediandk.so", shims::kMediandkImage,
     shims::kMediandkSize},
    {"libcamera2ndk.so", "/system/lib/libcamera2ndk.so", shims::kCamera2ndkImage,
     shims::kCamera2ndkSize},
    // No Vulkan here: the loader answers that no driver is present, so an
    // engine takes its GLES path instead of waiting on the device's own loader.
    {"libvulkan.so", "/system/lib/libvulkan.so", shims::kVulkanImage, shims::kVulkanSize},
    // The runtime image is where a native library finds the JavaVM. ART devices
    // carry libart.so and Dalvik ones libdvm.so; the container answers both
    // names with the guest's own VM, so a game that opens either gets a VM that
    // its JNIEnv, method ids and threads already belong to.
    {"libart.so", "/system/lib/libart.so", shims::kArtImage, shims::kArtSize},
    {"libdvm.so", "/system/lib/libdvm.so", shims::kDvmImage, shims::kDvmSize},
    // Tegra's TSec streaming wrapper is a vendor image. Shield builds list it
    // in DT_NEEDED unconditionally, so without the name the launcher library
    // never loads and every Java_* export it carries stays unregistered.
    {"libtsec_wrapper.so", "/system/lib/libtsec_wrapper.so", shims::kTsecImage,
     shims::kTsecSize},
    // Not part of the platform image: the container's answer to a name lookup,
    // mapped before the application so its getaddrinfo() is the one that wins.
    {"libtessella_net.so", "/system/lib/libtessella_net.so", guest_net::kNetImage,
     guest_net::kNetSize},
    // The same for the property reads: bionic has no property area in this
    // container, so __system_property_get() answers from the guest profile.
    {"libtessella_props.so", "/system/lib/libtessella_props.so", guest_props::kPropsImage,
     guest_props::kPropsSize},
};

bool FileSize(const std::string& path, std::uint32_t* size) {
    struct stat st {};
    if (::stat(path.c_str(), &st) != 0) {
        return false;
    }
    if (!S_ISREG(st.st_mode)) {
        return false;
    }
    *size = static_cast<std::uint32_t>(st.st_size);
    return true;
}

bool WriteFile(const std::string& path, const void* data, std::uint32_t size, std::string* error) {
    // A partially written file from an interrupted run must never be treated as
    // the real library: write to a temporary name and rename over it.
    const std::string temporary = path + ".tmp";
    const int fd = ::open(temporary.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0644);
    if (fd < 0) {
        *error = "cannot create " + temporary + ": " + std::strerror(errno);
        return false;
    }
    const auto* bytes = static_cast<const unsigned char*>(data);
    std::uint32_t written = 0;
    while (written < size) {
        const ssize_t count = ::write(fd, bytes + written, size - written);
        if (count < 0) {
            if (errno == EINTR) {
                continue;
            }
            *error = "cannot write " + temporary + ": " + std::strerror(errno);
            ::close(fd);
            ::unlink(temporary.c_str());
            return false;
        }
        written += static_cast<std::uint32_t>(count);
    }
    if (::close(fd) != 0) {
        *error = "cannot close " + temporary + ": " + std::strerror(errno);
        ::unlink(temporary.c_str());
        return false;
    }
    if (::rename(temporary.c_str(), path.c_str()) != 0) {
        *error = "cannot rename " + temporary + ": " + std::strerror(errno);
        ::unlink(temporary.c_str());
        return false;
    }
    return true;
}

}  // namespace

GuestSysroot::GuestSysroot(std::string directory) : directory_(std::move(directory)) {}

std::string GuestSysroot::DefaultDirectory(const std::string& code_cache_dir) {
    return code_cache_dir + "/sysroot";
}

bool GuestSysroot::Materialize(std::string* error) {
    if (ready_) {
        return true;
    }
    if (directory_.empty()) {
        *error = "no sysroot directory";
        return false;
    }
    if (::mkdir(directory_.c_str(), 0755) != 0 && errno != EEXIST) {
        *error = "cannot create " + directory_ + ": " + std::strerror(errno);
        return false;
    }

    for (const Image& image : kImages) {
        const std::string path = directory_ + "/" + image.relative_path;
        std::uint32_t existing = 0;
        if (FileSize(path, &existing) && existing == image.size) {
            continue;
        }
        if (!WriteFile(path, image.data, image.size, error)) {
            return false;
        }
    }

    ready_ = true;
    std::string disk;
    for (const Image& image : kImages) {
        std::uint32_t actual = 0;
        FileSize(directory_ + "/" + image.relative_path, &actual);
        disk += std::string(disk.empty() ? "" : ", ") + image.relative_path + "=" +
                std::to_string(actual);
    }
    TESSELLA_LOG_INFO("Tessella", "sysroot: %s (%s) disk: %s",
                        directory_.c_str(), Inventory().c_str(), disk.c_str());
    return true;
}

std::string NormalizeSlashes(std::string_view path) {
    std::string out;
    out.reserve(path.size());
    bool prev_slash = false;
    for (char ch : path) {
        if (ch == '/') {
            if (!prev_slash) {
                out.push_back(ch);
                prev_slash = true;
            }
        } else {
            out.push_back(ch);
            prev_slash = false;
        }
    }
    return out;
}

bool IsHostLibraryTree(std::string_view path) {
    static constexpr std::string_view kBlockedPrefixes[] = {
        "/system/lib/",
        "/system/lib64/",
        "/vendor/lib/",
        "/vendor/lib64/",
        "/system/vendor/lib/",
        "/system/vendor/lib64/",
        "/product/lib/",
        "/product/lib64/",
        "/system_ext/lib/",
        "/system_ext/lib64/",
        "/odm/lib/",
        "/odm/lib64/",
    };
    for (const std::string_view prefix : kBlockedPrefixes) {
        if (path.size() >= prefix.size() && path.compare(0, prefix.size(), prefix) == 0) {
            return true;
        }
    }
    if (path.size() >= 6 && path.compare(0, 6, "/apex/") == 0) {
        if (path.find("/lib/") != std::string_view::npos ||
            path.find("/lib64/") != std::string_view::npos ||
            (path.size() >= 3 && path.compare(path.size() - 3, 3, ".so") == 0)) {
            return true;
        }
    }
    return false;
}

std::optional<std::string> GuestSysroot::HostPath(std::string_view guest_path) const {
    if (!ready_) {
        return std::nullopt;
    }
    const std::string normalized = NormalizeSlashes(guest_path);
    if (normalized == "/system/lib" || normalized == "/system/lib/") {
        return directory_;
    }
    for (const Image& image : kImages) {
        if (normalized == image.guest_path) {
            return directory_ + "/" + image.relative_path;
        }
    }
    // Never fall through to host 32-bit or 64-bit system/vendor library trees:
    // on 32+64 or Tango/HBT hosts that opens incompatible host Android .so
    // files, and on 64-bit-only SoCs (Snapdragon 8 Elite) those paths are
    // absent. Returning a sentinel inside the sysroot makes ENOENT uniform
    // across all hardware.
    if (IsHostLibraryTree(normalized)) {
        return directory_ + "/.missing";
    }
    return std::nullopt;
}

std::string GuestSysroot::Inventory() const {
    std::string text;
    for (const Image& image : kImages) {
        if (!text.empty()) {
            text += ", ";
        }
        text += image.guest_path;
        text += "=";
        text += std::to_string(image.size);
    }
    return text;
}

}  // namespace tessella

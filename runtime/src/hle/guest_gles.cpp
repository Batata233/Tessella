#include <android/log.h>

#include "tessella/log.h"
#include <dlfcn.h>

#include <algorithm>
#include <atomic>
#include <array>
#include <csetjmp>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <set>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#include "tessella/a32_machine.h"
#include "tessella/crash_handler.h"
#include "tessella/guest_arena.h"
#include "tessella/guest_modules.h"
#include "tessella/hle.h"
#include "tessella/host_gpu_quirks.h"
#include "tessella/handles.h"
#include "tessella/image_enhance.h"
#include "tessella/last_run_report.h"
#include "tessella/tessella_tweaks.h"

// GLES is forwarded to the host driver. The guest address space is the
// arena and the arena is ordinary host memory, so a guest pointer is already a
// pointer the driver can read and write. Everything else has to be marshalled:
//
//   * EGL objects are 64-bit host pointers and live in the shared handle table,
//     so only plain ints cross the boundary here;
//   * pointers the driver hands back (glGetString, glGetVertexAttribPointerv)
//     are host pointers and have to become guest addresses;
//   * the version string carries the driver's ES 3.x surface because loaders
//     such as glad parse it to decide which entry points to fetch; the ES 3.0
//     core calls this container serves (texture storage, framebuffer ops,
//     glReadBuffer) are forwarded to the host driver, and anything an engine
//     resolves but never calls costs nothing;
//   * the extension list is still filtered and GL_MAJOR/MINOR stay at 2.0, so
//     feature detection that goes through those paths keeps an engine on the
//     subset this container can serve.
//
// Every pointer that comes from the guest is range-checked against the arena
// with the size the driver is about to touch, so a bad guest pointer faults in
// the guest instead of taking the host process down.

namespace tessella {
namespace {

// The ES 3.0 entry points are exported by libGLESv3.so; libGLESv2.so carries the
// ES 2.0 set and, depending on the platform build, an incomplete copy of the 3.0
// one. Resolving through the ES 2.0 library alone left every 3.0 call null --
// glTexStorage2D, glBindSampler, glDrawBuffers, glMapBufferRange and the rest --
// and a null entry point is silently dropped by the handlers below. An engine on
// the 3.0 path then draws from textures that never received storage and presents
// a black frame with no error anywhere in the log. Both libraries are asked, the
// 3.0 one first.
void* GlSymbol(const char* name) {
    static void* es3 = dlopen("libGLESv3.so", RTLD_NOW | RTLD_LOCAL);
    static void* es2 = dlopen("libGLESv2.so", RTLD_NOW | RTLD_LOCAL);
    if (es3 != nullptr) {
        if (void* symbol = ::dlsym(es3, name)) {
            return symbol;
        }
    }
    if (es2 != nullptr) {
        if (void* symbol = ::dlsym(es2, name)) {
            return symbol;
        }
    }
    // A missing entry point used to be indistinguishable from a call that did
    // nothing, which is how the entire ES 3.0 surface stayed dead without a line
    // in the log. Say it once per name.
    static std::mutex reported_mutex;
    static std::set<std::string> reported;
    {
        const std::lock_guard lock(reported_mutex);
        if (reported.insert(name).second) {
            TESSELLA_LOG_WARN("Tessella", "gles: entry point %s is not on this driver", name);
        }
    }
    return nullptr;
}

template <typename Function>
Function Gl(const char* name) {
    return reinterpret_cast<Function>(GlSymbol(name));
}

// GLES 1.x entry points live in a different host library than the ES2 ones, and
// the fixed-function calls below exist only there. The guest asks EGL for a 1.0
// context, so the driver state those calls touch is the state its draw uses.
void* Gl1Symbol(const char* name) {
    static void* library = dlopen("libGLESv1_CM.so", RTLD_NOW | RTLD_LOCAL);
    if (library != nullptr) {
        if (void* symbol = ::dlsym(library, name)) {
            return symbol;
        }
    }
    // Same reasoning as above: an ES1 entry point the host library does not
    // export silently turns the call into a no-op, and the guest state that call
    // would have set never appears.
    static std::mutex reported_mutex;
    static std::set<std::string> reported;
    {
        const std::lock_guard lock(reported_mutex);
        if (reported.insert(name).second) {
            TESSELLA_LOG_WARN("Tessella", "gles: ES1 entry point %s is not on this driver", name);
        }
    }
    return nullptr;
}

template <typename Function>
Function Gl1(const char* name) {
    return reinterpret_cast<Function>(Gl1Symbol(name));
}

// Client version of the EGL context that is current on this thread, or 0 when
// EGL cannot say. The context is usually created by the guest's Java half,
// which talks to the host EGL directly, so the container never sees that
// eglCreateContext and cannot remember the version at creation time. A GLES 1.x
// context has neither shaders nor the ES2 entry points, and telling an engine
// that it has an ES 3 context sends it down a path the context cannot serve.
int CurrentContextVersion() {
    using GetCurrentDisplay = void* (*)(void);
    using GetCurrentContext = void* (*)(void);
    using QueryContext = int (*)(void*, void*, int, int*);
    static void* library = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    if (library == nullptr) {
        return 0;
    }
    static const auto get_display =
        reinterpret_cast<GetCurrentDisplay>(::dlsym(library, "eglGetCurrentDisplay"));
    static const auto get_context =
        reinterpret_cast<GetCurrentContext>(::dlsym(library, "eglGetCurrentContext"));
    static const auto query_context =
        reinterpret_cast<QueryContext>(::dlsym(library, "eglQueryContext"));
    if (get_display == nullptr || get_context == nullptr || query_context == nullptr) {
        return 0;
    }
    void* display = get_display();
    void* context = get_context();
    int version = 0;
    if (display == nullptr || context == nullptr ||
        query_context(display, context, 0x3098 /* EGL_CONTEXT_CLIENT_VERSION */, &version) == 0) {
        return 0;
    }
    return version;
}

// Dispatches an entry point present in both libGLESv1_CM and libGLESv2/v3
// according to the active EGL context's client version, falling back to ES2/3
// if the ES1 symbol is absent.
template <typename Function>
Function GlForVersion(int context_version, Function es1, Function es2) {
    return (context_version == 1 && es1 != nullptr) ? es1 : es2;
}

// The EGL context current on this thread, or null when EGL cannot say. The
// extension list belongs to a context, not to the process, so it is cached by
// this pointer: a process can hold contexts of different versions, and the
// guest asks index by index through glGetStringi.
void* CurrentEglContext() {
    using GetCurrentContext = void* (*)(void);
    static void* library = dlopen("libEGL.so", RTLD_NOW | RTLD_LOCAL);
    if (library == nullptr) {
        return nullptr;
    }
    static const auto get_context =
        reinterpret_cast<GetCurrentContext>(::dlsym(library, "eglGetCurrentContext"));
    return get_context != nullptr ? get_context() : nullptr;
}

bool ContainsExtensionToken(const char* list, std::string_view target) {
    if (list == nullptr || target.empty()) {
        return false;
    }
    std::string_view sv(list);
    std::size_t pos = 0;
    while ((pos = sv.find(target, pos)) != std::string_view::npos) {
        const bool left_ok = (pos == 0 || sv[pos - 1] == ' ');
        const std::size_t end = pos + target.size();
        const bool right_ok = (end == sv.size() || sv[end] == ' ');
        if (left_ok && right_ok) {
            return true;
        }
        pos = end;
    }
    return false;
}

bool HasAnisotropyExtension(int context_version) {
    constexpr std::string_view kExt = "GL_EXT_texture_filter_anisotropic";
    if (context_version >= 3) {
        static const auto get_iv = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
        static const auto get_stri =
            Gl<const unsigned char* (*)(unsigned int, unsigned int)>("glGetStringi");
        if (get_iv != nullptr && get_stri != nullptr) {
            int count = 0;
            get_iv(0x821D /* GL_NUM_EXTENSIONS */, &count);
            if (count > 0) {
                for (int i = 0; i < count; ++i) {
                    const auto* item =
                        reinterpret_cast<const char*>(get_stri(0x1F03, static_cast<unsigned int>(i)));
                    if (item != nullptr && kExt == item) {
                        return true;
                    }
                }
                return false;
            }
        }
    }
    static const auto get_str1 = Gl1<const unsigned char* (*)(unsigned int)>("glGetString");
    static const auto get_str2 = Gl<const unsigned char* (*)(unsigned int)>("glGetString");
    const auto get_str = GlForVersion(context_version, get_str1, get_str2);
    if (get_str == nullptr) {
        return false;
    }
    return ContainsExtensionToken(reinterpret_cast<const char*>(get_str(0x1F03)), kExt);
}

struct PendingGlError;
void StashHostError(PendingGlError& pending);

// Tessella: filtro anisotrópico forçado. Quando o jogo escolhe um filtro de
// minificação com mipmap, a textura recebe também o nível anisotrópico pedido
// (limitado ao do driver e verificado por contexto EGL para não gerar
// GL_INVALID_ENUM). Texturas sem mipmap ficam como o jogo deixou.
using AnisotropySetter = void (*)(unsigned int, unsigned int, float);

// The target is a texture target (glTexParameter) or a sampler object
// (glSamplerParameter, which a GLES3 engine such as SuperTuxKart filters with
// instead of the texture's own state); the setter is the matching entry point.
void ForceAnisotropy(PendingGlError& pending, unsigned target, unsigned pname, int param,
                     AnisotropySetter set) {
    constexpr unsigned kMinFilter = 0x2801;
    constexpr unsigned kMaxAnisotropy = 0x84FE;
    constexpr unsigned kMaxAnisotropyLimit = 0x84FF;
    const int wanted = tessella::engine::Anisotropy();
    if (wanted <= 1 || pname != kMinFilter || param < 0x2700 || param > 0x2703 || set == nullptr) {
        return;
    }
    void* context = CurrentEglContext();
    if (context == nullptr) {
        return;
    }
    const int version = CurrentContextVersion();
    const std::uint64_t cache_key =
        (static_cast<std::uint64_t>(reinterpret_cast<std::uintptr_t>(context)) << 4) ^
        static_cast<std::uint64_t>(version & 0xF);
    static std::mutex limits_mutex;
    static std::unordered_map<std::uint64_t, float> limits_by_context;
    float limit = -1.f;
    {
        const std::lock_guard lock(limits_mutex);
        if (const auto it = limits_by_context.find(cache_key); it != limits_by_context.end()) {
            limit = it->second;
        }
    }
    if (limit >= 0.f) {
        if (limit >= 1.f) {
            set(target, kMaxAnisotropy, std::min(static_cast<float>(wanted), limit));
            tessella::engine::RecordAnisotropyApplied();
        }
        return;
    }

    // Probe once per (EGLContext, ES client version) while shielding any pre-existing
    // guest error in `pending`: some GLES 1.x wrappers (e.g. Adreno ES-CM 1.1) advertise
    // GL_EXT_texture_filter_anisotropic yet raise GL_INVALID_ENUM on 0x84FE, and drivers
    // may reuse the same EGLContext pointer address for a later ES 2/3 context.
    StashHostError(pending);
    static const auto err1 = Gl1<unsigned int (*)(void)>("glGetError");
    static const auto err2 = Gl<unsigned int (*)(void)>("glGetError");
    const auto take_error = GlForVersion(version, err1, err2);
    limit = 0.f;
    if (HasAnisotropyExtension(version)) {
        static const auto get1 = Gl1<void (*)(unsigned int, float*)>("glGetFloatv");
        static const auto get2 = Gl<void (*)(unsigned int, float*)>("glGetFloatv");
        const auto get = GlForVersion(version, get1, get2);
        if (get != nullptr) {
            get(kMaxAnisotropyLimit, &limit);
            if (take_error != nullptr && take_error() != 0) {
                limit = 0.f;
            }
        }
    }
    bool accepted = false;
    if (limit >= 1.f) {
        set(target, kMaxAnisotropy, std::min(static_cast<float>(wanted), limit));
        const unsigned set_err = take_error != nullptr ? take_error() : 0u;
        if (set_err == 0u) {
            accepted = true;
            tessella::engine::RecordAnisotropyApplied();
        } else {
            limit = 0.f;
            tessella::engine::RecordAnisotropyRejected();
            TESSELLA_LOG_INFO(
                "Tessella",
                "anisotrópico (ctx=%p, gles=%d): driver rejeitou 0x84FE (err=0x%x), desativado",
                context, version, set_err);
        }
    } else {
        tessella::engine::RecordAnisotropyRejected();
    }
    {
        const std::lock_guard lock(limits_mutex);
        if (limits_by_context.size() > 64) {
            limits_by_context.clear();
        }
        limits_by_context[cache_key] = limit;
    }
    if (accepted) {
        TESSELLA_LOG_INFO("Tessella", "anisotrópico (ctx=%p, gles=%d): pedido %d, driver até %.0f",
                        context, version, wanted, limit);
    }
}

void ForceAnisotropy(PendingGlError& pending, unsigned target, unsigned pname, int param) {
    static const auto set1 = Gl1<AnisotropySetter>("glTexParameterf");
    static const auto set2 = Gl<AnisotropySetter>("glTexParameterf");
    ForceAnisotropy(pending, target, pname, param,
                    GlForVersion(CurrentContextVersion(), set1, set2));
}

float FloatArg(HleCall& call, std::size_t index) {
    const std::uint32_t bits = call.Arg(index);
    float value = 0.0f;
    std::memcpy(&value, &bits, sizeof(value));
    return value;
}

// A guest range the driver is about to read or write. `valid` is false when the
// guest passed a non-null address whose range is not mapped: that is a guest
// bug, and calling the driver with it would be a host crash, so the call is
// skipped. A null address is a legitimate GL null argument.
struct Buffer {
    void* bytes = nullptr;
    bool valid = true;
};

Buffer GuestBuffer(HleCall& call, std::uint32_t address, std::size_t length) {
    if (address == 0) {
        return Buffer{nullptr, true};
    }
    std::byte* bytes = call.Mapped(address, length);
    return Buffer{bytes, bytes != nullptr};
}

void RejectBuffer(const char* name, std::uint32_t address, std::size_t length) {
    static std::atomic<int> reported{0};
    if (reported.fetch_add(1) < 32) {
        TESSELLA_LOG_WARN("Tessella",
                            "gles: %s got unmapped guest range 0x%08x+%zu", name, address,
                            length);
    }
}

// An engine that reflects a program it could not build passes handle 0 to the
// query calls. The driver answers an invalid handle with an error and leaves the
// out-parameters alone; an engine that then trusts an uninitialized count
// enumerates for millions of iterations, which is indistinguishable from a hang.
// Answering "nothing" keeps the failure cheap, and the call site is worth naming
// once because it means a shader did not come back from the driver.
bool MissingObject(HleCall& call, std::uint32_t handle, const char* function) {
    if (handle != 0) {
        return false;
    }
    static std::mutex seen_mutex;
    static std::set<std::string> seen;
    const std::lock_guard lock(seen_mutex);
    if (seen.insert(function).second) {
        TESSELLA_LOG_WARN("Tessella",
                            "gles: %s called on handle 0 (lr=0x%08x)", function,
                            call.Machine().Reg(14));
    }
    return true;
}

bool CheckBuffer(const char* name, std::uint32_t address, const Buffer& buffer,
                 std::size_t length) {
    if (buffer.valid) {
        return true;
    }
    RejectBuffer(name, address, length);
    return false;
}

// Arrays of names are required when the count is non-zero: the driver writes
// count entries, so a null pointer there is a guest bug rather than GL null.
bool RequireArray(const char* name, std::uint32_t address, const Buffer& buffer,
                  std::size_t length, int count) {
    if (count > 0 && buffer.bytes == nullptr) {
        RejectBuffer(name, address, length);
        return false;
    }
    return CheckBuffer(name, address, buffer, length);
}

std::uint32_t GuestAddress(GuestArena& arena, const void* pointer) {
    const auto base = reinterpret_cast<std::uintptr_t>(arena.Base());
    const auto value = reinterpret_cast<std::uintptr_t>(pointer);
    if (value < base || value - base >= arena.Size()) {
        return 0;
    }
    return static_cast<std::uint32_t>(value - base);
}

// GLES 2.0 attribute list pointers are byte offsets into the bound buffer when
// one is bound and guest addresses otherwise.
void* OffsetOrPointer(HleCall& call, std::uint32_t address, std::uint32_t buffer,
                      std::size_t length, const char* name, bool* ok) {
    *ok = true;
    if (buffer != 0) {
        return reinterpret_cast<void*>(static_cast<std::uintptr_t>(address));
    }
    const Buffer range = GuestBuffer(call, address, length);
    *ok = CheckBuffer(name, address, range, length);
    return range.bytes;
}

// A fixed-function array argument (a matrix, a fog or material colour). Unlike a
// vertex array this is always guest memory and never a buffer offset, and the
// driver dereferences it immediately, so a null or unmapped range is refused
// instead of handed to the host.
template <typename Element, std::size_t Count>
const Element* ArrayArg(HleCall& call, std::uint32_t address, const char* name) {
    const std::size_t length = Count * sizeof(Element);
    const Buffer range = GuestBuffer(call, address, length);
    if (range.bytes == nullptr) {
        RejectBuffer(name, address, length);
        return nullptr;
    }
    return static_cast<const Element*>(range.bytes);
}

// A query out-parameter. The driver writes as many elements as the pname
// decides, so the caller maps the widest answer that pname can produce and the
// range check has to cover exactly that; a shorter mapping lets the driver write
// past the guest buffer that was checked.
template <typename Element>
Element* QueryArg(HleCall& call, std::uint32_t address, std::size_t count, const char* name) {
    const std::size_t length = count * sizeof(Element);
    Element* out = reinterpret_cast<Element*>(call.Mapped(address, length));
    if (out == nullptr) {
        RejectBuffer(name, address, length);
    }
    return out;
}

// Bytes per pixel of a client texture / readback buffer, or 0 for a format the
// helper does not know. A zero makes the caller skip the range check, so the
// table has to cover the ES 3.0 formats as well as the ES 2.0 ones.
std::size_t PixelSize(unsigned format, unsigned type) {
    // Types that pack a whole pixel into one element; the format does not add
    // components on top of them.
    switch (type) {
        case 0x8363:  // GL_UNSIGNED_SHORT_5_6_5
        case 0x8033:  // GL_UNSIGNED_SHORT_4_4_4_4
        case 0x8034:  // GL_UNSIGNED_SHORT_5_5_5_1
            return 2;
        case 0x8368:  // GL_UNSIGNED_INT_2_10_10_10_REV
        case 0x84fa:  // GL_UNSIGNED_INT_24_8
        case 0x8c3b:  // GL_UNSIGNED_INT_10F_11F_11F_REV
        case 0x8c3e:  // GL_UNSIGNED_INT_5_9_9_9_REV
            return 4;
        case 0x8dad:  // GL_FLOAT_32_UNSIGNED_INT_24_8_REV
            return 8;
        default:
            break;
    }
    std::size_t components = 0;
    switch (format) {
        case 0x1903:  // GL_RED
        case 0x8d94:  // GL_RED_INTEGER
            components = 1;
            break;
        case 0x8227:  // GL_RG
        case 0x8228:  // GL_RG_INTEGER
            components = 2;
            break;
        case 0x1907:  // GL_RGB
        case 0x8c40:  // GL_SRGB_EXT
        case 0x8d98:  // GL_RGB_INTEGER
            components = 3;
            break;
        case 0x1908:  // GL_RGBA
        case 0x8c42:  // GL_SRGB_ALPHA_EXT
        case 0x8d99:  // GL_RGBA_INTEGER
        case 0x80e1:  // GL_BGRA_EXT (see BgraToRgba)
            components = 4;
            break;
        case 0x190a:  // GL_LUMINANCE_ALPHA
            components = 2;
            break;
        case 0x1909:  // GL_LUMINANCE
        case 0x1906:  // GL_ALPHA
        case 0x1902:  // GL_DEPTH_COMPONENT
        case 0x84f9:  // GL_DEPTH_STENCIL
            components = 1;
            break;
        default:
            return 0;
    }
    std::size_t element = 0;
    switch (type) {
        case 0x1400:  // GL_BYTE
        case 0x1401:  // GL_UNSIGNED_BYTE
            element = 1;
            break;
        case 0x1402:  // GL_SHORT
        case 0x1403:  // GL_UNSIGNED_SHORT
        case 0x140b:  // GL_HALF_FLOAT
        case 0x8d61:  // GL_HALF_FLOAT_OES
            element = 2;
            break;
        case 0x1404:  // GL_INT
        case 0x1405:  // GL_UNSIGNED_INT
        case 0x1406:  // GL_FLOAT
            element = 4;
            break;
        default:
            return 0;
    }
    return components * element;
}

// Where the image sits inside the guest buffer the driver is about to read or
// write. GL_UNPACK_ROW_LENGTH and the skip values move it: a row can be longer
// than the image is wide and the first pixel can start several rows into the
// pointer. Ignoring them makes the check either too short -- the driver reads
// past the checked range -- or too long, and a valid call is refused.
std::size_t ImageSize(unsigned width, unsigned height, unsigned format, unsigned type,
                      int alignment, int row_length = 0, int skip_rows = 0,
                      int skip_pixels = 0) {
    const std::size_t pixel = PixelSize(format, type);
    if (pixel == 0 || width == 0 || height == 0) {
        return 0;
    }
    const std::size_t align = static_cast<std::size_t>(alignment > 0 ? alignment : 1);
    const std::size_t stride =
        static_cast<std::size_t>(row_length > 0 ? row_length : static_cast<int>(width));
    std::size_t row = stride * pixel;
    row = (row + align - 1) / align * align;
    const std::size_t first_row = static_cast<std::size_t>(skip_rows > 0 ? skip_rows : 0);
    const std::size_t first_column =
        static_cast<std::size_t>(skip_pixels > 0 ? skip_pixels : 0);
    const std::size_t first = first_row * row + first_column * pixel;
    return first + static_cast<std::size_t>(height - 1) * row +
           static_cast<std::size_t>(width) * pixel;
}

// The same for a 3D upload: images are padded to GL_UNPACK_IMAGE_HEIGHT rows and
// GL_UNPACK_SKIP_IMAGES of them can precede the first image.
std::size_t ImageSize3D(unsigned width, unsigned height, unsigned depth, unsigned format,
                        unsigned type, int alignment, int row_length, int skip_rows,
                        int skip_pixels, int image_height, int skip_images) {
    const std::size_t slice =
        ImageSize(width, height, format, type, alignment, row_length, skip_rows, skip_pixels);
    if (slice == 0 || depth == 0) {
        return 0;
    }
    const std::size_t pixel = PixelSize(format, type);
    const std::size_t align = static_cast<std::size_t>(alignment > 0 ? alignment : 1);
    const std::size_t stride =
        static_cast<std::size_t>(row_length > 0 ? row_length : static_cast<int>(width));
    std::size_t row = stride * pixel;
    row = (row + align - 1) / align * align;
    const std::size_t rows =
        static_cast<std::size_t>(image_height > 0 ? image_height : static_cast<int>(height));
    const std::size_t image = rows * row;
    const std::size_t first =
        static_cast<std::size_t>(skip_images > 0 ? skip_images : 0) * image;
    return first + slice + static_cast<std::size_t>(depth - 1) * image;
}

// How many elements glGet* writes for this pname. Multi-value state is the
// exception; most queries write one value. A multi-value pname missing from this
// table makes the range check too short and the driver then writes past the
// guest buffer that was checked, so the table has to cover every ES 2.0/3.0
// query that answers with more than one element.
std::size_t ValueCount(unsigned pname) {
    switch (pname) {
        // The fixed-function pipeline answers this query with its matrices, and
        // a matrix is the longest answer any glGet* gives: sixteen elements
        // written into a cell checked for one is sixty bytes past the buffer.
        // glGetFloatv(GL_MODELVIEW_MATRIX) is how an ES 1.x renderer reads its
        // transform back, so this is the common path and not a corner of it.
        case 0x0ba6:  // GL_MODELVIEW_MATRIX
        case 0x0ba7:  // GL_PROJECTION_MATRIX
        case 0x0ba8:  // GL_TEXTURE_MATRIX
        case 0x898d:  // GL_MODELVIEW_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898e:  // GL_PROJECTION_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898f:  // GL_TEXTURE_MATRIX_FLOAT_AS_INT_BITS_OES
            return 16;
        case 0x92be:  // GL_PRIMITIVE_BOUNDING_BOX
            return 8;
        case 0x0ba2:  // GL_VIEWPORT
        case 0x0c10:  // GL_SCISSOR_BOX
        case 0x0c22:  // GL_COLOR_CLEAR_VALUE
        case 0x0c23:  // GL_COLOR_WRITEMASK
        case 0x8005:  // GL_BLEND_COLOR
        case 0x0b00:  // GL_CURRENT_COLOR
        case 0x0b03:  // GL_CURRENT_TEXTURE_COORDS
        case 0x0b53:  // GL_LIGHT_MODEL_AMBIENT
        case 0x0b66:  // GL_FOG_COLOR
            return 4;
        case 0x0b02:  // GL_CURRENT_NORMAL
        case 0x8129:  // GL_POINT_DISTANCE_ATTENUATION
        case 0x91be:  // GL_MAX_COMPUTE_WORK_GROUP_COUNT
        case 0x91bf:  // GL_MAX_COMPUTE_WORK_GROUP_SIZE
            return 3;
        case 0x0b70:  // GL_DEPTH_RANGE
        case 0x0b12:  // GL_SMOOTH_POINT_SIZE_RANGE
        case 0x0b22:  // GL_SMOOTH_LINE_WIDTH_RANGE
        case 0x0d3a:  // GL_MAX_VIEWPORT_DIMS
        case 0x846d:  // GL_ALIASED_POINT_SIZE_RANGE
        case 0x846e:  // GL_ALIASED_LINE_WIDTH_RANGE
            return 2;
        default:
            return 1;
    }
}

// glGetFixedv answers a matrix as 16 elements and every colour, position, plane
// and env parameter as at most 4. A shorter mapping would let the driver write
// past the guest buffer that was checked.
std::size_t FixedQueryCount(unsigned pname) {
    switch (pname) {
        case 0x0ba6:  // GL_MODELVIEW_MATRIX
        case 0x0ba7:  // GL_PROJECTION_MATRIX
        case 0x0ba8:  // GL_TEXTURE_MATRIX
        // Neither of the next four is specified for this entry point:
        // OES_matrix_get names its three matrices for GetIntegerv, and
        // GL_PRIMITIVE_BOUNDING_BOX belongs to ES 3.2, which cannot share a
        // context with an ES1 call. A conformant driver answers INVALID_ENUM
        // and writes nothing. They are named anyway because everywhere else a
        // name missing from this table only asks for more room than the answer
        // needs, which costs nothing, while these four answer with more than
        // the default four and so asked for less: the one direction that lets
        // the driver write past the range that was checked.
        case 0x898d:  // GL_MODELVIEW_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898e:  // GL_PROJECTION_MATRIX_FLOAT_AS_INT_BITS_OES
        case 0x898f:  // GL_TEXTURE_MATRIX_FLOAT_AS_INT_BITS_OES
            return 16;
        case 0x92be:  // GL_PRIMITIVE_BOUNDING_BOX
            return 8;
        // 0x0b70 is GL_DEPTH_RANGE. The table reached it through a 0x0b11
        // labelled GL_DEPTH_RANGE, which is really GL_POINT_SIZE, so the range
        // itself fell to the default and was asked for four.
        case 0x0b70:  // GL_DEPTH_RANGE
        case 0x0b12:  // GL_SMOOTH_POINT_SIZE_RANGE
        case 0x0b22:  // GL_SMOOTH_LINE_WIDTH_RANGE
        case 0x846d:  // GL_ALIASED_POINT_SIZE_RANGE
        case 0x846e:  // GL_ALIASED_LINE_WIDTH_RANGE
            return 2;
        case 0x0b02:  // GL_CURRENT_NORMAL
        case 0x8129:  // GL_POINT_DISTANCE_ATTENUATION
            return 3;
        // Both answer with a single element, and both were asked for more:
        // GL_POINT_SIZE for two, under the comment above, and
        // GL_MATRIX_PALETTE_OES -- the enable bit of OES_matrix_palette rather
        // than a matrix -- for sixteen. Over-asking overran nothing here,
        // because this table's default is longer and not shorter, but a guest
        // whose cell ends the mapping had the query refused instead of served.
        case 0x0b11:  // GL_POINT_SIZE
        case 0x8840:  // GL_MATRIX_PALETTE_OES
            return 1;
        default:
            return 4;
    }
}

// ETC1 is advertised to the guest unconditionally, and the extension spec
// requires the format in both GL_NUM_COMPRESSED_TEXTURE_FORMATS and
// GL_COMPRESSED_TEXTURE_FORMATS. A driver that does not list it would otherwise
// answer with a list that contradicts the extension string the guest was just
// given, and a guest that cross-checks the two skips the pages it was told it
// could upload.
constexpr unsigned kEtc1Format = 0x8d64;  // GL_ETC1_RGB8_OES

// One cap for the count, for the guest buffer sizing and for the append below.
// The three used to read different limits, so a driver listing a full table
// could be told "65 formats" while the list it then filled held 64. Raised to
// 96 so container-emulated ETC1/S3TC/PVRTC entries never crowd out driver ETC2.
constexpr int kMaxCompressedFormats = 96;

// Above this the driver's list is not read at all: the temporary buffer would be
// sized from a number no real driver produces, and a wrong number would have the
// host call write past whatever was allocated.
constexpr int kMaxDriverFormats = 1024;

// A driver error the container caused itself, held until the guest asks. Objects
// of this live in GlesState, one per context, because the host error state is per
// context as well.
struct PendingGlError {
    std::atomic<unsigned int> value{0};
};

// These two queries are the container's own. Whatever the driver reports for one
// of them must not be picked up by the guest: a query that fails without a
// current host context leaves an error, and the guest reads it as the answer to
// its own glGetError, which makes a perfectly good draw call look broken.
//
// Taking it away is not enough either: the guest may have an error of its own
// waiting, and glGetError has no way to put one back. So the container keeps an
// error of its own instead. Whatever this code pulls out of the driver is held
// aside, and the guest's glGetError answer is the older of the two -- the error
// the guest earned keeps its place, and the container's own probe is never
// visible to it.
void StashHostError(PendingGlError& pending) {
    static const auto take1 = Gl1<unsigned int (*)(void)>("glGetError");
    static const auto take2 = Gl<unsigned int (*)(void)>("glGetError");
    const auto take_error = GlForVersion(CurrentContextVersion(), take1, take2);
    if (take_error == nullptr) {
        return;
    }
    const unsigned int error = take_error();
    if (error == 0) {
        return;
    }
    unsigned int expected = 0;
    pending.value.compare_exchange_strong(expected, error);
}

// The driver's own count, left exactly as the driver reports it: the list below
// is read into a buffer sized from it, so the host call never writes more
// entries than the buffer holds. The caller compares it with kMaxDriverFormats
// before it allocates anything.
int DriverCompressedFormatCountRaw(PendingGlError& pending) {
    static const auto get1 = Gl1<void (*)(unsigned int, int*)>("glGetIntegerv");
    static const auto get2 = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    const auto get_integer = GlForVersion(CurrentContextVersion(), get1, get2);
    if (get_integer == nullptr) {
        return 0;
    }
    int count = 0;
    get_integer(0x86a2 /* GL_NUM_COMPRESSED_TEXTURE_FORMATS */, &count);
    StashHostError(pending);
    return count > 0 ? count : 0;
}

// The driver's list, read into a buffer sized from its own count. Handing the
// host call a fixed 64-entry array is an overflow the moment a driver lists
// more; the caller decides how many of these entries the guest may see.
std::vector<int> DriverCompressedFormats(PendingGlError& pending, int raw) {
    std::vector<int> formats(static_cast<std::size_t>(raw), 0);
    if (raw <= 0) {
        return formats;
    }
    static const auto get1 = Gl1<void (*)(unsigned int, int*)>("glGetIntegerv");
    static const auto get2 = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    const auto get_integer = GlForVersion(CurrentContextVersion(), get1, get2);
    if (get_integer == nullptr) {
        formats.clear();
        return formats;
    }
    get_integer(0x86a3 /* GL_COMPRESSED_TEXTURE_FORMATS */, formats.data());
    StashHostError(pending);
    return formats;
}

// The one list the guest is ever shown. ETC1 goes in first and cannot be pushed
// out by the cap, because the container serves it in software on any driver:
// listing it here is what makes the advertised extension string true. The count
// returned by GL_NUM_COMPRESSED_TEXTURE_FORMATS and the entries written by
// GL_COMPRESSED_TEXTURE_FORMATS both come from this vector, so the two answers
// cannot disagree -- a guest that cross-checked them used to find the extension
// present and the format missing whenever the driver's own table was full.
std::vector<int> AdvertisedCompressedFormats(PendingGlError& pending) {
    static constexpr unsigned kSoftwareCompressedFormats[] = {
        kEtc1Format,
        0x8c00,  // GL_COMPRESSED_RGB_PVRTC_4BPPV1_IMG
        0x8c01,  // GL_COMPRESSED_RGB_PVRTC_2BPPV1_IMG
        0x8c02,  // GL_COMPRESSED_RGBA_PVRTC_4BPPV1_IMG
        0x8c03,  // GL_COMPRESSED_RGBA_PVRTC_2BPPV1_IMG
        0x83f0,  // GL_COMPRESSED_RGB_S3TC_DXT1_EXT
        0x83f1,  // GL_COMPRESSED_RGBA_S3TC_DXT1_EXT
        0x83f2,  // GL_COMPRESSED_RGBA_S3TC_DXT3_EXT
        0x83f3,  // GL_COMPRESSED_RGBA_S3TC_DXT5_EXT
    };
    std::vector<int> out;
    out.reserve(kMaxCompressedFormats);
    const auto push_unique = [&out](int format) {
        for (const int existing : out) {
            if (existing == format) {
                return;
            }
        }
        if (static_cast<int>(out.size()) < kMaxCompressedFormats) {
            out.push_back(format);
        }
    };
    for (const unsigned format : kSoftwareCompressedFormats) {
        push_unique(static_cast<int>(format));
    }
    // Only advertise SW-decoded ATC enums when the host driver lacks native ATC
    // (e.g. Arm Mali). On Adreno (`native_atc == true`), the driver's own list
    // below already supplies them natively and stays 100% untouched.
    if (CurrentHostGpuQuirks().emulate_atc) {
        push_unique(0x8c92);  // GL_ATC_RGB_AMD
        push_unique(0x8c93);  // GL_ATC_RGBA_EXPLICIT_ALPHA_AMD
        push_unique(0x87ee);  // GL_ATC_RGBA_INTERPOLATED_ALPHA_AMD
    }
    const int raw = DriverCompressedFormatCountRaw(pending);
    if (raw > 0 && raw <= kMaxDriverFormats) {
        for (const int format : DriverCompressedFormats(pending, raw)) {
            push_unique(format);
            if (static_cast<int>(out.size()) >= kMaxCompressedFormats) {
                break;
            }
        }
    }
    // A driver that claims more entries than the bounded buffer above can hold
    // is not queried at all: the guest then sees only the formats this
    // container decodes itself, which is honest and cannot overrun anything.
    return out;
}

int AdvertisedCompressedFormatCount(PendingGlError& pending) {
    return static_cast<int>(AdvertisedCompressedFormats(pending).size());
}

// The format lists have no fixed length: the driver answers how many entries it
// has, and the guest's buffer is sized from that same number. The number is
// capped so a broken answer cannot ask for an unbounded check.
std::size_t ValueCountQuery(PendingGlError& pending, unsigned pname) {
    unsigned int count_name = 0;
    switch (pname) {
        case 0x86a3: {  // GL_COMPRESSED_TEXTURE_FORMATS
            return static_cast<std::size_t>(AdvertisedCompressedFormatCount(pending));
        }
        case 0x87ff:  // GL_PROGRAM_BINARY_FORMATS
            count_name = 0x87fe;  // GL_NUM_PROGRAM_BINARY_FORMATS
            break;
        case 0x8df8:  // GL_SHADER_BINARY_FORMATS
            count_name = 0x8df9;  // GL_NUM_SHADER_BINARY_FORMATS
            break;
        default:
            return ValueCount(pname);
    }
    static const auto get1 = Gl1<void (*)(unsigned int, int*)>("glGetIntegerv");
    static const auto get2 = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    const auto get_integer = GlForVersion(CurrentContextVersion(), get1, get2);
    if (get_integer == nullptr) {
        return 0;
    }
    int count = 0;
    get_integer(count_name, &count);
    StashHostError(pending);
    if (count <= 0) {
        return 0;
    }
    return count > 64 ? 64u : static_cast<std::size_t>(count);
}

std::size_t IndexSize(unsigned type) {
    switch (type) {
        case 0x1401:  // GL_UNSIGNED_BYTE
            return 1;
        case 0x1403:  // GL_UNSIGNED_SHORT
            return 2;
        case 0x1405:  // GL_UNSIGNED_INT
            return 4;
        default:
            return 0;
    }
}

// Per-container GL state. The bindings drive the offset/pointer decision for the
// vertex and index calls, the string cache exists because the driver's strings
// live on the host and the guest needs a stable copy in its own address space.
// Keeping both here means a second container in the same process never sees the
// previous container's cells or bindings.
struct StringCell {
    std::uint32_t address = 0;
    std::string text;
};

struct GlesState {
    std::mutex mutex;
    // Driver errors the container caused while answering the guest: the guest's
    // own pending error keeps precedence, see StashHostError.
    PendingGlError pending_error;
    std::unordered_map<unsigned int, StringCell> strings;
    std::unordered_map<unsigned long long, StringCell> indexed_strings;
    std::uint32_t array_buffer = 0;
    std::uint32_t element_buffer = 0;
    // A bound pixel buffer turns the pixels argument into an offset, so the two
    // have to be told apart before anything is range-checked.
    std::uint32_t unpack_buffer = 0;  // GL_PIXEL_UNPACK_BUFFER
    std::uint32_t pack_buffer = 0;    // GL_PIXEL_PACK_BUFFER
    int unpack_alignment = 4;
    int pack_alignment = 4;
    // Pixel store state that moves the first pixel of an image away from the
    // pointer: a row length longer than the image, skipped rows, pixels and
    // images. ES 3.0 engines set them for atlas sub-uploads.
    int unpack_row_length = 0;
    int unpack_skip_rows = 0;
    int unpack_skip_pixels = 0;
    int unpack_image_height = 0;
    int unpack_skip_images = 0;
    int pack_row_length = 0;
    int pack_skip_rows = 0;
    int pack_skip_pixels = 0;
    // A glMapBufferRange range held in a staging cell in the HLE data area,
    // because the driver's own mapping is host memory the guest cannot address.
    // Ranges are identified by the buffer object: an engine maps several buffers
    // through one target (GL_COPY_WRITE_BUFFER is its staging path) and every one
    // of them stays mapped until its own unmap, so a table keyed by target throws
    // away the range that was mapped first.
    struct Mapping {
        std::uint32_t cell = 0;
        std::intptr_t offset = 0;
        std::intptr_t length = 0;
        std::uint32_t buffer = 0;
        unsigned int target = 0;
        bool writable = false;
    };
    // Keyed by buffer object.
    std::unordered_map<unsigned int, Mapping> mappings;
    // Every binding the driver reports, by target. The four named fields above
    // are the hot paths; a target the container has no field for still has to be
    // known, because a mapped range is looked up by the buffer bound to its
    // target when the guest unmaps it. Both are written only through
    // SetTrackedBinding, so they cannot disagree.
    std::unordered_map<unsigned int, unsigned int> bindings;
    // Client-side vertex arrays: the driver dereferences these only at the draw
    // that reads them, so the range has to be checked there, not at the call
    // that sets the pointer.
    struct ClientArray {
        bool enabled = false;
        std::uint32_t pointer = 0;
        unsigned int buffer = 0;  // non-zero: the pointer is an offset and the data is safe
        int size = 4;
        unsigned int type = 0x1406;  // GL_FLOAT
        int stride = 0;
    };
    std::array<ClientArray, 16> attribs{};
    ClientArray legacy_vertex;
    ClientArray legacy_color;
    ClientArray legacy_normal;
    ClientArray legacy_texcoord;
    // Largest index value an element buffer holds, per index width: a draw with
    // client arrays has no other way to know how far the arrays are read.
    struct IndexMax {
        std::uint32_t bytes = 0;
        std::uint32_t shorts = 0;
        std::uint32_t words = 0;
        // The buffer's contents as the guest uploaded them, when they are known
        // and small enough to keep: a draw then reads exactly the indices it
        // uses. Irrlicht keeps one shared quad index buffer for every 2D batch;
        // its whole-buffer maximum is near 65535, and a text batch of a few
        // quads drawn from client arrays was refused as a 2.6 MB read.
        std::vector<std::byte> shadow;
        bool shadow_valid = false;
    };
    std::unordered_map<unsigned int, IndexMax> index_max;
};

// Pixel store state, copied out under the state lock so a call site can compute
// a buffer layout without holding it.
struct PixelStore {
    int alignment = 4;
    int row_length = 0;
    int skip_rows = 0;
    int skip_pixels = 0;
    int image_height = 0;
    int skip_images = 0;
};

PixelStore UnpackStoreLocked(const GlesState& state) {
    PixelStore store;
    store.alignment = state.unpack_alignment;
    store.row_length = state.unpack_row_length;
    store.skip_rows = state.unpack_skip_rows;
    store.skip_pixels = state.unpack_skip_pixels;
    store.image_height = state.unpack_image_height;
    store.skip_images = state.unpack_skip_images;
    return store;
}

PixelStore PackStoreLocked(const GlesState& state) {
    PixelStore store;
    store.alignment = state.pack_alignment;
    store.row_length = state.pack_row_length;
    store.skip_rows = state.pack_skip_rows;
    store.skip_pixels = state.pack_skip_pixels;
    return store;
}

// Largest upload the container copies through the data area. Staging is the
// fallback for a range that is not entirely mapped, not the normal path.
constexpr std::size_t kMaxStagedBytes = 32u << 20;

// The driver reads guest pixels through the fastmem view, so a range that is not
// entirely mapped must not reach it: the read would run past the mapping and
// take the host process down. The image itself can still be valid -- an engine
// uploads a sub-rectangle of an atlas, or the tail of a buffer it allocated
// flat -- so the mapped bytes are copied into a staging block and the rest is
// zeroed instead of dropping the upload.
class StagedRead {
public:
    StagedRead(HleRegistry& registry, HleCall& call, std::uint32_t address, std::size_t length)
        : registry_(registry) {
        if (length == 0) {
            ok_ = true;
            return;
        }
        // A null pixels argument is legal on the upload paths: allocate the
        // storage without data. Staging a zero-filled block for it would copy
        // megabytes for every mip level of a texture that has none.
        if (address == 0) {
            ok_ = true;
            return;
        }
        if (static_cast<std::uint64_t>(address) + length > 0xffffffffull) {
            return;
        }
        if (std::byte* mapped = call.Mapped(address, length)) {
            bytes_ = mapped;
            ok_ = true;
            return;
        }
        if (length > kMaxStagedBytes) {
            return;
        }
        cell_ = registry_.AllocateData(static_cast<std::uint32_t>(length));
        if (cell_ == 0) {
            return;
        }
        auto* staging = static_cast<std::byte*>(registry_.Arena().Ptr(cell_));
        if (staging == nullptr) {
            registry_.ReleaseData(cell_);
            cell_ = 0;
            return;
        }
        std::memset(staging, 0, length);
        // Copy what is mapped one page at a time: the range also straddles the
        // end of a mapping, and the pages before it still hold the pixels.
        for (std::size_t offset = 0; offset < length;) {
            const std::size_t to_page = 4096 - ((address + offset) & 4095u);
            const std::size_t chunk = to_page < length - offset ? to_page : length - offset;
            if (std::byte* source =
                    call.Mapped(static_cast<std::uint32_t>(address + offset), chunk)) {
                std::memcpy(staging + offset, source, chunk);
            }
            offset += chunk;
        }
        bytes_ = staging;
        ok_ = true;
    }

    ~StagedRead() {
        if (cell_ != 0) {
            registry_.ReleaseData(cell_);
        }
    }

    StagedRead(const StagedRead&) = delete;
    StagedRead& operator=(const StagedRead&) = delete;

    std::byte* bytes() const { return bytes_; }
    bool ok() const { return ok_; }

private:
    HleRegistry& registry_;
    std::uint32_t cell_ = 0;
    std::byte* bytes_ = nullptr;
    bool ok_ = false;
};

// Largest index value in an element buffer, for every index width. A draw that
// reads a client-side vertex array with an element buffer bound has no other way
// to know how far that array is read: the driver resolves the indices itself.
GlesState::IndexMax ScanIndexMax(const std::byte* data, std::size_t length) {
    GlesState::IndexMax out;
    if (data == nullptr) {
        return out;
    }
    for (std::size_t i = 0; i < length; ++i) {
        const auto value = static_cast<std::uint32_t>(data[i]);
        if (value > out.bytes) {
            out.bytes = value;
        }
    }
    for (std::size_t i = 0; i + 1 < length; i += 2) {
        std::uint16_t value = 0;
        std::memcpy(&value, data + i, sizeof(value));
        if (value > out.shorts) {
            out.shorts = value;
        }
    }
    for (std::size_t i = 0; i + 3 < length; i += 4) {
        std::uint32_t value = 0;
        std::memcpy(&value, data + i, sizeof(value));
        if (value > out.words) {
            out.words = value;
        }
    }
    return out;
}

// Keeps the element-buffer index bounds current. A draw that reads client-side
// vertex arrays needs the largest index the buffer can hold; reading it back from
// the driver at draw time would stall the pipeline, so the bound is taken when
// the buffer is uploaded.
constexpr std::size_t kIndexShadowLimit = 8u << 20;

// `offset` places a partial update inside the buffer; a replacement starts at 0.
// The caller holds no lock.
void NoteIndexData(GlesState& state, std::uint32_t name, std::size_t offset,
                   std::size_t length, bool replace, const std::byte* data) {
    if (name == 0) {
        return;
    }
    GlesState::IndexMax scan = ScanIndexMax(data, length);
    const std::lock_guard lock(state.mutex);
    GlesState::IndexMax& cell = state.index_max[name];
    if (replace) {
        // A size-only allocation has undefined contents; zeros are as good a
        // shadow as any until the guest writes into it.
        if (length <= kIndexShadowLimit) {
            if (data != nullptr) {
                scan.shadow.assign(data, data + length);
            } else {
                scan.shadow.assign(length, std::byte{0});
            }
            scan.shadow_valid = true;
        }
        cell = std::move(scan);
        return;
    }
    if (cell.shadow_valid && data != nullptr && offset + length <= cell.shadow.size()) {
        std::memcpy(cell.shadow.data() + offset, data, length);
    } else {
        cell.shadow_valid = false;
        cell.shadow.clear();
    }
    // A partial update can only raise the bound: an over-estimate keeps the check
    // valid, an under-estimate would let a bad index through unread.
    if (scan.bytes > cell.bytes) cell.bytes = scan.bytes;
    if (scan.shorts > cell.shorts) cell.shorts = scan.shorts;
    if (scan.words > cell.words) cell.words = scan.words;
}

void UpdateIndexMax(const std::shared_ptr<GlesState>& state, unsigned int target,
                    std::size_t offset, std::size_t length, bool replace, const std::byte* data) {
    if (target != 0x8893) {  // GL_ELEMENT_ARRAY_BUFFER
        return;
    }
    std::uint32_t name = 0;
    {
        const std::lock_guard lock(state->mutex);
        name = state->element_buffer;
    }
    NoteIndexData(*state, name, offset, length, replace, data);
}

// Largest index among `count` indices of `index_size` bytes at `offset` of the
// buffer's shadow; false when the shadow does not cover them.
bool ScanShadowIndices(const GlesState::IndexMax& cell, std::size_t offset, int count,
                       std::size_t index_size, std::uint64_t* max_index) {
    if (!cell.shadow_valid || index_size == 0 || count < 0) {
        return false;
    }
    const std::size_t length = static_cast<std::size_t>(count) * index_size;
    if (offset > cell.shadow.size() || length > cell.shadow.size() - offset) {
        return false;
    }
    const std::byte* at = cell.shadow.data() + offset;
    std::uint64_t best = 0;
    for (int i = 0; i < count; ++i, at += index_size) {
        std::uint32_t value = 0;
        if (index_size == 1) {
            value = static_cast<std::uint32_t>(*at);
        } else if (index_size == 2) {
            std::uint16_t v16 = 0;
            std::memcpy(&v16, at, 2);
            value = v16;
        } else {
            std::memcpy(&value, at, 4);
        }
        if (value > best) best = value;
    }
    *max_index = best;
    return true;
}

// Bytes one vertex array element occupies in guest memory.
std::size_t AttributeElementSize(unsigned int type) {
    switch (type) {
        case 0x1400:  // GL_BYTE
        case 0x1401:  // GL_UNSIGNED_BYTE
            return 1;
        case 0x1402:  // GL_SHORT
        case 0x1403:  // GL_UNSIGNED_SHORT
        case 0x140b:  // GL_HALF_FLOAT
        case 0x8d61:  // GL_HALF_FLOAT_OES
            return 2;
        case 0x1404:  // GL_INT
        case 0x1405:  // GL_UNSIGNED_INT
        case 0x1406:  // GL_FLOAT
        case 0x8368:  // GL_UNSIGNED_INT_2_10_10_10_REV
        case 0x8d9f:  // GL_INT_2_10_10_10_REV
            return 4;
        default:
            return 0;
    }
}

bool HasClientArrays(const std::shared_ptr<GlesState>& state) {
    const std::lock_guard lock(state->mutex);
    for (const GlesState::ClientArray& array : state->attribs) {
        if (array.enabled && array.buffer == 0) {
            return true;
        }
    }
    return state->legacy_vertex.enabled || state->legacy_color.enabled ||
           state->legacy_normal.enabled || state->legacy_texcoord.enabled;
}

// The driver dereferences a client-side array only when the draw runs, so the
// check belongs here, with the largest vertex index the draw can reach. Only
// arrays without a buffer object need it: with a buffer bound the driver reads
// its own memory.
bool ValidateDrawArrays(HleCall& call, const std::shared_ptr<GlesState>& state,
                        const char* name, std::uint64_t max_index, bool bounded) {
    if (!bounded) {
        return true;
    }
    const auto check = [&](const GlesState::ClientArray& array) {
        if (!array.enabled || array.buffer != 0 || array.size <= 0) {
            return true;
        }
        const std::size_t element = AttributeElementSize(array.type);
        if (element == 0) {
            return true;
        }
        const std::uint64_t stride =
            array.stride > 0 ? static_cast<std::uint64_t>(array.stride)
                             : static_cast<std::uint64_t>(array.size) * element;
        const std::uint64_t end = static_cast<std::uint64_t>(array.pointer) +
                                  max_index * stride +
                                  static_cast<std::uint64_t>(array.size) * element;
        if (end > 0xffffffffull) {
            RejectBuffer(name, array.pointer, 1);
            return false;
        }
        const std::size_t length = static_cast<std::size_t>(end - array.pointer);
        if (call.Mapped(array.pointer, length) == nullptr) {
            RejectBuffer(name, array.pointer, length);
            return false;
        }
        return true;
    };
    const std::lock_guard lock(state->mutex);
    for (const GlesState::ClientArray& array : state->attribs) {
        if (!check(array)) {
            return false;
        }
    }
    return check(state->legacy_vertex) && check(state->legacy_color) &&
           check(state->legacy_normal) && check(state->legacy_texcoord);
}

// Stages a guest-side index array into a host buffer under the read probe and
// computes its largest index. Returns false when the range is invalid or when
// a concurrent unmap faults during the copy, so the draw is dropped cleanly.
// Exposed in hle.h for native probe tests.
}  // namespace

bool StageClientIndices(GuestArena& arena, std::uint32_t address, int count, unsigned int type,
                        std::vector<std::byte>* out, std::uint64_t* max_index) {
    if (out == nullptr || max_index == nullptr) {
        return false;
    }
    const std::size_t element = IndexSize(type);
    if (element == 0 || count <= 0 || address == 0) {
        return false;
    }
    const std::uint64_t total = static_cast<std::uint64_t>(count) * element;
    if (total > kMaxStagedBytes || static_cast<std::uint64_t>(address) + total > 0xffffffffull) {
        return false;
    }
    const std::size_t length = static_cast<std::size_t>(total);
    if (!arena.IsMapped(address, length)) {
        return false;
    }
    const std::byte* src = arena.Ptr(address);
    if (src == nullptr) {
        return false;
    }
    out->resize(length);
    if (!CopyUnderGuestReadProbe(src, out->data(), length)) {
        out->clear();
        static std::atomic<int> faulted{0};
        if (faulted.fetch_add(1) < 8) {
            TESSELLA_LOG_WARN("Tessella",
                            "gles: index staging faulted on 0x%08x+%zu, draw dropped (guest race)",
                            address, length);
        }
        return false;
    }
    std::uint64_t largest = 0;
    const std::byte* staged = out->data();
    for (int i = 0; i < count; ++i) {
        std::uint32_t value = 0;
        if (element == 1) {
            value = static_cast<unsigned char>(staged[i]);
        } else if (element == 2) {
            std::uint16_t half = 0;
            std::memcpy(&half, staged + static_cast<std::size_t>(i) * 2, sizeof(half));
            value = half;
        } else {
            std::memcpy(&value, staged + static_cast<std::size_t>(i) * 4, sizeof(value));
        }
        if (value > largest) {
            largest = value;
        }
    }
    *max_index = largest;
    return true;
}

namespace {

// The buffer the container believes is bound to target, in the terms the guest
// uses. Never called while the state mutex is already held elsewhere in a way
// that matters: every caller takes the lock around it.
std::uint32_t TrackedBinding(const GlesState& state, unsigned int target) {
    const auto found = state.bindings.find(target);
    if (found != state.bindings.end()) {
        return found->second;
    }
    switch (target) {
        case 0x8892:  // GL_ARRAY_BUFFER
            return state.array_buffer;
        case 0x8893:  // GL_ELEMENT_ARRAY_BUFFER
            return state.element_buffer;
        case 0x88ec:  // GL_PIXEL_UNPACK_BUFFER
            return state.unpack_buffer;
        case 0x88eb:  // GL_PIXEL_PACK_BUFFER
            return state.pack_buffer;
        default:
            return 0;
    }
}

// Records what the driver has bound to target. The caller holds the state mutex.
void SetTrackedBinding(GlesState& state, unsigned int target, std::uint32_t buffer) {
    state.bindings[target] = buffer;
    switch (target) {
        case 0x8892:  // GL_ARRAY_BUFFER
            state.array_buffer = buffer;
            break;
        case 0x8893:  // GL_ELEMENT_ARRAY_BUFFER
            state.element_buffer = buffer;
            break;
        case 0x88ec:  // GL_PIXEL_UNPACK_BUFFER
            state.unpack_buffer = buffer;
            break;
        case 0x88eb:  // GL_PIXEL_PACK_BUFFER
            state.pack_buffer = buffer;
            break;
        default:
            break;
    }
}

// The query that reads back a glBindBuffer target, for every buffer target of
// ES 3.2 (table 6.1). 0 for anything else, which the driver refuses.
unsigned int BufferBindingQuery(unsigned int target) {
    switch (target) {
        case 0x8892: return 0x8894;  // GL_ARRAY_BUFFER
        case 0x8893: return 0x8895;  // GL_ELEMENT_ARRAY_BUFFER
        case 0x88eb: return 0x88ed;  // GL_PIXEL_PACK_BUFFER
        case 0x88ec: return 0x88ef;  // GL_PIXEL_UNPACK_BUFFER
        case 0x8f36: return 0x8f36;  // GL_COPY_READ_BUFFER, same value as its binding
        case 0x8f37: return 0x8f37;  // GL_COPY_WRITE_BUFFER, same value as its binding
        case 0x8c8e: return 0x8c8f;  // GL_TRANSFORM_FEEDBACK_BUFFER
        case 0x8a11: return 0x8a28;  // GL_UNIFORM_BUFFER
        case 0x92c0: return 0x92c1;  // GL_ATOMIC_COUNTER_BUFFER
        case 0x90ee: return 0x90ef;  // GL_DISPATCH_INDIRECT_BUFFER
        case 0x8f3f: return 0x8f43;  // GL_DRAW_INDIRECT_BUFFER
        case 0x90d2: return 0x90d3;  // GL_SHADER_STORAGE_BUFFER
        case 0x8c2a: return 0x8c2a;  // GL_TEXTURE_BUFFER, same value as its binding
        default: return 0;
    }
}

// The mapping the guest means by glUnmapBuffer(target) or
// glFlushMappedBufferRange(target): the range on the buffer bound to that target
// and, when the engine unmapped without rebinding, the only range still open on
// the target. The caller holds the state mutex.
bool FindMapping(GlesState& state, unsigned int target, GlesState::Mapping* mapping,
                 unsigned int* owner) {
    const std::uint32_t buffer = TrackedBinding(state, target);
    const auto found = state.mappings.find(buffer);
    if (found != state.mappings.end()) {
        *mapping = found->second;
        *owner = found->first;
        return true;
    }
    for (const auto& entry : state.mappings) {
        if (entry.second.target == target) {
            *mapping = entry.second;
            *owner = entry.first;
            return true;
        }
    }
    return false;
}

// Reads a range of the buffer bound to target. glGetBufferSubData is not on
// every driver (this one does not export it), and mapping the same range is the
// portable way to get the bytes out; without it a guest that maps a range for
// reading gets zeros back and works on data it never wrote.
bool ReadBackRange(unsigned int target, std::intptr_t offset, std::intptr_t length, void* out) {
    const auto read_back =
        Gl<void (*)(unsigned int, std::intptr_t, std::intptr_t, void*)>("glGetBufferSubData");
    if (read_back != nullptr) {
        read_back(target, offset, length, out);
    } else {
        const auto map = Gl<void* (*)(unsigned int, std::intptr_t, std::intptr_t, unsigned int)>(
            "glMapBufferRange");
        const auto unmap = Gl<unsigned char (*)(unsigned int)>("glUnmapBuffer");
        if (map == nullptr || unmap == nullptr) {
            return false;
        }
        const auto* source =
            static_cast<const unsigned char*>(map(target, offset, length, 0x0001u /* READ */));
        if (source == nullptr) {
            return false;
        }
        std::memcpy(out, source, static_cast<std::size_t>(length));
        unmap(target);
    }
    // The read is the container's own call: an error it raises must not be left
    // for the guest to read as the answer to its next query.
    const auto take_error = Gl<unsigned int (*)(void)>("glGetError");
    if (take_error != nullptr) {
        take_error();
    }
    return true;
}

// The staging cell of a mapped range reaches the driver through glBufferSubData,
// which writes into the buffer bound to the target at that moment. The engine may
// have rebound the target since it mapped, so the binding is set to the mapped
// buffer for the duration of the upload and put back afterwards.
void UploadMappedRange(HleRegistry& registry, GlesState& state, unsigned int target,
                       const GlesState::Mapping& mapping, std::intptr_t offset,
                       std::intptr_t length) {
    if (!mapping.writable || mapping.cell == 0 || length <= 0 || offset < 0) {
        return;
    }
    if (offset >= mapping.length) {
        return;
    }
    if (offset + length > mapping.length) {
        length = mapping.length - offset;
    }
    const auto upload =
        Gl<void (*)(unsigned int, std::intptr_t, std::intptr_t, const void*)>("glBufferSubData");
    if (upload == nullptr) {
        return;
    }
    const auto* bytes = static_cast<const std::byte*>(registry.Arena().Ptr(mapping.cell));
    if (bytes == nullptr) {
        return;
    }
    std::uint32_t current = 0;
    {
        const std::lock_guard lock(state.mutex);
        current = TrackedBinding(state, target);
    }
    const auto bind = Gl<void (*)(unsigned int, unsigned int)>("glBindBuffer");
    const bool rebind = bind != nullptr && mapping.buffer != 0 && current != mapping.buffer;
    if (rebind) {
        bind(target, mapping.buffer);
    }
    upload(target, mapping.offset + offset, length, bytes + offset);
    if (target == 0x8893) {  // GL_ELEMENT_ARRAY_BUFFER: keep the index bounds current
        NoteIndexData(state, mapping.buffer, static_cast<std::size_t>(mapping.offset + offset),
                      static_cast<std::size_t>(length), false, bytes + offset);
    }
    if (rebind) {
        bind(target, current);
    }
}

// The pixels argument of an upload call in the form the driver takes it. A bound
// GL_PIXEL_UNPACK_BUFFER makes the argument an offset into that buffer, so no
// guest memory is involved; otherwise the guest range is checked and, when it is
// not entirely mapped, served from a staging copy instead of being dropped.
class UploadPixels {
public:
    UploadPixels(HleRegistry& registry, HleCall& call,
                 const std::shared_ptr<GlesState>& state, std::uint32_t address,
                 std::size_t length, const char* name) {
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            unpack_buffer = state->unpack_buffer;
        }
        if (unpack_buffer != 0) {
            bytes_ = reinterpret_cast<void*>(static_cast<std::uintptr_t>(address));
            ok_ = true;
            return;
        }
        staged_ = std::make_unique<StagedRead>(registry, call, address, length);
        if (!staged_->ok()) {
            RejectBuffer(name, address, length);
            return;
        }
        bytes_ = staged_->bytes();
        ok_ = true;
    }

    void* bytes() const { return bytes_; }
    bool ok() const { return ok_; }
    // False when a pixel unpack buffer was bound: the address is then an offset
    // inside the buffer object, not a pointer into guest memory, and only GL may
    // read it. Code that needs the bytes on the CPU has to refuse such a call.
    bool cpu() const { return staged_ != nullptr; }

private:
    std::unique_ptr<StagedRead> staged_;
    void* bytes_ = nullptr;
    bool ok_ = false;
};

// A texture this container decoded is one tightly packed array of RGBA rows.
// A plain glTexImage2D/glTexSubImage2D does not read it that way: it honours
// whatever unpack state the guest left behind -- alignment, row length, the
// skip values, and on ES 3 the pixel unpack buffer -- none of which applied to
// the compressed call that produced these pixels. Each parameter the guest
// actually changed is reset for the upload and put back afterwards; the ones it
// never touched are never sent to the driver, so an ES 2 context is not handed
// a name it would reject.
class TightUnpack {
public:
    explicit TightUnpack(const std::shared_ptr<GlesState>& state) {
        // The store is owned by GlesState and is written by glPixelStorei and
        // glBindBuffer from whichever thread the guest runs them on: read it
        // under the same lock those handlers take, once, and work from the
        // snapshot. UnpackStoreLocked() expects that lock to be held.
        {
            const std::lock_guard lock(state->mutex);
            saved_ = UnpackStoreLocked(*state);
            buffer_ = state->unpack_buffer;
        }
        // The same library question as the upload below: on a GLES 1.x context
        // the entry points live in libGLESv1_CM, and a driver that does not
        // export them elsewhere would leave the unpack state set -- with
        // GL_UNPACK_ALIGNMENT at 8 an odd-width RGBA row reads wrong.
        const bool legacy = CurrentContextVersion() == 1;
        store_ = legacy ? Gl1<void (*)(unsigned int, int)>("glPixelStorei")
                        : Gl<void (*)(unsigned int, int)>("glPixelStorei");
        bind_ = legacy ? Gl1<void (*)(unsigned int, unsigned int)>("glBindBuffer")
                       : Gl<void (*)(unsigned int, unsigned int)>("glBindBuffer");
        if (store_ == nullptr) {
            return;
        }
        if (saved_.alignment != 1) {
            store_(0x0cf5 /* GL_UNPACK_ALIGNMENT */, 1);
        }
        if (saved_.row_length != 0) {
            store_(0x0cf2 /* GL_UNPACK_ROW_LENGTH */, 0);
        }
        if (saved_.skip_rows != 0) {
            store_(0x0cf3 /* GL_UNPACK_SKIP_ROWS */, 0);
        }
        if (saved_.skip_pixels != 0) {
            store_(0x0cf4 /* GL_UNPACK_SKIP_PIXELS */, 0);
        }
        if (saved_.image_height != 0) {
            store_(0x806e /* GL_UNPACK_IMAGE_HEIGHT */, 0);
        }
        if (saved_.skip_images != 0) {
            store_(0x806d /* GL_UNPACK_SKIP_IMAGES */, 0);
        }
        if (buffer_ != 0 && bind_ != nullptr) {
            bind_(0x88ec /* GL_PIXEL_UNPACK_BUFFER */, 0);
        }
    }
    TightUnpack(const TightUnpack&) = delete;
    TightUnpack& operator=(const TightUnpack&) = delete;
    ~TightUnpack() {
        if (store_ == nullptr) {
            return;
        }
        if (saved_.alignment != 1) {
            store_(0x0cf5, saved_.alignment);
        }
        if (saved_.row_length != 0) {
            store_(0x0cf2, saved_.row_length);
        }
        if (saved_.skip_rows != 0) {
            store_(0x0cf3, saved_.skip_rows);
        }
        if (saved_.skip_pixels != 0) {
            store_(0x0cf4, saved_.skip_pixels);
        }
        if (saved_.image_height != 0) {
            store_(0x806e, saved_.image_height);
        }
        if (saved_.skip_images != 0) {
            store_(0x806d, saved_.skip_images);
        }
        if (buffer_ != 0 && bind_ != nullptr) {
            bind_(0x88ec, buffer_);
        }
    }

private:
    PixelStore saved_;
    std::uint32_t buffer_ = 0;
    void (*store_)(unsigned int, int) = nullptr;
    void (*bind_)(unsigned int, unsigned int) = nullptr;
};

// GL_BGRA_EXT uploads, done as GL_RGBA.
//
// The driver lists GL_EXT_texture_format_BGRA8888, so it is advertised, but the
// Adreno 740 answers glTexImage2D(GL_BGRA_EXT, ..., GL_BGRA_EXT) with
// GL_INVALID_VALUE on an ES 3 context. Irrlicht (Luanti, SuperTuxKart) stores
// every ARGB image that way, glyph pages included, so its menus had no text.
// The container swaps the channels itself and every texture it creates from
// BGRA is plain RGBA; later sub-uploads in BGRA are converted the same way, so
// texture and update always agree.
constexpr unsigned kBgraExt = 0x80e1;
constexpr unsigned kBgra8Ext = 0x93a1;

bool IsBgraUpload(unsigned format, unsigned type) {
    return format == kBgraExt && type == 0x1401 /* GL_UNSIGNED_BYTE */;
}

std::vector<unsigned char> BgraToRgba(const void* source, int width, int height,
                                      const PixelStore& store) {
    std::vector<unsigned char> out;
    if (source == nullptr || width <= 0 || height <= 0) return out;
    const std::size_t align = static_cast<std::size_t>(store.alignment > 0 ? store.alignment : 1);
    const std::size_t stride = static_cast<std::size_t>(store.row_length > 0 ? store.row_length : width);
    const std::size_t row = (stride * 4 + align - 1) / align * align;
    const auto* base = static_cast<const unsigned char*>(source) +
                       static_cast<std::size_t>(std::max(store.skip_rows, 0)) * row +
                       static_cast<std::size_t>(std::max(store.skip_pixels, 0)) * 4;
    out.resize(static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 4);
    unsigned char* to = out.data();
    for (int y = 0; y < height; ++y) {
        const unsigned char* from = base + static_cast<std::size_t>(y) * row;
        for (int x = 0; x < width; ++x, from += 4, to += 4) {
            to[0] = from[2];
            to[1] = from[1];
            to[2] = from[0];
            to[3] = from[3];
        }
    }
    return out;
}

unsigned RgbaInternal(unsigned internal) {
    if (internal == kBgraExt) return 0x1908;   // GL_RGBA
    if (internal == kBgra8Ext) return 0x8058;  // GL_RGBA8
    return internal;
}

// Copies `text` into a guest cell and returns its address. The cell is reused as
// long as the text does not change: the guest keeps the pointer, so it has to
// stay valid and identical between calls.
std::uint32_t StringCellAddress(HleRegistry& registry, StringCell& cell,
                                const std::string& text) {
    if (cell.address == 0 || cell.text != text) {
        if (cell.address != 0) {
            registry.ReleaseData(cell.address);
        }
        cell.text = text;
        cell.address = registry.AllocateData(static_cast<std::uint32_t>(text.size() + 1));
        if (cell.address == 0) {
            return 0;
        }
        std::memcpy(registry.Arena().Ptr(cell.address), text.c_str(), text.size() + 1);
    }
    return cell.address;
}

// The capability table. `core_version` is the context version whose core API
// already contains the extension's functionality: a driver on that version does
// not have to repeat the old name, and a driver that stopped repeating it is not
// missing the feature. Demanding the driver name for everything is what made
// packed_depth_stencil disappear on an ES 3 context -- and without it an engine
// builds a depth-only renderbuffer, attaches it at the stencil point and keeps
// drawing into an incomplete framebuffer: every draw fails with
// GL_INVALID_FRAMEBUFFER_OPERATION and the window presents pure black while all
// counters look healthy. The tokens are the same numbers in both worlds
// (GL_DEPTH24_STENCIL8_OES == GL_DEPTH24_STENCIL8), so reporting the name is
// enough; nothing else has to change.
//
// 0 in `core_version` means "only when the driver lists it". The list must not
// be empty: engines probe it to pick internal formats for off-screen targets.
//
// `max_version` bounds a name to the API that actually serves it. GL_OES_frame-
// buffer_object is the case that forced the field: its entry points are the
// OES-suffixed ones, and the handlers below reach them through libGLESv1_CM
// only. Announcing it on an ES 2 or 3 context tells the guest that
// glBindFramebufferOES works there, and the guest then picks that call instead
// of the core one. The functionality is core from ES 2 on, so nothing is lost.
struct SafeExtension {
    const char* name;
    int core_version;
    int max_version;  // 0 = no upper bound
};

constexpr SafeExtension kSafeExtensions[] = {
    {"GL_OES_framebuffer_object", 0, 1},
    {"GL_OES_packed_depth_stencil", 3, 0},
    {"GL_OES_depth24", 3, 0},
    {"GL_OES_rgb8_rgba8", 3, 0},
    {"GL_OES_fbo_render_mipmap", 3, 0},
    {"GL_OES_standard_derivatives", 3, 0},
    {"GL_OES_stencil8", 3, 0},
    {"GL_OES_stencil4", 0, 0},
    {"GL_EXT_texture_format_BGRA8888", 0, 0},
    {"GL_EXT_color_buffer_half_float", 0, 0},
    {"GL_EXT_color_buffer_float", 0, 0},
    {"GL_OES_texture_half_float", 0, 0},
    {"GL_OES_texture_half_float_linear", 0, 0},
    {"GL_OES_texture_float", 0, 0},
    {"GL_OES_texture_float_linear", 0, 0},
    {"GL_EXT_sRGB", 0, 0},
    {"GL_OES_depth_texture", 0, 0},
    {"GL_OES_vertex_half_float", 0, 0},
    {"GL_EXT_shader_texture_lod", 0, 0},
    // Compressed formats are advertised only when the driver lists them, with
    // the exception of formats the container decodes in software across all
    // GPUs (ETC1, S3TC, PVRTC1). Hiding the compressed names made an engine
    // that picks its page by capability skip every compressed page without a GL
    // call and without an error.
    {"GL_OES_compressed_ETC1_RGB8_texture", 0, 0},
    {"GL_IMG_texture_compression_pvrtc", 0, 0},
    {"GL_AMD_compressed_ATC_texture", 0, 0},
    {"GL_EXT_texture_compression_dxt1", 0, 0},
    {"GL_EXT_texture_compression_s3tc", 0, 0},
};

// ETC1 (GL_ETC1_RGB8_OES), S3TC, and PVRTC1. The container decodes these in
// software instead of forwarding them unsupported to drivers, which makes the
// advertised extension names hold across GPUs and GLES 1.x/2.0/3.0 contexts.
constexpr unsigned kEtc1Rgb8Oes = 0x8d64;
constexpr unsigned kPvrtcRgb4Bpp = 0x8c00;   // GL_COMPRESSED_RGB_PVRTC_4BPPV1_IMG
constexpr unsigned kPvrtcRgb2Bpp = 0x8c01;   // GL_COMPRESSED_RGB_PVRTC_2BPPV1_IMG
constexpr unsigned kPvrtcRgba4Bpp = 0x8c02;  // GL_COMPRESSED_RGBA_PVRTC_4BPPV1_IMG
constexpr unsigned kPvrtcRgba2Bpp = 0x8c03;  // GL_COMPRESSED_RGBA_PVRTC_2BPPV1_IMG
constexpr unsigned kS3tcRgbDxt1Ext = 0x83f0;   // GL_COMPRESSED_RGB_S3TC_DXT1_EXT
constexpr unsigned kS3tcRgbaDxt1Ext = 0x83f1;  // GL_COMPRESSED_RGBA_S3TC_DXT1_EXT
constexpr unsigned kS3tcRgbaDxt3Ext = 0x83f2;  // GL_COMPRESSED_RGBA_S3TC_DXT3_EXT
constexpr unsigned kS3tcRgbaDxt5Ext = 0x83f3;  // GL_COMPRESSED_RGBA_S3TC_DXT5_EXT
constexpr unsigned kAtcRgbAmd = 0x8c92;        // GL_ATC_RGB_AMD
constexpr unsigned kAtcRgbaExplicitAmd = 0x8c93;     // GL_ATC_RGBA_EXPLICIT_ALPHA_AMD
constexpr unsigned kAtcRgbaInterpolatedAmd = 0x87ee; // GL_ATC_RGBA_INTERPOLATED_ALPHA_AMD

bool IsPvrtcFormat(unsigned format) {
    return format == kPvrtcRgb4Bpp || format == kPvrtcRgb2Bpp ||
           format == kPvrtcRgba4Bpp || format == kPvrtcRgba2Bpp;
}

bool IsAtcFormat(unsigned format) {
    return format == kAtcRgbAmd || format == kAtcRgbaExplicitAmd ||
           format == kAtcRgbaInterpolatedAmd;
}

bool HasGlExtensionToken(const char* extensions, std::string_view token) {
    if (extensions == nullptr || token.empty()) {
        return false;
    }
    std::string_view view(extensions);
    std::size_t pos = 0;
    while (pos < view.size()) {
        while (pos < view.size() && view[pos] == ' ') {
            ++pos;
        }
        const std::size_t end = view.find(' ', pos);
        const std::string_view item =
            end == std::string_view::npos ? view.substr(pos) : view.substr(pos, end - pos);
        if (item == token) {
            return true;
        }
        if (end == std::string_view::npos) {
            break;
        }
        pos = end + 1;
    }
    return false;
}

bool ContainsAsciiCaseInsensitive(std::string_view haystack, std::string_view needle) {
    if (needle.empty() || haystack.size() < needle.size()) {
        return false;
    }
    const auto lower = [](char c) -> char {
        return (c >= 'A' && c <= 'Z') ? static_cast<char>(c - 'A' + 'a') : c;
    };
    for (std::size_t i = 0; i + needle.size() <= haystack.size(); ++i) {
        bool match = true;
        for (std::size_t j = 0; j < needle.size(); ++j) {
            if (lower(haystack[i + j]) != lower(needle[j])) {
                match = false;
                break;
            }
        }
        if (match) {
            return true;
        }
    }
    return false;
}

bool IsSoftwareDecodedCompressedFormat(unsigned format) {
    switch (format) {
        case kEtc1Rgb8Oes:
        case kPvrtcRgb4Bpp:
        case kPvrtcRgb2Bpp:
        case kPvrtcRgba4Bpp:
        case kPvrtcRgba2Bpp:
        case kS3tcRgbDxt1Ext:
        case kS3tcRgbaDxt1Ext:
        case kS3tcRgbaDxt3Ext:
        case kS3tcRgbaDxt5Ext:
            return true;
        case kAtcRgbAmd:
        case kAtcRgbaExplicitAmd:
        case kAtcRgbaInterpolatedAmd:
            // Adreno supports ATC natively in hardware; Arm Mali and other GPUs
            // without GL_AMD_compressed_ATC_texture decode in SW.
            return CurrentHostGpuQuirks().emulate_atc;
        default:
            return false;
    }
}

// Four modifiers per table: the two index bits are magnitude and sign, so each
// table holds +small, +large, -small, -large. A two-value table was both short
// by half and had no negative arm at all, which turned every block into a
// brightened copy of its base color.
constexpr int kEtc1Modifiers[8][4] = {
    {2, 8, -2, -8},       {5, 17, -5, -17},     {9, 29, -9, -29},
    {13, 42, -13, -42},   {18, 60, -18, -60},   {24, 80, -24, -80},
    {33, 106, -33, -106}, {47, 183, -47, -183},
};

// One ETC1 page decodes into RGBA, four bytes per pixel, so the size the guest
// may ask for is bounded by memory, not by taste: 4096x4096 is already 64 MiB.
// Past this the page is refused and reported, never dropped silently.
constexpr std::size_t kEtc1MaxBytes = 64u << 20;

// The largest side the decoder accepts: the driver's own GL_MAX_TEXTURE_SIZE,
// bounded by the allocation budget above. Querying it keeps the answer
// consistent with what the guest was told about the device, instead of a
// constant that quietly disagrees with the advertised limit. 4096 when the
// driver cannot say, which every GPU this container runs on exceeds.
int Etc1MaxDimension() {
    // Per context, like the extension list: two contexts of different versions
    // can report different GL_MAX_TEXTURE_SIZE, and a limit computed once per
    // process would hand the second one the first one's answer.
    const int version = CurrentContextVersion();
    void* const context = CurrentEglContext();
    static std::mutex cache_mutex;
    static void* cached_context = nullptr;
    static int cached_version = -1;
    static int cached_limit = 0;
    const std::lock_guard lock(cache_mutex);
    if (context != nullptr && context == cached_context && version == cached_version) {
        return cached_limit;
    }
    int max = 4096;
    static const auto get1 = Gl1<void (*)(unsigned int, int*)>("glGetIntegerv");
    static const auto get2 = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    const auto get_integer = GlForVersion(version, get1, get2);
    int reported = 0;
    if (get_integer != nullptr) {
        get_integer(0x0d33 /* GL_MAX_TEXTURE_SIZE */, &reported);
    }
    if (reported >= 64) {
        max = reported;
    }
    while (max > 64 && static_cast<std::size_t>(max) * static_cast<std::size_t>(max) * 4u >
                           kEtc1MaxBytes) {
        max /= 2;
    }
    if (context != nullptr) {
        cached_context = context;
        cached_version = version;
        cached_limit = max;
    }
    return max;
}

int ClampByte(int value) {
    return value < 0 ? 0 : (value > 255 ? 255 : value);
}

// Differential channels are 5 bits wide; the top three are replicated into the
// low ones so that the full scale reaches 255, the same way a 4-bit channel is
// scaled by 17.
int ExpandEtc1FiveBit(int value) {
    return (value << 3) | (value >> 2);
}

// One 64-bit ETC1 block into a 4x4 RGBA8888 tile of 64 bytes. From the most
// significant byte the layout is: the three color pairs, then the two table
// codewords with the differential and flip flags, then the 32-bit index map.
// The index of a pixel is bit x*4+y of the low 16-bit plane (index bit 0) and of
// the plane at +16 (index bit 1) -- column-major, not row-major.
void DecodeEtc1Block(std::uint64_t block, unsigned char* out) {
    const bool differential = ((block >> 33) & 1u) != 0;
    const bool flip = ((block >> 32) & 1u) != 0;
    const int table1 = static_cast<int>((block >> 37) & 7u);
    const int table2 = static_cast<int>((block >> 34) & 7u);
    int palette1[3];
    int palette2[3];
    if (differential) {
        // Five-bit base plus a signed three-bit delta for the second palette.
        for (int c = 0; c < 3; ++c) {
            const int shift = 59 - c * 8;
            const int base = static_cast<int>((block >> shift) & 0x1fu);
            const int raw = static_cast<int>((block >> (shift - 3)) & 7u);
            const int delta = (raw & 4) != 0 ? raw - 8 : raw;  // sign-extend 3 bits
            const int other = base + delta;
            palette1[c] = ExpandEtc1FiveBit(base);
            palette2[c] = ExpandEtc1FiveBit(other < 0 ? 0 : (other > 31 ? 31 : other));
        }
    } else {
        for (int c = 0; c < 3; ++c) {
            const int shift = 60 - c * 8;
            palette1[c] = static_cast<int>((block >> shift) & 0xfu) * 17;
            palette2[c] = static_cast<int>((block >> (shift - 4)) & 0xfu) * 17;
        }
    }
    const auto* mods1 = kEtc1Modifiers[table1];
    const auto* mods2 = kEtc1Modifiers[table2];
    const std::uint32_t indices = static_cast<std::uint32_t>(block & 0xffffffffu);
    for (int y = 0; y < 4; ++y) {
        for (int x = 0; x < 4; ++x) {
            const int bit = x * 4 + y;
            const unsigned index = ((indices >> (16 + bit)) & 1u) * 2u | ((indices >> bit) & 1u);
            const bool second = flip ? (y >= 2) : (x >= 2);
            const int* base = second ? palette2 : palette1;
            const int modifier = (second ? mods2 : mods1)[index];
            unsigned char* pixel = out + static_cast<std::size_t>(y * 4 + x) * 4;
            pixel[0] = static_cast<unsigned char>(ClampByte(base[0] + modifier));
            pixel[1] = static_cast<unsigned char>(ClampByte(base[1] + modifier));
            pixel[2] = static_cast<unsigned char>(ClampByte(base[2] + modifier));
            pixel[3] = 255;
        }
    }
}

// Decodes a whole ETC1 image into a tightly packed RGBA8888 buffer, `width*4`
// bytes per row. The last block column and row may cover pixels the image does
// not have: those are dropped here rather than left in the buffer, because the
// upload passes `width` and `height` and the driver then reads rows of exactly
// `width*4` bytes -- a block-aligned stride would shear every row.
std::vector<unsigned char> DecodeEtc1(const void* data, std::size_t size, int width, int height) {
    std::vector<unsigned char> out;
    if (data == nullptr || width <= 0 || height <= 0) {
        return out;
    }
    const int limit = Etc1MaxDimension();
    if (width > limit || height > limit) {
        // The guest chose this size from the GL_MAX_TEXTURE_SIZE it was given,
        // so a refusal here is the container's limit, not a broken request. Say
        // so once: the texture is lost either way, and a lost texture with no
        // line explaining it is what took days to find the last time.
        static std::atomic<bool> reported{false};
        if (!reported.exchange(true)) {
            TESSELLA_LOG_WARN("Tessella",
                            "gles: ETC1 %dx%d refused, this container decodes up to %d",
                            width, height, limit);
        }
        return out;
    }
    const int blocks_x = (width + 3) / 4;
    const int blocks_y = (height + 3) / 4;
    const std::size_t blocks = static_cast<std::size_t>(blocks_x) * static_cast<std::size_t>(blocks_y);
    if (size < blocks * 8) {  // the guest buffer must hold every block we read
        return out;
    }
    out.assign(static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 4, 255);
    const auto* bytes = static_cast<const unsigned char*>(data);
    unsigned char tile[64];
    for (int by = 0; by < blocks_y; ++by) {
        for (int bx = 0; bx < blocks_x; ++bx) {
            std::uint64_t block = 0;
            const std::size_t at = (static_cast<std::size_t>(by) * blocks_x + bx) * 8;
            for (int i = 0; i < 8; ++i) {
                block = (block << 8) | bytes[at + i];
            }
            DecodeEtc1Block(block, tile);
            const int columns = (bx * 4 + 4 <= width) ? 4 : width - bx * 4;
            for (int y = 0; y < 4; ++y) {
                const int row = by * 4 + y;
                if (row >= height || columns <= 0) {
                    break;
                }
                std::memcpy(out.data() + (static_cast<std::size_t>(row) * width + bx * 4) * 4,
                            tile + y * 16, static_cast<std::size_t>(columns) * 4);
            }
        }
    }
    return out;
}

std::uint16_t ReadLe16(const unsigned char* p) {
    return static_cast<std::uint16_t>(p[0]) | (static_cast<std::uint16_t>(p[1]) << 8);
}

std::uint32_t ReadLe32(const unsigned char* p) {
    return static_cast<std::uint32_t>(p[0]) | (static_cast<std::uint32_t>(p[1]) << 8) |
           (static_cast<std::uint32_t>(p[2]) << 16) | (static_cast<std::uint32_t>(p[3]) << 24);
}

void UnpackRgb565(std::uint16_t c, unsigned char* rgb) {
    const int r5 = (c >> 11) & 0x1f;
    const int g6 = (c >> 5) & 0x3f;
    const int b5 = c & 0x1f;
    rgb[0] = static_cast<unsigned char>((r5 << 3) | (r5 >> 2));
    rgb[1] = static_cast<unsigned char>((g6 << 2) | (g6 >> 4));
    rgb[2] = static_cast<unsigned char>((b5 << 3) | (b5 >> 2));
}

// Decodes an 8-byte BC1/DXT color block into a 4x4 RGBA8888 tile.
// BC2 (DXT3) and BC3 (DXT5) always use the 4-color interpolation branch
// regardless of c0 vs c1; BC1 (DXT1) switches to 3-color + c3=(0,0,0,A)
// when c0 <= c1.
void DecodeDxtColorBlock(const unsigned char* src, bool four_color_only, bool punchthrough_alpha,
                         unsigned char* out) {
    const std::uint16_t c0 = ReadLe16(src);
    const std::uint16_t c1 = ReadLe16(src + 2);
    const std::uint32_t bits = ReadLe32(src + 4);
    unsigned char palette[4][4];
    UnpackRgb565(c0, palette[0]);
    palette[0][3] = 255;
    UnpackRgb565(c1, palette[1]);
    palette[1][3] = 255;
    if (four_color_only || c0 > c1) {
        for (int c = 0; c < 3; ++c) {
            palette[2][c] = static_cast<unsigned char>((2 * palette[0][c] + palette[1][c] + 1) / 3);
            palette[3][c] = static_cast<unsigned char>((palette[0][c] + 2 * palette[1][c] + 1) / 3);
        }
        palette[2][3] = 255;
        palette[3][3] = 255;
    } else {
        for (int c = 0; c < 3; ++c) {
            palette[2][c] = static_cast<unsigned char>((palette[0][c] + palette[1][c]) / 2);
            palette[3][c] = 0;
        }
        palette[2][3] = 255;
        palette[3][3] = punchthrough_alpha ? 0 : 255;
    }
    for (int i = 0; i < 16; ++i) {
        const unsigned idx = (bits >> (2 * i)) & 3u;
        unsigned char* pixel = out + static_cast<std::size_t>(i) * 4;
        pixel[0] = palette[idx][0];
        pixel[1] = palette[idx][1];
        pixel[2] = palette[idx][2];
        pixel[3] = palette[idx][3];
    }
}

void DecodeDxt3Block(const unsigned char* src, unsigned char* out) {
    DecodeDxtColorBlock(src + 8, true, false, out);
    for (int i = 0; i < 16; ++i) {
        const unsigned byte = src[i / 2];
        const unsigned nibble = (i & 1) == 0 ? (byte & 0x0fu) : ((byte >> 4) & 0x0fu);
        out[static_cast<std::size_t>(i) * 4 + 3] = static_cast<unsigned char>(nibble * 17u);
    }
}

void DecodeDxt5Block(const unsigned char* src, unsigned char* out) {
    DecodeDxtColorBlock(src + 8, true, false, out);
    const unsigned a0 = src[0];
    const unsigned a1 = src[1];
    unsigned char alphas[8];
    alphas[0] = static_cast<unsigned char>(a0);
    alphas[1] = static_cast<unsigned char>(a1);
    if (a0 > a1) {
        for (int k = 1; k <= 6; ++k) {
            alphas[k + 1] = static_cast<unsigned char>(((7 - k) * a0 + k * a1 + 3) / 7);
        }
    } else {
        for (int k = 1; k <= 4; ++k) {
            alphas[k + 1] = static_cast<unsigned char>(((5 - k) * a0 + k * a1 + 2) / 5);
        }
        alphas[6] = 0;
        alphas[7] = 255;
    }
    std::uint64_t alpha_bits = 0;
    for (int i = 0; i < 6; ++i) {
        alpha_bits |= static_cast<std::uint64_t>(src[2 + i]) << (8 * i);
    }
    for (int i = 0; i < 16; ++i) {
        const unsigned idx = static_cast<unsigned>((alpha_bits >> (3 * i)) & 7u);
        out[static_cast<std::size_t>(i) * 4 + 3] = alphas[idx];
    }
}

// Decodes S3TC DXT1/DXT3/DXT5 compressed blocks into tightly packed RGBA8888,
// truncating partial boundary blocks cleanly for small/NPOT mip levels.
std::vector<unsigned char> DecodeS3tc(unsigned format, const void* data, std::size_t size,
                                      int width, int height) {
    std::vector<unsigned char> out;
    if (data == nullptr || width <= 0 || height <= 0) {
        return out;
    }
    const std::size_t block_bytes =
        (format == kS3tcRgbDxt1Ext || format == kS3tcRgbaDxt1Ext) ? 8 : 16;
    const int limit = Etc1MaxDimension();
    if (width > limit || height > limit) {
        static std::atomic<bool> reported{false};
        if (!reported.exchange(true)) {
            TESSELLA_LOG_WARN("Tessella",
                            "gles: S3TC %dx%d refused, this container decodes up to %d",
                            width, height, limit);
        }
        return out;
    }
    const int blocks_x = (width + 3) / 4;
    const int blocks_y = (height + 3) / 4;
    const std::size_t blocks = static_cast<std::size_t>(blocks_x) * static_cast<std::size_t>(blocks_y);
    if (blocks > SIZE_MAX / block_bytes || size < blocks * block_bytes) {
        return out;
    }
    out.assign(static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 4, 255);
    const auto* bytes = static_cast<const unsigned char*>(data);
    unsigned char tile[64];
    for (int by = 0; by < blocks_y; ++by) {
        for (int bx = 0; bx < blocks_x; ++bx) {
            const std::size_t at = (static_cast<std::size_t>(by) * blocks_x + bx) * block_bytes;
            const unsigned char* block = bytes + at;
            if (format == kS3tcRgbDxt1Ext) {
                DecodeDxtColorBlock(block, false, false, tile);
            } else if (format == kS3tcRgbaDxt1Ext) {
                DecodeDxtColorBlock(block, false, true, tile);
            } else if (format == kS3tcRgbaDxt3Ext) {
                DecodeDxt3Block(block, tile);
            } else if (format == kS3tcRgbaDxt5Ext) {
                DecodeDxt5Block(block, tile);
            } else {
                out.clear();
                return out;
            }
            const int columns = (bx * 4 + 4 <= width) ? 4 : width - bx * 4;
            for (int y = 0; y < 4; ++y) {
                const int row = by * 4 + y;
                if (row >= height || columns <= 0) {
                    break;
                }
                std::memcpy(out.data() + (static_cast<std::size_t>(row) * width + bx * 4) * 4,
                            tile + y * 16, static_cast<std::size_t>(columns) * 4);
            }
        }
    }
    return out;
}

std::uint32_t LoadLe32(const unsigned char* src) {
    return static_cast<std::uint32_t>(src[0]) |
           (static_cast<std::uint32_t>(src[1]) << 8) |
           (static_cast<std::uint32_t>(src[2]) << 16) |
           (static_cast<std::uint32_t>(src[3]) << 24);
}

std::size_t TwiddlePvrtcIndex(int x, int y, int width_blocks, int height_blocks) {
    const unsigned min_dim = static_cast<unsigned>(std::min(width_blocks, height_blocks));
    unsigned ux = static_cast<unsigned>(x);
    unsigned uy = static_cast<unsigned>(y);
    std::size_t twiddled = 0;
    unsigned src_bit = 1;
    unsigned dst_shift = 0;
    while (src_bit < min_dim) {
        if ((uy & src_bit) != 0) {
            twiddled |= std::size_t{1} << dst_shift;
        }
        ++dst_shift;
        if ((ux & src_bit) != 0) {
            twiddled |= std::size_t{1} << dst_shift;
        }
        ++dst_shift;
        src_bit <<= 1;
    }
    const unsigned max_val = (width_blocks < height_blocks) ? uy : ux;
    twiddled |= static_cast<std::size_t>(max_val & ~(min_dim - 1u)) << (dst_shift / 2);
    return twiddled;
}

struct PvrtcColor {
    int r;
    int g;
    int b;
    int a;
};

PvrtcColor UnpackPvrtcColorA(std::uint32_t col) {
    const std::uint32_t raw = (col >> 1) & 0x7fffu;
    if ((raw & 0x4000u) != 0) {
        const int r5 = static_cast<int>((raw >> 9) & 0x1fu);
        const int g5 = static_cast<int>((raw >> 4) & 0x1fu);
        const int b4 = static_cast<int>(raw & 0x0fu);
        return {(r5 << 3) | (r5 >> 2), (g5 << 3) | (g5 >> 2), (b4 << 4) | b4, 255};
    }
    const int a3 = static_cast<int>((raw >> 11) & 0x7u);
    const int r4 = static_cast<int>((raw >> 7) & 0xfu);
    const int g4 = static_cast<int>((raw >> 3) & 0xfu);
    const int b3 = static_cast<int>(raw & 0x7u);
    return {(r4 << 4) | r4, (g4 << 4) | g4, (b3 << 5) | (b3 << 2) | (b3 >> 1),
            (a3 << 5) | (a3 << 2) | (a3 >> 1)};
}

PvrtcColor UnpackPvrtcColorB(std::uint32_t col) {
    const std::uint32_t raw = (col >> 16) & 0xffffu;
    if ((raw & 0x8000u) != 0) {
        const int r5 = static_cast<int>((raw >> 10) & 0x1fu);
        const int g5 = static_cast<int>((raw >> 5) & 0x1fu);
        const int b5 = static_cast<int>(raw & 0x1fu);
        return {(r5 << 3) | (r5 >> 2), (g5 << 3) | (g5 >> 2), (b5 << 3) | (b5 >> 2), 255};
    }
    const int a3 = static_cast<int>((raw >> 12) & 0x7u);
    const int r4 = static_cast<int>((raw >> 8) & 0xfu);
    const int g4 = static_cast<int>((raw >> 4) & 0xfu);
    const int b4 = static_cast<int>(raw & 0xfu);
    return {(r4 << 4) | r4, (g4 << 4) | g4, (b4 << 4) | b4,
            (a3 << 5) | (a3 << 2) | (a3 >> 1)};
}

int PvrtcDirectWeight(std::uint32_t mod, std::uint32_t col, int lx, int ly, bool is_2bpp,
                      bool* punchthrough) {
    static constexpr int kWeights[2][4] = {
        {0, 3, 5, 8},
        {0, 4, 4, 8},
    };
    const std::uint32_t mode = col & 1u;
    if (!is_2bpp) {
        const int idx = static_cast<int>((mod >> (2 * (ly * 4 + lx))) & 3u);
        if (mode != 0 && idx == 2) {
            *punchthrough = true;
        }
        return kWeights[mode][idx];
    }
    if (mode == 0) {
        return ((mod >> (ly * 8 + lx)) & 1u) != 0 ? 8 : 0;
    }
    if (((lx ^ ly) & 1) == 0) {
        const int idx = static_cast<int>((mod >> (2 * (ly * 4 + (lx >> 1)))) & 3u);
        return kWeights[0][idx];
    }
    return -1;
}

// Decodes PowerVR PVRTC1 (2bpp/4bpp, RGB/RGBA) into tightly packed RGBA8888 so
// titles using .pvr assets render hardware-equivalent mipmaps on Adreno/Mali.
std::vector<unsigned char> DecodePvrtc(unsigned format, const void* data, std::size_t size,
                                       int width, int height) {
    std::vector<unsigned char> out;
    if (data == nullptr || width <= 0 || height <= 0) {
        return out;
    }
    const int limit = Etc1MaxDimension();
    if (width > limit || height > limit) {
        static std::atomic<bool> reported{false};
        if (!reported.exchange(true)) {
            TESSELLA_LOG_WARN("Tessella",
                            "gles: PVRTC %dx%d refused, this container decodes up to %d",
                            width, height, limit);
        }
        return out;
    }
    const bool is_2bpp = (format == kPvrtcRgb2Bpp || format == kPvrtcRgba2Bpp);
    const bool has_alpha = (format == kPvrtcRgba4Bpp || format == kPvrtcRgba2Bpp);
    const int block_w = is_2bpp ? 8 : 4;
    const int block_h = 4;
    const int words_x = std::max(2, (width + block_w - 1) / block_w);
    const int words_y = std::max(2, (height + block_h - 1) / block_h);
    const bool pot_grid =
        (words_x & (words_x - 1)) == 0 && (words_y & (words_y - 1)) == 0;
    const std::size_t total_words =
        static_cast<std::size_t>(words_x) * static_cast<std::size_t>(words_y);
    if (!pot_grid || total_words > SIZE_MAX / 8 || size < total_words * 8) {
        return out;
    }

    struct BlockData {
        std::uint32_t mod;
        std::uint32_t col;
        PvrtcColor a;
        PvrtcColor b;
    };
    const auto* bytes = static_cast<const unsigned char*>(data);
    std::vector<BlockData> blocks(total_words);
    for (int by = 0; by < words_y; ++by) {
        for (int bx = 0; bx < words_x; ++bx) {
            const std::size_t src_idx = TwiddlePvrtcIndex(bx, by, words_x, words_y);
            const unsigned char* src = bytes + src_idx * 8;
            const std::uint32_t mod = LoadLe32(src);
            const std::uint32_t col = LoadLe32(src + 4);
            blocks[static_cast<std::size_t>(by) * words_x + bx] = {
                mod,
                col,
                UnpackPvrtcColorA(col),
                UnpackPvrtcColorB(col),
            };
        }
    }

    const int wrap_w = words_x * block_w;
    const int wrap_h = words_y * block_h;
    const auto sample_even_weight = [&](int px, int py) {
        const int wx = (px + wrap_w) % wrap_w;
        const int wy = (py + wrap_h) % wrap_h;
        const BlockData& blk =
            blocks[static_cast<std::size_t>(wy / block_h) * words_x + (wx / block_w)];
        bool ignored = false;
        const int w = PvrtcDirectWeight(blk.mod, blk.col, wx % block_w, wy % block_h, is_2bpp,
                                        &ignored);
        return w >= 0 ? w : 0;
    };

    out.assign(static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 4, 255);
    const int half_w = block_w / 2;
    const int half_h = block_h / 2;
    const int area = block_w * block_h;
    for (int y = 0; y < height; ++y) {
        const int by_cur = y / block_h;
        const int ly = y % block_h;
        const int by0 = (ly < half_h) ? ((by_cur + words_y - 1) % words_y) : by_cur;
        const int by1 = (by0 + 1) % words_y;
        const int fy = (ly - half_h + block_h) % block_h;
        const int iy = block_h - fy;
        for (int x = 0; x < width; ++x) {
            const int bx_cur = x / block_w;
            const int lx = x % block_w;
            const int bx0 = (lx < half_w) ? ((bx_cur + words_x - 1) % words_x) : bx_cur;
            const int bx1 = (bx0 + 1) % words_x;
            const int fx = (lx - half_w + block_w) % block_w;
            const int ix = block_w - fx;

            const BlockData& b00 = blocks[static_cast<std::size_t>(by0) * words_x + bx0];
            const BlockData& b10 = blocks[static_cast<std::size_t>(by0) * words_x + bx1];
            const BlockData& b01 = blocks[static_cast<std::size_t>(by1) * words_x + bx0];
            const BlockData& b11 = blocks[static_cast<std::size_t>(by1) * words_x + bx1];

            const int w00 = ix * iy;
            const int w10 = fx * iy;
            const int w01 = ix * fy;
            const int w11 = fx * fy;

            const auto interp = [&](auto pick) {
                return (pick(b00) * w00 + pick(b10) * w10 + pick(b01) * w01 + pick(b11) * w11) /
                       area;
            };
            const int ar = interp([](const BlockData& b) { return b.a.r; });
            const int ag = interp([](const BlockData& b) { return b.a.g; });
            const int ab = interp([](const BlockData& b) { return b.a.b; });
            const int aa = interp([](const BlockData& b) { return b.a.a; });
            const int br = interp([](const BlockData& b) { return b.b.r; });
            const int bg = interp([](const BlockData& b) { return b.b.g; });
            const int bb = interp([](const BlockData& b) { return b.b.b; });
            const int ba = interp([](const BlockData& b) { return b.b.a; });

            const BlockData& cur = blocks[static_cast<std::size_t>(by_cur) * words_x + bx_cur];
            bool punchthrough = false;
            int weight = PvrtcDirectWeight(cur.mod, cur.col, lx, ly, is_2bpp, &punchthrough);
            if (weight < 0) {
                weight = (sample_even_weight(x - 1, y) + sample_even_weight(x + 1, y) +
                          sample_even_weight(x, y - 1) + sample_even_weight(x, y + 1) + 2) /
                         4;
            }

            const std::size_t dst =
                (static_cast<std::size_t>(y) * width + static_cast<std::size_t>(x)) * 4;
            out[dst + 0] = static_cast<unsigned char>((ar * (8 - weight) + br * weight) / 8);
            out[dst + 1] = static_cast<unsigned char>((ag * (8 - weight) + bg * weight) / 8);
            out[dst + 2] = static_cast<unsigned char>((ab * (8 - weight) + bb * weight) / 8);
            out[dst + 3] = !has_alpha
                               ? 255
                               : (punchthrough
                                      ? 0
                                      : static_cast<unsigned char>(
                                            (aa * (8 - weight) + ba * weight) / 8));
        }
    }
    return out;
}

// The driver's extension list, read the way the current context allows. An ES 3
// context keeps glGetString(GL_EXTENSIONS) valid; glGetStringi is an additional
// indexed way to enumerate the same list, so on ES 3 the indexed path is tried
// first and the single string is the fallback when it yields nothing. Before
// ES 3 that indexed path must not run at all: GL_NUM_EXTENSIONS is not a valid
// glGetIntegerv pname there, the call would fail and leave GL_INVALID_ENUM
// behind, and the guest reads that error as the failure of whatever it checks
// next. A GLES 1.x context answers only through libGLESv1_CM -- its entry points
// are a different library and a different surface -- so the resolver follows the
// context version, the same way the glGetString handler does.
std::vector<std::string> DriverExtensions() {
    std::vector<std::string> out;
    const int version = CurrentContextVersion();
    const bool legacy = version == 1;
    const auto get_string =
        legacy ? Gl1<const unsigned char* (*)(unsigned int)>("glGetString")
               : Gl<const unsigned char* (*)(unsigned int)>("glGetString");
    const auto get_string_i =
        legacy ? nullptr
               : Gl<const unsigned char* (*)(unsigned int, unsigned int)>("glGetStringi");
    const auto get_integer =
        legacy ? nullptr : Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
    if (get_string_i != nullptr && get_integer != nullptr && version >= 3) {
        int count = 0;
        get_integer(0x821d, &count);  // GL_NUM_EXTENSIONS
        if (count > 0 && count < 4096) {
            for (int i = 0; i < count; ++i) {
                const unsigned char* name = get_string_i(0x1f03, i);
                if (name != nullptr) {
                    out.emplace_back(reinterpret_cast<const char*>(name));
                }
            }
        }
    }
    if (out.empty() && get_string != nullptr) {
        const unsigned char* all = get_string(0x1f03);
        if (all != nullptr) {
            const char* text = reinterpret_cast<const char*>(all);
            const std::size_t length = std::strlen(text);
            std::size_t at = 0;
            while (at < length) {
                std::size_t end = at;
                while (end < length && text[end] != ' ') {
                    ++end;
                }
                if (end > at) {
                    out.emplace_back(text + at, end - at);
                }
                at = end + 1;
            }
        }
    }
    return out;
}

// What the container tells the guest it supports: the core capabilities of the
// context version plus the extensions the driver really lists. On an ES 2.0
// context the driver lists extensions in one string; on an ES 3.0 context the
// guest enumerates them through GL_NUM_EXTENSIONS and glGetStringi, and that is
// the path Unity 5.3 takes. Answering zero there made it believe the GPU had no
// packed_depth_stencil -- and no other extension at all -- so it fell back to a
// framebuffer the driver rejects every draw against: black window, healthy
// counters.
//
// Cached per EGL context. The guest asks once per index, and re-reading the
// whole driver list on every index is quadratic traffic in the middle of
// graphics initialisation. A process may hold contexts with different versions,
// so the cache key is the context pointer, not the process.
std::vector<std::string> AdvertisedExtensions() {
    const int version = CurrentContextVersion();
    void* const context = CurrentEglContext();
    static std::mutex cache_mutex;
    static std::vector<std::string> cached;
    static void* cached_context = nullptr;
    static int cached_version = -1;
    {
        const std::lock_guard lock(cache_mutex);
        if (context != nullptr && context == cached_context && version == cached_version &&
            !cached.empty()) {
            return cached;
        }
    }
    const std::vector<std::string> driver = DriverExtensions();
    std::vector<std::string> out;
    const auto listed = [&driver](const char* name) {
        for (const std::string& have : driver) {
            if (have == name) {
                return true;
            }
        }
        return false;
    };
    for (const SafeExtension& entry : kSafeExtensions) {
        if (entry.max_version != 0 && version > entry.max_version) {
            continue;
        }
        const bool core = entry.core_version != 0 && version >= entry.core_version;
        if (!core && !listed(entry.name)) {
            continue;
        }
        out.emplace_back(entry.name);
    }
    static constexpr const char* kAlwaysAdvertisedExtensions[] = {
        "GL_OES_compressed_ETC1_RGB8_texture",
        "GL_IMG_texture_compression_pvrtc",
        "GL_EXT_texture_compression_s3tc",
        "GL_EXT_texture_compression_dxt1",
    };
    for (const char* required : kAlwaysAdvertisedExtensions) {
        bool present = false;
        for (const std::string& name : out) {
            if (name == required) {
                present = true;
                break;
            }
        }
        if (!present) {
            out.emplace_back(required);
        }
    }
    // Advertise GL_AMD_compressed_ATC_texture ONLY when the host driver lacks
    // native ATC and our SW ATC decoder is active (e.g. Arm Mali). On Adreno,
    // `emulate_atc` is false and the driver's native entry above is preserved.
    if (CurrentHostGpuQuirks().emulate_atc) {
        bool present = false;
        for (const std::string& name : out) {
            if (name == "GL_AMD_compressed_ATC_texture") {
                present = true;
                break;
            }
        }
        if (!present) {
            out.emplace_back("GL_AMD_compressed_ATC_texture");
        }
    }
    {
        const std::lock_guard lock(cache_mutex);
        cached = out;
        cached_context = context;
        cached_version = version;
    }
    // One line at startup: the guest's whole capability answer, which is what
    // decides whether a compressed page is ever requested. The second line
    // lists what the driver really offers but the allow-list above hides. An
    // engine never complains about a capability it cannot see: it silently
    // takes another path, and the only visible symptom is a screen that waits
    // forever for content that will never be produced. Both lines exist so that
    // a missing name is visible in the first seconds of a log instead of after
    // days of tracing.
    static std::atomic<bool> logged{false};
    if (!logged.exchange(true)) {
        std::string all;
        for (const std::string& name : out) {
            all += name;
            all += ' ';
        }
        TESSELLA_LOG_INFO("Tessella", "gles: advertising %u of %u driver extensions: %s",
                        static_cast<unsigned>(out.size()),
                        static_cast<unsigned>(driver.size()), all.c_str());
        std::string hidden;
        unsigned hidden_count = 0;
        for (const std::string& name : driver) {
            bool advertised = false;
            for (const std::string& shown : out) {
                if (shown == name) {
                    advertised = true;
                    break;
                }
            }
            if (advertised) {
                continue;
            }
            ++hidden_count;
            if (hidden_count <= 48) {
                hidden += name;
                hidden += ' ';
            }
        }
        if (hidden_count != 0) {
            TESSELLA_LOG_INFO("Tessella", "gles: hidden from the guest (%u): %s%s", hidden_count,
                            hidden.c_str(), hidden_count > 48 ? "..." : "");
        }
    }
    return out;
}

// Mechanical handlers, generated by tools/gen_gles.py from the NDK's own GLES
// headers. Included inside the anonymous namespace so Gl<>/FloatArg stay
// private to this file, and so the generated function gets internal linkage.
#include "generated/guest_gles_auto.inc"

// ---- uniform precision across the two stages -------------------------------
//
// GLSL ES 1.00 section 4.3.4: uniforms with the same name must match in type and
// precision across the shaders linked into one program. The drivers of the era
// this container exists for did not enforce it, so an archive can ship a pair
// that disagrees: N.O.V.A. 3 declares `uniform highp float WaveTime` in a vertex
// shader and `lowp` in the fragment one, a current Mali compiler refuses the
// link ("L0001 The fragment floating-point variable WaveTime does not match the
// vertex variable WaveTime"), and the effect it drives never renders.
//
// Only a link the driver refused is touched, so a driver that accepts such a
// pair links it exactly as shipped. Sources are read back from the driver,
// which holds them for as long as the shader exists, including one deleted
// while still attached.

// One `uniform <precision> <type> <name>;` the scanner understood, and where the
// precision word sits so it can be replaced in place.
struct UniformDecl {
    std::string name;
    int rank = 0;
    std::size_t precision_at = 0;
    std::size_t precision_len = 0;
};

// lowp < mediump < highp; 0 means no qualifier, which is left alone: its meaning
// depends on the stage's default precision, and changing one is not a local edit.
int PrecisionRank(std::string_view word) {
    if (word == "lowp") { return 1; }
    if (word == "mediump") { return 2; }
    if (word == "highp") { return 3; }
    return 0;
}

const char* PrecisionName(int rank) {
    return rank == 1 ? "lowp" : rank == 2 ? "mediump" : "highp";
}

bool IdentifierChar(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_';
}

// The GLSL ES 1.00 whitespace set, section 3.1.
bool SpaceChar(char c) {
    return c == ' ' || c == '\t' || c == '\v' || c == '\f' || c == '\r' || c == '\n';
}

// highp is optional in the fragment language (GLSL ES 1.00 section 4.5.4), and
// a driver without it reports the fragment highp float format as precision 0.
// First read after a failed link, so a context is current.
int FragmentHighestRank() {
    static const int rank = [] {
        const auto query =
            Gl<void (*)(unsigned int, unsigned int, int*, int*)>("glGetShaderPrecisionFormat");
        int range[2] = {};
        int precision = 0;
        if (query != nullptr) {
            query(0x8b30 /* GL_FRAGMENT_SHADER */, 0x8df2 /* GL_HIGH_FLOAT */, range, &precision);
        }
        return precision > 0 ? 3 : 2;
    }();
    return rank;
}

// Declarations with an explicit precision qualifier and a single name.
// Deliberately narrow: a declaration this does not recognise stays as it was.
std::vector<UniformDecl> ScanUniforms(const std::string& source) {
    // Comments are blanked in place, so offsets into `code` address `source`
    // and a commented-out declaration cannot invent a disagreement.
    std::string code = source;
    std::size_t i = 0;
    while (i + 1 < code.size()) {
        std::size_t end = 0;
        if (code[i] == '/' && code[i + 1] == '/') {
            end = std::min(code.find('\n', i), code.size());
        } else if (code[i] == '/' && code[i + 1] == '*') {
            const std::size_t close = code.find("*/", i + 2);
            end = close == std::string::npos ? code.size() : close + 2;
        } else {
            ++i;
            continue;
        }
        for (; i < end; ++i) {
            if (code[i] != '\n') { code[i] = ' '; }
        }
    }

    const auto skip_space = [&code](std::size_t at) {
        while (at < code.size() && SpaceChar(code[at])) { ++at; }
        return at;
    };
    const auto word_at = [&code](std::size_t at) {
        std::size_t end = at;
        while (end < code.size() && IdentifierChar(code[end])) { ++end; }
        return std::string_view(code).substr(at, end - at);
    };
    std::vector<UniformDecl> found;
    std::size_t at = 0;
    while ((at = code.find("uniform", at)) != std::string::npos) {
        const std::size_t keyword = at;
        at += 7;
        if ((keyword > 0 && IdentifierChar(code[keyword - 1])) ||
            (at < code.size() && IdentifierChar(code[at]))) {
            continue;  // part of a longer identifier
        }
        std::size_t next = skip_space(at);
        const std::string_view precision = word_at(next);
        const int rank = PrecisionRank(precision);
        if (rank == 0) {
            continue;
        }
        const std::size_t precision_at = next;
        next = skip_space(next + precision.size());
        const std::string_view type = word_at(next);
        next = skip_space(next + type.size());
        const std::string_view name = word_at(next);
        if (type.empty() || name.empty()) {
            continue;
        }
        // `uniform lowp float a, b;` gives both names one qualifier, so it
        // cannot be rewritten for one of them.
        const std::size_t end = code.find(';', next);
        if (end == std::string::npos || code.find(',', next) < end) {
            continue;
        }
        found.push_back(UniformDecl{std::string(name), rank, precision_at, precision.size()});
    }
    return found;
}

// Gives each named uniform its wanted precision, back to front so the offsets
// the scan took stay valid.
std::string MatchPrecision(std::string source, const std::vector<UniformDecl>& decls,
                           const std::unordered_map<std::string, int>& wanted) {
    for (auto it = decls.rbegin(); it != decls.rend(); ++it) {
        const auto found = wanted.find(it->name);
        if (found != wanted.end() && found->second != it->rank) {
            source.replace(it->precision_at, it->precision_len, PrecisionName(found->second));
        }
    }
    return source;
}

}  // namespace

std::vector<unsigned char> DecodeCompressedTexture(unsigned int format, const void* data,
                                                   std::size_t size, int width, int height) {
    if (format == kEtc1Rgb8Oes) {
        auto decoded = DecodeEtc1(data, size, width, height);
        if (!decoded.empty()) {
            tessella::engine::report::RecordSwDecode(
                tessella::engine::report::SwDecodeFormat::kEtc1);
        }
        return decoded;
    }
    if (IsPvrtcFormat(format)) {
        auto decoded = DecodePvrtc(format, data, size, width, height);
        if (!decoded.empty()) {
            tessella::engine::report::RecordSwDecode(
                tessella::engine::report::SwDecodeFormat::kPvrtc1);
        }
        return decoded;
    }
    if (format == kS3tcRgbDxt1Ext || format == kS3tcRgbaDxt1Ext ||
        format == kS3tcRgbaDxt3Ext || format == kS3tcRgbaDxt5Ext) {
        auto decoded = DecodeS3tc(format, data, size, width, height);
        if (!decoded.empty()) {
            tessella::engine::report::RecordSwDecode(
                tessella::engine::report::SwDecodeFormat::kS3tc);
        }
        return decoded;
    }
    if (IsAtcFormat(format)) {
        // Software decoder for GL_AMD_compressed_ATC_texture (0x8C92 / 0x8C93 / 0x87EE)
        // on non-Adreno GPUs such as Arm Mali where hardware ATC is absent.
        if (data == nullptr || width <= 0 || height <= 0) {
            return {};
        }
        const std::size_t bx = static_cast<std::size_t>((width + 3) / 4);
        const std::size_t by = static_cast<std::size_t>((height + 3) / 4);
        const std::size_t block_bytes = (format == kAtcRgbAmd) ? 8 : 16;
        const std::size_t needed = bx * by * block_bytes;
        const std::size_t out_bytes =
            static_cast<std::size_t>(width) * static_cast<std::size_t>(height) * 4u;
        if (size < needed || out_bytes > kEtc1MaxBytes) {
            return {};
        }
        const auto* src = static_cast<const unsigned char*>(data);
        std::vector<unsigned char> out(out_bytes, 255);
        for (std::size_t ty = 0; ty < by; ++ty) {
            for (std::size_t tx = 0; tx < bx; ++tx) {
                const unsigned char* blk = src + (ty * bx + tx) * block_bytes;
                unsigned char alpha_lut[16];
                if (format == kAtcRgbAmd) {
                    std::fill(std::begin(alpha_lut), std::end(alpha_lut), 255);
                } else if (format == kAtcRgbaExplicitAmd) {
                    std::uint64_t abits = 0;
                    for (int i = 0; i < 8; ++i) {
                        abits |= static_cast<std::uint64_t>(blk[i]) << (i * 8);
                    }
                    for (int p = 0; p < 16; ++p) {
                        const unsigned a4 = static_cast<unsigned>((abits >> (p * 4)) & 0xFu);
                        alpha_lut[p] = static_cast<unsigned char>((a4 << 4) | a4);
                    }
                } else {
                    const int a0 = blk[0];
                    const int a1 = blk[1];
                    int pal[8];
                    pal[0] = a0;
                    pal[1] = a1;
                    if (a0 > a1) {
                        for (int i = 1; i <= 6; ++i) {
                            pal[i + 1] = ((7 - i) * a0 + i * a1) / 7;
                        }
                    } else {
                        for (int i = 1; i <= 4; ++i) {
                            pal[i + 1] = ((5 - i) * a0 + i * a1) / 5;
                        }
                        pal[6] = 0;
                        pal[7] = 255;
                    }
                    std::uint64_t aidx = 0;
                    for (int i = 0; i < 6; ++i) {
                        aidx |= static_cast<std::uint64_t>(blk[2 + i]) << (i * 8);
                    }
                    for (int p = 0; p < 16; ++p) {
                        alpha_lut[p] = static_cast<unsigned char>(pal[(aidx >> (p * 3)) & 7u]);
                    }
                }

                const unsigned char* cblk = (format == kAtcRgbAmd) ? blk : (blk + 8);
                const std::uint16_t raw0 =
                    static_cast<std::uint16_t>(cblk[0] | (cblk[1] << 8));
                const std::uint16_t raw1 =
                    static_cast<std::uint16_t>(cblk[2] | (cblk[3] << 8));
                const bool method1 = (raw0 & 0x8000u) != 0;

                const int r0_5 = (raw0 >> 10) & 0x1F;
                const int g0_5 = (raw0 >> 5) & 0x1F;
                const int b0_5 = raw0 & 0x1F;
                const int r0 = (r0_5 << 3) | (r0_5 >> 2);
                const int g0 = (g0_5 << 3) | (g0_5 >> 2);
                const int b0 = (b0_5 << 3) | (b0_5 >> 2);

                const int r1_5 = (raw1 >> 11) & 0x1F;
                const int g1_6 = (raw1 >> 5) & 0x3F;
                const int b1_5 = raw1 & 0x1F;
                const int r1 = (r1_5 << 3) | (r1_5 >> 2);
                const int g1 = (g1_6 << 2) | (g1_6 >> 4);
                const int b1 = (b1_5 << 3) | (b1_5 >> 2);

                int c[4][3];
                if (!method1) {
                    c[0][0] = r0; c[0][1] = g0; c[0][2] = b0;
                    c[1][0] = (5 * r0 + 3 * r1) / 8;
                    c[1][1] = (5 * g0 + 3 * g1) / 8;
                    c[1][2] = (5 * b0 + 3 * b1) / 8;
                    c[2][0] = (3 * r0 + 5 * r1) / 8;
                    c[2][1] = (3 * g0 + 5 * g1) / 8;
                    c[2][2] = (3 * b0 + 5 * b1) / 8;
                    c[3][0] = r1; c[3][1] = g1; c[3][2] = b1;
                } else {
                    c[0][0] = 0; c[0][1] = 0; c[0][2] = 0;
                    c[1][0] = std::clamp(r0 - r1 / 4, 0, 255);
                    c[1][1] = std::clamp(g0 - g1 / 4, 0, 255);
                    c[1][2] = std::clamp(b0 - b1 / 4, 0, 255);
                    c[2][0] = r0; c[2][1] = g0; c[2][2] = b0;
                    c[3][0] = r1; c[3][1] = g1; c[3][2] = b1;
                }

                const std::uint32_t indices =
                    static_cast<std::uint32_t>(cblk[4]) |
                    (static_cast<std::uint32_t>(cblk[5]) << 8) |
                    (static_cast<std::uint32_t>(cblk[6]) << 16) |
                    (static_cast<std::uint32_t>(cblk[7]) << 24);
                for (int py = 0; py < 4; ++py) {
                    const int y = static_cast<int>(ty * 4) + py;
                    if (y >= height) break;
                    for (int px = 0; px < 4; ++px) {
                        const int x = static_cast<int>(tx * 4) + px;
                        if (x >= width) break;
                        const int p = py * 4 + px;
                        const unsigned ci = (indices >> (p * 2)) & 3u;
                        const std::size_t dst_off =
                            (static_cast<std::size_t>(y) * static_cast<std::size_t>(width) +
                             static_cast<std::size_t>(x)) * 4u;
                        out[dst_off + 0] = static_cast<unsigned char>(c[ci][0]);
                        out[dst_off + 1] = static_cast<unsigned char>(c[ci][1]);
                        out[dst_off + 2] = static_cast<unsigned char>(c[ci][2]);
                        out[dst_off + 3] = alpha_lut[p];
                    }
                }
            }
        }
        tessella::engine::report::RecordSwDecode(
            tessella::engine::report::SwDecodeFormat::kS3tc);
        return out;
    }
    return {};
}

// Runs after every link and costs one status query when it succeeded. When the
// driver refused it and the attached shaders declare one uniform at different
// precisions, declares it at the highest of them the fragment stage supports and
// links again. Either way the shaders end with the guest's source, and a program
// that still does not link ends with the guest's own link, so nothing changes
// outside this bug.
void MatchUniformPrecision(unsigned int program, void (*link)(unsigned int)) {
    static const auto get_program =
        Gl<void (*)(unsigned int, unsigned int, int*)>("glGetProgramiv");
    static const auto get_shader = Gl<void (*)(unsigned int, unsigned int, int*)>("glGetShaderiv");
    static const auto get_attached =
        Gl<void (*)(unsigned int, int, int*, unsigned int*)>("glGetAttachedShaders");
    static const auto get_source =
        Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderSource");
    static const auto set_source =
        Gl<void (*)(unsigned int, int, const char* const*, const int*)>("glShaderSource");
    static const auto compile = Gl<void (*)(unsigned int)>("glCompileShader");
    if (get_program == nullptr || get_shader == nullptr || get_attached == nullptr ||
        get_source == nullptr || set_source == nullptr || compile == nullptr) {
        return;
    }
    // Stays 1 when the query writes nothing: no current context, or a name that
    // is not a program, which raises the same error the link already raised.
    int linked = 1;
    get_program(program, 0x8b82 /* GL_LINK_STATUS */, &linked);
    if (linked != 0) {
        return;
    }

    struct Stage {
        unsigned int shader = 0;
        bool fragment = false;
        std::string source;
        std::vector<UniformDecl> uniforms;
    };
    unsigned int shaders[8] = {};
    int attached = 0;
    get_attached(program, 8, &attached, shaders);
    std::vector<Stage> stages;
    for (int i = 0; i < std::min(attached, 8); ++i) {
        Stage stage;
        stage.shader = shaders[i];
        int compiled = 0;
        int type = 0;
        int length = 0;
        get_shader(stage.shader, 0x8b81 /* GL_COMPILE_STATUS */, &compiled);
        get_shader(stage.shader, 0x8b4f /* GL_SHADER_TYPE */, &type);
        get_shader(stage.shader, 0x8b88 /* GL_SHADER_SOURCE_LENGTH */, &length);
        if (compiled == 0 || length <= 1) {
            return;  // the link failed for another reason, or there is no source to read
        }
        stage.source.resize(static_cast<std::size_t>(length));  // the length counts the terminator
        int written = 0;
        get_source(stage.shader, length, &written, stage.source.data());
        stage.source.resize(static_cast<std::size_t>(std::clamp(written, 0, length - 1)));
        stage.fragment = type == 0x8b30 /* GL_FRAGMENT_SHADER */;
        stage.uniforms = ScanUniforms(stage.source);
        stages.push_back(std::move(stage));
    }

    struct Usage {
        int stages = 0;
        int low = 3;
        int high = 1;
        bool fragment = false;
        bool ambiguous = false;
        std::size_t last_stage = 0;
    };
    std::unordered_map<std::string, Usage> usage;
    for (std::size_t s = 0; s < stages.size(); ++s) {
        for (const UniformDecl& decl : stages[s].uniforms) {
            Usage& use = usage[decl.name];
            if (use.stages > 0 && use.last_stage == s) {
                // Declared twice in one shader: preprocessor branches, and which
                // one the compiler took is not something this can tell.
                use.ambiguous = true;
                continue;
            }
            use.last_stage = s;
            ++use.stages;
            use.low = std::min(use.low, decl.rank);
            use.high = std::max(use.high, decl.rank);
            use.fragment = use.fragment || stages[s].fragment;
        }
    }
    std::unordered_map<std::string, int> wanted;
    for (const auto& [name, use] : usage) {
        if (use.stages > 1 && !use.ambiguous && use.low != use.high) {
            wanted[name] = use.fragment ? std::min(use.high, FragmentHighestRank()) : use.high;
        }
    }
    if (wanted.empty()) {
        return;
    }

    const auto recompile = [](const Stage& stage, const std::string& text) {
        const char* data = text.c_str();
        const int size = static_cast<int>(text.size());
        set_source(stage.shader, 1, &data, &size);
        compile(stage.shader);
        int compiled = 0;
        get_shader(stage.shader, 0x8b81 /* GL_COMPILE_STATUS */, &compiled);
        return compiled != 0;
    };
    std::vector<const Stage*> changed;
    bool compiled = true;
    for (const Stage& stage : stages) {
        const std::string text = MatchPrecision(stage.source, stage.uniforms, wanted);
        if (text != stage.source) {
            changed.push_back(&stage);
            if (!recompile(stage, text)) {
                compiled = false;
                break;
            }
        }
    }
    if (compiled) {
        link(program);
        get_program(program, 0x8b82 /* GL_LINK_STATUS */, &linked);
    }
    // A shader can be attached to other programs too, so it gets back the source
    // the guest gave it. A program already linked keeps its executable when its
    // shaders are recompiled (GLES 2.0.25 section 2.10.3).
    for (const Stage* stage : changed) {
        recompile(*stage, stage->source);
    }
    if (linked != 0) {
        // An archive builds the same material many times over: once per uniform.
        for (const auto& [name, rank] : wanted) {
            if (LogAllowed(("gles-precision:" + name).c_str(), 1)) {
                TESSELLA_LOG_INFO("Tessella",
                                "gles: uniform %s is %s in one stage and %s in the other; "
                                "declaring it %s in both so program %u links",
                                name.c_str(), PrecisionName(usage[name].low),
                                PrecisionName(usage[name].high), PrecisionName(rank), program);
            }
        }
        return;
    }
    // Still refused: the program gets the outcome of the guest's own link back.
    if (compiled) {
        link(program);
    }
    if (LogAllowed("gles-precision-unlinked", 8)) {
        TESSELLA_LOG_WARN("Tessella",
                        "gles: matching uniform precision did not let program %u link; left "
                        "as the guest built it", program);
    }
}

namespace {

std::size_t FindAfterVersionDirective(const std::string& source) {
    std::size_t pos = 0;
    while (pos < source.size()) {
        const std::size_t line_start = pos;
        std::size_t line_end = source.find('\n', pos);
        if (line_end == std::string::npos) {
            line_end = source.size();
        } else {
            ++line_end;
        }
        std::size_t p = line_start;
        while (p < line_end && (source[p] == ' ' || source[p] == '\t' || source[p] == '\r')) {
            ++p;
        }
        if (p == line_end || source[p] == '\n' ||
            (p + 1 < line_end && source[p] == '/' && source[p + 1] == '/')) {
            pos = line_end;
            continue;
        }
        if (source.compare(p, 8, "#version") == 0) {
            return line_end;
        }
        return line_start;
    }
    return 0;
}

std::size_t FindAfterPreprocessorDirectives(const std::string& source) {
    std::size_t pos = FindAfterVersionDirective(source);
    while (pos < source.size()) {
        const std::size_t line_start = pos;
        std::size_t line_end = source.find('\n', pos);
        if (line_end == std::string::npos) {
            line_end = source.size();
        } else {
            ++line_end;
        }
        std::size_t p = line_start;
        while (p < line_end && (source[p] == ' ' || source[p] == '\t' || source[p] == '\r')) {
            ++p;
        }
        if (p == line_end || source[p] == '\n' ||
            (p + 1 < line_end && source[p] == '/' && source[p + 1] == '/') ||
            source.compare(p, 10, "#extension") == 0 ||
            source.compare(p, 9, "precision") == 0) {
            pos = line_end;
            continue;
        }
        return line_start;
    }
    return pos;
}

std::string ReplaceStandaloneIdentifier(const std::string& source, std::string_view from,
                                        std::string_view to, bool* replaced) {
    std::string out;
    out.reserve(source.size() + 64);
    std::size_t pos = 0;
    bool hit = false;
    while (pos < source.size()) {
        const std::size_t found = source.find(from, pos);
        if (found == std::string::npos) {
            out.append(source, pos, source.size() - pos);
            break;
        }
        const bool left_ok = found == 0 || !IdentifierChar(source[found - 1]);
        const std::size_t after = found + from.size();
        const bool right_ok = after >= source.size() || !IdentifierChar(source[after]);
        out.append(source, pos, found - pos);
        if (left_ok && right_ok) {
            out.append(to);
            hit = true;
        } else {
            out.append(from);
        }
        pos = after;
    }
    if (replaced != nullptr) {
        *replaced = hit;
    }
    return out;
}

}  // namespace

bool FixFragDepthShader(unsigned int shader, void (*compile)(unsigned int)) {
    static const auto get_shader = Gl<void (*)(unsigned int, unsigned int, int*)>("glGetShaderiv");
    static const auto get_log =
        Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
    static const auto get_source =
        Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderSource");
    static const auto set_source =
        Gl<void (*)(unsigned int, int, const char* const*, const int*)>("glShaderSource");
    static const auto get_string = Gl<const unsigned char* (*)(unsigned int)>("glGetString");
    if (compile == nullptr || get_shader == nullptr || get_log == nullptr ||
        get_source == nullptr || set_source == nullptr) {
        return false;
    }
    int status = 1;
    get_shader(shader, 0x8b81 /* GL_COMPILE_STATUS */, &status);
    if (status != 0) {
        return false;
    }
    int type = 0;
    get_shader(shader, 0x8b4f /* GL_SHADER_TYPE */, &type);
    if (type != 0x8b30 /* GL_FRAGMENT_SHADER */) {
        return false;
    }
    char log[1024] = {};
    int log_written = 0;
    get_log(shader, static_cast<int>(sizeof(log)), &log_written, log);
    if (std::string_view(log, static_cast<std::size_t>(std::max(0, log_written)))
            .find("gl_FragDepth") == std::string_view::npos) {
        return false;
    }
    int src_len = 0;
    get_shader(shader, 0x8b88 /* GL_SHADER_SOURCE_LENGTH */, &src_len);
    if (src_len <= 1) {
        return false;
    }
    std::string original(static_cast<std::size_t>(src_len), '\0');
    int src_written = 0;
    get_source(shader, src_len, &src_written, original.data());
    original.resize(static_cast<std::size_t>(std::clamp(src_written, 0, src_len - 1)));
    if (original.find("#version 300") != std::string::npos ||
        original.find("#version 310") != std::string::npos ||
        original.find("#version 320") != std::string::npos) {
        return false;
    }
    bool replaced = false;
    const std::string ext_body =
        ReplaceStandaloneIdentifier(original, "gl_FragDepth", "gl_FragDepthEXT", &replaced);
    if (!replaced) {
        return false;
    }
    const auto try_compile = [&](const std::string& candidate) -> bool {
        const char* ptr = candidate.c_str();
        const int len = static_cast<int>(candidate.size());
        set_source(shader, 1, &ptr, &len);
        compile(shader);
        int ok = 0;
        get_shader(shader, 0x8b81 /* GL_COMPILE_STATUS */, &ok);
        return ok != 0;
    };
    const char* ext_str = get_string != nullptr
                              ? reinterpret_cast<const char*>(get_string(0x1f03 /* GL_EXTENSIONS */))
                              : nullptr;
    if (HasGlExtensionToken(ext_str, "GL_EXT_frag_depth")) {
        std::string with_ext = ext_body;
        if (with_ext.find("GL_EXT_frag_depth") == std::string::npos) {
            const std::size_t at = FindAfterVersionDirective(with_ext);
            with_ext.insert(at, "#extension GL_EXT_frag_depth : enable\n");
        }
        if (try_compile(with_ext)) {
            if (LogAllowed("gles-fragdepth-ext", 4)) {
                TESSELLA_LOG_INFO("Tessella",
                                  "gles: shader %u compiled after GL_EXT_frag_depth compat rewrite",
                                  shader);
            }
            return true;
        }
    }
    std::string fallback = original;
    const std::size_t insert_at = FindAfterPreprocessorDirectives(fallback);
    fallback.insert(insert_at,
                    "float _tessella_frag_depth;\n#define gl_FragDepth _tessella_frag_depth\n");
    if (try_compile(fallback)) {
        if (LogAllowed("gles-fragdepth-fallback", 4)) {
            TESSELLA_LOG_INFO("Tessella",
                              "gles: shader %u compiled after gl_FragDepth local fallback rewrite (len=%zu)",
                              shader, original.size());
        }
        return true;
    }
    const char* ptr = original.c_str();
    const int len = static_cast<int>(original.size());
    set_source(shader, 1, &ptr, &len);
    compile(shader);
    return false;
}

HostGpuQuirks DetectHostGpuQuirks(const char* vendor, const char* renderer,
                                  const char* raw_extensions) {
    HostGpuQuirks quirks;
    if (vendor != nullptr) {
        quirks.vendor = vendor;
    }
    if (renderer != nullptr) {
        quirks.renderer = renderer;
    }
    quirks.is_arm_mali = ContainsAsciiCaseInsensitive(quirks.renderer, "mali") ||
                         ContainsAsciiCaseInsensitive(quirks.vendor, "arm");
    quirks.is_adreno = ContainsAsciiCaseInsensitive(quirks.renderer, "adreno") ||
                       ContainsAsciiCaseInsensitive(quirks.vendor, "qualcomm");
    quirks.native_atc = HasGlExtensionToken(raw_extensions, "GL_AMD_compressed_ATC_texture");
    quirks.emulate_atc = !quirks.native_atc;
    quirks.mali_quirks = quirks.is_arm_mali;
    return quirks;
}

const HostGpuQuirks& CurrentHostGpuQuirks() {
    static std::mutex mutex;
    static HostGpuQuirks cached;
    static bool initialized = false;
    {
        const std::lock_guard lock(mutex);
        if (initialized) {
            return cached;
        }
    }
    const int version = CurrentContextVersion();
    const bool legacy = version == 1;
    const auto get_string =
        legacy ? Gl1<const unsigned char* (*)(unsigned int)>("glGetString")
               : Gl<const unsigned char* (*)(unsigned int)>("glGetString");
    if (get_string == nullptr) {
        static const HostGpuQuirks fallback{};
        return fallback;
    }
    const char* vendor = reinterpret_cast<const char*>(get_string(0x1f00 /* GL_VENDOR */));
    const char* renderer = reinterpret_cast<const char*>(get_string(0x1f01 /* GL_RENDERER */));
    if (vendor == nullptr && renderer == nullptr) {
        // No current EGL context yet: return safe defaults without caching.
        static const HostGpuQuirks uninitialized{};
        return uninitialized;
    }
    std::string raw_ext_joined;
    const auto driver_exts = DriverExtensions();
    for (const std::string& e : driver_exts) {
        if (!raw_ext_joined.empty()) {
            raw_ext_joined += ' ';
        }
        raw_ext_joined += e;
    }
    HostGpuQuirks detected = DetectHostGpuQuirks(vendor, renderer, raw_ext_joined.c_str());
    const std::lock_guard lock(mutex);
    if (!initialized) {
        cached = std::move(detected);
        initialized = true;
        TESSELLA_LOG_INFO(
            "Tessella",
            "gles: host_gpu vendor='%s' renderer='%s' mali_quirks=%s sw_atc=%s native_atc=%s",
            cached.vendor.c_str(), cached.renderer.c_str(),
            cached.mali_quirks ? "true" : "false",
            cached.emulate_atc ? "true" : "false",
            cached.native_atc ? "true" : "false");
    }
    return cached;
}

// Tessella: the OpenGL ES 3.0 entry points that had no handler. GL_VERSION
// says 3.0, and eglGetProcAddress answered null for these: Skia (Flutter's
// renderer) validates its whole function table and refused the context over
// glDrawElementsInstanced, glCopyBufferSubData and glSamplerParameteriv, so a
// Flutter application never drew a frame. Everything here is a plain
// forward with the guest's pointers checked, except where a comment says
// otherwise. glDrawElementsInstanced and glGetInteger64v live next to their
// siblings in RegisterGlesFunctions, because they share its state.
void RegisterGles3Completion(HleRegistry& registry, const std::shared_ptr<GlesState>& state) {
    // A getter that writes `count` values of type T through the last argument.
    // `count` is a window: the arena commits whole pages, so a value the driver
    // does not write costs nothing.
    const auto getter3 = [&registry](const char* name, std::size_t bytes) {
        using Function = void (*)(unsigned int, unsigned int, void*);
        const Function function = Gl<Function>(name);
        registry.Add(name, [name, function, bytes](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            void* out = call.Mapped(call.Arg(2), bytes);
            if (out == nullptr) {
                RejectBuffer(name, call.Arg(2), bytes);
                return;
            }
            function(call.Arg(0), call.Arg(1), out);
        });
    };
    // glSamplerParameter{iv,fv}, glGetSamplerParameter{iv,fv}: four values for
    // GL_TEXTURE_BORDER_COLOR, one for everything else.
    getter3("glGetSamplerParameteriv", 4 * sizeof(int));
    getter3("glGetSamplerParameterfv", 4 * sizeof(float));
    getter3("glGetQueryiv", sizeof(int));
    getter3("glGetQueryObjectuiv", sizeof(unsigned int));
    getter3("glGetBufferParameteri64v", sizeof(std::int64_t));
    getter3("glGetVertexAttribIiv", 4 * sizeof(int));
    getter3("glGetVertexAttribIuiv", 4 * sizeof(unsigned int));
    getter3("glGetUniformuiv", 16 * sizeof(unsigned int));
    getter3("glGetIntegeri_v", sizeof(int));
    getter3("glGetInteger64i_v", sizeof(std::int64_t));
    getter3("glGetBooleani_v", sizeof(unsigned char));
    const auto sampler_setter = [&registry, state](const char* name, bool floats) {
        using Function = void (*)(unsigned int, unsigned int, const void*);
        const Function function = Gl<Function>(name);
        registry.Add(name, [name, function, floats, state](HleCall& call) {
            static const auto set = Gl<AnisotropySetter>("glSamplerParameterf");
            if (function == nullptr) {
                return;
            }
            const unsigned pname = call.Arg(1);
            const std::size_t length = (pname == 0x1004 ? 4 : 1) * 4;  // GL_TEXTURE_BORDER_COLOR
            const Buffer values = GuestBuffer(call, call.Arg(2), length);
            if (values.bytes == nullptr || !CheckBuffer(name, call.Arg(2), values, length)) {
                return;
            }
            function(call.Arg(0), pname, values.bytes);
            int first = 0;
            if (floats) {
                float value = 0.0f;
                std::memcpy(&value, values.bytes, sizeof(value));
                first = static_cast<int>(value);
            } else {
                std::memcpy(&first, values.bytes, sizeof(first));
            }
            ForceAnisotropy(state->pending_error, call.Arg(0), pname, first, set);
        });
    };
    sampler_setter("glSamplerParameteriv", false);
    sampler_setter("glSamplerParameterfv", true);

    // Unsigned and non-square uniform arrays, the ES 3.0 additions to the
    // uniform_vector family in RegisterGlesFunctions.
    const auto uniform_array = [&registry](const char* name, std::size_t elements,
                                           bool matrix) {
        using Vector = void (*)(int, int, const void*);
        using Matrix = void (*)(int, int, unsigned char, const void*);
        void* const raw = Gl<void*>(name);
        registry.Add(name, [name, raw, elements, matrix](HleCall& call) {
            if (raw == nullptr) {
                return;
            }
            const int count = static_cast<int>(call.Arg(1));
            if (count < 0 || count > 65536) {
                return;
            }
            const std::size_t length = static_cast<std::size_t>(count) * elements * 4;
            const std::size_t argument = matrix ? 3 : 2;
            const Buffer values = GuestBuffer(call, call.Arg(argument), length);
            if (!CheckBuffer(name, call.Arg(argument), values, length)) {
                return;
            }
            if (matrix) {
                reinterpret_cast<Matrix>(raw)(static_cast<int>(call.Arg(0)), count,
                                              static_cast<unsigned char>(call.Arg(2)), values.bytes);
            } else {
                reinterpret_cast<Vector>(raw)(static_cast<int>(call.Arg(0)), count, values.bytes);
            }
        });
    };
    uniform_array("glUniform1uiv", 1, false);
    uniform_array("glUniform2uiv", 2, false);
    uniform_array("glUniform3uiv", 3, false);
    uniform_array("glUniform4uiv", 4, false);
    uniform_array("glUniformMatrix2x3fv", 6, true);
    uniform_array("glUniformMatrix3x2fv", 6, true);
    uniform_array("glUniformMatrix2x4fv", 8, true);
    uniform_array("glUniformMatrix4x2fv", 8, true);
    uniform_array("glUniformMatrix3x4fv", 12, true);
    uniform_array("glUniformMatrix4x3fv", 12, true);

    const auto attribute4 = [&registry](const char* name) {
        using Function = void (*)(unsigned int, const void*);
        const Function function = Gl<Function>(name);
        registry.Add(name, [name, function](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            const Buffer values = GuestBuffer(call, call.Arg(1), 16);
            if (values.bytes == nullptr || !CheckBuffer(name, call.Arg(1), values, 16)) {
                return;
            }
            function(call.Arg(0), values.bytes);
        });
    };
    attribute4("glVertexAttribI4iv");
    attribute4("glVertexAttribI4uiv");

    registry.Add("glGetFragDataLocation", [](HleCall& call) {
        static const auto function =
            Gl<int (*)(unsigned int, const char*)>("glGetFragDataLocation");
        std::string name;
        if (function == nullptr || !call.ReadCString(call.Arg(1), name, 1024)) {
            call.Return(0xffffffffu);
            return;
        }
        call.Return(static_cast<std::uint32_t>(function(call.Arg(0), name.c_str())));
    });

    // Uniform blocks. GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES writes one index
    // per active uniform of the block, so the window is sized from that count.
    registry.Add("glGetActiveUniformBlockiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int*)>(
                "glGetActiveUniformBlockiv");
        if (function == nullptr || MissingObject(call, call.Arg(0), "glGetActiveUniformBlockiv")) {
            return;
        }
        std::size_t count = 1;
        if (call.Arg(2) == 0x8a43) {  // GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES
            int active = 0;
            function(call.Arg(0), call.Arg(1), 0x8a42, &active);  // ..._ACTIVE_UNIFORMS
            count = active > 0 ? static_cast<std::size_t>(active) : 1;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(3), count * sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetActiveUniformBlockiv", call.Arg(3), count * sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), out);
    });
    registry.Add("glGetActiveUniformBlockName", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, char*)>(
                "glGetActiveUniformBlockName");
        const int size = static_cast<int>(call.Arg(2));
        if (function == nullptr || size < 0) {
            return;
        }
        int* length =
            call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int))) : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(4), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            !CheckBuffer("glGetActiveUniformBlockName", call.Arg(4), name,
                         static_cast<std::size_t>(size))) {
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetActiveUniformBlockName")) {
            if (length != nullptr) *length = 0;
            if (name.bytes != nullptr && size > 0) static_cast<char*>(name.bytes)[0] = '\0';
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, static_cast<char*>(name.bytes));
    });
    registry.Add("glGetActiveUniformsiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const unsigned int*, unsigned int, int*)>(
                "glGetActiveUniformsiv");
        const int count = static_cast<int>(call.Arg(1));
        if (function == nullptr || count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * 4;
        const Buffer indices = GuestBuffer(call, call.Arg(2), length);
        const Buffer out = GuestBuffer(call, call.Arg(4), length);
        if (!CheckBuffer("glGetActiveUniformsiv", call.Arg(2), indices, length) ||
            !CheckBuffer("glGetActiveUniformsiv", call.Arg(4), out, length) ||
            MissingObject(call, call.Arg(0), "glGetActiveUniformsiv")) {
            return;
        }
        function(call.Arg(0), count, static_cast<const unsigned int*>(indices.bytes), call.Arg(3),
                 static_cast<int*>(out.bytes));
    });
    // The names are an array of guest pointers: each string is read on its own.
    registry.Add("glGetUniformIndices", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const char* const*, unsigned int*)>(
                "glGetUniformIndices");
        const int count = static_cast<int>(call.Arg(1));
        if (function == nullptr || count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * 4;
        const Buffer pointers = GuestBuffer(call, call.Arg(2), length);
        const Buffer out = GuestBuffer(call, call.Arg(3), length);
        if (!CheckBuffer("glGetUniformIndices", call.Arg(2), pointers, length) ||
            !CheckBuffer("glGetUniformIndices", call.Arg(3), out, length) ||
            pointers.bytes == nullptr || out.bytes == nullptr) {
            return;
        }
        std::vector<std::string> names(static_cast<std::size_t>(count));
        std::vector<const char*> raw(static_cast<std::size_t>(count));
        for (int i = 0; i < count; ++i) {
            std::uint32_t address = 0;
            std::memcpy(&address, static_cast<const std::byte*>(pointers.bytes) + i * 4, 4);
            if (!call.ReadCString(address, names[static_cast<std::size_t>(i)], 1024)) {
                names[static_cast<std::size_t>(i)].clear();
            }
            raw[static_cast<std::size_t>(i)] = names[static_cast<std::size_t>(i)].c_str();
        }
        function(call.Arg(0), count, raw.data(), static_cast<unsigned int*>(out.bytes));
    });

    // A GPU-side copy can write into an element buffer, whose largest index the
    // container keeps from the guest's uploads to bound client-array draws. The
    // copy's contents are not seen here, so that buffer loses its record and its
    // draws go unbounded, as for any buffer the container knows nothing about.
    registry.Add("glCopyBufferSubData", [state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, std::intptr_t, std::intptr_t, std::intptr_t)>(
                "glCopyBufferSubData");
        if (function == nullptr) {
            return;
        }
        {
            const std::lock_guard lock(state->mutex);
            state->index_max.erase(TrackedBinding(*state, call.Arg(1)));
        }
        function(call.Arg(0), call.Arg(1),
                 static_cast<std::intptr_t>(static_cast<std::int32_t>(call.Arg(2))),
                 static_cast<std::intptr_t>(static_cast<std::int32_t>(call.Arg(3))),
                 static_cast<std::intptr_t>(static_cast<std::int32_t>(call.Arg(4))));
    });
    // The pointer of a mapped range is the staging cell glMapBufferRange gave
    // the guest, not the driver's.
    registry.Add("glGetBufferPointerv", [state](HleCall& call) {
        auto* out = reinterpret_cast<std::uint32_t*>(call.Mapped(call.Arg(2), sizeof(std::uint32_t)));
        if (out == nullptr) {
            RejectBuffer("glGetBufferPointerv", call.Arg(2), sizeof(std::uint32_t));
            return;
        }
        *out = 0;
        if (call.Arg(1) != 0x88bd) {  // GL_BUFFER_MAP_POINTER
            return;
        }
        const std::lock_guard lock(state->mutex);
        GlesState::Mapping mapping;
        unsigned int owner = 0;
        if (FindMapping(*state, call.Arg(0), &mapping, &owner)) {
            *out = mapping.cell;
        }
    });
}

void RegisterGlesFunctions(HleRegistry& registry) {
    auto state = std::make_shared<GlesState>();

    // The mechanical entry points first. HleRegistry::Add replaces an existing
    // name, so the hand-written handlers below -- the ones whose pointers, 64-bit
    // values or return buffers need marshalling -- always win.
    RegisterGlesGeneratedFunctions(registry);
    // Tessella: the generated sampler setters, with the forced anisotropy.
    registry.Add("glSamplerParameteri", [state](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, unsigned int, int)>("glSamplerParameteri");
        static const auto set = Gl<AnisotropySetter>("glSamplerParameterf");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        ForceAnisotropy(state->pending_error, call.Arg(0), call.Arg(1),
                        static_cast<int>(call.Arg(2)), set);
    });
    registry.Add("glSamplerParameterf", [state](HleCall& call) {
        static const auto function = Gl<AnisotropySetter>("glSamplerParameterf");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        ForceAnisotropy(state->pending_error, call.Arg(0), call.Arg(1),
                        static_cast<int>(FloatArg(call, 2)), function);
    });
    RegisterGles3Completion(registry, state);

    // ---- strings and errors ------------------------------------------------

    registry.Add("glGetString", [&registry, state](HleCall& call) {
        // The query has to come from the library that matches the current
        // context: on a GLES 1.x context the ES2 wrapper answers for a
        // different API surface, or not at all.
        static const auto es2 = Gl<const unsigned char* (*)(unsigned int)>("glGetString");
        static const auto es1 = Gl1<const unsigned char* (*)(unsigned int)>("glGetString");
        const int context_version = CurrentContextVersion();
        const auto function = (context_version == 1 && es1 != nullptr) ? es1 : es2;
        if (function == nullptr) {
            call.Return(0);
            return;
        }
        const unsigned int name = call.Arg(0);
        const unsigned char* text = function(name);
        // GL_EXTENSIONS is answered from the container's own list below, so a
        // driver that has no single extension string (any ES 3.0 context) still
        // gives the guest an answer instead of "no extensions at all".
        if (text == nullptr && name != 0x1f03) {
            call.Return(0);
            return;
        }
        std::string value(text != nullptr ? reinterpret_cast<const char*>(text) : "");
        // The version string tells loaders what to resolve; the extension list
        // is answered from the advertised set (see below), which is the same set
        // glGetStringi enumerates and GL_NUM_EXTENSIONS counts.
        if (name == 0x1f02) {  // GL_VERSION
            // Loaders parse this string to decide which entry points to fetch,
            // so it has to describe the surface this container serves and match
            // GL_MAJOR_VERSION, GL_MINOR_VERSION and the shading language string
            // exactly. The ES 2.0 context path also answers 3.0: engines built
            // against an ES 3 driver call the 3.0 surface unconditionally
            // (Minecraft's screenshot path does exactly that with glReadBuffer),
            // and telling them 2.0 leaves those pointers null.
            //
            // A GLES 1.x context is the exception: it has no shader path, and an
            // engine told it has one takes the ES2 route and dereferences what
            // the context never provided.
            value = context_version == 1 ? "OpenGL ES-CM 1.1 (Tessella)"
                                         : "OpenGL ES 3.0 (Tessella)";
        } else if (name == 0x8b8c) {  // GL_SHADING_LANGUAGE_VERSION
            // Not a valid query on a GLES 1.x context: the driver answers
            // with an error and a null pointer, and the guest has to see the
            // same answer instead of a version it cannot use.
            if (context_version == 1) {
                call.Return(0);
                return;
            }
            // Must agree with GL_VERSION above, or an engine that reads both
            // concludes the shading language cannot express the API it was told
            // about and falls back to a path the container does not serve.
            value = "OpenGL ES GLSL ES 3.00";
        } else if (name == 0x1f03) {  // GL_EXTENSIONS
            // The same list glGetStringi enumerates and GL_NUM_EXTENSIONS
            // counts, so every query path agrees whatever the driver answers.
            // Keep a trailing space after the final token (matching real
            // Android GLES drivers): legacy engines such as Irrlicht/Glitch
            // (`CCommonGLDriverBase::initExtensions`) only commit a token when
            // they see `' '`, and otherwise silently drop the last extension
            // (e.g. `GL_AMD_compressed_ATC_texture` appended for SW ATC).
            value.clear();
            for (const std::string& have : AdvertisedExtensions()) {
                value += have;
                value += ' ';
            }
        }
        const std::lock_guard lock(state->mutex);
        const std::uint32_t cell = StringCellAddress(registry, state->strings[name], value);
        call.Return(cell);
    });
    registry.Add("glGetStringi", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<const unsigned char* (*)(unsigned int, unsigned int)>("glGetStringi");
        if (function == nullptr) {
            call.Return(0);
            return;
        }
        const unsigned int name = call.Arg(0);
        const unsigned int index = call.Arg(1);
        std::string value;
        if (name == 0x1f03) {  // GL_EXTENSIONS
            // The enumerated list is the same filtered list the single-string
            // query answers with and that GL_NUM_EXTENSIONS counts. Handing the
            // guest the driver's own list would advertise entry points and
            // formats this container does not serve.
            const std::vector<std::string> advertised = AdvertisedExtensions();
            if (index >= advertised.size()) {
                call.Return(0);
                return;
            }
            value = advertised[index];
        } else {
            const unsigned char* text = function(name, index);
            if (text == nullptr) {
                call.Return(0);
                return;
            }
            value = reinterpret_cast<const char*>(text);
        }
        const unsigned long long key = (static_cast<unsigned long long>(name) << 32) | index;
        const std::lock_guard lock(state->mutex);
        const std::uint32_t cell =
            StringCellAddress(registry, state->indexed_strings[key], value);
        call.Return(cell);
    });
    registry.Add("glGetError", [state](HleCall& call) {
        static const auto es1 = Gl1<unsigned int (*)(void)>("glGetError");
        static const auto es2 = Gl<unsigned int (*)(void)>("glGetError");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            call.Return(0u);
            return;
        }
        // The container's own probes take their errors aside instead of dropping
        // them, so the driver may hold nothing while the guest is still owed one.
        // GL keeps the first error, so the older of the two is the answer.
        const unsigned int fresh = function();
        if (fresh != 0) {
            unsigned int expected = 0;
            state->pending_error.value.compare_exchange_strong(expected, fresh);
        }
        const unsigned int reported = state->pending_error.value.exchange(0);
        if (reported != 0) {
            tessella::engine::report::RecordGlesError();
        }
        call.Return(reported);
    });
    // The answers glGetIntegerv gives in place of the driver's, shared with
    // glGetInteger64v so that both widths agree. False for a name the driver
    // answers itself.
    const auto guest_integer = [state](unsigned pname, int* out) -> bool {
        static const auto es1 = Gl1<void (*)(unsigned int, int*)>("glGetIntegerv");
        static const auto es2 = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
        // These three answer for the surface the container serves, the way a
        // driver does, and not for the host context the driver happens to run.
        // They have to agree with GL_VERSION and GL_SHADING_LANGUAGE_VERSION
        // above: an engine reads all of them into the caps it validates itself
        // against, and a mismatch sends Unity 5.3 down a path its context does
        // not support (it printed "GPU not supported" and exited on the reverse
        // mismatch).
        const int context_version = CurrentContextVersion();
        const auto function = GlForVersion(context_version, es1, es2);
        switch (pname) {
            case 0x8ca6:  // GL_FRAMEBUFFER_BINDING
                // The container may serve the window from an offscreen frame.
                // The guest bound zero and has to keep hearing zero, or the
                // next engine that asks will treat the window as a foreign
                // target and stop drawing to it.
                if (function != nullptr) {
                    function(pname, out);
                }
                if (image::IsInternalFramebuffer(static_cast<unsigned>(*out))) {
                    *out = 0;
                }
                return true;
            case 0x0d33: {  // GL_MAX_TEXTURE_SIZE
                // The guest sizes its pages from this answer, and every ETC1/S3TC page
                // is decoded here on the CPU: a limit above the decoder's own
                // would let an engine pick a page that is then refused. Advertise
                // the one value both halves can honour.
                if (function != nullptr) {
                    function(pname, out);
                }
                const int limit = Etc1MaxDimension();
                if (*out > limit) {
                    *out = limit;
                }
                return true;
            }
            case 0x821b:  // GL_MAJOR_VERSION
                *out = context_version == 1 ? 1 : 3;
                return true;
            case 0x821c:  // GL_MINOR_VERSION
                *out = 0;
                return true;
            case 0x821d:  // GL_NUM_EXTENSIONS
                // The count has to match what glGetStringi enumerates and what
                // the single-string query returns, or an engine that probes the
                // enumerated path sees no extensions at all.
                *out = static_cast<int>(AdvertisedExtensions().size());
                return true;
            case 0x86a2: {  // GL_NUM_COMPRESSED_TEXTURE_FORMATS
                // Same reason as the list below: the count has to include the
                // ETC1 entry this container adds when the driver omits it, and
                // it must be the same number the list can actually hold.
                *out = AdvertisedCompressedFormatCount(state->pending_error);
                return true;
            }
            case 0x86a3: {  // GL_COMPRESSED_TEXTURE_FORMATS
                if (out == nullptr) {
                    return true;
                }
                // The same vector the count above was derived from, so the guest
                // that sizes its buffer from the count always finds exactly that
                // many entries here, ETC1 included.
                const std::vector<int> formats = AdvertisedCompressedFormats(state->pending_error);
                for (std::size_t i = 0; i < formats.size(); ++i) {
                    out[i] = formats[i];
                }
                return true;
            }
            default:
                return false;
        }
    };
    registry.Add("glGetIntegerv", [state, guest_integer](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, int*)>("glGetIntegerv");
        static const auto es2 = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const std::size_t length = ValueCountQuery(state->pending_error, call.Arg(0)) * sizeof(int);
        int* out = length != 0
                       ? reinterpret_cast<int*>(call.Mapped(call.Arg(1), length))
                       : nullptr;
        if (length != 0 && out == nullptr) {
            RejectBuffer("glGetIntegerv", call.Arg(1), length);
            return;
        }
        if (!guest_integer(call.Arg(0), out)) {
            function(call.Arg(0), out);
        }
    });
    // The 64-bit twin answers the container's names through the same table as
    // glGetIntegerv, and only the rest from the driver.
    registry.Add("glGetInteger64v", [state, guest_integer](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, std::int64_t*)>("glGetInteger64v");
        if (function == nullptr) {
            return;
        }
        const std::size_t count = ValueCountQuery(state->pending_error, call.Arg(0));
        auto* out = count != 0 ? reinterpret_cast<std::int64_t*>(
                                     call.Mapped(call.Arg(1), count * sizeof(std::int64_t)))
                               : nullptr;
        if (count != 0 && out == nullptr) {
            RejectBuffer("glGetInteger64v", call.Arg(1), count * sizeof(std::int64_t));
            return;
        }
        std::vector<int> narrow(count != 0 ? count : 1, 0);
        if (guest_integer(call.Arg(0), narrow.data())) {
            for (std::size_t i = 0; i < count; ++i) {
                out[i] = narrow[i];
            }
            return;
        }
        function(call.Arg(0), out);
    });
    registry.Add("glGetFloatv", [state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, float*)>("glGetFloatv");
        static const auto es2 = Gl<void (*)(unsigned int, float*)>("glGetFloatv");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const std::size_t length = ValueCountQuery(state->pending_error, call.Arg(0)) * sizeof(float);
        float* out = length != 0
                         ? reinterpret_cast<float*>(call.Mapped(call.Arg(1), length))
                         : nullptr;
        if (length != 0 && out == nullptr) {
            RejectBuffer("glGetFloatv", call.Arg(1), length);
            return;
        }
        function(call.Arg(0), out);
    });
    registry.Add("glGetBooleanv", [state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, unsigned char*)>("glGetBooleanv");
        static const auto es2 = Gl<void (*)(unsigned int, unsigned char*)>("glGetBooleanv");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const std::size_t length = ValueCountQuery(state->pending_error, call.Arg(0));
        unsigned char* out =
            length != 0
                ? reinterpret_cast<unsigned char*>(call.Mapped(call.Arg(1), length))
                : nullptr;
        if (length != 0 && out == nullptr) {
            RejectBuffer("glGetBooleanv", call.Arg(1), length);
            return;
        }
        function(call.Arg(0), out);
    });
    registry.Add("glGetShaderPrecisionFormat", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*, int*)>("glGetShaderPrecisionFormat");
        if (function == nullptr) {
            return;
        }
        int* range = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), 8)) : nullptr;
        int* precision =
            call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), 4)) : nullptr;
        if ((call.Arg(2) != 0 && range == nullptr) ||
            (call.Arg(3) != 0 && precision == nullptr)) {
            RejectBuffer("glGetShaderPrecisionFormat", call.Arg(2), 8);
            return;
        }
        function(call.Arg(0), call.Arg(1), range, precision);
    });

    // ---- state -------------------------------------------------------------

    registry.Add("glEnable", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glEnable");
        static const auto es2 = Gl<void (*)(unsigned int)>("glEnable");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDisable", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glDisable");
        static const auto es2 = Gl<void (*)(unsigned int)>("glDisable");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glIsEnabled", [](HleCall& call) {
        static const auto es1 = Gl1<unsigned char (*)(unsigned int)>("glIsEnabled");
        static const auto es2 = Gl<unsigned char (*)(unsigned int)>("glIsEnabled");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glClear", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glClear");
        static const auto es2 = Gl<void (*)(unsigned int)>("glClear");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glClearColor", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(float, float, float, float)>("glClearColor");
        static const auto es2 = Gl<void (*)(float, float, float, float)>("glClearColor");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    // ES1 fixed-point twin of glClearColor. Untranslated it leaves the clear
    // colour at the context default, which is black.
    registry.Add("glClearColorx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int, int)>("glClearColorx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glClearDepthf", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(float)>("glClearDepthf");
        static const auto es2 = Gl<void (*)(float)>("glClearDepthf");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(FloatArg(call, 0));
    });
    registry.Add("glClearStencil", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(int)>("glClearStencil");
        static const auto es2 = Gl<void (*)(int)>("glClearStencil");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(static_cast<int>(call.Arg(0)));
    });
    registry.Add("glDepthFunc", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glDepthFunc");
        static const auto es2 = Gl<void (*)(unsigned int)>("glDepthFunc");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDepthMask", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned char)>("glDepthMask");
        static const auto es2 = Gl<void (*)(unsigned char)>("glDepthMask");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(static_cast<unsigned char>(call.Arg(0)));
    });
    registry.Add("glDepthRangef", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(float, float)>("glDepthRangef");
        static const auto es2 = Gl<void (*)(float, float)>("glDepthRangef");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(FloatArg(call, 0), FloatArg(call, 1));
    });
    registry.Add("glColorMask", [](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned char, unsigned char, unsigned char, unsigned char)>("glColorMask");
        static const auto es2 =
            Gl<void (*)(unsigned char, unsigned char, unsigned char, unsigned char)>("glColorMask");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(static_cast<unsigned char>(call.Arg(0)),
                     static_cast<unsigned char>(call.Arg(1)),
                     static_cast<unsigned char>(call.Arg(2)),
                     static_cast<unsigned char>(call.Arg(3)));
        }
    });
    registry.Add("glViewport", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(int, int, int, int)>("glViewport");
        static const auto es2 = Gl<void (*)(int, int, int, int)>("glViewport");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glScissor", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(int, int, int, int)>("glScissor");
        static const auto es2 = Gl<void (*)(int, int, int, int)>("glScissor");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glBlendFunc", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, unsigned int)>("glBlendFunc");
        static const auto es2 = Gl<void (*)(unsigned int, unsigned int)>("glBlendFunc");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glBlendFuncSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glBlendFuncSeparate");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });
    registry.Add("glBlendEquation", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glBlendEquation");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glBlendEquationSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBlendEquationSeparate");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glBlendColor", [](HleCall& call) {
        static const auto function = Gl<void (*)(float, float, float, float)>("glBlendColor");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glCullFace", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glCullFace");
        static const auto es2 = Gl<void (*)(unsigned int)>("glCullFace");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glFrontFace", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glFrontFace");
        static const auto es2 = Gl<void (*)(unsigned int)>("glFrontFace");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glLogicOp", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glLogicOp");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glLineWidth", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(float)>("glLineWidth");
        static const auto es2 = Gl<void (*)(float)>("glLineWidth");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(FloatArg(call, 0));
    });
    registry.Add("glLineWidthx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int)>("glLineWidthx");
        if (function != nullptr) function(static_cast<int>(call.Arg(0)));
    });
    registry.Add("glPolygonOffset", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(float, float)>("glPolygonOffset");
        static const auto es2 = Gl<void (*)(float, float)>("glPolygonOffset");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(FloatArg(call, 0), FloatArg(call, 1));
    });
    registry.Add("glPolygonOffsetx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int)>("glPolygonOffsetx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glHint", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, unsigned int)>("glHint");
        static const auto es2 = Gl<void (*)(unsigned int, unsigned int)>("glHint");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glPixelStorei", [state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, int)>("glPixelStorei");
        static const auto es2 = Gl<void (*)(unsigned int, int)>("glPixelStorei");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
        const int value = static_cast<int>(call.Arg(1));
        const std::lock_guard lock(state->mutex);
        switch (call.Arg(0)) {
            case 0x0cf5:  // GL_UNPACK_ALIGNMENT
                state->unpack_alignment = value;
                break;
            case 0x0cf2:  // GL_UNPACK_ROW_LENGTH
                state->unpack_row_length = value;
                break;
            case 0x0cf3:  // GL_UNPACK_SKIP_ROWS
                state->unpack_skip_rows = value;
                break;
            case 0x0cf4:  // GL_UNPACK_SKIP_PIXELS
                state->unpack_skip_pixels = value;
                break;
            case 0x806e:  // GL_UNPACK_IMAGE_HEIGHT
                state->unpack_image_height = value;
                break;
            case 0x806d:  // GL_UNPACK_SKIP_IMAGES
                state->unpack_skip_images = value;
                break;
            case 0x0d05:  // GL_PACK_ALIGNMENT
                state->pack_alignment = value;
                break;
            case 0x0d02:  // GL_PACK_ROW_LENGTH
                state->pack_row_length = value;
                break;
            case 0x0d03:  // GL_PACK_SKIP_ROWS
                state->pack_skip_rows = value;
                break;
            case 0x0d04:  // GL_PACK_SKIP_PIXELS
                state->pack_skip_pixels = value;
                break;
            default:
                break;
        }
    });
    // ES 2.0 has a single read buffer, so there is nothing to select there and
    // the call is a no-op. On an ES 3.0 context it is real state: it decides
    // which attachment glReadPixels and glBlitFramebuffer read from, and an
    // engine that selects GL_COLOR_ATTACHMENT0 for a readback gets the back
    // buffer instead when the selection is dropped.
    registry.Add("glReadBuffer", [](HleCall& call) {
        if (CurrentContextVersion() < 3) {
            return;
        }
        static const auto function = Gl<void (*)(unsigned int)>("glReadBuffer");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });

    registry.Add("glSampleCoverage", [](HleCall& call) {
        static const auto function = Gl<void (*)(float, unsigned char)>("glSampleCoverage");
        if (function != nullptr) {
            function(FloatArg(call, 0), static_cast<unsigned char>(call.Arg(1)));
        }
    });
    registry.Add("glSampleCoveragex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, unsigned char)>("glSampleCoveragex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<unsigned char>(call.Arg(1)));
        }
    });
    registry.Add("glStencilFunc", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, int, unsigned int)>("glStencilFunc");
        static const auto es2 = Gl<void (*)(unsigned int, int, unsigned int)>("glStencilFunc");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2));
        }
    });
    registry.Add("glStencilFuncSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, unsigned int)>("glStencilFuncSeparate");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)), call.Arg(3));
        }
    });
    registry.Add("glStencilMask", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glStencilMask");
        static const auto es2 = Gl<void (*)(unsigned int)>("glStencilMask");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glStencilMaskSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glStencilMaskSeparate");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glStencilOp", [](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, unsigned int, unsigned int)>("glStencilOp");
        static const auto es2 =
            Gl<void (*)(unsigned int, unsigned int, unsigned int)>("glStencilOp");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0), call.Arg(1), call.Arg(2));
    });
    registry.Add("glStencilOpSeparate", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glStencilOpSeparate");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });

    registry.Add("glGenBuffers", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(int, unsigned int*)>("glGenBuffers");
        static const auto es2 = Gl<void (*)(int, unsigned int*)>("glGenBuffers");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenBuffers", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteBuffers", [&registry, state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(int, const unsigned int*)>("glDeleteBuffers");
        static const auto es2 = Gl<void (*)(int, const unsigned int*)>("glDeleteBuffers");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteBuffers", call.Arg(1), names, length, count)) {
            return;
        }
        std::vector<std::uint32_t> released;
        if (names.bytes != nullptr) {
            // Deleting a buffer resets every binding to it in this context (ES 2.0
            // section 2.9), and a range still mapped from it has nowhere to go.
            // Stale tracking would turn a guest address into a buffer offset or an
            // offset into a host pointer, and a buffer that reuses the name would
            // inherit the old mapping and index bounds.
            const auto* values = reinterpret_cast<const unsigned int*>(names.bytes);
            const std::lock_guard lock(state->mutex);
            for (int i = 0; i < count; ++i) {
                const unsigned int name = values[i];
                if (name == 0) {
                    continue;  // the driver ignores it, and it is what unbound means
                }
                // Only existing keys are assigned, so the iteration stays valid.
                for (const auto& [target, bound] : state->bindings) {
                    if (bound == name) {
                        SetTrackedBinding(*state, target, 0);
                    }
                }
                if (const auto found = state->mappings.find(name); found != state->mappings.end()) {
                    released.push_back(found->second.cell);
                    state->mappings.erase(found);
                }
                state->index_max.erase(name);
            }
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
        for (const std::uint32_t cell : released) {
            if (cell != 0) {
                registry.ReleaseData(cell);
            }
        }
    });
    registry.Add("glBindBuffer", [state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, unsigned int)>("glBindBuffer");
        static const auto es2 = Gl<void (*)(unsigned int, unsigned int)>("glBindBuffer");
        static const auto get1 = Gl1<void (*)(unsigned int, int*)>("glGetIntegerv");
        static const auto get2 = Gl<void (*)(unsigned int, int*)>("glGetIntegerv");
        const int version = CurrentContextVersion();
        const auto function = GlForVersion(version, es1, es2);
        const auto get_integer = GlForVersion(version, get1, get2);
        if (function == nullptr) {
            return;
        }
        const unsigned int target = call.Arg(0);
        function(target, call.Arg(1));
        // The tracking holds what the driver bound, not what was asked: a refused
        // bind keeps the old binding, and a stale one would turn a guest address
        // into a buffer offset or an offset into a host pointer. The read-back
        // stays -1 when the context lacks the target or there is no context; a
        // name of 2^31 or more reads back negative, so only -1 means unwritten.
        const unsigned int query = BufferBindingQuery(target);
        int bound = -1;
        if (query != 0 && get_integer != nullptr) {
            get_integer(query, &bound);
        }
        if (bound == -1) {
            return;
        }
        const std::lock_guard lock(state->mutex);
        SetTrackedBinding(*state, target, static_cast<std::uint32_t>(bound));
    });
    // The offset and size are GLintptr and GLsizeiptr: 32-bit and signed on the
    // guest, widened with their sign so the driver checks exactly what was passed.
    // No guest memory is involved.
    registry.Add("glBindBufferRange", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, std::intptr_t, std::ptrdiff_t)>(
                "glBindBufferRange");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), static_cast<std::int32_t>(call.Arg(3)),
                 static_cast<std::int32_t>(call.Arg(4)));
    });
    registry.Add("glBufferData", [&registry, state](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, std::ptrdiff_t, const void*, unsigned int)>("glBufferData");
        static const auto es2 =
            Gl<void (*)(unsigned int, std::ptrdiff_t, const void*, unsigned int)>("glBufferData");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const std::ptrdiff_t size = static_cast<std::int32_t>(call.Arg(1));
        if (size < 0) {
            return;
        }
        // `data` is a pointer to the new contents (or null), never an offset.
        // Null is a legal size-only allocation and must stay null instead of
        // being turned into a zero-filled staging block.
        void* data = nullptr;
        if (call.Arg(2) != 0) {
            StagedRead staged(registry, call, call.Arg(2), static_cast<std::size_t>(size));
            if (!staged.ok()) {
                RejectBuffer("glBufferData", call.Arg(2), static_cast<std::size_t>(size));
                return;
            }
            data = staged.bytes();
            function(call.Arg(0), size, data, call.Arg(3));
            UpdateIndexMax(state, call.Arg(0), 0, static_cast<std::size_t>(size), true,
                           static_cast<const std::byte*>(data));
            return;
        }
        function(call.Arg(0), size, nullptr, call.Arg(3));
        UpdateIndexMax(state, call.Arg(0), 0, static_cast<std::size_t>(size), true, nullptr);
    });
    registry.Add("glBufferSubData", [&registry, state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, std::ptrdiff_t, std::ptrdiff_t,
                                             const void*)>("glBufferSubData");
        static const auto es2 = Gl<void (*)(unsigned int, std::ptrdiff_t, std::ptrdiff_t,
                                            const void*)>("glBufferSubData");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const std::ptrdiff_t offset = static_cast<std::int32_t>(call.Arg(1));
        const std::ptrdiff_t size = static_cast<std::int32_t>(call.Arg(2));
        if (offset < 0 || size < 0) {
            return;
        }
        StagedRead staged(registry, call, call.Arg(3), static_cast<std::size_t>(size));
        if (!staged.ok()) {
            RejectBuffer("glBufferSubData", call.Arg(3), static_cast<std::size_t>(size));
            return;
        }
        function(call.Arg(0), offset, size, staged.bytes());
        UpdateIndexMax(state, call.Arg(0), static_cast<std::size_t>(offset),
                       static_cast<std::size_t>(size), false,
                       static_cast<const std::byte*>(staged.bytes()));
    });
    registry.Add("glGetBufferParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetBufferParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetBufferParameteriv", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    // glMapBufferRange hands the guest a pointer into the driver's buffer. That
    // memory is host memory the guest cannot address, so the range is mapped
    // through a staging cell instead: filled from the driver when the guest asked
    // for the old contents, uploaded back on unmap. Answering null here lost
    // everything an engine wrote through the pointer -- dynamic geometry never
    // reached the GPU while every call counter looked healthy.
    registry.Add("glMapBufferRange", [&registry, state](HleCall& call) {
        const unsigned int target = call.Arg(0);
        const std::int64_t offset = static_cast<std::int32_t>(call.Arg(1));
        const std::int64_t length = static_cast<std::int32_t>(call.Arg(2));
        const unsigned int access = call.Arg(3);
        if (offset < 0 || length <= 0 ||
            static_cast<std::uint64_t>(offset) + static_cast<std::uint64_t>(length) >
                0x7fffffffull ||
            length > static_cast<std::int64_t>(kMaxStagedBytes)) {
            call.Return(0);
            return;
        }
        const std::uint32_t cell = registry.AllocateData(static_cast<std::uint32_t>(length));
        if (cell == 0) {
            call.Return(0);
            return;
        }
        auto* staging = static_cast<std::byte*>(registry.Arena().Ptr(cell));
        if (staging == nullptr) {
            registry.ReleaseData(cell);
            call.Return(0);
            return;
        }
        std::memset(staging, 0, static_cast<std::size_t>(length));
        if ((access & 0x0001u) != 0) {  // GL_MAP_READ_BIT
            ReadBackRange(target, static_cast<std::intptr_t>(offset),
                          static_cast<std::intptr_t>(length), staging);
        }
        std::uint32_t replaced = 0;
        {
            const std::lock_guard lock(state->mutex);
            const std::uint32_t owner = TrackedBinding(*state, target);
            GlesState::Mapping& mapping = state->mappings[owner];
            replaced = mapping.cell;
            mapping.cell = cell;
            mapping.offset = static_cast<std::intptr_t>(offset);
            mapping.length = static_cast<std::intptr_t>(length);
            mapping.buffer = owner;
            mapping.target = target;
            mapping.writable = (access & 0x0002u) != 0;  // GL_MAP_WRITE_BIT
        }
        if (replaced != 0) {
            registry.ReleaseData(replaced);
        }
        call.Return(cell);
    });
    registry.Add("glUnmapBuffer", [&registry, state](HleCall& call) {
        const unsigned int target = call.Arg(0);
        GlesState::Mapping mapping;
        unsigned int owner = 0;
        bool mapped = false;
        {
            const std::lock_guard lock(state->mutex);
            if (FindMapping(*state, target, &mapping, &owner)) {
                state->mappings.erase(owner);
                mapped = true;
            }
        }
        if (!mapped || mapping.cell == 0) {
            call.Return(0);  // the driver answers GL_FALSE for an unmapped target
            return;
        }
        if (mapping.writable) {
            UploadMappedRange(registry, *state, target, mapping, 0, mapping.length);
        }
        registry.ReleaseData(mapping.cell);
        call.Return(1);  // GL_TRUE
    });
    registry.Add("glFlushMappedBufferRange", [&registry, state](HleCall& call) {
        const unsigned int target = call.Arg(0);
        const std::intptr_t offset = static_cast<std::int32_t>(call.Arg(1));
        const std::intptr_t length = static_cast<std::int32_t>(call.Arg(2));
        if (offset < 0 || length <= 0) {
            return;
        }
        GlesState::Mapping mapping;
        unsigned int owner = 0;
        bool mapped = false;
        {
            const std::lock_guard lock(state->mutex);
            mapped = FindMapping(*state, target, &mapping, &owner);
        }
        if (!mapped) {
            return;
        }
        // A flushed range has to reach the driver now: an engine that streams
        // geometry maps once, writes, flushes and draws every frame, and only
        // unmaps when the buffer is recycled. Waiting for the unmap left the
        // driver reading the buffer's previous contents, so every dynamic draw
        // came out of zeroed vertices with nothing in the log to show it.
        UploadMappedRange(registry, *state, target, mapping, offset, length);
    });

    // ---- GL_OES_framebuffer_object (GLES 1.x extension) -------------------
    // These names must go through libGLESv1_CM.so: the guest can be running an
    // ES 1.x context, where the OES extension is the API and the GLES 2.0 core
    // entry points are not a valid substitute. Keep the same guest-buffer
    // checks as the core handlers above before passing pointers to the driver.
    registry.Add("glGenFramebuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int*)>("glGenFramebuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenFramebuffersOES", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteFramebuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, const unsigned int*)>("glDeleteFramebuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteFramebuffersOES", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.Add("glBindFramebufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int)>("glBindFramebufferOES");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
	});
    registry.Add("glIsFramebufferOES", [](HleCall& call) {
        static const auto function = Gl1<unsigned char (*)(unsigned int)>("glIsFramebufferOES");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glCheckFramebufferStatusOES", [](HleCall& call) {
        static const auto function =
            Gl1<unsigned int (*)(unsigned int)>("glCheckFramebufferStatusOES");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glFramebufferTexture2DOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, unsigned int, unsigned int, int)>(
                "glFramebufferTexture2DOES");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glFramebufferRenderbufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glFramebufferRenderbufferOES");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });
    registry.Add("glGenRenderbuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int*)>("glGenRenderbuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenRenderbuffersOES", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteRenderbuffersOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, const unsigned int*)>("glDeleteRenderbuffersOES");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteRenderbuffersOES", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.Add("glBindRenderbufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int)>("glBindRenderbufferOES");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glIsRenderbufferOES", [](HleCall& call) {
        static const auto function =
            Gl1<unsigned char (*)(unsigned int)>("glIsRenderbufferOES");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glRenderbufferStorageOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int, int)>("glRenderbufferStorageOES");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glGetFramebufferAttachmentParameterivOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, unsigned int, int*)>(
                "glGetFramebufferAttachmentParameterivOES");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetFramebufferAttachmentParameterivOES", call.Arg(3), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), out);
    });
    registry.Add("glGetRenderbufferParameterivOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetRenderbufferParameterivOES");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetRenderbufferParameterivOES", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });

    registry.Add("glIsBuffer", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsBuffer");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });

    // ---- shaders and programs ---------------------------------------------

    registry.Add("glCreateShader", [](HleCall& call) {
        static const auto function = Gl<unsigned int (*)(unsigned int)>("glCreateShader");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glCreateProgram", [](HleCall& call) {
        static const auto function = Gl<unsigned int (*)(void)>("glCreateProgram");
        const unsigned int program = function != nullptr ? function() : 0;
        static std::atomic<unsigned> seen{0};
        if (seen.fetch_add(1, std::memory_order_relaxed) < 8) {
            TESSELLA_LOG_DEBUG("Tessella", "gles: createProgram -> %u", program);
        }
        if (program == 0) {
            static const auto get_error = Gl<unsigned int (*)(void)>("glGetError");
            TESSELLA_LOG_WARN("Tessella", "gles: createProgram failed, error=0x%x",
                                get_error != nullptr ? get_error() : 0);
        }
        call.Return(program);
    });
    registry.Add("glShaderSource", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const char* const*, const int*)>("glShaderSource");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(1));
        if (count <= 0 || count > 64) {
            return;
        }
        std::vector<std::uint32_t> pointers(static_cast<std::size_t>(count), 0);
        const std::size_t pointer_bytes = pointers.size() * sizeof(std::uint32_t);
        if (!call.CopyIn(call.Arg(2), pointers.data(), pointer_bytes)) {
            RejectBuffer("glShaderSource", call.Arg(2), pointer_bytes);
            return;
        }
        std::vector<int> lengths(static_cast<std::size_t>(count), -1);
        if (call.Arg(3) != 0 &&
            !call.CopyIn(call.Arg(3), lengths.data(), lengths.size() * sizeof(int))) {
            RejectBuffer("glShaderSource", call.Arg(3), lengths.size() * sizeof(int));
            return;
        }
        // The sources are copied so the driver never scans guest memory looking
        // for a terminator it was not promised.
        std::vector<std::string> copies(static_cast<std::size_t>(count));
        std::vector<const char*> strings(static_cast<std::size_t>(count), nullptr);
        std::vector<int> sizes(static_cast<std::size_t>(count), 0);
        for (int i = 0; i < count; ++i) {
            if (pointers[static_cast<std::size_t>(i)] == 0) {
                continue;
            }
            if (lengths[static_cast<std::size_t>(i)] < 0) {
                std::string text;
                if (!call.ReadCString(pointers[static_cast<std::size_t>(i)], text, 1u << 20)) {
                    RejectBuffer("glShaderSource", pointers[static_cast<std::size_t>(i)], 1);
                    return;
                }
                copies[static_cast<std::size_t>(i)] = std::move(text);
            } else {
                const std::size_t length =
                    static_cast<std::size_t>(lengths[static_cast<std::size_t>(i)]);
                const std::byte* source =
                    call.Mapped(pointers[static_cast<std::size_t>(i)], length);
                if (source == nullptr) {
                    RejectBuffer("glShaderSource", pointers[static_cast<std::size_t>(i)], length);
                    return;
                }
                copies[static_cast<std::size_t>(i)].assign(
                    reinterpret_cast<const char*>(source), length);
            }
            strings[static_cast<std::size_t>(i)] = copies[static_cast<std::size_t>(i)].data();
            sizes[static_cast<std::size_t>(i)] =
                static_cast<int>(copies[static_cast<std::size_t>(i)].size());
        }
        function(call.Arg(0), count, strings.data(), sizes.data());
    });
    registry.Add("glCompileShader", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glCompileShader");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0));
        // The verdict is taken here, not when the engine asks: a failed shader
        // is often deleted before its status is queried, and then the only
        // trace left is a subsystem that silently turns itself off.
        static const auto get_shaderiv =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetShaderiv");
        if (get_shaderiv == nullptr) {
            return;
        }
        int status = 1;
        get_shaderiv(call.Arg(0), 0x8b81 /* GL_COMPILE_STATUS */, &status);
        if (status != 0) {
            return;
        }
        if (FixFragDepthShader(call.Arg(0), function)) {
            return;
        }
        static std::atomic<unsigned> reported{0};
        if (reported.fetch_add(1, std::memory_order_relaxed) >= 8) {
            return;
        }
        int type = 0;
        get_shaderiv(call.Arg(0), 0x8b4f /* GL_SHADER_TYPE */, &type);
        char text[1024] = {};
        int written = 0;
        static const auto info_log =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        if (info_log != nullptr) {
            info_log(call.Arg(0), static_cast<int>(sizeof(text)), &written, text);
        }
        TESSELLA_LOG_WARN("Tessella", "gles: compile failed shader=%u type=0x%x: %s", call.Arg(0), type,
                        text);
    });
    registry.Add("glReleaseShaderCompiler", [](HleCall&) {
        static const auto function = Gl<void (*)(void)>("glReleaseShaderCompiler");
        if (function != nullptr) function();
    });
    registry.Add("glShaderBinary", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*, unsigned int, const void*, int)>("glShaderBinary");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        const int binary_length = static_cast<int>(call.Arg(4));
        if (count < 0 || count > 4096 || binary_length < 0) {
            return;
        }
        const std::size_t names_length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), names_length);
        const Buffer binary =
            GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(binary_length));
        if (!RequireArray("glShaderBinary", call.Arg(1), names, names_length, count) ||
            !CheckBuffer("glShaderBinary", call.Arg(3), binary,
                         static_cast<std::size_t>(binary_length))) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes), call.Arg(2), binary.bytes,
                 binary_length);
    });
    // The program-binary pair is driver work, not a stub. An engine caches the
    // linked program and reads GL_LINK_STATUS right after loading it, so a
    // handler that silently returns nothing is indistinguishable from a
    // shader that failed to compile. The host driver validates the blob the
    // same way the device does and reports a rejected one through glGetError.
    registry.Add("glProgramBinary", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, const void*, int)>("glProgramBinary");
        if (function == nullptr) {
            return;
        }
        const int length = static_cast<int>(call.Arg(3));
        if (length < 0) {
            return;
        }
        const Buffer binary = GuestBuffer(call, call.Arg(2), static_cast<std::size_t>(length));
        if (!CheckBuffer("glProgramBinary", call.Arg(2), binary,
                         static_cast<std::size_t>(length))) {
            return;
        }
        function(call.Arg(0), call.Arg(1), binary.bytes, length);
    });
    registry.Add("glGetProgramBinary", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, int, int*, unsigned int*, void*)>(
            "glGetProgramBinary");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0
                          ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                          : nullptr;
        unsigned int* format =
            call.Arg(3) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(3), sizeof(unsigned int)))
                : nullptr;
        const Buffer binary = GuestBuffer(call, call.Arg(4), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) || (call.Arg(3) != 0 && format == nullptr) ||
            !CheckBuffer("glGetProgramBinary", call.Arg(4), binary,
                         static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, format, binary.bytes);
    });
    registry.Add("glAttachShader", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glAttachShader");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glDetachShader", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glDetachShader");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glLinkProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glLinkProgram");
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0));
        MatchUniformPrecision(call.Arg(0), function);
    });
    registry.Add("glValidateProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glValidateProgram");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glUseProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glUseProgram");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDeleteShader", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glDeleteShader");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glDeleteProgram", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glDeleteProgram");
        if (function != nullptr) function(call.Arg(0));
    });
    // A shader that fails to compile or link is deleted and the engine silently
    // drops the feature, so the reason has to be read out of the driver while
    // the object still exists.
    registry.Add("glGetShaderiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetShaderiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetShaderiv", call.Arg(2), sizeof(int));
            return;
        }
        const unsigned int shader = call.Arg(0);
        const unsigned int name = call.Arg(1);
        if (MissingObject(call, shader, "glGetShaderiv")) {
            *out = 0;
            return;
        }
        function(shader, name, out);
        if (name != 0x8b81 /* GL_COMPILE_STATUS */ || *out != 0) {
            return;
        }
        static std::atomic<unsigned> reported{0};
        if (reported.fetch_add(1, std::memory_order_relaxed) >= 8) {
            return;
        }
        char log[1024] = {};
        int written = 0;
        static const auto info_log =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        if (info_log != nullptr) {
            info_log(shader, static_cast<int>(sizeof(log)), &written, log);
        }
        TESSELLA_LOG_WARN("Tessella", "gles: shader %u failed: %s", shader, log);
        int length = 0;
        function(shader, 0x8b84 /* GL_INFO_LOG_LENGTH */, &length);
        int source_length = 0;
        function(shader, 0x8b88 /* GL_SHADER_SOURCE_LENGTH */, &source_length);
        if (source_length > 0 && source_length < (1 << 20)) {
            std::string source(static_cast<std::size_t>(source_length), '\0');
            int copied = 0;
            static const auto get_source =
                Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderSource");
            if (get_source != nullptr) {
                get_source(shader, source_length, &copied, source.data());
            }
            TESSELLA_LOG_WARN("Tessella",
                                "gles: shader %u source is %d chars, %s", shader, copied,
                                source.find("#include") == std::string::npos
                                    ? "no include directive reached the driver"
                                    : "include directives were not inlined");
            std::size_t start = 0;
            unsigned line_number = 1;
            while (start < source.size() && line_number <= 400) {
                std::size_t end = source.find('\n', start);
                if (end == std::string::npos) {
                    end = source.size();
                }
                const std::string line = source.substr(start, end - start);
                if (!line.empty()) {
                    TESSELLA_LOG_WARN("Tessella", "gles: %3u | %s",
                                        line_number, line.c_str());
                }
                start = end + 1;
                ++line_number;
            }
        }
    });
    registry.Add("glGetProgramiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetProgramiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetProgramiv", call.Arg(2), sizeof(int));
            return;
        }
        const unsigned int program = call.Arg(0);
        const unsigned int name = call.Arg(1);
        if (MissingObject(call, program, "glGetProgramiv")) {
            *out = 0;
            return;
        }
        function(program, name, out);
        if (name == 0x8b86 /* GL_ACTIVE_UNIFORMS */ || name == 0x8b89 /* GL_ACTIVE_ATTRIBUTES */
            || program == 0) {
            static std::atomic<unsigned> counted{0};
            if (counted.fetch_add(1, std::memory_order_relaxed) < 24) {
                TESSELLA_LOG_DEBUG("Tessella",
                                    "gles: programiv program=%u name=0x%x -> %d", program, name, *out);
            }
        }
        if (name != 0x8b82 /* GL_LINK_STATUS */ || *out != 0) {
            return;
        }
        static std::atomic<unsigned> reported{0};
        if (reported.fetch_add(1, std::memory_order_relaxed) >= 8) {
            return;
        }
        char log[1024] = {};
        int written = 0;
        static const auto info_log =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetProgramInfoLog");
        if (info_log != nullptr) {
            info_log(program, static_cast<int>(sizeof(log)), &written, log);
        }
        TESSELLA_LOG_WARN("Tessella", "gles: program %u failed: %s caller=%s", program, log,
                        tessella::DescribeGuestAddress(call.Machine().Reg(14)).c_str());
        unsigned int shaders[8] = {};
        int attached = 0;
        static const auto get_attached =
            Gl<void (*)(unsigned int, int, int*, unsigned int*)>("glGetAttachedShaders");
        if (get_attached != nullptr) {
            get_attached(program, 8, &attached, shaders);
        }
        static const auto shader_info =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        for (int i = 0; i < attached && i < 8; ++i) {
            char text[1024] = {};
            int size = 0;
            if (shader_info != nullptr) {
                shader_info(shaders[i], static_cast<int>(sizeof(text)), &size, text);
            }
            TESSELLA_LOG_WARN("Tessella", "gles: program %u shader %u: %s",
                                program, shaders[i], text);
        }
    });
    registry.Add("glGetShaderInfoLog", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderInfoLog");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                       : nullptr;
        const Buffer log = GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) ||
            !CheckBuffer("glGetShaderInfoLog", call.Arg(3), log, static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, static_cast<char*>(log.bytes));
    });
    registry.Add("glGetProgramInfoLog", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetProgramInfoLog");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                       : nullptr;
        const Buffer log = GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) ||
            !CheckBuffer("glGetProgramInfoLog", call.Arg(3), log, static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, static_cast<char*>(log.bytes));
    });
    registry.Add("glGetShaderSource", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, char*)>("glGetShaderSource");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(1));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                       : nullptr;
        const Buffer source = GuestBuffer(call, call.Arg(3), static_cast<std::size_t>(size));
        if ((call.Arg(2) != 0 && length == nullptr) ||
            !CheckBuffer("glGetShaderSource", call.Arg(3), source, static_cast<std::size_t>(size))) {
            return;
        }
        function(call.Arg(0), size, length, static_cast<char*>(source.bytes));
    });
    registry.Add("glGetAttachedShaders", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*, unsigned int*)>("glGetAttachedShaders");
        if (function == nullptr) {
            return;
        }
        const int max_count = static_cast<int>(call.Arg(1));
        if (max_count < 0 || max_count > 65536) {
            return;
        }
        int* count = call.Arg(2) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)))
                                      : nullptr;
        const std::size_t length =
            static_cast<std::size_t>(max_count) * sizeof(unsigned int);
        const Buffer shaders = GuestBuffer(call, call.Arg(3), length);
        if ((call.Arg(2) != 0 && count == nullptr) ||
            !RequireArray("glGetAttachedShaders", call.Arg(3), shaders, length, max_count)) {
            return;
        }
        function(call.Arg(0), max_count, count,
                 static_cast<unsigned int*>(shaders.bytes));
    });
    registry.Add("glGetAttribLocation", [](HleCall& call) {
        static const auto function =
            Gl<int (*)(unsigned int, const char*)>("glGetAttribLocation");
        if (function == nullptr) {
            call.Return(0xffffffffu);
            return;
        }
        std::string name;
        if (!call.ReadCString(call.Arg(1), name, 1024)) {
            call.Return(0xffffffffu);
            return;
        }
        call.Return(static_cast<std::uint32_t>(function(call.Arg(0), name.c_str())));
    });
    // ES 3.0 uniform blocks. Missing, the guest got 0 back -- a valid index --
    // and bound its block wherever that landed.
    registry.Add("glGetUniformBlockIndex", [](HleCall& call) {
        constexpr std::uint32_t kInvalidIndex = 0xffffffffu;
        static const auto function =
            Gl<unsigned (*)(unsigned int, const char*)>("glGetUniformBlockIndex");
        std::string name;
        if (function == nullptr || !call.ReadCString(call.Arg(1), name, 1024)) {
            call.Return(kInvalidIndex);
            return;
        }
        call.Return(function(call.Arg(0), name.c_str()));
    });
    registry.Add("glGetActiveUniformBlockiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int*)>(
                "glGetActiveUniformBlockiv");
        const unsigned int program = call.Arg(0);
        const unsigned int index = call.Arg(1);
        const unsigned int pname = call.Arg(2);
        // GL_UNIFORM_BLOCK_ACTIVE_UNIFORM_INDICES writes one entry per active
        // uniform of the block; every other name writes a single value.
        std::size_t count = 1;
        if (pname == 0x8a43 && function != nullptr) {
            int active = 0;
            function(program, index, 0x8a42 /* GL_UNIFORM_BLOCK_ACTIVE_UNIFORMS */, &active);
            if (active < 0) {
                return;
            }
            count = active > 0 ? static_cast<std::size_t>(active) : 1;
        }
        const std::size_t bytes = count * sizeof(int);
        const Buffer params = GuestBuffer(call, call.Arg(3), bytes);
        if (params.bytes == nullptr) {
            RejectBuffer("glGetActiveUniformBlockiv", call.Arg(3), bytes);
            return;
        }
        if (function == nullptr) {
            return;
        }
        function(program, index, pname, static_cast<int*>(params.bytes));
    });
    registry.Add("glGetActiveUniformBlockName", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, char*)>(
                "glGetActiveUniformBlockName");
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                                       : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(4), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            !CheckBuffer("glGetActiveUniformBlockName", call.Arg(4), name,
                         static_cast<std::size_t>(size))) {
            return;
        }
        if (function == nullptr) {
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, static_cast<char*>(name.bytes));
    });
    registry.Add("glGetActiveUniformsiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const unsigned int*, unsigned int, int*)>(
                "glGetActiveUniformsiv");
        const int count = static_cast<int>(call.Arg(1));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t bytes = static_cast<std::size_t>(count) * sizeof(int);
        const Buffer indices = GuestBuffer(call, call.Arg(2), bytes);
        const Buffer params = GuestBuffer(call, call.Arg(4), bytes);
        if (!CheckBuffer("glGetActiveUniformsiv", call.Arg(2), indices, bytes) ||
            !CheckBuffer("glGetActiveUniformsiv", call.Arg(4), params, bytes)) {
            return;
        }
        if (function == nullptr ||
            (count > 0 && (indices.bytes == nullptr || params.bytes == nullptr))) {
            return;
        }
        function(call.Arg(0), count, static_cast<const unsigned int*>(indices.bytes), call.Arg(3),
                 static_cast<int*>(params.bytes));
    });
    registry.Add("glGetUniformLocation", [](HleCall& call) {
        static const auto function =
            Gl<int (*)(unsigned int, const char*)>("glGetUniformLocation");
        if (function == nullptr) {
            call.Return(0xffffffffu);
            return;
        }
        std::string name;
        if (!call.ReadCString(call.Arg(1), name, 1024)) {
            call.Return(0xffffffffu);
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetUniformLocation")) {
            call.Return(0xffffffffu);
            return;
        }
        call.Return(static_cast<std::uint32_t>(function(call.Arg(0), name.c_str())));
    });
    registry.Add("glBindAttribLocation", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, const char*)>("glBindAttribLocation");
        if (function == nullptr) {
            return;
        }
        std::string name;
        if (!call.ReadCString(call.Arg(2), name, 1024)) {
            return;
        }
        function(call.Arg(0), call.Arg(1), name.c_str());
    });
    registry.Add("glGetActiveAttrib", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, int*, unsigned int*, char*)>(
                "glGetActiveAttrib");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                                       : nullptr;
        int* components =
            call.Arg(4) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), sizeof(int))) : nullptr;
        unsigned int* type =
            call.Arg(5) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(5), sizeof(unsigned int)))
                : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(6), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            (call.Arg(4) != 0 && components == nullptr) ||
            (call.Arg(5) != 0 && type == nullptr) ||
            !CheckBuffer("glGetActiveAttrib", call.Arg(6), name, static_cast<std::size_t>(size))) {
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetActiveAttrib")) {
            if (length != nullptr) *length = 0;
            if (components != nullptr) *components = 0;
            if (type != nullptr) *type = 0;
            if (name.bytes != nullptr) static_cast<char*>(name.bytes)[0] = '\0';
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, components, type,
                 static_cast<char*>(name.bytes));
    });
    registry.Add("glGetActiveUniform", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, int*, unsigned int*, char*)>(
                "glGetActiveUniform");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                                       : nullptr;
        int* components =
            call.Arg(4) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), sizeof(int))) : nullptr;
        unsigned int* type =
            call.Arg(5) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(5), sizeof(unsigned int)))
                : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(6), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            (call.Arg(4) != 0 && components == nullptr) ||
            (call.Arg(5) != 0 && type == nullptr) ||
            !CheckBuffer("glGetActiveUniform", call.Arg(6), name, static_cast<std::size_t>(size))) {
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetActiveUniform")) {
            if (length != nullptr) *length = 0;
            if (components != nullptr) *components = 0;
            if (type != nullptr) *type = 0;
            if (name.bytes != nullptr) static_cast<char*>(name.bytes)[0] = '\0';
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, components, type,
                 static_cast<char*>(name.bytes));
        // A render thread was seen re-entering this call and glGetUniformLocation
        // in a tight loop, which is what an enumeration with a bogus bound looks
        // like. Log the start of every enumeration as well as the first few
        // calls, so the beginning of such a loop is not invisible.
        static std::atomic<unsigned> seen{0};
        const unsigned count = seen.fetch_add(1, std::memory_order_relaxed);
        if (count < 8 || call.Arg(1) == 0 || count % (1u << 20) == 0) {
            TESSELLA_LOG_DEBUG("Tessella",
                                "gles: getActiveUniform #%u program=%u index=%u name='%s' length=%d",
                                count, call.Arg(0), call.Arg(1),
                                static_cast<const char*>(name.bytes),
                                length != nullptr ? *length : -1);
        }
    });
    registry.Add("glIsProgram", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsProgram");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glIsShader", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsShader");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });

    // ---- vertex attributes and drawing -------------------------------------

    registry.Add("glVertexAttribPointer", [state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, unsigned char, int, const void*)>(
                "glVertexAttribPointer");
        if (function == nullptr) {
            return;
        }
        const unsigned int index = call.Arg(0);
        const int size = static_cast<int>(call.Arg(1));
        const unsigned int type = call.Arg(2);
        const int stride = static_cast<int>(call.Arg(4));
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        // The driver dereferences the array only at the draw, so the first
        // element is checked here and the range the draw reaches is checked by
        // ValidateDrawArrays.
        const std::size_t element = AttributeElementSize(type);
        const std::size_t first =
            element != 0 && size > 0 ? element * static_cast<std::size_t>(size) : 1;
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(5), buffer, first,
                                        "glVertexAttribPointer", &ok);
        if (!ok) {
            return;
        }
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            GlesState::ClientArray& array = state->attribs[index];
            array.pointer = call.Arg(5);
            array.buffer = buffer;
            array.size = size;
            array.type = type;
            array.stride = stride;
        }
        function(index, size, type, static_cast<unsigned char>(call.Arg(3)), stride, pointer);
    });
    registry.Add("glVertexAttribIPointer", [state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, const void*)>(
                "glVertexAttribIPointer");
        if (function == nullptr) {
            return;
        }
        const unsigned int index = call.Arg(0);
        const int size = static_cast<int>(call.Arg(1));
        const unsigned int type = call.Arg(2);
        const int stride = static_cast<int>(call.Arg(3));
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        const std::size_t element = AttributeElementSize(type);
        const std::size_t first =
            element != 0 && size > 0 ? element * static_cast<std::size_t>(size) : 1;
        bool ok = true;
        void* pointer =
            OffsetOrPointer(call, call.Arg(4), buffer, first, "glVertexAttribIPointer", &ok);
        if (!ok) {
            return;
        }
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            GlesState::ClientArray& array = state->attribs[index];
            array.pointer = call.Arg(4);
            array.buffer = buffer;
            array.size = size;
            array.type = type;
            array.stride = stride;
        }
        function(index, size, type, stride, pointer);
    });
    registry.Add("glEnableVertexAttribArray", [state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int)>("glEnableVertexAttribArray");
        if (function != nullptr) function(call.Arg(0));
        const unsigned int index = call.Arg(0);
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            state->attribs[index].enabled = true;
        }
    });
    registry.Add("glDisableVertexAttribArray", [state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int)>("glDisableVertexAttribArray");
        if (function != nullptr) function(call.Arg(0));
        const unsigned int index = call.Arg(0);
        if (index < state->attribs.size()) {
            const std::lock_guard lock(state->mutex);
            state->attribs[index].enabled = false;
        }
    });
    registry.Add("glVertexAttrib1f", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int, float)>("glVertexAttrib1f");
        if (function != nullptr) function(call.Arg(0), FloatArg(call, 1));
    });
    registry.Add("glVertexAttrib2f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, float, float)>("glVertexAttrib2f");
        if (function != nullptr) function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2));
    });
    registry.Add("glVertexAttrib3f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, float, float, float)>("glVertexAttrib3f");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glVertexAttrib4f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, float, float, float, float)>("glVertexAttrib4f");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4));
        }
    });
    registry.Add("glVertexAttrib1fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib1fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 4);
        if (!CheckBuffer("glVertexAttrib1fv", call.Arg(1), values, 4)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glVertexAttrib2fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib2fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 8);
        if (!CheckBuffer("glVertexAttrib2fv", call.Arg(1), values, 8)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glVertexAttrib3fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib3fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 12);
        if (!CheckBuffer("glVertexAttrib3fv", call.Arg(1), values, 12)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glVertexAttrib4fv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, const float*)>("glVertexAttrib4fv");
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(1), 16);
        if (!CheckBuffer("glVertexAttrib4fv", call.Arg(1), values, 16)) {
            return;
        }
        function(call.Arg(0), static_cast<const float*>(values.bytes));
    });
    registry.Add("glGetVertexAttribfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, float*)>("glGetVertexAttribfv");
        if (function == nullptr) {
            return;
        }
        float* out = reinterpret_cast<float*>(call.Mapped(call.Arg(2), 16));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribfv", call.Arg(2), 16);
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetVertexAttribiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetVertexAttribiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), 16));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribiv", call.Arg(2), 16);
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetVertexAttribPointerv", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, void**)>("glGetVertexAttribPointerv");
        if (function == nullptr) {
            return;
        }
        std::uint32_t* out = reinterpret_cast<std::uint32_t*>(call.Mapped(call.Arg(2), 4));
        if (out == nullptr) {
            RejectBuffer("glGetVertexAttribPointerv", call.Arg(2), 4);
            return;
        }
        // The host stores a 64-bit pointer here; the guest cell is 32 bits. With
        // a buffer bound the value is an offset and passes through unchanged,
        // otherwise it is an arena address and has to be rebased.
        void* host = nullptr;
        function(call.Arg(0), call.Arg(1), &host);
        std::uint32_t value = 0;
        if (host != nullptr) {
            std::uint32_t buffer = 0;
            {
                const std::lock_guard lock(state->mutex);
                buffer = state->array_buffer;
            }
            if (buffer != 0) {
                value = static_cast<std::uint32_t>(reinterpret_cast<std::uintptr_t>(host));
            } else {
                value = GuestAddress(registry.Arena(), host);
            }
        }
        const std::uint32_t cell = call.Arg(2);
        call.CopyOut(cell, &value, sizeof(value));
    });
    registry.Add("glDrawArrays", [state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, int, int)>("glDrawArrays");
        static const auto es2 = Gl<void (*)(unsigned int, int, int)>("glDrawArrays");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const int first = static_cast<int>(call.Arg(1));
        const int count = static_cast<int>(call.Arg(2));
        if (first < 0 || count < 0) {
            return;
        }
        if (count > 0 && HasClientArrays(state)) {
            const std::uint64_t max_index = static_cast<std::uint64_t>(first) +
                                            static_cast<std::uint64_t>(count - 1);
            if (!ValidateDrawArrays(call, state, "glDrawArrays", max_index, true)) {
                return;
            }
        }
        function(call.Arg(0), first, count);
    });
    // glDrawElements and glDrawRangeElements read the same index data; only the
    // argument slots differ. Answers the pointer to hand the driver, or false
    // when the draw has to be dropped.
    const auto prepare_elements = [&registry, state](HleCall& call, int count, unsigned type,
                                                     std::uint32_t address, const char* name,
                                                     void** indices,
                                                     std::vector<std::byte>* staged_indices) -> bool {
        if (count < 0) {
            return false;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->element_buffer;
        }
        const std::size_t index_size = IndexSize(type);
        const std::size_t length =
            index_size != 0 ? static_cast<std::size_t>(count) * index_size : 1;
        std::uint64_t client_max_index = 0;
        bool has_client_max = false;
        if (buffer == 0 && count > 0) {
            if (!StageClientIndices(registry.Arena(), address, count, type, staged_indices,
                                    &client_max_index)) {
                RejectBuffer(name, address, length);
                return false;
            }
            *indices = staged_indices->data();
            has_client_max = true;
        } else {
            bool ok = true;
            *indices = OffsetOrPointer(call, address, buffer, length, name, &ok);
            if (!ok) {
                return false;
            }
        }
        // Client-side attributes are read through the indices, so the largest
        // index the draw can reach bounds the range they have to cover. With an
        // element buffer that value comes from the upload-time scan; without
        // one the guest's own index array was staged and scanned above.
        if (count > 0 && HasClientArrays(state)) {
            bool bounded = false;
            std::uint64_t max_index = 0;
            if (buffer != 0) {
                std::uint32_t whole_bytes = 0, whole_shorts = 0, whole_words = 0;
                bool known = false;
                bool exact = false;
                {
                    const std::lock_guard lock(state->mutex);
                    const auto found = state->index_max.find(buffer);
                    if (found != state->index_max.end()) {
                        whole_bytes = found->second.bytes;
                        whole_shorts = found->second.shorts;
                        whole_words = found->second.words;
                        known = true;
                        exact = ScanShadowIndices(found->second, address, count, index_size,
                                                  &max_index);
                    }
                }
                GlesState::IndexMax bounds;
                bounds.bytes = whole_bytes;
                bounds.shorts = whole_shorts;
                bounds.words = whole_words;
                if (exact) {
                    bounded = true;
                } else if (known) {
                    max_index = index_size == 1 ? bounds.bytes
                                : index_size == 2 ? bounds.shorts
                                                  : bounds.words;
                    bounded = true;
                }
            } else if (has_client_max) {
                max_index = client_max_index;
                bounded = true;
            } else {
                return false;
            }
            if (!ValidateDrawArrays(call, state, name, max_index, bounded)) {
                return false;
            }
        }
        return true;
    };
    registry.Add("glDrawElements", [prepare_elements](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, int, unsigned int, const void*)>("glDrawElements");
        static const auto es2 =
            Gl<void (*)(unsigned int, int, unsigned int, const void*)>("glDrawElements");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(1));
        thread_local std::vector<std::byte> t_staged_indices;
        void* indices = nullptr;
        if (!prepare_elements(call, count, call.Arg(2), call.Arg(3), "glDrawElements", &indices,
                              &t_staged_indices)) {
            return;
        }
        function(call.Arg(0), count, call.Arg(2), indices);
        if (t_staged_indices.capacity() > (4u << 20)) {
            std::vector<std::byte>().swap(t_staged_indices);
        }
    });
    // glDrawRangeElements(mode, start, end, count, type, indices), ES 3.0. It was
    // missing from the registry and every call was a silent no-op: Irrlicht
    // (Luanti, SuperTuxKart) draws its 2D batches -- all menu text -- with it.
    registry.Add("glDrawRangeElements", [prepare_elements](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int, unsigned int, const void*)>(
                "glDrawRangeElements");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(3));
        thread_local std::vector<std::byte> t_staged_indices;
        void* indices = nullptr;
        if (!prepare_elements(call, count, call.Arg(4), call.Arg(5), "glDrawRangeElements",
                              &indices, &t_staged_indices)) {
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), count, call.Arg(4), indices);
        if (t_staged_indices.capacity() > (4u << 20)) {
            std::vector<std::byte>().swap(t_staged_indices);
        }
    });
    // glDrawElementsInstanced(mode, count, type, indices, instancecount), ES 3.0:
    // the indices are read and bounded exactly as glDrawElements reads them.
    registry.Add("glDrawElementsInstanced", [prepare_elements](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, const void*, int)>(
                "glDrawElementsInstanced");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(1));
        thread_local std::vector<std::byte> t_staged_indices;
        void* indices = nullptr;
        if (!prepare_elements(call, count, call.Arg(2), call.Arg(3), "glDrawElementsInstanced",
                              &indices, &t_staged_indices)) {
            return;
        }
        function(call.Arg(0), count, call.Arg(2), indices, static_cast<int>(call.Arg(4)));
        if (t_staged_indices.capacity() > (4u << 20)) {
            std::vector<std::byte>().swap(t_staged_indices);
        }
    });

    // ---- fixed-function pipeline (GLES 1.x) --------------------------------
    //
    // The guest may ask EGL for a 1.x context; such an engine draws with client
    // arrays and the fixed-function matrix stack instead of shaders. Those
    // entry points exist only in libGLESv1_CM, and their pointer arguments are
    // guest addresses. Leaving them unresolved does not fail loudly: the array
    // stays unset in the driver, and the first glDrawElements reads the vertex
    // array through a null pointer and takes the host process down inside the
    // driver.
    registry.Add("glEnableClientState", [state](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glEnableClientState");
        if (function != nullptr) {
            function(call.Arg(0));
        }
        const std::lock_guard lock(state->mutex);
        switch (call.Arg(0)) {
            case 0x8074:  // GL_VERTEX_ARRAY
                state->legacy_vertex.enabled = true;
                break;
            case 0x8075:  // GL_NORMAL_ARRAY
                state->legacy_normal.enabled = true;
                break;
            case 0x8076:  // GL_COLOR_ARRAY
                state->legacy_color.enabled = true;
                break;
            case 0x8078:  // GL_TEXTURE_COORD_ARRAY
                state->legacy_texcoord.enabled = true;
                break;
            default:
                break;
        }
    });
    registry.Add("glDisableClientState", [state](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glDisableClientState");
        if (function != nullptr) {
            function(call.Arg(0));
        }
        const std::lock_guard lock(state->mutex);
        switch (call.Arg(0)) {
            case 0x8074:  // GL_VERTEX_ARRAY
                state->legacy_vertex.enabled = false;
                break;
            case 0x8075:  // GL_NORMAL_ARRAY
                state->legacy_normal.enabled = false;
                break;
            case 0x8076:  // GL_COLOR_ARRAY
                state->legacy_color.enabled = false;
                break;
            case 0x8078:  // GL_TEXTURE_COORD_ARRAY
                state->legacy_texcoord.enabled = false;
                break;
            default:
                break;
        }
    });
    registry.Add("glVertexPointer", [state](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glVertexPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glVertexPointer", &ok);
        if (!ok) {
            return;
        }
        // Record the array even when a buffer is bound: the pointer is then an
        // offset, and the zero buffer recorded above would make the draw-time
        // check read guest address 0 and drop every such draw.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_vertex.pointer = call.Arg(3);
            state->legacy_vertex.buffer = buffer;
            state->legacy_vertex.size = static_cast<int>(call.Arg(0));
            state->legacy_vertex.type = call.Arg(1);
            state->legacy_vertex.stride = static_cast<int>(call.Arg(2));
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.Add("glColorPointer", [state](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glColorPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glColorPointer", &ok);
        if (!ok) {
            return;
        }
        // Same as the vertex array: with a buffer bound the pointer is an offset,
        // and leaving the array at buffer 0 makes the draw check reject it.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_color.pointer = call.Arg(3);
            state->legacy_color.buffer = buffer;
            state->legacy_color.size = static_cast<int>(call.Arg(0));
            state->legacy_color.type = call.Arg(1);
            state->legacy_color.stride = static_cast<int>(call.Arg(2));
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.Add("glTexCoordPointer", [state](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glTexCoordPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glTexCoordPointer", &ok);
        if (!ok) {
            return;
        }
        // Same as the vertex array: with a buffer bound the pointer is an offset.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_texcoord.pointer = call.Arg(3);
            state->legacy_texcoord.buffer = buffer;
            state->legacy_texcoord.size = static_cast<int>(call.Arg(0));
            state->legacy_texcoord.type = call.Arg(1);
            state->legacy_texcoord.stride = static_cast<int>(call.Arg(2));
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.Add("glNormalPointer", [state](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, int, const void*)>("glNormalPointer");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(2), buffer, 1, "glNormalPointer", &ok);
        if (!ok) {
            return;
        }
        // Same as the vertex array: with a buffer bound the pointer is an offset.
        {
            const std::lock_guard lock(state->mutex);
            state->legacy_normal.pointer = call.Arg(2);
            state->legacy_normal.buffer = buffer;
            state->legacy_normal.size = 3;
            state->legacy_normal.type = call.Arg(0);
            state->legacy_normal.stride = static_cast<int>(call.Arg(1));
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), pointer);
    });
    registry.Add("glPointSizePointerOES", [state](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, int, const void*)>("glPointSizePointerOES");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer =
            OffsetOrPointer(call, call.Arg(2), buffer, 1, "glPointSizePointerOES", &ok);
        if (!ok) {
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), pointer);
    });
    // OES_matrix_palette, the skinning path of every GLES1 engine of that era.
    // The Adreno GLES1 driver implements it, but the two pointer setters take
    // guest addresses, so they need the same rebasing as the plain vertex array.
    // Serving them as unknown imports is worse than useless: the array-enabled
    // enum goes through glEnableClientState untouched, so the driver believes
    // the matrix-index array is live while its pointer was never set, and the
    // next draw dereferences it inside the driver and kills the host.
    registry.Add("glMatrixIndexPointerOES", [state](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glMatrixIndexPointerOES");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer =
            OffsetOrPointer(call, call.Arg(3), buffer, 1, "glMatrixIndexPointerOES", &ok);
        if (!ok) {
            return;
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.Add("glWeightPointerOES", [state](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, unsigned int, int, const void*)>("glWeightPointerOES");
        if (function == nullptr) {
            return;
        }
        std::uint32_t buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            buffer = state->array_buffer;
        }
        bool ok = true;
        void* pointer = OffsetOrPointer(call, call.Arg(3), buffer, 1, "glWeightPointerOES", &ok);
        if (!ok) {
            return;
        }
        function(static_cast<int>(call.Arg(0)), call.Arg(1), static_cast<int>(call.Arg(2)),
                 pointer);
    });
    registry.Add("glCurrentPaletteMatrixOES", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glCurrentPaletteMatrixOES");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glLoadPaletteFromModelViewMatrixOES", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glLoadPaletteFromModelViewMatrixOES");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glMatrixMode", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glMatrixMode");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glPushMatrix", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glPushMatrix");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glPopMatrix", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glPopMatrix");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glTranslatef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float)>("glTranslatef");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2));
        }
    });
    registry.Add("glRotatef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float, float)>("glRotatef");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glScalef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float)>("glScalef");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2));
        }
    });

    // ---- the rest of the fixed-function state ------------------------------
    //
    // A GLES 1.x engine sets up its pipeline with many small state calls between
    // draws: the projection matrix, the texture environment, fog, the colour of
    // the geometry that follows. An entry point that has no stub is not an error
    // the guest can see -- the platform answers zero and the call vanishes -- so
    // a missing glLoadIdentity/glOrthof pair leaves the projection wherever the
    // previous frame left it and the engine draws its next screen in clip space:
    // the window fills with garbage instead of failing. The whole ES 1.1
    // fixed-function surface is forwarded for that reason.
    registry.Add("glLoadIdentity", [](HleCall&) {
        static const auto function = Gl1<void (*)()>("glLoadIdentity");
        if (function != nullptr) {
            function();
        }
    });
    registry.Add("glLoadMatrixf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const float*)>("glLoadMatrixf");
        const float* values = ArrayArg<float, 16>(call, call.Arg(0), "glLoadMatrixf");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glLoadMatrixx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const int*)>("glLoadMatrixx");
        const int* values = ArrayArg<int, 16>(call, call.Arg(0), "glLoadMatrixx");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glMultMatrixf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const float*)>("glMultMatrixf");
        const float* values = ArrayArg<float, 16>(call, call.Arg(0), "glMultMatrixf");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glMultMatrixx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const int*)>("glMultMatrixx");
        const int* values = ArrayArg<int, 16>(call, call.Arg(0), "glMultMatrixx");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glOrthof", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(float, float, float, float, float, float)>("glOrthof");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4), FloatArg(call, 5));
        }
    });
    registry.Add("glOrthox", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, int, int, int, int, int)>("glOrthox");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)));
        }
    });
    registry.Add("glFrustumf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(float, float, float, float, float, float)>("glFrustumf");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4), FloatArg(call, 5));
        }
    });
    registry.Add("glFrustumx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, int, int, int, int, int)>("glFrustumx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)));
        }
    });
    registry.Add("glTranslatex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int)>("glTranslatex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glScalex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int)>("glScalex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glRotatex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int, int)>("glRotatex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glColor4f", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float, float)>("glColor4f");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3));
        }
    });
    registry.Add("glColor4x", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int, int)>("glColor4x");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glColor4ub", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned char, unsigned char, unsigned char, unsigned char)>(
                "glColor4ub");
        if (function != nullptr) {
            function(static_cast<unsigned char>(call.Arg(0)),
                     static_cast<unsigned char>(call.Arg(1)),
                     static_cast<unsigned char>(call.Arg(2)),
                     static_cast<unsigned char>(call.Arg(3)));
        }
    });
    registry.Add("glNormal3f", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float, float, float)>("glNormal3f");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2));
        }
    });
    registry.Add("glNormal3x", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int, int)>("glNormal3x");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glShadeModel", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glShadeModel");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glAlphaFunc", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glAlphaFunc");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glAlphaFuncx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glAlphaFuncx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glFogf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glFogf");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glFogx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glFogx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glFogfv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const float*)>("glFogfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glFogfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glFogxv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const int*)>("glFogxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glFogxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glLightModelf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glLightModelf");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glLightModelx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glLightModelx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glLightModelfv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const float*)>("glLightModelfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glLightModelfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glLightModelxv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const int*)>("glLightModelxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glLightModelxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glLightf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, unsigned int, float)>("glLightf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glLightx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, unsigned int, int)>("glLightx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glLightfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glLightfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glLightfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glLightxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glLightxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glLightxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glMaterialf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float)>("glMaterialf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glMaterialx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glMaterialx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glMaterialfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glMaterialfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glMaterialfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glMaterialxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glMaterialxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glMaterialxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    // Tessella: OES_draw_texture, the ES1 way to blit the bound texture's crop
    // rectangle straight to the window. SDL 1.2's Android port presents every
    // frame with glDrawTexiOES (OpenTTD and the other pelya ports), and 2D
    // engines of the ES1 era draw their sprites with it; without it the frame
    // is swapped, and stays black.
    registry.Add("glDrawTexiOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, int, int, int, int)>("glDrawTexiOES");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glDrawTexxOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(int, int, int, int, int)>("glDrawTexxOES");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glDrawTexsOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(short, short, short, short, short)>("glDrawTexsOES");
        if (function != nullptr) {
            function(static_cast<short>(call.Arg(0)), static_cast<short>(call.Arg(1)),
                     static_cast<short>(call.Arg(2)), static_cast<short>(call.Arg(3)),
                     static_cast<short>(call.Arg(4)));
        }
    });
    registry.Add("glDrawTexfOES", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(float, float, float, float, float)>("glDrawTexfOES");
        if (function != nullptr) {
            function(FloatArg(call, 0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4));
        }
    });
    registry.Add("glDrawTexivOES", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const int*)>("glDrawTexivOES");
        const int* values = ArrayArg<int, 5>(call, call.Arg(0), "glDrawTexivOES");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glDrawTexxvOES", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const int*)>("glDrawTexxvOES");
        const int* values = ArrayArg<int, 5>(call, call.Arg(0), "glDrawTexxvOES");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glDrawTexsvOES", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const short*)>("glDrawTexsvOES");
        const short* values = ArrayArg<short, 5>(call, call.Arg(0), "glDrawTexsvOES");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glDrawTexfvOES", [](HleCall& call) {
        static const auto function = Gl1<void (*)(const float*)>("glDrawTexfvOES");
        const float* values = ArrayArg<float, 5>(call, call.Arg(0), "glDrawTexfvOES");
        if (function != nullptr && values != nullptr) {
            function(values);
        }
    });
    registry.Add("glTexEnvi", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexEnvi");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexEnvf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float)>("glTexEnvf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glTexEnvx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexEnvx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexEnvfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glTexEnvfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glTexEnvfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexEnvxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexEnvxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexEnvxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexEnviv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexEnviv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexEnviv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexGeni", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexGeni");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexGenf", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float)>("glTexGenf");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
        }
    });
    registry.Add("glTexGenx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexGenx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexGenfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glTexGenfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(2), "glTexGenfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glTexGenxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexGenxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexGenxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glClientActiveTexture", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int)>("glClientActiveTexture");
        if (function != nullptr) {
            function(call.Arg(0));
        }
    });
    registry.Add("glMultiTexCoord4f", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, float, float, float, float)>("glMultiTexCoord4f");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1), FloatArg(call, 2), FloatArg(call, 3),
                     FloatArg(call, 4));
        }
    });
    registry.Add("glMultiTexCoord4x", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, int, int, int, int)>("glMultiTexCoord4x");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glPointSize", [](HleCall& call) {
        static const auto function = Gl1<void (*)(float)>("glPointSize");
        if (function != nullptr) {
            function(FloatArg(call, 0));
        }
    });
    registry.Add("glPointSizex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int)>("glPointSizex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)));
        }
    });
    registry.Add("glPointParameterf", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, float)>("glPointParameterf");
        if (function != nullptr) {
            function(call.Arg(0), FloatArg(call, 1));
        }
    });
    registry.Add("glPointParameterfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, const float*)>("glPointParameterfv");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glPointParameterfv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glPointParameterx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int)>("glPointParameterx");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glPointParameterxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, const int*)>("glPointParameterxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glPointParameterxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glClipPlanef", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const float*)>("glClipPlanef");
        const float* values = ArrayArg<float, 4>(call, call.Arg(1), "glClipPlanef");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glClipPlanex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, const int*)>("glClipPlanex");
        const int* values = ArrayArg<int, 4>(call, call.Arg(1), "glClipPlanex");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), values);
        }
    });
    registry.Add("glDepthRangex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int, int)>("glDepthRangex");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glClearDepthx", [](HleCall& call) {
        static const auto function = Gl1<void (*)(int)>("glClearDepthx");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)));
        }
    });

    // ---- uniforms ----------------------------------------------------------

    registry.Add("glUniform1i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int)>("glUniform1i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)));
        }
    });
    registry.Add("glUniform2i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int)>("glUniform2i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glUniform3i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int, int)>("glUniform3i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glUniform4i", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, int, int, int, int)>("glUniform4i");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glUniform1f", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, float)>("glUniform1f");
        if (function != nullptr) function(static_cast<int>(call.Arg(0)), FloatArg(call, 1));
    });
    registry.Add("glUniform2f", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, float, float)>("glUniform2f");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), FloatArg(call, 1), FloatArg(call, 2));
        }
    });
    registry.Add("glUniform3f", [](HleCall& call) {
        static const auto function = Gl<void (*)(int, float, float, float)>("glUniform3f");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), FloatArg(call, 1), FloatArg(call, 2),
                     FloatArg(call, 3));
        }
    });
    registry.Add("glUniform4f", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, float, float, float, float)>("glUniform4f");
        if (function != nullptr) {
            function(static_cast<int>(call.Arg(0)), FloatArg(call, 1), FloatArg(call, 2),
                     FloatArg(call, 3), FloatArg(call, 4));
        }
    });
    // Array uniforms: count is the number of vectors the guest promised, and the
    // driver reads count * components floats.
    const auto uniform_vector = [&registry](const char* name, std::size_t components) {
        using Function = void (*)(int, int, const float*);
        const Function function = Gl<Function>(name);  // resolved once, at registration
        registry.Add(name, [name, function, components](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            const int count = static_cast<int>(call.Arg(1));
            if (count < 0 || count > 65536) {
                return;
            }
            const std::size_t length = static_cast<std::size_t>(count) * components * sizeof(float);
            const Buffer values = GuestBuffer(call, call.Arg(2), length);
            if (!CheckBuffer(name, call.Arg(2), values, length)) {
                return;
            }
            function(static_cast<int>(call.Arg(0)), count,
                     static_cast<const float*>(values.bytes));
        });
    };
    uniform_vector("glUniform1fv", 1);
    uniform_vector("glUniform2fv", 2);
    uniform_vector("glUniform3fv", 3);
    uniform_vector("glUniform4fv", 4);
    const auto uniform_int_vector = [&registry](const char* name, std::size_t components) {
        using Function = void (*)(int, int, const int*);
        const Function function = Gl<Function>(name);  // resolved once, at registration
        registry.Add(name, [name, function, components](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            const int count = static_cast<int>(call.Arg(1));
            if (count < 0 || count > 65536) {
                return;
            }
            const std::size_t length = static_cast<std::size_t>(count) * components * sizeof(int);
            const Buffer values = GuestBuffer(call, call.Arg(2), length);
            if (!CheckBuffer(name, call.Arg(2), values, length)) {
                return;
            }
            function(static_cast<int>(call.Arg(0)), count,
                     static_cast<const int*>(values.bytes));
        });
    };
    uniform_int_vector("glUniform1iv", 1);
    uniform_int_vector("glUniform2iv", 2);
    uniform_int_vector("glUniform3iv", 3);
    uniform_int_vector("glUniform4iv", 4);
    const auto uniform_matrix = [&registry](const char* name, std::size_t edge) {
        using Function = void (*)(int, int, unsigned char, const float*);
        const Function function = Gl<Function>(name);  // resolved once, at registration
        registry.Add(name, [name, function, edge](HleCall& call) {
            if (function == nullptr) {
                return;
            }
            const int count = static_cast<int>(call.Arg(1));
            if (count < 0 || count > 65536) {
                return;
            }
            const std::size_t length =
                static_cast<std::size_t>(count) * edge * edge * sizeof(float);
            const Buffer values = GuestBuffer(call, call.Arg(3), length);
            if (!CheckBuffer(name, call.Arg(3), values, length)) {
                return;
            }
            function(static_cast<int>(call.Arg(0)), count,
                     static_cast<unsigned char>(call.Arg(2)),
                     static_cast<const float*>(values.bytes));
        });
    };
    uniform_matrix("glUniformMatrix2fv", 2);
    uniform_matrix("glUniformMatrix3fv", 3);
    uniform_matrix("glUniformMatrix4fv", 4);
    registry.Add("glGetUniformfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, float*)>("glGetUniformfv");
        if (function == nullptr) {
            return;
        }
        // A uniform is at most a mat4 here; the arena commits whole pages, so a
        // 16-float window is a safe upper bound for the range check.
        float* out = reinterpret_cast<float*>(call.Mapped(call.Arg(2), 16 * sizeof(float)));
        if (out == nullptr) {
            RejectBuffer("glGetUniformfv", call.Arg(2), 16 * sizeof(float));
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), out);
    });
    registry.Add("glGetUniformiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int*)>("glGetUniformiv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), 16 * sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetUniformiv", call.Arg(2), 16 * sizeof(int));
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), out);
    });

    // ---- textures ----------------------------------------------------------

    registry.Add("glGenTextures", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(int, unsigned int*)>("glGenTextures");
        static const auto es2 = Gl<void (*)(int, unsigned int*)>("glGenTextures");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenTextures", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteTextures", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(int, const unsigned int*)>("glDeleteTextures");
        static const auto es2 = Gl<void (*)(int, const unsigned int*)>("glDeleteTextures");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteTextures", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.Add("glBindTexture", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, unsigned int)>("glBindTexture");
        static const auto es2 = Gl<void (*)(unsigned int, unsigned int)>("glBindTexture");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glActiveTexture", [](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int)>("glActiveTexture");
        static const auto es2 = Gl<void (*)(unsigned int)>("glActiveTexture");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glTexImage2D", [&registry, state](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                         const void*)>("glTexImage2D");
        static const auto es2 =
            Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                        const void*)>("glTexImage2D");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        const std::size_t length =
            ImageSize(call.Arg(3), call.Arg(4), call.Arg(6), call.Arg(7), store.alignment,
                      store.row_length, store.skip_rows, store.skip_pixels);
        const std::size_t checked = length != 0 ? length : 1;
        void* pixels = nullptr;
        if (unpack_buffer != 0) {
            // A bound pixel-unpack buffer turns the argument into an offset; the
            // bytes are already on the GPU and no guest memory is involved.
            pixels = reinterpret_cast<void*>(static_cast<std::uintptr_t>(call.Arg(8)));
        } else {
            StagedRead staged(registry, call, call.Arg(8), checked);
            if (!staged.ok()) {
                RejectBuffer("glTexImage2D", call.Arg(8), checked);
                return;
            }
            pixels = staged.bytes();
            if (IsBgraUpload(call.Arg(6), call.Arg(7))) {
                const std::vector<unsigned char> rgba =
                    BgraToRgba(pixels, static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)), store);
                const TightUnpack tight(state);
                function(call.Arg(0), static_cast<int>(call.Arg(1)),
                         static_cast<int>(RgbaInternal(call.Arg(2))), static_cast<int>(call.Arg(3)),
                         static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)), 0x1908 /* GL_RGBA */,
                         call.Arg(7), rgba.empty() ? nullptr : rgba.data());
                return;
            }
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
    });
    registry.Add("glTexSubImage2D", [&registry, state](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                         const void*)>("glTexSubImage2D");
        static const auto es2 =
            Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                        const void*)>("glTexSubImage2D");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        // glTexSubImage2D(target, level, xoffset, yoffset, width, height, format,
        // type, pixels): the size of the source image comes from width and
        // height, which sit two slots later than in glTexImage2D.
        const std::size_t length =
            ImageSize(call.Arg(4), call.Arg(5), call.Arg(6), call.Arg(7), store.alignment,
                      store.row_length, store.skip_rows, store.skip_pixels);
        const std::size_t checked = length != 0 ? length : 1;
        void* pixels = nullptr;
        if (unpack_buffer != 0) {
            pixels = reinterpret_cast<void*>(static_cast<std::uintptr_t>(call.Arg(8)));
        } else {
            // The upload is still served when the range does not fit one mapped
            // run: a sub-rectangle of an atlas, or the tail of a buffer the guest
            // allocated flat, holds the pixels the guest meant to send. The
            // driver only ever reads the staged copy, never the guest range.
            StagedRead staged(registry, call, call.Arg(8), checked);
            if (!staged.ok()) {
                RejectBuffer("glTexSubImage2D", call.Arg(8), checked);
                return;
            }
            pixels = staged.bytes();
            if (IsBgraUpload(call.Arg(6), call.Arg(7))) {
                const std::vector<unsigned char> rgba =
                    BgraToRgba(pixels, static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)), store);
                if (rgba.empty()) return;
                const TightUnpack tight(state);
                function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                         static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                         static_cast<int>(call.Arg(5)), 0x1908 /* GL_RGBA */, call.Arg(7), rgba.data());
                return;
            }
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), call.Arg(6), call.Arg(7), pixels);
    });
    // ---- ES 3.0 texture storage and framebuffer ---------------------------
    // The host driver is ES 3.x and reports that even for the ES 2.0 context the
    // guest asks for. Engines read the version string and therefore reach these
    // calls; forward them so the renderer sees the same surface as on a device.
    registry.Add("glTexStorage2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int)>("glTexStorage2D");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), RgbaInternal(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)));
    });
    registry.Add("glTexStorage3D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int)>(
                "glTexStorage3D");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), RgbaInternal(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)));
    });
    registry.Add("glTexImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, unsigned int,
                        unsigned int, const void*)>("glTexImage3D");
        if (function == nullptr) return;
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        const std::size_t length =
            ImageSize3D(call.Arg(3), call.Arg(4), call.Arg(5), call.Arg(7), call.Arg(8),
                        store.alignment, store.row_length, store.skip_rows, store.skip_pixels,
                        store.image_height, store.skip_images);
        const std::size_t checked = length != 0 ? length : 1;
        void* pixels = nullptr;
        if (unpack_buffer != 0) {
            pixels = reinterpret_cast<void*>(static_cast<std::uintptr_t>(call.Arg(9)));
        } else {
            StagedRead staged(registry, call, call.Arg(9), checked);
            if (!staged.ok()) {
                RejectBuffer("glTexImage3D", call.Arg(9), checked);
                return;
            }
            pixels = staged.bytes();
            function(call.Arg(0), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                     static_cast<int>(call.Arg(6)), call.Arg(7), call.Arg(8), pixels);
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), call.Arg(7), call.Arg(8), pixels);
    });
    registry.Add("glTexSubImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int, unsigned int,
                        unsigned int, const void*)>("glTexSubImage3D");
        if (function == nullptr) return;
        PixelStore store;
        std::uint32_t unpack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = UnpackStoreLocked(*state);
            unpack_buffer = state->unpack_buffer;
        }
        const std::size_t length =
            ImageSize3D(call.Arg(5), call.Arg(6), call.Arg(7), call.Arg(8), call.Arg(9),
                        store.alignment, store.row_length, store.skip_rows, store.skip_pixels,
                        store.image_height, store.skip_images);
        const std::size_t checked = length != 0 ? length : 1;
        void* pixels = nullptr;
        if (unpack_buffer != 0) {
            pixels = reinterpret_cast<void*>(static_cast<std::uintptr_t>(call.Arg(10)));
        } else {
            StagedRead staged(registry, call, call.Arg(10), checked);
            if (!staged.ok()) {
                RejectBuffer("glTexSubImage3D", call.Arg(10), checked);
                return;
            }
            pixels = staged.bytes();
            function(call.Arg(0), static_cast<int>(call.Arg(1)),
                     static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                     static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                     static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                     call.Arg(8), call.Arg(9), pixels);
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                 call.Arg(8), call.Arg(9), pixels);
    });
    registry.Add("glCompressedTexImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int, int, int,
                        const void*)>("glCompressedTexImage3D");
        if (function == nullptr) return;
        const int size = static_cast<int>(call.Arg(7));
        if (size < 0) return;
        const UploadPixels data(registry, call, state, call.Arg(8),
                                static_cast<std::size_t>(size), "glCompressedTexImage3D");
        if (!data.ok()) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)), size,
                 data.bytes());
    });
    registry.Add("glCompressedTexSubImage3D", [&registry, state](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int, unsigned int,
                        int, const void*)>("glCompressedTexSubImage3D");
        if (function == nullptr) return;
        const int size = static_cast<int>(call.Arg(9));
        if (size < 0) return;
        const UploadPixels data(registry, call, state, call.Arg(10),
                                static_cast<std::size_t>(size), "glCompressedTexSubImage3D");
        if (!data.ok()) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                 call.Arg(8), size, data.bytes());
    });
    registry.Add("glCopyTexSubImage3D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int, int)>(
                "glCopyTexSubImage3D");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                 static_cast<int>(call.Arg(8)));
    });
    registry.Add("glFramebufferTextureLayer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int, int)>(
                "glFramebufferTextureLayer");
        if (function == nullptr) return;
        function(call.Arg(0), call.Arg(1), call.Arg(2), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)));
    });
    registry.Add("glRenderbufferStorageMultisample", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int)>(
                "glRenderbufferStorageMultisample");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)));
    });
    registry.Add("glBlitFramebuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, int, int, int, int, int, int, int, unsigned int,
                        unsigned int)>("glBlitFramebuffer");
        if (function == nullptr) return;
        function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)),
                 static_cast<int>(call.Arg(4)), static_cast<int>(call.Arg(5)),
                 static_cast<int>(call.Arg(6)), static_cast<int>(call.Arg(7)),
                 call.Arg(8), call.Arg(9));
    });
    registry.Add("glDrawBuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDrawBuffers");
        if (function == nullptr) return;
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0) return;
        const Buffer buffers =
            GuestBuffer(call, call.Arg(1), static_cast<std::size_t>(count) * sizeof(unsigned));
        if (!RequireArray("glDrawBuffers", call.Arg(1), buffers,
                          static_cast<std::size_t>(count) * sizeof(unsigned), count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(buffers.bytes));
    });
    // GL_EXT_discard_framebuffer / ES 3.0 invalidation is only advisory: the driver
    // is allowed to throw the contents of the listed attachments away. An engine
    // passes it for a target it will not read again, but the container sits between
    // the engine and the driver and cannot prove that. Unity 5.3 draws its frame
    // into its own target, invalidates it, and composites from that very target in
    // the same frame; forwarding the hint let the driver drop exactly the pixels the
    // composite samples, and the window presented black while every draw counter
    // looked healthy. Keeping the contents costs one tile write-back per target and
    // is always correct.
    registry.Add("glInvalidateFramebuffer", [](HleCall&) {
        // Deliberately does nothing; see the comment above.
    });
    registry.Add("glInvalidateSubFramebuffer", [](HleCall&) {
        // Same as glInvalidateFramebuffer above: advisory, and unsafe to honour.
    });
    // ---- GL sync objects --------------------------------------------------
    //
    // A GLsync is a driver pointer that the guest keeps in its own structures and
    // hands back, so it never sees the pointer itself: the handle table turns it
    // into an index and every call that takes a sync translates it back. The
    // calls are rare here (one capability probe at startup), but a fence the
    // driver was never told about is a fence that never flushes anything.
    registry.Add("glFenceSync", [](HleCall& call) {
        static const auto function = Gl<void* (*)(unsigned int, unsigned int)>("glFenceSync");
        if (function == nullptr) {
            call.Return(0);
            return;
        }
        call.Return(tessella::RegisterHostHandle(function(call.Arg(0), call.Arg(1))));
    });
    registry.Add("glClientWaitSync", [](HleCall& call) {
        static const auto function =
            Gl<unsigned int (*)(void*, unsigned int, std::uint64_t)>("glClientWaitSync");
        void* sync = tessella::LookupHostHandle(call.Arg(0));
        if (function == nullptr || sync == nullptr) {
            call.Return(0x911a);  // GL_ALREADY_SIGNALED: there is no fence to wait for
            return;
        }
        // GLuint64 arrives as an aligned register pair, low word first.
        const std::uint64_t timeout = static_cast<std::uint64_t>(call.Arg(2)) |
                                      (static_cast<std::uint64_t>(call.Arg(3)) << 32);
        call.Return(function(sync, call.Arg(1), timeout));
    });
    registry.Add("glWaitSync", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(void*, unsigned int, std::uint64_t)>("glWaitSync");
        void* sync = tessella::LookupHostHandle(call.Arg(0));
        if (function == nullptr || sync == nullptr) {
            return;
        }
        const std::uint64_t timeout = static_cast<std::uint64_t>(call.Arg(2)) |
                                      (static_cast<std::uint64_t>(call.Arg(3)) << 32);
        function(sync, call.Arg(1), timeout);
    });
    registry.Add("glDeleteSync", [](HleCall& call) {
        static const auto function = Gl<void (*)(void*)>("glDeleteSync");
        void* sync = tessella::LookupHostHandle(call.Arg(0));
        if (function != nullptr && sync != nullptr) {
            function(sync);
        }
    });
    registry.Add("glIsSync", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(void*)>("glIsSync");
        void* sync = tessella::LookupHostHandle(call.Arg(0));
        call.Return(function != nullptr && sync != nullptr ? function(sync) : 0);
    });
    registry.Add("glGetSynciv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(void*, unsigned int, int, int*, int*)>("glGetSynciv");
        void* sync = tessella::LookupHostHandle(call.Arg(0));
        if (function == nullptr || sync == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length =
            call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                             : nullptr;
        const std::size_t values_length =
            sizeof(int) * static_cast<std::size_t>(size != 0 ? size : 1);
        int* values = call.Arg(4) != 0
                          ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), values_length))
                          : nullptr;
        function(sync, call.Arg(1), size, length, values);
    });
    registry.Add("glGetInternalformativ", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int, int*)>(
                "glGetInternalformativ");
        if (function == nullptr) return;
        const int count = static_cast<int>(call.Arg(3));
        if (count < 0) return;
        int* out = reinterpret_cast<int*>(
            call.Mapped(call.Arg(4), static_cast<std::size_t>(count) * sizeof(int)));
        if (count > 0 && out == nullptr) {
            RejectBuffer("glGetInternalformativ", call.Arg(4),
                         static_cast<std::size_t>(count) * sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), count, out);
    });
    registry.Add("glClearBufferfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const float*)>("glClearBufferfv");
        if (function == nullptr) return;
        const Buffer value = GuestBuffer(call, call.Arg(2), 4 * sizeof(float));
        if (!CheckBuffer("glClearBufferfv", call.Arg(2), value, 4 * sizeof(float))) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<const float*>(value.bytes));
    });
    registry.Add("glClearBufferiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const int*)>("glClearBufferiv");
        if (function == nullptr) return;
        const Buffer value = GuestBuffer(call, call.Arg(2), 4 * sizeof(int));
        if (!CheckBuffer("glClearBufferiv", call.Arg(2), value, 4 * sizeof(int))) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<const int*>(value.bytes));
    });
    registry.Add("glClearBufferuiv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const unsigned int*)>("glClearBufferuiv");
        if (function == nullptr) return;
        const Buffer value = GuestBuffer(call, call.Arg(2), 4 * sizeof(unsigned));
        if (!CheckBuffer("glClearBufferuiv", call.Arg(2), value, 4 * sizeof(unsigned))) {
            return;
        }
        function(call.Arg(0), static_cast<int>(call.Arg(1)),
                 static_cast<const unsigned int*>(value.bytes));
    });
    registry.Add("glClearBufferfi", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, float, int)>("glClearBufferfi");
        if (function == nullptr) return;
        function(call.Arg(0), static_cast<int>(call.Arg(1)), FloatArg(call, 2),
                 static_cast<int>(call.Arg(3)));
    });
    registry.Add("glCompressedTexImage2D", [&registry, state](HleCall& call) {
        const int size = static_cast<int>(call.Arg(6));
        if (size < 0) {
            return;
        }
        const UploadPixels data(registry, call, state, call.Arg(7),
                                static_cast<std::size_t>(size), "glCompressedTexImage2D");
        if (!data.ok()) {
            return;
        }
        const int context_version = CurrentContextVersion();
        const unsigned int format = call.Arg(2);
        // ETC1 and S3TC (DXT1/DXT3/DXT5) are decoded by the container into
        // RGBA8888 so old engines work across drivers (and GLES 1.x contexts)
        // regardless of hardware compressed-format support. With a pixel unpack
        // buffer bound the argument is an offset inside that buffer object.
        if (IsSoftwareDecodedCompressedFormat(format)) {
            std::vector<unsigned char> staged;
            const void* source = data.bytes();
            if (!data.cpu()) {
                staged.resize(static_cast<std::size_t>(size));
                if (!ReadBackRange(0x88ec /* GL_PIXEL_UNPACK_BUFFER */,
                                   static_cast<std::intptr_t>(call.Arg(7)),
                                   static_cast<std::intptr_t>(size), staged.data())) {
                    return;
                }
                source = staged.data();
            }
            const int width = static_cast<int>(call.Arg(3));
            const int height = static_cast<int>(call.Arg(4));
            if (IsPvrtcFormat(format)) {
                static std::atomic<bool> logged_pvrtc{false};
                if (!logged_pvrtc.exchange(true)) {
                    TESSELLA_LOG_INFO("Tessella",
                                    "gles: software-decoding PVRTC format=0x%x %dx%d (es%d)",
                                    format, width, height, context_version);
                }
            } else if (IsAtcFormat(format)) {
                static std::atomic<bool> logged_atc{false};
                if (!logged_atc.exchange(true)) {
                    TESSELLA_LOG_INFO("Tessella",
                                    "gles: software-decoding ATC format=0x%x %dx%d (es%d)",
                                    format, width, height, context_version);
                }
            } else if (format != kEtc1Rgb8Oes) {
                static std::atomic<bool> logged_s3tc{false};
                if (!logged_s3tc.exchange(true)) {
                    TESSELLA_LOG_INFO("Tessella",
                                    "gles: software-decoding S3TC format=0x%x %dx%d (es%d)",
                                    format, width, height, context_version);
                }
            }
            const std::vector<unsigned char> pixels =
                DecodeCompressedTexture(format, source, static_cast<std::size_t>(size),
                                        width, height);
            static const auto upload =
                Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                            const void*)>("glTexImage2D");
            static const auto upload_legacy =
                Gl1<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                             const void*)>("glTexImage2D");
            const auto upload_fn = GlForVersion(context_version, upload_legacy, upload);
            if (pixels.empty() || upload_fn == nullptr) {
                return;
            }
            // The decode is tightly packed; whatever unpack state the guest left
            // behind is not its layout.
            const TightUnpack tight(state);
            upload_fn(call.Arg(0), static_cast<int>(call.Arg(1)), 0x1908 /* GL_RGBA */,
                      width, height, 0,
                      0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, pixels.data());
            return;
        }
        static const auto es2 =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int, int, const void*)>(
                "glCompressedTexImage2D");
        static const auto es1 =
            Gl1<void (*)(unsigned int, int, unsigned int, int, int, int, int, const void*)>(
                "glCompressedTexImage2D");
        const auto function = GlForVersion(context_version, es1, es2);
        if (function == nullptr) {
            return;
        }
        StashHostError(state->pending_error);
        function(call.Arg(0), static_cast<int>(call.Arg(1)), format,
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), size, data.bytes());
        static const auto get_err1 = Gl1<unsigned int (*)(void)>("glGetError");
        static const auto get_err2 = Gl<unsigned int (*)(void)>("glGetError");
        const auto get_err = GlForVersion(context_version, get_err1, get_err2);
        if (get_err != nullptr) {
            const unsigned int err = get_err();
            if (err != 0) {
                unsigned int expected = 0;
                state->pending_error.value.compare_exchange_strong(expected, err);
                if (LogAllowed("glCompressedTexImage2D", 8)) {
                    TESSELLA_LOG_WARN("Tessella",
                                    "gles: glCompressedTexImage2D format=0x%x %dx%d (es%d) failed with error 0x%x",
                                    format, static_cast<int>(call.Arg(3)),
                                    static_cast<int>(call.Arg(4)), context_version, err);
                }
            }
        }
    });
    registry.Add("glCompressedTexSubImage2D", [&registry, state](HleCall& call) {
        const int size = static_cast<int>(call.Arg(7));
        if (size < 0) {
            return;
        }
        const UploadPixels data(registry, call, state, call.Arg(8),
                                static_cast<std::size_t>(size), "glCompressedTexSubImage2D");
        if (!data.ok()) {
            return;
        }
        const int context_version = CurrentContextVersion();
        const unsigned int format = call.Arg(6);
        if (IsSoftwareDecodedCompressedFormat(format)) {
            std::vector<unsigned char> staged;
            const void* source = data.bytes();
            if (!data.cpu()) {
                staged.resize(static_cast<std::size_t>(size));
                if (!ReadBackRange(0x88ec /* GL_PIXEL_UNPACK_BUFFER */,
                                   static_cast<std::intptr_t>(call.Arg(8)),
                                   static_cast<std::intptr_t>(size), staged.data())) {
                    return;
                }
                source = staged.data();
            }
            const int width = static_cast<int>(call.Arg(4));
            const int height = static_cast<int>(call.Arg(5));
            const std::vector<unsigned char> pixels =
                DecodeCompressedTexture(format, source, static_cast<std::size_t>(size),
                                        width, height);
            static const auto upload =
                Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                            const void*)>("glTexSubImage2D");
            static const auto upload_legacy =
                Gl1<void (*)(unsigned int, int, int, int, int, int, unsigned int, unsigned int,
                             const void*)>("glTexSubImage2D");
            const auto upload_fn = GlForVersion(context_version, upload_legacy, upload);
            if (pixels.empty() || upload_fn == nullptr) {
                return;
            }
            const TightUnpack tight(state);
            upload_fn(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                      static_cast<int>(call.Arg(3)), width, height,
                      0x1908 /* GL_RGBA */, 0x1401 /* GL_UNSIGNED_BYTE */, pixels.data());
            return;
        }
        static const auto es2 =
            Gl<void (*)(unsigned int, int, int, int, int, int, unsigned int, int, const void*)>(
                "glCompressedTexSubImage2D");
        static const auto es1 =
            Gl1<void (*)(unsigned int, int, int, int, int, int, unsigned int, int, const void*)>(
                "glCompressedTexSubImage2D");
        const auto function = GlForVersion(context_version, es1, es2);
        if (function == nullptr) {
            return;
        }
        StashHostError(state->pending_error);
        function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                 static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                 static_cast<int>(call.Arg(5)), format, size, data.bytes());
        static const auto get_err1 = Gl1<unsigned int (*)(void)>("glGetError");
        static const auto get_err2 = Gl<unsigned int (*)(void)>("glGetError");
        const auto get_err = GlForVersion(context_version, get_err1, get_err2);
        if (get_err != nullptr) {
            const unsigned int err = get_err();
            if (err != 0) {
                unsigned int expected = 0;
                state->pending_error.value.compare_exchange_strong(expected, err);
                if (LogAllowed("glCompressedTexSubImage2D", 8)) {
                    TESSELLA_LOG_WARN("Tessella",
                                    "gles: glCompressedTexSubImage2D format=0x%x %dx%d (es%d) failed with error 0x%x",
                                    format, static_cast<int>(call.Arg(4)),
                                    static_cast<int>(call.Arg(5)), context_version, err);
                }
            }
        }
    });
    registry.Add("glCopyTexImage2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, unsigned int, int, int, int, int)>("glCopyTexImage2D");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), call.Arg(2),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)));
        }
    });
    registry.Add("glCopyTexSubImage2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, int, int, int, int, int, int)>("glCopyTexSubImage2D");
        if (function != nullptr) {
            function(call.Arg(0), static_cast<int>(call.Arg(1)), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)), static_cast<int>(call.Arg(4)),
                     static_cast<int>(call.Arg(5)), static_cast<int>(call.Arg(6)),
                     static_cast<int>(call.Arg(7)));
        }
    });
    registry.Add("glTexParameteri", [state](HleCall& call) {
        static const auto es1 = Gl1<void (*)(unsigned int, unsigned int, int)>("glTexParameteri");
        static const auto es2 = Gl<void (*)(unsigned int, unsigned int, int)>("glTexParameteri");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
            ForceAnisotropy(state->pending_error, call.Arg(0), call.Arg(1),
                            static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexParameterf", [state](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, unsigned int, float)>("glTexParameterf");
        static const auto es2 = Gl<void (*)(unsigned int, unsigned int, float)>("glTexParameterf");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), FloatArg(call, 2));
            ForceAnisotropy(state->pending_error, call.Arg(0), call.Arg(1),
                            static_cast<int>(FloatArg(call, 2)));
        }
    });
    registry.Add("glTexParameterfv", [state](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, unsigned int, const float*)>("glTexParameterfv");
        static const auto es2 =
            Gl<void (*)(unsigned int, unsigned int, const float*)>("glTexParameterfv");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(2), 4 * sizeof(float));
        if (!CheckBuffer("glTexParameterfv", call.Arg(2), values, 4 * sizeof(float))) {
            return;
        }
        const auto* floats = static_cast<const float*>(values.bytes);
        function(call.Arg(0), call.Arg(1), floats);
        if (floats != nullptr && call.Arg(1) == 0x2801) {
            ForceAnisotropy(state->pending_error, call.Arg(0), call.Arg(1),
                            static_cast<int>(floats[0]));
        }
    });
    registry.Add("glTexParameteriv", [state](HleCall& call) {
        static const auto es1 =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexParameteriv");
        static const auto es2 =
            Gl<void (*)(unsigned int, unsigned int, const int*)>("glTexParameteriv");
        const auto function = GlForVersion(CurrentContextVersion(), es1, es2);
        if (function == nullptr) {
            return;
        }
        const Buffer values = GuestBuffer(call, call.Arg(2), 4 * sizeof(int));
        if (!CheckBuffer("glTexParameteriv", call.Arg(2), values, 4 * sizeof(int))) {
            return;
        }
        const auto* ints = static_cast<const int*>(values.bytes);
        function(call.Arg(0), call.Arg(1), ints);
        if (ints != nullptr && call.Arg(1) == 0x2801) {
            ForceAnisotropy(state->pending_error, call.Arg(0), call.Arg(1), ints[0]);
        }
    });
    // The fixed-point twin of glTexParameterf. It is not a formatting variant:
    // the driver keeps the filter and wrap modes as real texture state, and a
    // dropped call leaves GL_NEAREST_MIPMAP_LINEAR behind. A title that uploads
    // only level 0 then owns a complete-less texture and samples black.
    registry.Add("glTexParameterx", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int)>("glTexParameterx");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)));
        }
    });
    registry.Add("glTexParameterxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, const int*)>("glTexParameterxv");
        const int* values = ArrayArg<int, 4>(call, call.Arg(2), "glTexParameterxv");
        if (function != nullptr && values != nullptr) {
            function(call.Arg(0), call.Arg(1), values);
        }
    });
    registry.Add("glGetTexParameterxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetTexParameterxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetTexParameterxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexParameterfv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, float*)>("glGetTexParameterfv");
        if (function == nullptr) {
            return;
        }
        float* out = reinterpret_cast<float*>(call.Mapped(call.Arg(2), 4 * sizeof(float)));
        if (out == nullptr) {
            RejectBuffer("glGetTexParameterfv", call.Arg(2), 4 * sizeof(float));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });
    registry.Add("glGetTexParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetTexParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), 4 * sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetTexParameteriv", call.Arg(2), 4 * sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });

    // ---- GLES 1.x queries ---------------------------------------------------
    //
    // The ES1 getters and their fixed-point twins are the readback side of the
    // fixed-function state above. A title that seeds its own render state from
    // a query and receives nothing puts the defaults back on every frame.
    registry.Add("glGetFixedv", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int*)>("glGetFixedv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(1), FixedQueryCount(call.Arg(0)), "glGetFixedv");
        if (out != nullptr) {
            function(call.Arg(0), out);
        }
    });
    // Client array pointers are guest addresses that the container translates on
    // the way in, so the value the guest could read back is a host pointer it must
    // never see. Answering null is the only answer that cannot be dereferenced
    // into host memory.
    registry.Add("glGetPointerv", [](HleCall& call) {
        int* out = QueryArg<int>(call, call.Arg(1), 1, "glGetPointerv");
        if (out != nullptr) {
            *out = 0;
        }
    });
    registry.Add("glGetClipPlanef", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, float*)>("glGetClipPlanef");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(1), 4, "glGetClipPlanef");
        if (out != nullptr) {
            function(call.Arg(0), out);
        }
    });
    registry.Add("glGetClipPlanex", [](HleCall& call) {
        static const auto function = Gl1<void (*)(unsigned int, int*)>("glGetClipPlanex");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(1), 4, "glGetClipPlanex");
        if (out != nullptr) {
            function(call.Arg(0), out);
        }
    });
    registry.Add("glGetLightfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float*)>("glGetLightfv");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(2), 4, "glGetLightfv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetLightxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetLightxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetLightxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetMaterialfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float*)>("glGetMaterialfv");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(2), 4, "glGetMaterialfv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetMaterialxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetMaterialxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetMaterialxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexEnvfv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, float*)>("glGetTexEnvfv");
        if (function == nullptr) {
            return;
        }
        float* out = QueryArg<float>(call, call.Arg(2), 4, "glGetTexEnvfv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexEnviv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetTexEnviv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetTexEnviv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGetTexEnvxv", [](HleCall& call) {
        static const auto function =
            Gl1<void (*)(unsigned int, unsigned int, int*)>("glGetTexEnvxv");
        if (function == nullptr) {
            return;
        }
        int* out = QueryArg<int>(call, call.Arg(2), 4, "glGetTexEnvxv");
        if (out != nullptr) {
            function(call.Arg(0), call.Arg(1), out);
        }
    });
    registry.Add("glGenerateMipmap", [](HleCall& call) {
        static const auto function = Gl<void (*)(unsigned int)>("glGenerateMipmap");
        if (function != nullptr) function(call.Arg(0));
    });
    registry.Add("glIsTexture", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsTexture");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });

    // ---- framebuffer objects (core in GLES 2.0) ---------------------------

    registry.Add("glGenFramebuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, unsigned int*)>("glGenFramebuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenFramebuffers", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteFramebuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteFramebuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteFramebuffers", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    registry.Add("glBindFramebuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindFramebuffer");
        if (function == nullptr) {
            return;
        }
        // The window may be an offscreen frame the container interposes so the
        // finished picture can be sharpened on its way to the panel. The guest
        // asked for its window and gets it; only the id underneath differs.
        function(call.Arg(0), image::FramebufferFor(call.Arg(1)));
    });
    registry.Add("glFramebufferTexture2D", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int, int)>(
                "glFramebufferTexture2D");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3),
                     static_cast<int>(call.Arg(4)));
        }
    });
    registry.Add("glFramebufferRenderbuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, unsigned int)>(
                "glFramebufferRenderbuffer");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), call.Arg(2), call.Arg(3));
        }
    });
    registry.Add("glCheckFramebufferStatus", [](HleCall& call) {
        static const auto function = Gl<unsigned int (*)(unsigned int)>("glCheckFramebufferStatus");
        const unsigned int status = function != nullptr ? function(call.Arg(0)) : 0;
        if (status != 0x8cd5u /* GL_FRAMEBUFFER_COMPLETE */ &&
            LogAllowed("gles-fbo-incomplete", 8)) {
            TESSELLA_LOG_WARN("Tessella", "gles: glCheckFramebufferStatus(0x%x) -> 0x%x",
                              call.Arg(0), status);
        }
        call.Return(status);
    });
    registry.Add("glIsFramebuffer", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsFramebuffer");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glGenRenderbuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, unsigned int*)>("glGenRenderbuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer out = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glGenRenderbuffers", call.Arg(1), out, length, count)) {
            return;
        }
        function(count, static_cast<unsigned int*>(out.bytes));
    });
    registry.Add("glDeleteRenderbuffers", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, const unsigned int*)>("glDeleteRenderbuffers");
        if (function == nullptr) {
            return;
        }
        const int count = static_cast<int>(call.Arg(0));
        if (count < 0 || count > 65536) {
            return;
        }
        const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
        const Buffer names = GuestBuffer(call, call.Arg(1), length);
        if (!RequireArray("glDeleteRenderbuffers", call.Arg(1), names, length, count)) {
            return;
        }
        function(count, static_cast<const unsigned int*>(names.bytes));
    });
    // ES 3's object factories all share one shape: a count and a guest array of
    // GLuint names the driver fills. The names are the only thing that crosses
    // the boundary, so the handler validates the range and hands the arena
    // pointer over. Without these the shim exports the entry point, the call
    // succeeds, and the engine binds object zero because no name was written.
    {
        const auto add_name_array = [&registry](const char* gen_name, const char* del_name) {
            const auto gen = Gl<void (*)(int, unsigned int*)>(gen_name);
            const auto del = Gl<void (*)(int, const unsigned int*)>(del_name);
            const std::string gen_id = gen_name;
            const std::string del_id = del_name;
            registry.Add(gen_name, [gen, gen_id](HleCall& call) {
                if (gen == nullptr) {
                    return;
                }
                const int count = static_cast<int>(call.Arg(0));
                if (count < 0 || count > 65536) {
                    return;
                }
                const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
                const Buffer out = GuestBuffer(call, call.Arg(1), length);
                if (!RequireArray(gen_id.c_str(), call.Arg(1), out, length, count)) {
                    return;
                }
                gen(count, static_cast<unsigned int*>(out.bytes));
            });
            registry.Add(del_name, [del, del_id](HleCall& call) {
                if (del == nullptr) {
                    return;
                }
                const int count = static_cast<int>(call.Arg(0));
                if (count < 0 || count > 65536) {
                    return;
                }
                const std::size_t length = static_cast<std::size_t>(count) * sizeof(unsigned int);
                const Buffer names = GuestBuffer(call, call.Arg(1), length);
                if (!RequireArray(del_id.c_str(), call.Arg(1), names, length, count)) {
                    return;
                }
                del(count, static_cast<const unsigned int*>(names.bytes));
            });
        };
        add_name_array("glGenVertexArrays", "glDeleteVertexArrays");
        add_name_array("glGenSamplers", "glDeleteSamplers");
        add_name_array("glGenQueries", "glDeleteQueries");
        add_name_array("glGenTransformFeedbacks", "glDeleteTransformFeedbacks");
        add_name_array("glGenProgramPipelines", "glDeleteProgramPipelines");
    }

    // Unity 5 skins on ES 3 with transform feedback: a vertex pass writes the
    // skinned vertices into a buffer that the draws then read. Without the
    // varyings the program captures nothing, glBeginTransformFeedback fails,
    // and every skinned mesh is drawn from a buffer nothing wrote.
    registry.Add("glTransformFeedbackVaryings", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, int, const char* const*, unsigned int)>(
                "glTransformFeedbackVaryings");
        if (function == nullptr) {
            return;
        }
        // A bound for the copy, not a GL limit: every name takes at least one
        // capture component, and drivers offer few (the spec minimum, 64, on Mali).
        const int count = static_cast<int>(call.Arg(1));
        if (count < 0 || count > 1024) {
            return;
        }
        std::vector<std::uint32_t> pointers(static_cast<std::size_t>(count), 0);
        const std::size_t pointer_bytes = pointers.size() * sizeof(std::uint32_t);
        if (count > 0 && !call.CopyIn(call.Arg(2), pointers.data(), pointer_bytes)) {
            RejectBuffer("glTransformFeedbackVaryings", call.Arg(2), pointer_bytes);
            return;
        }
        std::vector<std::string> names(pointers.size());
        std::vector<const char*> strings(pointers.size(), nullptr);
        for (std::size_t i = 0; i < pointers.size(); ++i) {
            // The cap only stops a read through a name that was never terminated.
            if (!call.ReadCString(pointers[i], names[i], 1u << 12)) {
                RejectBuffer("glTransformFeedbackVaryings", pointers[i], 1);
                return;
            }
            strings[i] = names[i].c_str();
        }
        function(call.Arg(0), count, strings.data(), call.Arg(3));
    });
    registry.Add("glGetTransformFeedbackVarying", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int*, int*, unsigned int*, char*)>(
                "glGetTransformFeedbackVarying");
        if (function == nullptr) {
            return;
        }
        const int size = static_cast<int>(call.Arg(2));
        if (size < 0) {
            return;
        }
        int* length = call.Arg(3) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)))
                                       : nullptr;
        int* elements =
            call.Arg(4) != 0 ? reinterpret_cast<int*>(call.Mapped(call.Arg(4), sizeof(int))) : nullptr;
        unsigned int* type =
            call.Arg(5) != 0
                ? reinterpret_cast<unsigned int*>(call.Mapped(call.Arg(5), sizeof(unsigned int)))
                : nullptr;
        const Buffer name = GuestBuffer(call, call.Arg(6), static_cast<std::size_t>(size));
        if ((call.Arg(3) != 0 && length == nullptr) ||
            (call.Arg(4) != 0 && elements == nullptr) ||
            (call.Arg(5) != 0 && type == nullptr) ||
            !CheckBuffer("glGetTransformFeedbackVarying", call.Arg(6), name,
                         static_cast<std::size_t>(size))) {
            return;
        }
        if (MissingObject(call, call.Arg(0), "glGetTransformFeedbackVarying")) {
            if (length != nullptr) *length = 0;
            if (elements != nullptr) *elements = 0;
            if (type != nullptr) *type = 0;
            if (name.bytes != nullptr && size > 0) static_cast<char*>(name.bytes)[0] = '\0';
            return;
        }
        function(call.Arg(0), call.Arg(1), size, length, elements, type,
                 static_cast<char*>(name.bytes));
    });
    registry.Add("glBindRenderbuffer", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int)>("glBindRenderbuffer");
        if (function != nullptr) function(call.Arg(0), call.Arg(1));
    });
    registry.Add("glRenderbufferStorage", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int, int)>("glRenderbufferStorage");
        if (function != nullptr) {
            function(call.Arg(0), call.Arg(1), static_cast<int>(call.Arg(2)),
                     static_cast<int>(call.Arg(3)));
        }
    });
    registry.Add("glIsRenderbuffer", [](HleCall& call) {
        static const auto function = Gl<unsigned char (*)(unsigned int)>("glIsRenderbuffer");
        call.Return(function != nullptr ? function(call.Arg(0)) : 0);
    });
    registry.Add("glGetFramebufferAttachmentParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, unsigned int, int*)>(
                "glGetFramebufferAttachmentParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(3), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetFramebufferAttachmentParameteriv", call.Arg(3), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), call.Arg(2), out);
    });
    registry.Add("glGetRenderbufferParameteriv", [](HleCall& call) {
        static const auto function =
            Gl<void (*)(unsigned int, unsigned int, int*)>("glGetRenderbufferParameteriv");
        if (function == nullptr) {
            return;
        }
        int* out = reinterpret_cast<int*>(call.Mapped(call.Arg(2), sizeof(int)));
        if (out == nullptr) {
            RejectBuffer("glGetRenderbufferParameteriv", call.Arg(2), sizeof(int));
            return;
        }
        function(call.Arg(0), call.Arg(1), out);
    });

    // ---- readback and synchronisation -------------------------------------

    registry.Add("glReadPixels", [state](HleCall& call) {
        static const auto function =
            Gl<void (*)(int, int, int, int, unsigned int, unsigned int, void*)>("glReadPixels");
        if (function == nullptr) {
            return;
        }
        PixelStore store;
        std::uint32_t pack_buffer = 0;
        {
            const std::lock_guard lock(state->mutex);
            store = PackStoreLocked(*state);
            pack_buffer = state->pack_buffer;
        }
        const std::size_t length = ImageSize(call.Arg(2), call.Arg(3), call.Arg(4), call.Arg(5),
                                             store.alignment, store.row_length, store.skip_rows,
                                             store.skip_pixels);
        const std::size_t checked = length != 0 ? length : 1;
        void* pixels = nullptr;
        if (pack_buffer != 0) {
            // A bound pixel-pack buffer turns the argument into an offset; the
            // driver writes into its own memory and no guest range is involved.
            pixels = reinterpret_cast<void*>(static_cast<std::uintptr_t>(call.Arg(6)));
        } else if (call.Arg(6) != 0) {
            // The driver writes the whole image; a range it cannot write end to
            // end has to be refused rather than half-filled.
            pixels = call.Mapped(call.Arg(6), checked);
            if (pixels == nullptr) {
                RejectBuffer("glReadPixels", call.Arg(6), checked);
                return;
            }
        }
        function(static_cast<int>(call.Arg(0)), static_cast<int>(call.Arg(1)),
                 static_cast<int>(call.Arg(2)), static_cast<int>(call.Arg(3)), call.Arg(4),
                 call.Arg(5), pixels);
    });
    registry.Add("glFlush", [](HleCall&) {
        static const auto function = Gl<void (*)(void)>("glFlush");
        if (function != nullptr) function();
    });
    registry.Add("glFinish", [](HleCall&) {
        static const auto function = Gl<void (*)(void)>("glFinish");
        if (function != nullptr) function();
    });
}

}  // namespace tessella

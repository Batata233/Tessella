// Verifies software S3TC (DXT1/DXT3/DXT5) and ETC1 texture decoding alongside
// live GLES 1.1 HLE dispatch (glCompressedTexImage2D -> libGLESv1_CM glTexImage2D
// + glGetError) against the device EGL/GLES1 driver in a pbuffer context.
#include <EGL/egl.h>
#include <GLES/gl.h>
#include <array>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#include "armbat/a32_machine.h"
#include "armbat/guest_arena.h"
#include "armbat/hle.h"
#include "armbat/tessella_tweaks.h"

namespace {

constexpr unsigned int kEtc1Rgb8Oes = 0x8d64;
constexpr unsigned int kDxt1Rgb = 0x83f0;
constexpr unsigned int kDxt1Rgba = 0x83f1;
constexpr unsigned int kDxt3Rgba = 0x83f2;
constexpr unsigned int kDxt5Rgba = 0x83f3;

int failures = 0;

void Check(bool condition, const char* what) {
    printf("  %s %s\n", condition ? "ok  " : "FAIL", what);
    if (!condition) {
        ++failures;
    }
}

bool PixelEquals(const unsigned char* p, unsigned char r, unsigned char g, unsigned char b,
                 unsigned char a) {
    return p[0] == r && p[1] == g && p[2] == b && p[3] == a;
}

void WriteLe16(unsigned char* dst, std::uint16_t v) {
    dst[0] = static_cast<unsigned char>(v & 0xffu);
    dst[1] = static_cast<unsigned char>((v >> 8) & 0xffu);
}

void WriteLe32(unsigned char* dst, std::uint32_t v) {
    dst[0] = static_cast<unsigned char>(v & 0xffu);
    dst[1] = static_cast<unsigned char>((v >> 8) & 0xffu);
    dst[2] = static_cast<unsigned char>((v >> 16) & 0xffu);
    dst[3] = static_cast<unsigned char>((v >> 24) & 0xffu);
}

void TestS3tcAndEtc1Decoders() {
    printf("unit: DecodeCompressedTexture\n");

    // 1. DXT1 RGB (0x83f0), 4-color mode (c0=0xF800 red > c1=0x07E0 green).
    // Pixel 0..3 indices: 0, 1, 2, 3 -> lowest byte 0b11_10_01_00 = 0xE4.
    std::array<unsigned char, 8> dxt1_4color{};
    WriteLe16(dxt1_4color.data(), 0xF800);
    WriteLe16(dxt1_4color.data() + 2, 0x07E0);
    WriteLe32(dxt1_4color.data() + 4, 0x000000E4u);
    auto rgba = armbat::DecodeCompressedTexture(kDxt1Rgb, dxt1_4color.data(), dxt1_4color.size(), 4, 4);
    Check(rgba.size() == 64 &&
              PixelEquals(&rgba[0], 255, 0, 0, 255) &&
              PixelEquals(&rgba[4], 0, 255, 0, 255) &&
              PixelEquals(&rgba[8], 170, 85, 0, 255) &&
              PixelEquals(&rgba[12], 85, 170, 0, 255),
          "DXT1 4-color interpolation (c0 > c1)");

    // 2. DXT1 3-color mode (c0=0x001F blue <= c1=0xFFFF white):
    // 0x83f0 keeps A=255 for index 3; 0x83f1 yields punchthrough A=0 for index 3.
    std::array<unsigned char, 8> dxt1_3color{};
    WriteLe16(dxt1_3color.data(), 0x001F);
    WriteLe16(dxt1_3color.data() + 2, 0xFFFF);
    WriteLe32(dxt1_3color.data() + 4, 0x000000E4u);
    auto dxt1_rgb = armbat::DecodeCompressedTexture(kDxt1Rgb, dxt1_3color.data(), dxt1_3color.size(), 4, 4);
    auto dxt1_rgba = armbat::DecodeCompressedTexture(kDxt1Rgba, dxt1_3color.data(), dxt1_3color.size(), 4, 4);
    Check(dxt1_rgb.size() == 64 &&
              PixelEquals(&dxt1_rgb[8], 127, 127, 255, 255) &&
              PixelEquals(&dxt1_rgb[12], 0, 0, 0, 255),
          "DXT1_RGB (0x83f0) 3-color midpoint and opaque black index 3");
    Check(dxt1_rgba.size() == 64 &&
              PixelEquals(&dxt1_rgba[8], 127, 127, 255, 255) &&
              PixelEquals(&dxt1_rgba[12], 0, 0, 0, 0),
          "DXT1_RGBA (0x83f1) 3-color punchthrough alpha index 3");

    // 3. DXT3 (0x83f2): explicit 4-bit alpha nibbles + ALWAYS 4-color color interpolation
    // even when c0 <= c1 (c0=0x001F blue <= c1=0xF800 red).
    std::array<unsigned char, 16> dxt3{};
    dxt3[0] = 0x50;  // pixel 0 alpha=0x0 (0), pixel 1 alpha=0x5 (85)
    dxt3[1] = 0xFA;  // pixel 2 alpha=0xA (170), pixel 3 alpha=0xF (255)
    WriteLe16(dxt3.data() + 8, 0x001F);
    WriteLe16(dxt3.data() + 10, 0xF800);
    WriteLe32(dxt3.data() + 12, 0x000000E4u);
    auto dxt3_rgba = armbat::DecodeCompressedTexture(kDxt3Rgba, dxt3.data(), dxt3.size(), 4, 4);
    Check(dxt3_rgba.size() == 64 &&
              PixelEquals(&dxt3_rgba[0], 0, 0, 255, 0) &&
              PixelEquals(&dxt3_rgba[4], 255, 0, 0, 85) &&
              PixelEquals(&dxt3_rgba[8], 85, 0, 170, 170) &&
              PixelEquals(&dxt3_rgba[12], 170, 0, 85, 255),
          "DXT3 explicit 4-bit alpha and forced 4-color interpolation when c0 <= c1");

    // 4a. DXT5 (0x83f3): 8-alpha interpolation branch (a0=210 > a1=0) across 48-bit index packing.
    std::array<unsigned char, 16> dxt5_a{};
    dxt5_a[0] = 210;
    dxt5_a[1] = 0;
    // Pixels 0..7 = alpha indices 0..7: 0 + (1<<3) + (2<<6) + (3<<9) + (4<<12) + (5<<15) + (6<<18) + (7<<21)
    const std::uint64_t a_indices =
        0ull | (1ull << 3) | (2ull << 6) | (3ull << 9) |
        (4ull << 12) | (5ull << 15) | (6ull << 18) | (7ull << 21);
    for (int i = 0; i < 6; ++i) {
        dxt5_a[2 + i] = static_cast<unsigned char>((a_indices >> (8 * i)) & 0xffu);
    }
    WriteLe16(dxt5_a.data() + 8, 0x0000);
    WriteLe16(dxt5_a.data() + 10, 0xFFFF);
    WriteLe32(dxt5_a.data() + 12, 0u);  // all color index 0 (black)
    auto dxt5_rgba_a = armbat::DecodeCompressedTexture(kDxt5Rgba, dxt5_a.data(), dxt5_a.size(), 4, 4);
    Check(dxt5_rgba_a.size() == 64 &&
              dxt5_rgba_a[0 * 4 + 3] == 210 &&
              dxt5_rgba_a[1 * 4 + 3] == 0 &&
              dxt5_rgba_a[2 * 4 + 3] == 180 &&
              dxt5_rgba_a[3 * 4 + 3] == 150 &&
              dxt5_rgba_a[4 * 4 + 3] == 120 &&
              dxt5_rgba_a[5 * 4 + 3] == 90 &&
              dxt5_rgba_a[6 * 4 + 3] == 60 &&
              dxt5_rgba_a[7 * 4 + 3] == 30,
          "DXT5 8-alpha interpolation branch (a0 > a1)");

    // 4b. DXT5 (0x83f3): 6-alpha + 0/255 branch (a0=0 <= a1=100) and c0 <= c1 4-color RGB.
    std::array<unsigned char, 16> dxt5_b{};
    dxt5_b[0] = 0;
    dxt5_b[1] = 100;
    // Pixels 0..7 = alpha indices 0, 1, 2, 3, 4, 5, 6, 7.
    for (int i = 0; i < 6; ++i) {
        dxt5_b[2 + i] = static_cast<unsigned char>((a_indices >> (8 * i)) & 0xffu);
    }
    WriteLe16(dxt5_b.data() + 8, 0x001F);
    WriteLe16(dxt5_b.data() + 10, 0xF800);
    WriteLe32(dxt5_b.data() + 12, 0x000000E4u);
    auto dxt5_rgba_b = armbat::DecodeCompressedTexture(kDxt5Rgba, dxt5_b.data(), dxt5_b.size(), 4, 4);
    Check(dxt5_rgba_b.size() == 64 &&
              dxt5_rgba_b[2 * 4 + 3] == 20 &&
              dxt5_rgba_b[5 * 4 + 3] == 80 &&
              dxt5_rgba_b[6 * 4 + 3] == 0 &&
              dxt5_rgba_b[7 * 4 + 3] == 255 &&
              dxt5_rgba_b[3 * 4 + 0] == 170 &&
              dxt5_rgba_b[3 * 4 + 2] == 85,
          "DXT5 6-alpha + 0/255 branch (a0 <= a1) and forced 4-color RGB");

    // 5. Small/NPOT mip dimensions (1x1, 2x2, 5x3) and boundary checks.
    auto mip1x1 = armbat::DecodeCompressedTexture(kDxt1Rgb, dxt1_4color.data(), dxt1_4color.size(), 1, 1);
    auto mip2x2 = armbat::DecodeCompressedTexture(kDxt1Rgb, dxt1_4color.data(), dxt1_4color.size(), 2, 2);
    std::vector<unsigned char> blocks4(4 * 8, 0);
    std::memcpy(blocks4.data() + 3 * 8, dxt1_4color.data(), 8);  // block (1,1) has red/green/etc
    auto npot = armbat::DecodeCompressedTexture(kDxt1Rgb, blocks4.data(), blocks4.size(), 5, 5);
    Check(mip1x1.size() == 4 && PixelEquals(&mip1x1[0], 255, 0, 0, 255) &&
              mip2x2.size() == 16 && PixelEquals(&mip2x2[4], 0, 255, 0, 255) &&
              npot.size() == 100 && PixelEquals(&npot[(4 * 5 + 4) * 4], 255, 0, 0, 255),
          "S3TC sub-block/NPOT dimensions (1x1, 2x2, 5x5)");

    Check(armbat::DecodeCompressedTexture(kDxt1Rgb, dxt1_4color.data(), 7, 4, 4).empty() &&
              armbat::DecodeCompressedTexture(kDxt5Rgba, dxt5_a.data(), 15, 4, 4).empty() &&
              armbat::DecodeCompressedTexture(kDxt1Rgb, dxt1_4color.data(), 8, 0, 4).empty() &&
              armbat::DecodeCompressedTexture(0xDEADu, dxt1_4color.data(), 8, 4, 4).empty(),
          "Decoder rejects truncated input, invalid dimensions, and unknown formats");

    // 6. ETC1 basic sanity: all-zero 64-bit block decodes to 4x4 opaque pixels.
    std::array<unsigned char, 8> etc1_zero{};
    auto etc1_rgba = armbat::DecodeCompressedTexture(kEtc1Rgb8Oes, etc1_zero.data(), etc1_zero.size(), 4, 4);
    Check(etc1_rgba.size() == 64 && etc1_rgba[3] == 255 && etc1_rgba[63] == 255,
          "ETC1 basic decode sanity");
}

void TestGles1HleUploadAndRender() {
    printf("device: GLES 1.1 HLE glCompressedTexImage2D + render\n");

    const EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    const EGLint config_attrs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, EGL_OPENGL_ES_BIT,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_NONE,
    };
    const EGLint surface_attrs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
    const EGLint context_attrs[] = {EGL_CONTEXT_CLIENT_VERSION, 1, EGL_NONE};
    EGLConfig config = nullptr;
    EGLint num_configs = 0;
    if (!eglInitialize(display, nullptr, nullptr) ||
        !eglChooseConfig(display, config_attrs, &config, 1, &num_configs) || num_configs == 0) {
        Check(false, "EGL ES1 pbuffer config available");
        return;
    }
    const EGLSurface surface = eglCreatePbufferSurface(display, config, surface_attrs);
    const EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, context_attrs);
    if (surface == EGL_NO_SURFACE || context == EGL_NO_CONTEXT ||
        !eglMakeCurrent(display, surface, surface, context)) {
        Check(false, "EGL ES1 pbuffer context made current");
        return;
    }
    printf("  driver: %s, %s\n", glGetString(GL_RENDERER), glGetString(GL_VERSION));

    armbat::GuestArena arena(64u << 20);
    Check(arena.Ok(), "guest arena created for HLE test");
    if (!arena.Ok()) {
        eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroyContext(display, context);
        eglDestroySurface(display, surface);
        eglTerminate(display);
        return;
    }

    constexpr std::uint32_t kTrapAddr = 0x00100000;
    constexpr std::uint32_t kDataAddr = 0x00200000;
    constexpr std::uint32_t kStackBase = 0x00300000;
    constexpr std::uint32_t kStackTop = 0x00310000;
    constexpr std::uint32_t kStubBase = 0x00800000;
    Check(arena.Map(kTrapAddr, 4096) && arena.Map(kDataAddr, 4096) &&
              arena.Map(kStackBase, kStackTop - kStackBase),
          "mapped guest trap, data, and stack pages");
    const std::uint32_t svc0 = 0xEF000000u;
    std::memcpy(arena.Ptr(kTrapAddr), &svc0, sizeof(svc0));

    armbat::A32Machine machine(arena);
    machine.SetReturnTrap(kTrapAddr);
    machine.SetSp(kStackTop);

    armbat::HleRegistry registry(machine, arena, kStubBase);
    armbat::RegisterGlesFunctions(registry);
    std::string prepare_error;
    const bool prepared = registry.Prepare(&prepare_error);
    if (!prepared) {
        printf("    prepare error: %s\n", prepare_error.c_str());
    }
    Check(prepared, "HLE registry prepared");

    const std::uint32_t fn_compressed = registry.Resolve("glCompressedTexImage2D");
    const std::uint32_t fn_get_error = registry.Resolve("glGetError");
    const std::uint32_t fn_pixel_store = registry.Resolve("glPixelStorei");
    const std::uint32_t fn_tex_image = registry.Resolve("glTexImage2D");
    const std::uint32_t fn_tex_param_i = registry.Resolve("glTexParameteri");
    const std::uint32_t fn_enable = registry.Resolve("glEnable");
    const std::uint32_t fn_disable = registry.Resolve("glDisable");
    const std::uint32_t fn_is_enabled = registry.Resolve("glIsEnabled");
    Check(fn_compressed != 0 && fn_get_error != 0 && fn_pixel_store != 0 &&
              fn_tex_image != 0 && fn_tex_param_i != 0 && fn_enable != 0 &&
              fn_disable != 0 && fn_is_enabled != 0,
          "resolved GLES1 HLE stubs (compressed, pixelStore, texImage, texParam, enable)");

    // Solid green 4x4 DXT1 RGB block (c0 = 0x07E0, c1 = 0x0000, all index 0).
    std::array<unsigned char, 8> solid_green_dxt1{};
    WriteLe16(solid_green_dxt1.data(), 0x07E0);
    WriteLe16(solid_green_dxt1.data() + 2, 0x0000);
    std::memcpy(arena.Ptr(kDataAddr), solid_green_dxt1.data(), solid_green_dxt1.size());

    // Solid blue 4x4 DXT3 block (alpha=0xff, color c0=0x001F, all index 0).
    std::array<unsigned char, 16> solid_blue_dxt3{};
    std::memset(solid_blue_dxt3.data(), 0xFF, 8);
    WriteLe16(solid_blue_dxt3.data() + 8, 0x001F);
    WriteLe16(solid_blue_dxt3.data() + 10, 0x0000);
    std::memcpy(arena.Ptr(kDataAddr + 64), solid_blue_dxt3.data(), solid_blue_dxt3.size());

    // Solid magenta 4x4 DXT5 block (alpha=0xff, color c0=0xF81F, all index 0).
    std::array<unsigned char, 16> solid_magenta_dxt5{};
    solid_magenta_dxt5[0] = 255;
    solid_magenta_dxt5[1] = 255;
    WriteLe16(solid_magenta_dxt5.data() + 8, 0xF81F);
    WriteLe16(solid_magenta_dxt5.data() + 10, 0x0000);
    std::memcpy(arena.Ptr(kDataAddr + 128), solid_magenta_dxt5.data(), solid_magenta_dxt5.size());

    GLuint textures[3] = {};
    glGenTextures(3, textures);
    Check(textures[0] != 0 && glGetError() == GL_NO_ERROR, "generated ES1 textures cleanly");

    const auto draw_and_sample = [](GLuint tex, unsigned char* out_rgba) {
        glBindTexture(GL_TEXTURE_2D, tex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glEnable(GL_TEXTURE_2D);
        glMatrixMode(GL_PROJECTION);
        glLoadIdentity();
        glOrthof(-1.f, 1.f, -1.f, 1.f, -1.f, 1.f);
        glMatrixMode(GL_MODELVIEW);
        glLoadIdentity();
        glClearColor(0.f, 0.f, 0.f, 1.f);
        glClear(GL_COLOR_BUFFER_BIT);
        static const GLfloat verts[] = {-1.f, -1.f, 1.f, -1.f, -1.f, 1.f, 1.f, 1.f};
        static const GLfloat uvs[] = {0.f, 0.f, 1.f, 0.f, 0.f, 1.f, 1.f, 1.f};
        glEnableClientState(GL_VERTEX_ARRAY);
        glEnableClientState(GL_TEXTURE_COORD_ARRAY);
        glVertexPointer(2, GL_FLOAT, 0, verts);
        glTexCoordPointer(2, GL_FLOAT, 0, uvs);
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
        glReadPixels(8, 8, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, out_rgba);
        glDisableClientState(GL_TEXTURE_COORD_ARRAY);
        glDisableClientState(GL_VERTEX_ARRAY);
    };

    // Upload & draw DXT1 green via HLE stub.
    glBindTexture(GL_TEXTURE_2D, textures[0]);
    machine.CallFunction(fn_compressed,
                         {GL_TEXTURE_2D, 0, kDxt1Rgb, 4, 4, 0, 8, kDataAddr});
    const std::uint32_t err1 = machine.CallFunction(fn_get_error, {});
    unsigned char px1[4] = {};
    draw_and_sample(textures[0], px1);
    Check(err1 == GL_NO_ERROR && glGetError() == GL_NO_ERROR &&
              px1[0] <= 4 && px1[1] >= 250 && px1[2] <= 4,
          "GLES1 HLE DXT1 upload succeeds (glGetError==0) and samples green instead of white");

    // Upload & draw DXT3 blue via HLE stub.
    glBindTexture(GL_TEXTURE_2D, textures[1]);
    machine.CallFunction(fn_compressed,
                         {GL_TEXTURE_2D, 0, kDxt3Rgba, 4, 4, 0, 16, kDataAddr + 64});
    const std::uint32_t err2 = machine.CallFunction(fn_get_error, {});
    unsigned char px2[4] = {};
    draw_and_sample(textures[1], px2);
    Check(err2 == GL_NO_ERROR && glGetError() == GL_NO_ERROR &&
              px2[0] <= 4 && px2[1] <= 4 && px2[2] >= 250,
          "GLES1 HLE DXT3 upload succeeds (glGetError==0) and samples blue instead of white");

    // Upload & draw DXT5 magenta via HLE stub.
    glBindTexture(GL_TEXTURE_2D, textures[2]);
    machine.CallFunction(fn_compressed,
                         {GL_TEXTURE_2D, 0, kDxt5Rgba, 4, 4, 0, 16, kDataAddr + 128});
    const std::uint32_t err3 = machine.CallFunction(fn_get_error, {});
    unsigned char px3[4] = {};
    draw_and_sample(textures[2], px3);
    Check(err3 == GL_NO_ERROR && glGetError() == GL_NO_ERROR &&
              px3[0] >= 250 && px3[1] <= 4 && px3[2] >= 250,
          "GLES1 HLE DXT5 upload succeeds (glGetError==0) and samples magenta instead of white");

    // Verify GLES 1.1 HLE routes glPixelStorei to libGLESv1_CM (odd-width RGB texture upload)
    // and ForceAnisotropy triggers zero GL errors on ES1 contexts.
    GLuint extra_tex = 0;
    glGenTextures(1, &extra_tex);
    glBindTexture(GL_TEXTURE_2D, extra_tex);
    machine.CallFunction(fn_pixel_store, {GL_UNPACK_ALIGNMENT, 1u});
    const GLenum err_ps = glGetError();
    GLint unpack_align = 0;
    glGetIntegerv(GL_UNPACK_ALIGNMENT, &unpack_align);
    // Odd width 3x2 GL_RGB (9 bytes per row * 2 rows = 18 bytes) requires alignment=1;
    // alignment=4 expects 12*2=24 bytes and either reads past buffer or stripes rows.
    std::array<unsigned char, 18> cyan_rgb{};
    for (std::size_t i = 0; i < cyan_rgb.size(); i += 3) {
        cyan_rgb[i + 0] = 0;
        cyan_rgb[i + 1] = 255;
        cyan_rgb[i + 2] = 255;
    }
    std::memcpy(arena.Ptr(kDataAddr + 256), cyan_rgb.data(), cyan_rgb.size());
    armbat::tessella::SetAnisotropy(8);
    machine.CallFunction(fn_tex_param_i,
                         {GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR});
    machine.CallFunction(fn_tex_param_i,
                         {GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST});
    machine.CallFunction(fn_tex_image,
                         {GL_TEXTURE_2D, 0, GL_RGB, 3, 2, 0, GL_RGB, GL_UNSIGNED_BYTE,
                          kDataAddr + 256});
    unsigned char px4[4] = {};
    draw_and_sample(extra_tex, px4);
    const std::uint32_t err4 = machine.CallFunction(fn_get_error, {});
    armbat::tessella::SetAnisotropy(0);
    glDeleteTextures(1, &extra_tex);
    Check(unpack_align == 1 && err_ps == GL_NO_ERROR && err4 == GL_NO_ERROR &&
              glGetError() == GL_NO_ERROR && px4[0] == 0 && px4[1] == 255 && px4[2] == 255,
          "GLES1 HLE glPixelStorei(UNPACK_ALIGNMENT, 1) + 3x2 RGB + ForceAnisotropy zero error");

    // Verify GLES 1.1 fixed-function cap GL_ALPHA_TEST routes to libGLESv1_CM, not libGLESv2.
    machine.CallFunction(fn_enable, {GL_ALPHA_TEST});
    const std::uint32_t alpha_on = machine.CallFunction(fn_is_enabled, {GL_ALPHA_TEST});
    machine.CallFunction(fn_disable, {GL_ALPHA_TEST});
    const std::uint32_t alpha_off = machine.CallFunction(fn_is_enabled, {GL_ALPHA_TEST});
    const std::uint32_t alpha_err = machine.CallFunction(fn_get_error, {});
    Check(alpha_on == 1 && alpha_off == 0 && alpha_err == GL_NO_ERROR,
          "GLES1 HLE glEnable/glIsEnabled/glDisable(GL_ALPHA_TEST) routes to libGLESv1_CM");

    glDeleteTextures(3, textures);
    eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    eglDestroyContext(display, context);
    eglDestroySurface(display, surface);
    eglTerminate(display);
}

}  // namespace

int main() {
    TestS3tcAndEtc1Decoders();
    TestGles1HleUploadAndRender();
    printf("%s (%d failures)\n", failures == 0 ? "PASS" : "FAIL", failures);
    return failures == 0 ? 0 : 1;
}

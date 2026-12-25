# The binaries below are cross-compiled for the device and run over adb (see
# README), so they are deliberately not registered with ctest: a host-side
# `ctest` could only ever report "exec format error".
add_executable(tessella-selftest runtime/selftest_cli.cpp)
target_link_libraries(tessella-selftest PRIVATE tessella_selftest tessella_warnings)
target_compile_features(tessella-selftest PRIVATE cxx_std_20)

# Headless container: `tessella-apk <application.apk>` maps the APK's ARMv7
# libraries and prints what happened. Same class the shell uses.
add_executable(tessella-apk apk_tool.cpp)
target_link_libraries(tessella-apk PRIVATE tessella_core tessella_warnings)
target_compile_features(tessella-apk PRIVATE cxx_std_20)

# The read window the kernel serves read-only descriptors from: its own file, so
# the position bookkeeping can be checked against read()/lseek() without a guest.
add_executable(read_window_test read_window_test.cpp ../runtime/src/kernel/read_window.cpp)
target_include_directories(read_window_test PRIVATE ../runtime/include)
target_compile_features(read_window_test PRIVATE cxx_std_20)

# Which library a Java_* name binds to when two loaded libraries export it, in
# either load order: the lookup rule GuestContainer follows, without a guest.
add_executable(native_lookup_test native_lookup_test.cpp)
target_include_directories(native_lookup_test PRIVATE ../runtime/include)
target_compile_features(native_lookup_test PRIVATE cxx_std_20)

# The uniform precision match that glLinkProgram runs, against the device's own
# GLES driver in a pbuffer context: whether a refused pair links, and whether the
# shaders, which other programs can share, keep the guest's source.
add_executable(gles_precision_test gles_precision_test.cpp)
target_link_libraries(gles_precision_test PRIVATE tessella_core tessella_warnings EGL GLESv2)
target_compile_features(gles_precision_test PRIVATE cxx_std_20)

# Consecutive SIGSEGV read probes and StageClientIndices draw-drop behavior.
add_executable(guest_probe_test guest_probe_test.cpp)
target_link_libraries(guest_probe_test PRIVATE tessella_core tessella_warnings)
target_compile_features(guest_probe_test PRIVATE cxx_std_20)

# Software S3TC/ETC1 texture decoding and live GLES 1.1 HLE dispatch.
add_executable(gles_compressed_test gles_compressed_test.cpp)
target_link_libraries(gles_compressed_test PRIVATE tessella_core tessella_warnings EGL GLESv1_CM)
target_compile_features(gles_compressed_test PRIVATE cxx_std_20)

# DynamicLoader GameInstaller_nativeStart gate matching and LicenseCheck seeding.
add_executable(native_start_gate_test native_start_gate_test.cpp)
target_link_libraries(native_start_gate_test PRIVATE tessella_core tessella_warnings)
target_compile_features(native_start_gate_test PRIVATE cxx_std_20)

# Generic legacy FreeType font compatibility (SFNT VF detection & static TTF fallback).
add_executable(legacy_font_compat_test legacy_font_compat_test.cpp)
target_link_libraries(legacy_font_compat_test PRIVATE tessella_core tessella_warnings)
target_compile_features(legacy_font_compat_test PRIVATE cxx_std_20)

# Block 1: sleeping-thread guest signal delivery, chdir/getcwd, /proc/self/maps, ES3 UBO HLE.
add_executable(signal_sleep_test signal_sleep_test.cpp)
target_link_libraries(signal_sleep_test PRIVATE tessella_core tessella_warnings)
target_compile_features(signal_sleep_test PRIVATE cxx_std_20)

# Block 3: Last Run Report async-signal-safe formatter and session persistence.
add_executable(last_run_report_test last_run_report_test.cpp)
target_link_libraries(last_run_report_test PRIVATE tessella_core tessella_warnings)
target_compile_features(last_run_report_test PRIVATE cxx_std_20)

# Block 4: In-game GuestArena memory scanner, refinement, freeze, and PROT_NONE safety.
add_executable(memory_scanner_test memory_scanner_test.cpp)
target_link_libraries(memory_scanner_test PRIVATE tessella_core tessella_warnings)
target_compile_features(memory_scanner_test PRIVATE cxx_std_20)

# Block 5: Per-thread .hot profile segregation and audio-thread zero-overhead guard.
add_executable(aot_hot_segregation_test aot_hot_segregation_test.cpp)
target_link_libraries(aot_hot_segregation_test PRIVATE tessella_core tessella_warnings)
target_compile_features(aot_hot_segregation_test PRIVATE cxx_std_20)

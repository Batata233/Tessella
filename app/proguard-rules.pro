# Tessella — regras do R8 para o build release.
#
# O container é guiado por nomes: o código nativo (runtime/) acha classes do host
# por nome via JNI, a reescrita de dex dos jogos aponta chamadas para classes
# dev.tessella.runtime.* e o ClassLoader dos jogos tem o ClassLoader do app como pai
# (parent-first). Um jogo que usa androidx/kotlin/guava acaba usando a cópia do
# host; se o R8 renomeasse ou cortasse membros dela, o jogo quebraria com
# NoSuchMethodError. Por isso só o código de UI do Tessella (Compose) é encolhido
# e ofuscado; tudo que um jogo ou o nativo pode alcançar fica como está.

# Container (HLE, JNI, reescrita de dex, PackageManager de reflexão, Instrumentation).
# Inclui GuestNatives (swapCount/setTargetFps/setFpsUnlocked), GuestTask,
# GuestMotionEvent, GuestContentQuery, GuestLicense, GuestPresent, GuestController e GuestDex.
# Nota: assets/guestplatform.dex (platform/src/android/**) é compilado via d8 fora do R8.
-keep class dev.tessella.runtime.** { *; }
-keep interface dev.tessella.runtime.** { *; }

# Ponte NVIDIA Tegra/Shield alcançada via JNI FindClass e ClassLoader pai.
-keep class com.nvidia.nvsi.** { *; }

# Ponte JNI do motor Tessella e modelos/serializers/estados (Fases 1-4 / P1-P5).
-keep class dev.tessella.engine.TessellaNative { *; }
-keep class dev.tessella.engine.TessellaSession** { *; }
-keep class dev.tessella.engine.ExecutionMode** { *; }
-keep class dev.tessella.engine.SessionStats** { *; }
-keep class dev.tessella.engine.LastRunReport** { *; }
-keep class dev.tessella.engine.EnhancementDiagnostics** { *; }
-keep class dev.tessella.inspector.** { *; }
-keep interface dev.tessella.inspector.** { *; }
-keep class dev.tessella.input.ProfileJson** { *; }
-keep class dev.tessella.input.ProfileEdits** { *; }
-keep class dev.tessella.input.ControlProfile** { *; }
-keep class dev.tessella.input.ControlSetup** { *; }
-keep class dev.tessella.input.Preset** { *; }
-keep class dev.tessella.input.TouchTarget** { *; }
-keep class dev.tessella.input.TouchBinding** { *; }
-keep class dev.tessella.input.OverlayElement** { *; }
-keep class dev.tessella.input.OverlayLayout** { *; }
-keep class dev.tessella.input.AxisSettings** { *; }
-keep class dev.tessella.input.BindingSource** { *; }
-keep class dev.tessella.input.OverlayEmit** { *; }
-keep class dev.tessella.input.GamepadCodes** { *; }
-keep class dev.tessella.monitor.HardwareMonitorConfig** { *; }
-keep class dev.tessella.monitor.HardwareMetrics** { *; }
-keep class dev.tessella.monitor.HardwareTelemetrySampler** { *; }
-keep class dev.tessella.ingame.RestartOverridesDraft** { *; }
-keep class dev.tessella.ingame.InGameMenuSnapshot** { *; }
-keep class dev.tessella.ingame.InGameMenuStore** { *; }
-keep class dev.tessella.mods.BinaryPatch** { *; }
-keep class dev.tessella.mods.ModInfo** { *; }
-keep class dev.tessella.mods.ModParser** { *; }
-keep class dev.tessella.mods.IpsParser** { *; }
-keep class dev.tessella.mods.MiniJson** { *; }
-keep enum dev.tessella.** { *; }

-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Bibliotecas que um jogo pode resolver pelo ClassLoader pai.
-keep class !androidx.compose.**,androidx.** { *; }
-keep interface !androidx.compose.**,androidx.** { *; }
-keep class kotlin.** { *; }
-keep class kotlinx.** { *; }
-keep class com.google.** { *; }
-keep class com.android.tools.smali.** { *; }
-keep class org.** { *; }

# Classes que o sistema instancia por nome (manifesto) já vêm do aapt2; os
# atributos abaixo preservam stack traces legíveis e anotações de runtime.
-keepattributes Signature,InnerClasses,EnclosingMethod,*Annotation*,SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Referências opcionais de guava/dexlib2 a classes que o Android não tem.
-dontwarn com.google.errorprone.annotations.**
-dontwarn com.google.j2objc.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**
-dontwarn sun.misc.Unsafe
-dontwarn java.lang.invoke.**
-dontwarn javax.lang.model.**
-dontwarn com.google.auto.**
-dontwarn org.jetbrains.annotations.**
-dontwarn android.**
-dontwarn dalvik.**
-dontwarn libcore.**
-dontwarn com.android.internal.**
-dontwarn java.lang.reflect.AnnotatedType

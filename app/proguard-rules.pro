# Tessella — regras do R8 para o build release.
#
# O container é guiado por nomes: o código nativo (runtime/) acha classes do host
# por nome via JNI, a reescrita de dex dos jogos aponta chamadas para classes
# dev.armbat.* e o ClassLoader dos jogos tem o ClassLoader do app como pai
# (parent-first). Um jogo que usa androidx/kotlin/guava acaba usando a cópia do
# host; se o R8 renomeasse ou cortasse membros dela, o jogo quebraria com
# NoSuchMethodError. Por isso só o código de UI do Tessella (Compose) é encolhido
# e ofuscado; tudo que um jogo ou o nativo pode alcançar fica como está.

# Container (HLE, JNI, reescrita de dex, PackageManager de reflexão, Instrumentation).
-keep class dev.armbat.** { *; }
-keep interface dev.armbat.** { *; }

# Ponte JNI do motor Tessella e o que o nativo devolve como JSON.
-keep class dev.tessella.engine.TessellaNative { *; }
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

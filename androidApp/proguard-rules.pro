# Add project specific ProGuard/R8 rules here.

# Retrace support: preserve source file and line numbers for stack traces
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Annotation retention for runtime reflection & serialization
-keepattributes *Annotation*
-keepattributes InnerClasses,EnclosingMethod

# Compose
-dontwarn androidx.compose.**

# Koog AI agents (zero reflection with native Tool<Args, Result>)
-dontwarn ai.koog.utils.io.**

# Koog tool parameter descriptions for LLM JSON schema generation
-keep @interface ai.koog.agents.core.tools.annotations.LLMDescription

# Ktor (engine discovery handled by Ktor consumer rules)
-dontwarn java.lang.management.**
-dontwarn io.ktor.**

# OpenTelemetry optional & incubator packages (Koog transitive)
-dontwarn com.google.auto.value.AutoValue**
-dontwarn io.opentelemetry.api.incubator.**
-dontwarn io.opentelemetry.sdk.metrics.internal.descriptor.**
-dontwarn io.opentelemetry.sdk.common.**
-dontwarn io.opentelemetry.api.internal.**
-dontwarn org.osgi.**

# Compile-time static analysis annotations (referenced by Google Tink & OpenTelemetry)
-dontwarn com.google.errorprone.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.checkerframework.**

# LiteRT-LM on-device EmbeddingGemma 2 runtime (verify manifest merge & R8 in Android CI)
-keep class com.google.ai.edge.litertlm.** { *; }
-dontwarn com.google.ai.edge.litert.**
-dontwarn com.google.gson.**






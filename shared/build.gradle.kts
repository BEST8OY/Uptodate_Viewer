plugins {
    id("org.jetbrains.kotlin.multiplatform")
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kover)
}

kotlin {
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }

    android {
        namespace = "com.clinref.shared"
        compileSdk {
            version = release(libs.versions.android.compileSdk.get().toInt()) {
                minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
            }
        }
        minSdk = libs.versions.android.minSdk.get().toInt()

        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        }

        androidResources {
            enable = true
        }

        withHostTest {
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
        }
    }

    sourceSets {
        commonMain {
            dependencies {
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kzstd)
                implementation(libs.ksoup)
                implementation(libs.sqlite.bundled)
                implementation(libs.room3.runtime)
                implementation(libs.koin.core)
                implementation(libs.koin.compose)
                implementation(libs.koin.compose.viewmodel)
                implementation(libs.lifecycle.viewmodel)
                implementation(libs.lifecycle.viewmodel.savedstate)
                implementation(libs.lifecycle.viewmodel.compose)
                implementation(libs.navigation3.runtime)
                implementation(libs.navigation3.ui)
                implementation(libs.lifecycle.viewmodel.navigation3)
                implementation(libs.compose.runtime)
                implementation(libs.compose.foundation)
                implementation(libs.compose.material3)
                implementation(libs.compose.ui)
                implementation(libs.compose.material.icons.extended)
                implementation(libs.compose.components.resources)
                implementation(libs.markdown.renderer)
                implementation(libs.markdown.renderer.m3)

                // Koog AI agents
                implementation(libs.koog.agents)
                implementation(libs.koog.agents.tools)
                implementation(libs.koog.prompt.executor.openai.client)
                implementation(libs.koog.prompt.executor.anthropic.client)
                implementation(libs.koog.prompt.executor.google.client)
                implementation(libs.koog.prompt.executor.openrouter.client)
            }
        }

        commonTest {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.junit)
                implementation(libs.mockk)
                implementation(libs.coroutines.test)
                implementation(libs.turbine)
                implementation(libs.koog.agents.test)
            }
        }

        androidMain {
            dependencies {
                implementation(libs.core.ktx)
                implementation(libs.webkit)
                implementation(libs.activity.compose)
                implementation(libs.koog.http.client.okhttp)
                implementation(libs.koog.utils.jvm)
            }
        }

        getByName("desktopMain") {
            dependencies {
                implementation(libs.koog.http.client.okhttp)
                implementation(libs.koog.utils.jvm)
                implementation(libs.kotlinx.coroutines.swing)
            }
        }

        getByName("androidHostTest") {
            dependencies {
            }
        }
    }
}

configurations.configureEach {
    exclude(group = "ai.koog", module = "utils-android")
}

dependencies {
    add("kspAndroid", libs.room3.compiler)
    add("kspDesktop", libs.room3.compiler)
}

kover {
    reports {
        filters {
            excludes {
                androidGeneratedClasses()
                classes(
                    "*.AppDatabase_Impl*",
                    "*.AppDatabaseConstructor*",
                    "*.*Dao_Impl*",
                    "*.*\$serializer*",
                    "*ComposableSingletons*",
                    "*.*_Factory*",
                    "*.*_MembersInjector*"
                )
                annotatedBy(
                    "androidx.compose.runtime.Composable",
                    "org.jetbrains.compose.ui.tooling.preview.Preview",
                    "androidx.compose.ui.tooling.preview.Preview"
                )
            }
        }
    }
}

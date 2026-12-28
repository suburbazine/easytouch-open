import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":shared"))
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation(libs.kotlinx.coroutines.swing)

    testImplementation(libs.junit)
}

compose.desktop {
    application {
        mainClass = "dev.easytouch.rv.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "EasyTouchOpen"
            packageVersion = "1.0.0"
            description = "Open-source local-first Bluetooth & Cloud controller for Micro-Air EasyTouch RV thermostats"
            vendor = "Xtremission LLC"
            copyright = "Copyright (c) 2026 EasyTouch Open Contributors (MIT License)"

            modules(
                "java.instrument",
                "java.logging",
                "java.management",
                "java.naming",
                "java.prefs",
                "java.security.jgss",
                "jdk.crypto.ec",
                "jdk.unsupported",
            )

            windows {
                menuGroup = "EasyTouch Open"
                shortcut = true
                upgradeUuid = "9B7E4B6A-5D8F-4A2B-8C1F-2E74E6A10350"
                iconFile.set(project.file("src/main/resources/icons/app_icon.ico"))
            }
            macOS {
                bundleID = "dev.easytouch.rv.desktop"
                iconFile.set(project.file("src/main/resources/icons/app_icon.icns"))
            }
            linux {
                packageName = "easytouch-open"
                menuGroup = "Utility"
                iconFile.set(project.file("src/main/resources/icons/app_icon.png"))
            }
        }
    }
}
